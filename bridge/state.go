package main

import (
	"crypto/rand"
	"errors"
	"fmt"
	"slices"
	"strings"
	"sync"
	"time"
)

var (
	errStale       = errors.New("player or track changed")
	errUnsupported = errors.New("this player does not support the action")
)

const maxPositionAge = 5 * time.Second

type playerView struct {
	ID           string  `json:"id"`
	Track        string  `json:"track"`
	Label        string  `json:"label"`
	Status       string  `json:"status"`
	Title        string  `json:"title"`
	Artist       string  `json:"artist"`
	Album        string  `json:"album"`
	Artwork      string  `json:"artwork"`
	PositionMS   int64   `json:"positionMs"`
	AdvanceMS    int64   `json:"positionAdvanceMs"`
	DurationMS   int64   `json:"durationMs"`
	SeekRevision uint64  `json:"seekRevision,omitempty"`
	Rate         float64 `json:"rate"`
	CanPlay      bool    `json:"canPlay"`
	CanPause     bool    `json:"canPause"`
	CanPrevious  bool    `json:"canPrevious"`
	CanNext      bool    `json:"canNext"`
	CanSeek      bool    `json:"canSeek"`
}

type player struct {
	playerView
	identity     string
	artURL       string
	mediaURL     string
	owner        string
	processID    uint32
	family       string
	priority     int
	playingRank  uint64
	measuredAt   time.Time
	seekPosition *int64
	seekFrom     int64
	seekUntil    time.Time
}

type playerChoice struct {
	ID     string `json:"id"`
	Label  string `json:"label"`
	Status string `json:"status"`
	Title  string `json:"title"`
}

type snapshot struct {
	Player   *playerView    `json:"player"`
	Players  []playerChoice `json:"players"`
	Selected string         `json:"selected"`
	Volume   *volumeState   `json:"volume,omitempty"`
}

type controlRequest struct {
	Action     string `json:"action"`
	Player     string `json:"player"`
	Track      string `json:"track"`
	PositionMS *int64 `json:"positionMs,omitempty"`
	Volume     *int   `json:"volume,omitempty"`
	Delta      *int   `json:"delta,omitempty"`
}

type artworkTask struct {
	player, track, artURL, mediaURL string
}

type state struct {
	mu       sync.Mutex
	players  map[string]player
	watchers map[chan struct{}]struct{}
	selected string
	active   string
	sequence uint64
	instance string
	volume   *volumeState
}

func newState() *state {
	return &state{
		players:  make(map[string]player),
		watchers: make(map[chan struct{}]struct{}),
		instance: rand.Text(),
	}
}

func (s *state) watch() (chan struct{}, func()) {
	channel := make(chan struct{}, 1)
	s.mu.Lock()
	s.watchers[channel] = struct{}{}
	s.mu.Unlock()
	return channel, func() {
		s.mu.Lock()
		delete(s.watchers, channel)
		s.mu.Unlock()
	}
}

func (s *state) signal() {
	for channel := range s.watchers {
		select {
		case channel <- struct{}{}:
		default:
		}
	}
}

func (s *state) put(updated player) {
	s.mu.Lock()
	defer s.mu.Unlock()
	old := s.players[updated.ID]
	updated.playingRank = old.playingRank
	if updated.Status == "Playing" && old.Status != "Playing" {
		s.sequence++
		updated.playingRank = s.sequence
	}
	if old.Track != "" && updated.identity == old.identity {
		updated.Track = old.Track
		updated.Artwork = old.Artwork
		updated.reconcilePosition(old)
	} else {
		s.sequence++
		updated.Track = fmt.Sprintf("%s-%d", s.instance, s.sequence)
	}
	s.players[updated.ID] = updated
	s.choose()
	s.signal()
}

func (p *player) reconcilePosition(old player) {
	p.SeekRevision = old.SeekRevision
	if p.seekPosition != nil {
		p.SeekRevision++
		p.PositionMS = *p.seekPosition
		p.seekFrom = old.PositionMS
		p.seekUntil = p.measuredAt.Add(2500 * time.Millisecond)
		return
	}
	if p.Status != old.Status || p.Rate != old.Rate || old.PositionMS < 0 {
		return
	}
	// Some players send Seeked before their Position property catches up.
	if p.measuredAt.Before(old.seekUntil) && p.PositionMS == old.seekFrom && p.PositionMS != old.PositionMS {
		p.PositionMS = old.PositionMS
		p.measuredAt = old.measuredAt
		p.seekFrom, p.seekUntil = old.seekFrom, old.seekUntil
	} else if p.PositionMS < 0 || (p.Status == "Playing" && p.PositionMS == old.PositionMS) {
		p.PositionMS = old.PositionMS
		p.measuredAt = old.measuredAt
	}
}

func (s *state) remove(id string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if _, exists := s.players[id]; !exists {
		return
	}
	delete(s.players, id)
	if s.selected == id {
		s.selected = ""
	}
	s.choose()
	s.signal()
}

func (s *state) selectPlayer(id string) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if id != "" {
		p, exists := s.players[id]
		if !exists || !s.visible(p) {
			return errStale
		}
	}
	s.selected = id
	s.choose()
	s.signal()
	return nil
}

func (s *state) visible(p player) bool {
	if p.ID == s.selected {
		return true
	}
	for _, other := range s.players {
		sameProcess := p.processID != 0 && other.processID == p.processID
		if (sameProcess || (p.owner != "" && other.owner == p.owner)) && other.Label == p.Label && other.Title == p.Title &&
			(len(other.ID) < len(p.ID) || (len(other.ID) == len(p.ID) && other.ID < p.ID)) {
			return false
		}
		if p.family != "" && p.Title != "" && other.family == p.family && other.priority > p.priority &&
			other.Status == p.Status &&
			strings.EqualFold(strings.TrimSpace(p.Title), strings.TrimSpace(other.Title)) &&
			(p.Artist == "" || other.Artist == "" || strings.EqualFold(p.Artist, other.Artist)) {
			return false
		}
	}
	return true
}

func (s *state) choose() {
	if s.selected != "" {
		s.active = s.selected
		return
	}
	var best player
	for _, p := range s.players {
		if !s.visible(p) || (p.Title == "" && p.Status == "Stopped") {
			continue
		}
		if best.ID == "" || s.prefer(p, best) {
			best = p
		}
	}
	s.active = best.ID
}

func (s *state) prefer(a, b player) bool {
	statusRank := func(status string) int {
		switch status {
		case "Playing":
			return 2
		case "Paused":
			return 1
		default:
			return 0
		}
	}
	if (a.Status == "Stopped") != (b.Status == "Stopped") {
		return b.Status == "Stopped"
	}
	if a.playingRank != b.playingRank {
		return a.playingRank > b.playingRank
	}
	if statusRank(a.Status) != statusRank(b.Status) {
		return statusRank(a.Status) > statusRank(b.Status)
	}
	if a.ID == s.active || b.ID == s.active {
		return a.ID == s.active
	}
	return a.ID < b.ID
}

func (s *state) snapshot() snapshot {
	s.mu.Lock()
	defer s.mu.Unlock()
	view := snapshot{Selected: s.selected, Players: make([]playerChoice, 0, len(s.players))}
	for _, p := range s.players {
		if s.visible(p) {
			view.Players = append(view.Players, playerChoice{p.ID, p.Label, p.Status, p.Title})
		}
	}
	slices.SortFunc(view.Players, func(a, b playerChoice) int {
		if label := strings.Compare(strings.ToLower(a.Label), strings.ToLower(b.Label)); label != 0 {
			return label
		}
		return strings.Compare(a.ID, b.ID)
	})
	if p, exists := s.players[s.active]; exists {
		current := p.playerView
		current.AdvanceMS = 0
		if current.Status == "Playing" && current.PositionMS >= 0 && !p.measuredAt.IsZero() {
			age := max(0, time.Since(p.measuredAt).Milliseconds())
			if age < maxPositionAge.Milliseconds() {
				current.PositionMS += int64(float64(age) * current.Rate)
				current.AdvanceMS = maxPositionAge.Milliseconds() - age
			}
		}
		if current.PositionMS >= 0 && current.DurationMS > 0 {
			current.PositionMS = min(current.PositionMS, current.DurationMS)
		}
		view.Player = &current
	}
	if s.volume != nil {
		vol := *s.volume
		view.Volume = &vol
	}
	return view
}

func (s *state) target(req controlRequest) (player, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	p, exists := s.players[s.active]
	if !exists || req.Player != p.ID || req.Track != p.Track {
		return player{}, errStale
	}
	return p, nil
}

func (s *state) activePlayerID() string {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.active
}

func (p playerView) allows(req controlRequest) bool {
	switch req.Action {
	case "play":
		return p.CanPlay && p.Status != "Playing"
	case "pause":
		return p.CanPause && p.Status == "Playing"
	case "previous":
		return p.CanPrevious
	case "next":
		return p.CanNext
	case "seek":
		return p.CanSeek && req.PositionMS != nil && *req.PositionMS >= 0 && *req.PositionMS < p.DurationMS
	default:
		return false
	}
}

func (s *state) currentArtwork() artworkTask {
	s.mu.Lock()
	defer s.mu.Unlock()
	p := s.players[s.active]
	return artworkTask{p.ID, p.Track, p.artURL, p.mediaURL}
}

func (s *state) setArtwork(task artworkTask, id string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	p, exists := s.players[task.player]
	if !exists || p.Track != task.track || p.artURL != task.artURL || p.mediaURL != task.mediaURL || p.Artwork == id {
		return
	}
	p.Artwork = id
	s.players[p.ID] = p
	s.signal()
}

func (s *state) setVolume(vol *volumeState) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if (s.volume == nil && vol == nil) || (s.volume != nil && vol != nil && *s.volume == *vol) {
		return
	}
	if vol == nil {
		s.volume = nil
	} else {
		copy := *vol
		s.volume = &copy
	}
	s.signal()
}
