package main

import (
	"context"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net/http"
	"strings"
	"sync"
	"time"
)

type api struct {
	state   *state
	cache   *artworkCache
	token   [sha256.Size]byte
	command func(context.Context, player, controlRequest) error
	volume  func(context.Context, controlRequest) error
	control sync.Mutex
	streams chan struct{}
}

func newAPI(s *state, cache *artworkCache, token string, command func(context.Context, player, controlRequest) error, volume func(context.Context, controlRequest) error) *api {
	return &api{
		state: s, cache: cache, token: sha256.Sum256([]byte(token)), command: command, volume: volume,
		streams: make(chan struct{}, 8),
	}
}

func (a *api) handler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /v1/events", a.events)
	mux.HandleFunc("GET /v1/state", a.getState)
	mux.HandleFunc("GET /v1/art/{id}", a.artwork)
	mux.HandleFunc("POST /v1/control", a.postControl)
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Cache-Control", "no-store")
		w.Header().Set("X-Content-Type-Options", "nosniff")
		value, ok := strings.CutPrefix(r.Header.Get("Authorization"), "Bearer ")
		hash := sha256.Sum256([]byte(value))
		if !ok || subtle.ConstantTimeCompare(hash[:], a.token[:]) != 1 {
			w.Header().Set("WWW-Authenticate", "Bearer")
			http.Error(w, "pairing token required", http.StatusUnauthorized)
			return
		}
		mux.ServeHTTP(w, r)
	})
}

func (a *api) getState(w http.ResponseWriter, _ *http.Request) {
	w.Header().Set("Content-Type", "application/json")
	_ = json.NewEncoder(w).Encode(a.state.snapshot())
}

func (a *api) events(w http.ResponseWriter, r *http.Request) {
	select {
	case a.streams <- struct{}{}:
		defer func() { <-a.streams }()
	default:
		http.Error(w, "too many event streams", http.StatusServiceUnavailable)
		return
	}
	w.Header().Set("Content-Type", "text/event-stream")
	w.Header().Set("X-Accel-Buffering", "no")
	watcher, stop := a.state.watch()
	defer stop()
	ticker := time.NewTicker(10 * time.Second)
	defer ticker.Stop()
	response := http.NewResponseController(w)
	// A stalled client must release its slot while healthy streams stay open indefinitely.
	writeEvent := func(event string) bool {
		_ = response.SetWriteDeadline(time.Now().Add(4 * time.Second))
		_, err := io.WriteString(w, event)
		return err == nil && response.Flush() == nil
	}
	event := func() bool {
		data, err := json.Marshal(a.state.snapshot())
		return err == nil && writeEvent("data: "+string(data)+"\n\n")
	}
	if !event() {
		return
	}
	for {
		select {
		case <-r.Context().Done():
			return
		case <-ticker.C:
			if !writeEvent(": keepalive\n\n") {
				return
			}
		case <-watcher:
			if !event() {
				return
			}
		}
	}
}

func (a *api) artwork(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("id")
	data := a.cache.get(id)
	if data == nil {
		http.NotFound(w, r)
		return
	}
	w.Header().Set("Content-Type", "image/jpeg")
	w.Header().Set("Cache-Control", "private, max-age=86400, immutable")
	w.Header().Set("ETag", fmt.Sprintf("%q", id))
	if r.Header.Get("If-None-Match") == w.Header().Get("ETag") {
		w.WriteHeader(http.StatusNotModified)
		return
	}
	_, _ = w.Write(data)
}

func (a *api) postControl(w http.ResponseWriter, r *http.Request) {
	var req controlRequest
	decoder := json.NewDecoder(http.MaxBytesReader(w, r.Body, 2048))
	decoder.DisallowUnknownFields()
	if err := decoder.Decode(&req); err != nil || decoder.Decode(new(any)) != io.EOF {
		http.Error(w, "invalid command body", http.StatusBadRequest)
		return
	}
	switch req.Action {
	case "select", "play", "pause", "previous", "next", "seek", "mute":
	case "volume":
		hasAbsolute := req.Volume != nil && *req.Volume >= 0 && *req.Volume <= 100
		hasDelta := req.Delta != nil && *req.Delta != 0 && *req.Delta >= -50 && *req.Delta <= 50
		if (req.Volume != nil && req.Delta != nil) || (!hasAbsolute && !hasDelta) {
			http.Error(w, "invalid volume target", http.StatusBadRequest)
			return
		}
	default:
		http.Error(w, "unknown action", http.StatusBadRequest)
		return
	}
	a.control.Lock()
	defer a.control.Unlock()
	if r.Context().Err() != nil {
		return
	}
	var err error
	switch req.Action {
	case "select":
		err = a.state.selectPlayer(req.Player)
	case "volume", "mute":
		if a.volume == nil {
			err = errUnsupported
		} else {
			err = a.volume(r.Context(), req)
		}
	default:
		var target player
		target, err = a.state.target(req)
		if err == nil {
			err = a.command(r.Context(), target, req)
		}
	}
	switch {
	case err == nil:
		w.WriteHeader(http.StatusNoContent)
	case errors.Is(err, errStale), errors.Is(err, errUnsupported):
		http.Error(w, err.Error(), http.StatusConflict)
	default:
		log.Printf("player command %s failed: %v", req.Action, err)
		http.Error(w, "player command failed", http.StatusBadGateway)
	}
}
