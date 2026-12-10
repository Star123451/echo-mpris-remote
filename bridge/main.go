package main

import (
	"context"
	"crypto/rand"
	"errors"
	"flag"
	"fmt"
	"log"
	"net"
	"net/http"
	"os"
	"os/signal"
	"path/filepath"
	"strconv"
	"strings"
	"syscall"
	"time"
)

type hosts []string

func (h *hosts) String() string { return strings.Join(*h, ",") }

func (h *hosts) Set(value string) error {
	host := strings.TrimSpace(value)
	if host == "" || strings.ContainsAny(host, "/@ \\") {
		return errors.New("expected an artwork hostname or IP address")
	}
	*h = append(*h, host)
	return nil
}

func main() {
	if err := run(); err != nil {
		log.Fatal(err)
	}
}

func run() error {
	base, err := os.UserConfigDir()
	if err != nil {
		return err
	}
	port := flag.Int("port", 8765, "loopback TCP port")
	config := flag.String("config", filepath.Join(base, "echo-mpris-remote"), "configuration directory")
	var privateArtHosts hosts
	flag.Var(&privateArtHosts, "art-host", "allow fetching artwork from this otherwise private hostname or IP (repeatable)")
	flag.Usage = func() {
		fmt.Fprintln(flag.CommandLine.Output(), "Usage: echo-mpris-bridge [options] [token | rotate-token]")
		flag.PrintDefaults()
	}
	flag.Parse()
	if flag.NArg() > 1 || *port < 1 || *port > 65535 {
		flag.Usage()
		return errors.New("invalid options")
	}
	operation := flag.Arg(0)
	if operation != "" && operation != "token" && operation != "rotate-token" {
		return errors.New("unknown command")
	}
	token, err := secret(*config, operation == "rotate-token")
	if err != nil {
		return err
	}
	if operation != "" {
		fmt.Println(token)
		return nil
	}
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()

	s := newState()
	cache := newArtworkCache()
	monitor := newMPRIS(s)
	vol := newVolumeControl(s)
	a := newAPI(s, cache, token, monitor.control, vol.apply)
	listener, err := net.Listen("tcp4", net.JoinHostPort("127.0.0.1", strconv.Itoa(*port)))
	if err != nil {
		return err
	}
	defer listener.Close()
	server := &http.Server{
		Handler: a.handler(), ReadHeaderTimeout: 5 * time.Second, ReadTimeout: 6 * time.Second,
		IdleTimeout: time.Minute, MaxHeaderBytes: 16 << 10,
		BaseContext: func(net.Listener) context.Context { return ctx },
	}
	go monitor.run(ctx)
	go vol.run(ctx)
	go newArtworkResolver(cache, privateArtHosts).run(ctx, s)
	go func() {
		<-ctx.Done()
		shutdown, cancel := context.WithTimeout(context.Background(), 3*time.Second)
		defer cancel()
		_ = server.Shutdown(shutdown)
	}()
	log.Printf("Bridge listening on %s", listener.Addr())
	if err := server.Serve(listener); !errors.Is(err, http.ErrServerClosed) {
		return err
	}
	return nil
}

func secret(dir string, replace bool) (string, error) {
	path := filepath.Join(dir, "token")
	read := func() (string, error) {
		data, err := os.ReadFile(path)
		if err != nil {
			return "", err
		}
		token := strings.TrimSpace(string(data))
		if len(token) < 26 || strings.ContainsAny(token, " \t\r\n") {
			return "", errors.New("invalid token file, use rotate-token to replace it")
		}
		return token, nil
	}
	if !replace {
		token, err := read()
		if !errors.Is(err, os.ErrNotExist) {
			return token, err
		}
	}
	if err := os.MkdirAll(dir, 0700); err != nil {
		return "", err
	}
	tmp, err := os.CreateTemp(dir, ".token-*")
	if err != nil {
		return "", err
	}
	defer os.Remove(tmp.Name())
	token := rand.Text()
	_, writeErr := fmt.Fprintln(tmp, token)
	closeErr := tmp.Close()
	if err := errors.Join(writeErr, closeErr); err != nil {
		return "", err
	}
	if replace {
		err = os.Rename(tmp.Name(), path)
	} else {
		err = os.Link(tmp.Name(), path)
		if errors.Is(err, os.ErrExist) {
			return read()
		}
	}
	return token, err
}
