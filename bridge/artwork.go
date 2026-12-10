package main

import (
	"bytes"
	"container/list"
	"context"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"image"
	"image/color"
	"image/draw"
	_ "image/gif"
	"image/jpeg"
	_ "image/png"
	"io"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"sync"
	"syscall"
	"time"

	xdraw "golang.org/x/image/draw"
	_ "golang.org/x/image/webp"
)

const (
	maxArtworkBytes = 8 << 20
	maxArtworkSide  = 512
	maxArtworkArea  = 24_000_000
	maxCacheBytes   = 16 << 20
)

var errImageSize = errors.New("artwork exceeds size limit")

type artworkEntry struct {
	id   string
	data []byte
}

type artworkCache struct {
	mu      sync.Mutex
	order   *list.List
	entries map[string]*list.Element
	size    int
}

func newArtworkCache() *artworkCache {
	return &artworkCache{order: list.New(), entries: make(map[string]*list.Element)}
}

func (c *artworkCache) put(data []byte) string {
	digest := sha256.Sum256(data)
	id := hex.EncodeToString(digest[:])
	c.mu.Lock()
	defer c.mu.Unlock()
	if element := c.entries[id]; element != nil {
		c.order.MoveToFront(element)
		return id
	}
	for c.size+len(data) > maxCacheBytes && c.order.Len() > 0 {
		last := c.order.Back()
		entry := last.Value.(artworkEntry)
		delete(c.entries, entry.id)
		c.size -= len(entry.data)
		c.order.Remove(last)
	}
	c.entries[id] = c.order.PushFront(artworkEntry{id, data})
	c.size += len(data)
	return id
}

func (c *artworkCache) get(id string) []byte {
	c.mu.Lock()
	defer c.mu.Unlock()
	if element := c.entries[id]; element != nil {
		c.order.MoveToFront(element)
		return element.Value.(artworkEntry).data
	}
	return nil
}

type artworkResolver struct {
	http       *http.Client
	cache      *artworkCache
	allowed    map[string]bool
	ffmpegPath string
}

func newArtworkResolver(cache *artworkCache, allowedHosts []string) *artworkResolver {
	allowed := make(map[string]bool)
	for _, host := range allowedHosts {
		allowed[strings.ToLower(strings.TrimSuffix(host, "."))] = true
	}
	ffmpeg, _ := exec.LookPath("ffmpeg")
	a := &artworkResolver{cache: cache, allowed: allowed, ffmpegPath: ffmpeg}
	a.http = &http.Client{
		Timeout: 5 * time.Second,
		Transport: &http.Transport{
			DialContext:            a.dial,
			MaxIdleConns:           8,
			IdleConnTimeout:        30 * time.Second,
			TLSHandshakeTimeout:    3 * time.Second,
			ResponseHeaderTimeout:  3 * time.Second,
			MaxResponseHeaderBytes: 64 << 10,
		},
		CheckRedirect: func(req *http.Request, via []*http.Request) error {
			if len(via) >= 4 || req.URL.User != nil || (req.URL.Scheme != "https" && req.URL.Scheme != "http") {
				return errors.New("artwork redirect refused")
			}
			if via[len(via)-1].URL.Scheme == "https" && req.URL.Scheme == "http" {
				return errors.New("artwork HTTPS downgrade refused")
			}
			return nil
		},
	}
	return a
}

var carrierNAT = netip.MustParsePrefix("100.64.0.0/10")

func (a *artworkResolver) dial(ctx context.Context, network, addr string) (net.Conn, error) {
	host, port, err := net.SplitHostPort(addr)
	if err != nil {
		return nil, err
	}
	ips, err := net.DefaultResolver.LookupNetIP(ctx, "ip", host)
	if err != nil {
		return nil, err
	}
	dialer := net.Dialer{Timeout: 2 * time.Second, FallbackDelay: -1}
	allowed := a.allowed[strings.ToLower(strings.TrimSuffix(host, "."))]
	lastErr := errors.New("artwork origin must be public or explicitly allowed")
	for _, resolved := range ips {
		ip := resolved.Unmap()
		if !ip.IsGlobalUnicast() && !(allowed && ip.IsLoopback()) ||
			!allowed && (ip.IsPrivate() || ip.IsLoopback() || carrierNAT.Contains(ip)) {
			continue
		}
		conn, err := dialer.DialContext(ctx, network, net.JoinHostPort(ip.String(), port))
		if err == nil {
			return conn, nil
		}
		lastErr = err
	}
	return nil, lastErr
}

func (a *artworkResolver) run(ctx context.Context, s *state) {
	changed, stop := s.watch()
	defer stop()
	retry := time.NewTicker(8 * time.Second)
	defer retry.Stop()
	var previous artworkTask
	type result struct {
		task artworkTask
		id   string
	}
	results := make(chan result, 1)
	// At most one image decoder runs at a time even during a burst of skips.
	var cancel context.CancelFunc
	defer func() {
		if cancel != nil {
			cancel()
		}
	}()
	busy := false
	launch := func() {
		task := s.currentArtwork()
		if task == previous {
			return
		}
		if busy {
			cancel()
			previous = artworkTask{}
			return
		}
		previous = task
		if task.artURL == "" && task.mediaURL == "" {
			return
		}
		var jobCtx context.Context
		jobCtx, cancel = context.WithTimeout(ctx, 7*time.Second)
		busy = true
		go func() {
			data := a.resolve(jobCtx, task)
			var id string
			if data != nil && jobCtx.Err() == nil {
				id = a.cache.put(data)
			}
			results <- result{task, id}
		}()
	}
	launch()
	for {
		select {
		case <-ctx.Done():
			return
		case <-changed:
			launch()
		case res := <-results:
			busy = false
			cancel()
			if res.id != "" {
				s.setArtwork(res.task, res.id)
			}
			launch()
		case <-retry.C:
			if !busy {
				view := s.snapshot()
				if view.Player != nil && view.Player.Artwork == "" {
					previous = artworkTask{}
					launch()
				}
			}
		}
	}
}

func (a *artworkResolver) resolve(ctx context.Context, task artworkTask) []byte {
	if task.artURL != "" {
		if data, err := a.readURL(ctx, task.artURL); err == nil {
			if normalized, err := normalizeArtwork(data); err == nil {
				return normalized
			}
		}
	}
	media, err := localPath(task.mediaURL)
	if err != nil {
		return nil
	}
	if data := a.embedded(ctx, media); data != nil {
		if normalized, err := normalizeArtwork(data); err == nil {
			return normalized
		}
	}
	for _, name := range []string{"cover", "folder", "front", "album", "Cover", "Folder", "Front", "Album"} {
		for _, ext := range []string{".jpg", ".jpeg", ".png", ".webp"} {
			if ctx.Err() != nil {
				return nil
			}
			if data, err := readFile(filepath.Join(filepath.Dir(media), name+ext)); err == nil {
				if normalized, err := normalizeArtwork(data); err == nil {
					return normalized
				}
			}
		}
	}
	return nil
}

func (a *artworkResolver) readURL(ctx context.Context, raw string) ([]byte, error) {
	if len(raw) > maxArtworkBytes*2 {
		return nil, errImageSize
	}
	if strings.HasPrefix(raw, "data:") {
		media, content, ok := strings.Cut(strings.TrimPrefix(raw, "data:"), ",")
		if !ok || !strings.HasPrefix(strings.ToLower(media), "image/") {
			return nil, errors.New("invalid image data URI")
		}
		content, err := url.PathUnescape(content)
		if err != nil {
			return nil, err
		}
		if strings.HasSuffix(strings.ToLower(media), ";base64") {
			return readLimited(base64.NewDecoder(base64.StdEncoding, strings.NewReader(content)))
		}
		return readLimited(strings.NewReader(content))
	}
	u, err := url.Parse(raw)
	if err != nil {
		return nil, err
	}
	switch u.Scheme {
	case "file":
		path, err := localPath(raw)
		if err != nil {
			return nil, err
		}
		return readFile(path)
	case "http", "https":
		if u.Host == "" || u.User != nil {
			return nil, errors.New("invalid artwork origin")
		}
		req, err := http.NewRequestWithContext(ctx, http.MethodGet, raw, nil)
		if err != nil {
			return nil, err
		}
		req.Header.Set("Accept", "image/*")
		resp, err := a.http.Do(req)
		if err != nil {
			return nil, err
		}
		defer resp.Body.Close()
		if resp.StatusCode != http.StatusOK || resp.ContentLength > maxArtworkBytes {
			return nil, errors.New("artwork unavailable")
		}
		return readLimited(resp.Body)
	default:
		return nil, errors.New("unsupported artwork URI")
	}
}

func localPath(raw string) (string, error) {
	u, err := url.Parse(raw)
	if err != nil || u.Scheme != "file" || u.User != nil || (u.Host != "" && u.Host != "localhost") ||
		!filepath.IsAbs(u.Path) {
		return "", errors.New("invalid local file URI")
	}
	return u.Path, nil
}

func regularFile(path string) (*os.File, error) {
	// Check before and after opening to avoid waiting on a FIFO or reading a device.
	before, err := os.Stat(path)
	if err != nil {
		return nil, err
	}
	if !before.Mode().IsRegular() {
		return nil, errors.New("artwork source is not a regular file")
	}
	f, err := os.OpenFile(path, os.O_RDONLY|syscall.O_NONBLOCK, 0)
	if err != nil {
		return nil, err
	}
	after, err := f.Stat()
	if err != nil || !after.Mode().IsRegular() {
		f.Close()
		return nil, errors.New("artwork source is not a regular file")
	}
	return f, nil
}

func readFile(path string) ([]byte, error) {
	f, err := regularFile(path)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	return readLimited(f)
}

func readLimited(r io.Reader) ([]byte, error) {
	data, err := io.ReadAll(io.LimitReader(r, maxArtworkBytes+1))
	if len(data) > maxArtworkBytes {
		return nil, errImageSize
	}
	return data, err
}

func (a *artworkResolver) embedded(parent context.Context, path string) []byte {
	if a.ffmpegPath == "" {
		return nil
	}
	file, err := regularFile(path)
	if err != nil {
		return nil
	}
	defer file.Close()
	ctx, cancel := context.WithTimeout(parent, 2400*time.Millisecond)
	defer cancel()
	cmd := exec.CommandContext(ctx, a.ffmpegPath, "-hide_banner", "-loglevel", "error", "-nostdin",
		"-protocol_whitelist", "file,pipe", "-i", "/proc/self/fd/3", "-map", "0:v:disp:attached_pic",
		"-frames:v", "1", "-c:v", "copy", "-f", "image2pipe", "pipe:1")
	cmd.ExtraFiles = []*os.File{file}
	out, err := cmd.StdoutPipe()
	if err != nil || cmd.Start() != nil {
		return nil
	}
	data, err := readLimited(out)
	if err != nil {
		cancel()
	}
	if cmd.Wait() != nil || err != nil {
		return nil
	}
	return data
}

func normalizeArtwork(original []byte) ([]byte, error) {
	cfg, _, err := image.DecodeConfig(bytes.NewReader(original))
	if err != nil {
		return nil, err
	}
	if cfg.Width < 1 || cfg.Height < 1 || cfg.Width > 8192 || cfg.Height > 8192 || cfg.Width*cfg.Height > maxArtworkArea {
		return nil, errImageSize
	}
	src, _, err := image.Decode(bytes.NewReader(original))
	if err != nil {
		return nil, err
	}
	ratio := min(1, float64(maxArtworkSide)/float64(max(cfg.Width, cfg.Height)))
	dst := image.NewRGBA(image.Rect(0, 0, max(1, int(float64(cfg.Width)*ratio)), max(1, int(float64(cfg.Height)*ratio))))
	draw.Draw(dst, dst.Bounds(), image.NewUniform(color.RGBA{18, 19, 24, 255}), image.Point{}, draw.Src)
	xdraw.CatmullRom.Scale(dst, dst.Bounds(), src, src.Bounds(), draw.Over, nil)
	var out bytes.Buffer
	err = jpeg.Encode(&out, dst, &jpeg.Options{Quality: 89})
	return out.Bytes(), err
}
