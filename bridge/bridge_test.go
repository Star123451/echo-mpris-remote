package main

import (
	"bufio"
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"image"
	"image/color"
	"image/png"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/godbus/dbus/v5"
)

func makeTrack(id, title, status string) player {
	return player{
		playerView: playerView{ID: id, Label: id, Title: title, Status: status, Rate: 1},
		identity:   title,
	}
}

func TestPlayerSelectionAndStaleTrack(t *testing.T) {
	s := newState()
	a := makeTrack("local", "First", "Playing")
	a.artURL = "file:///tmp/first.png"
	s.put(a)
	before := s.snapshot().Player
	task := s.currentArtwork()
	s.put(makeTrack("browser", "Radio", "Playing"))
	if got := s.snapshot().Player.ID; got != "browser" {
		t.Fatalf("newly playing source = %s", got)
	}
	s.put(makeTrack("browser", "Radio", "Paused"))
	if got := s.snapshot().Player.ID; got != "browser" {
		t.Fatalf("paused control changed source to %s", got)
	}
	if err := s.selectPlayer("local"); err != nil {
		t.Fatal(err)
	}
	a.identity, a.Title = "Second", "Second"
	s.put(a)
	s.setArtwork(task, "stale art")
	if got := s.snapshot().Player; got.Artwork != "" || got.Track == before.Track {
		t.Fatalf("second track retained old identifier or art: %#v", got)
	}
	if _, err := s.target(controlRequest{Player: before.ID, Track: before.Track}); err != errStale {
		t.Fatalf("stale target error = %v", err)
	}
	s.remove("local")
	if view := s.snapshot(); view.Selected != "" || view.Player.ID != "browser" {
		t.Fatalf("removed override did not fall back: %#v", view)
	}
}

func TestCachedPositionKeepsOriginalMeasurement(t *testing.T) {
	s := newState()
	p := makeTrack("local", "Track", "Playing")
	p.PositionMS = 10_000
	p.measuredAt = time.Now().Add(-2 * time.Second)
	s.put(p)
	before := s.snapshot().Player.PositionMS

	p.measuredAt = time.Now()
	s.put(p)
	if got := s.snapshot().Player.PositionMS; got < before {
		t.Fatalf("cached position rewound from %d to %d", before, got)
	}

	seek := p.PositionMS
	p.seekPosition = &seek
	s.put(p)
	if got := s.snapshot().Player; got.PositionMS >= before || got.SeekRevision != 1 {
		t.Fatalf("explicit seek did not reset the position: %#v", got)
	}
}

func TestStalledPlayerStopsProjectingPosition(t *testing.T) {
	s := newState()
	p := makeTrack("local", "Track", "Playing")
	p.PositionMS = 10_000
	p.measuredAt = time.Now().Add(-maxPositionAge - time.Second)
	s.put(p)

	p.measuredAt = time.Now()
	s.put(p)
	if got := s.snapshot().Player; got.PositionMS != 10_000 || got.AdvanceMS != 0 {
		t.Fatalf("stale position kept advancing: %#v", got)
	}
	p.PositionMS = 11_000
	s.put(p)
	if got := s.snapshot().Player; got.PositionMS < 11_000 || got.AdvanceMS <= 0 {
		t.Fatalf("fresh position did not restart the clock: %#v", got)
	}
}

func TestSeekedIgnoresCachedPositionForSameTrack(t *testing.T) {
	s := newState()
	p := makeTrack("local", "Track", "Paused")
	p.PositionMS = 20_000
	p.measuredAt = time.Now()
	s.put(p)

	seek := int64(20_600)
	p.seekPosition = &seek
	s.put(p)
	p.seekPosition = nil
	p.measuredAt = time.Now()
	s.put(p)
	if got := s.snapshot().Player; got.PositionMS != seek || got.SeekRevision != 1 {
		t.Fatalf("cached property rolled back a seek: %#v", got)
	}

	p.identity = "different track"
	p.PositionMS = 0
	p.seekPosition = &seek
	s.put(p)
	if got := s.snapshot().Player; got.PositionMS != 0 || got.SeekRevision != 0 {
		t.Fatalf("seek contaminated a different track: %#v", got)
	}
}

func TestChromiumTrackPathReuseAndMissingDuration(t *testing.T) {
	p := mprisPlayer{name: mprisPrefix + "chromium.instance", owner: ":1.42", family: "chromium"}
	props := map[string]dbus.Variant{
		"CanControl": dbus.MakeVariant(true), "CanSeek": dbus.MakeVariant(true),
		"Position": dbus.MakeVariant(int64(1500 * 1000)), "PlaybackStatus": dbus.MakeVariant("Paused"),
	}
	track := func(title string) player {
		props["Metadata"] = dbus.MakeVariant(map[string]dbus.Variant{
			"mpris:trackid": dbus.MakeVariant(dbus.ObjectPath("/org/chromium/MediaPlayer2/Track")),
			"xesam:title":   dbus.MakeVariant(title),
			"xesam:artist":  dbus.MakeVariant([]string{"A", "B"}),
		})
		result, _ := parsePlayer(p, props, time.Now())
		return result
	}
	first, second := track("Song 1"), track("Song 2")
	if first.identity == second.identity || first.PositionMS != 1500 || first.DurationMS != -1 || first.Artist != "A, B" {
		t.Fatalf("unexpected parsed metadata: %#v", first)
	}
	position := int64(2_000)
	if first.allows(controlRequest{Action: "seek", PositionMS: &position}) {
		t.Fatal("seek with unknown duration allowed")
	}
	props["Metadata"] = dbus.MakeVariant(map[string]dbus.Variant{
		"xesam:title":  dbus.MakeVariant("Title - Artist - Navidrome"),
		"mpris:artUrl": dbus.MakeVariant("file:///tmp/navidrome-favicon.png"),
		"mpris:length": dbus.MakeVariant(int64(0)),
	})
	fallback, _ := parsePlayer(p, props, time.Now())
	if fallback.artURL != "" || fallback.PositionMS != -1 || fallback.DurationMS != -1 || fallback.CanSeek {
		t.Fatalf("Navidrome page icon or invalid position survived: %#v", fallback)
	}
}

func TestArtworkSourcesAndBoundedDimensions(t *testing.T) {
	img := image.NewNRGBA(image.Rect(0, 0, 960, 480))
	img.Set(0, 0, color.NRGBA{148, 60, 37, 255})
	var original bytes.Buffer
	if err := png.Encode(&original, img); err != nil {
		t.Fatal(err)
	}
	path := filepath.Join(t.TempDir(), "art with spaces.png")
	if err := os.WriteFile(path, original.Bytes(), 0600); err != nil {
		t.Fatal(err)
	}
	origin := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		w.Header().Set("Content-Type", "image/png")
		_, _ = w.Write(original.Bytes())
	}))
	defer origin.Close()
	u, _ := url.Parse(origin.URL)
	resolver := newArtworkResolver(newArtworkCache(), []string{u.Hostname()})
	for label, uri := range map[string]string{
		"file": (&url.URL{Scheme: "file", Path: path}).String(),
		"data": "data:image/png;base64," + base64.StdEncoding.EncodeToString(original.Bytes()),
		"http": origin.URL,
	} {
		t.Run(label, func(t *testing.T) {
			imageBytes := resolver.resolve(context.Background(), artworkTask{artURL: uri})
			cfg, format, err := image.DecodeConfig(bytes.NewReader(imageBytes))
			if err != nil || format != "jpeg" || cfg.Width != 512 || cfg.Height != 256 {
				t.Fatalf("normalized image: %v, %s, %v", cfg, format, err)
			}
		})
	}
	private := newArtworkResolver(newArtworkCache(), nil)
	if _, err := private.readURL(context.Background(), origin.URL); err == nil {
		t.Fatal("loopback origin accepted without an allowlist entry")
	}
}

func TestAPIAuthenticationStreamAndStaleCommand(t *testing.T) {
	s, cache := newState(), newArtworkCache()
	s.put(makeTrack("source", "Original", "Playing"))
	called := 0
	var volumeReqs []controlRequest
	a := newAPI(s, cache, "paired-test-token", func(context.Context, player, controlRequest) error {
		called++
		return nil
	}, func(_ context.Context, req controlRequest) error {
		volumeReqs = append(volumeReqs, req)
		return nil
	})
	endpoint := httptest.NewServer(a.handler())
	defer endpoint.Close()
	client := &http.Client{Timeout: 2 * time.Second}
	request := func(method, path, data string, auth bool) *http.Response {
		t.Helper()
		r, err := http.NewRequest(method, endpoint.URL+path, strings.NewReader(data))
		if err != nil {
			t.Fatal(err)
		}
		if auth {
			r.Header.Set("Authorization", "Bearer paired-test-token")
		}
		resp, err := client.Do(r)
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { _ = resp.Body.Close() })
		return resp
	}
	unauthorized := request("GET", "/v1/state", "", false)
	if got := unauthorized.StatusCode; got != 401 {
		t.Fatalf("unauthenticated state = %d", got)
	}
	_ = unauthorized.Body.Close()
	stream := request("GET", "/v1/events", "", true)
	defer stream.Body.Close()
	lines := bufio.NewReader(stream.Body)
	first, _ := lines.ReadString('\n')
	_, _ = lines.ReadString('\n')
	var live snapshot
	if err := json.Unmarshal([]byte(strings.TrimPrefix(first, "data: ")), &live); err != nil || live.Player.Title != "Original" {
		t.Fatalf("first event: %q", first)
	}
	data, _ := json.Marshal(controlRequest{Action: "next", Player: live.Player.ID, Track: live.Player.Track})
	s.put(makeTrack("source", "Replacement", "Playing"))
	changed, _ := lines.ReadString('\n')
	if !strings.Contains(changed, "Replacement") {
		t.Fatalf("changed event: %q", changed)
	}
	resp := request("POST", "/v1/control", string(data), true)
	if resp.StatusCode != 409 || called != 0 {
		t.Fatalf("stale control reached player: %d, calls %d", resp.StatusCode, called)
	}
	volResp := request("POST", "/v1/control", `{"action":"volume","delta":5}`, true)
	if volResp.StatusCode != 204 || len(volumeReqs) != 1 || *volumeReqs[0].Delta != 5 {
		t.Fatalf("volume control failed: status=%d reqs=%#v", volResp.StatusCode, volumeReqs)
	}
	badVol := request("POST", "/v1/control", `{"action":"volume","volume":101}`, true)
	if badVol.StatusCode != 400 {
		t.Fatalf("out-of-range volume status = %d", badVol.StatusCode)
	}
}

func TestVolumeParsingAndState(t *testing.T) {
	vol, err := parseWpctlVolume("Volume: 0.59\n")
	if err != nil || vol.Level != 59 || vol.Muted {
		t.Fatalf("wpctl parse = %#v, %v", vol, err)
	}
	muted, err := parseWpctlVolume("Volume: 0.42 [MUTED]\n")
	if err != nil || muted.Level != 42 || !muted.Muted {
		t.Fatalf("wpctl muted parse = %#v, %v", muted, err)
	}
	level, err := parsePactlVolume("Volume: front-left: 38341 /  59% / -13.97 dB,   front-right: 38341 /  59% / -13.97 dB\n")
	if err != nil || level != 59 {
		t.Fatalf("pactl parse = %d, %v", level, err)
	}
	if !parsePactlMute("Mute: yes\n") || parsePactlMute("Mute: no\n") {
		t.Fatal("pactl mute parse failed")
	}

	s := newState()
	s.setVolume(&volumeState{Level: 65, Muted: false})
	snap := s.snapshot()
	if snap.Volume == nil || snap.Volume.Level != 65 || snap.Volume.Muted {
		t.Fatalf("snapshot volume = %#v", snap.Volume)
	}
}

func TestParsePlayerUint64AndAlbumArtistFallback(t *testing.T) {
	p := mprisPlayer{name: mprisPrefix + "mpv", owner: ":1.9"}
	props := map[string]dbus.Variant{
		"PlaybackStatus": dbus.MakeVariant("Playing"),
		"Position":       dbus.MakeVariant(uint64(12_500_000)),
		"Metadata": dbus.MakeVariant(map[string]dbus.Variant{
			"xesam:title":       dbus.MakeVariant("Track"),
			"xesam:artist":      dbus.MakeVariant([]string{" ", ""}),
			"xesam:albumArtist": dbus.MakeVariant([]string{"Album Artist", " "}),
			"mpris:length":      dbus.MakeVariant(uint64(180_000_000)),
		}),
	}
	parsed, _ := parsePlayer(p, props, time.Now())
	if parsed.PositionMS != 12_500 || parsed.DurationMS != 180_000 || parsed.Artist != "Album Artist" {
		t.Fatalf("unexpected parsed uint64/artist fallback: %#v", parsed)
	}
}

func TestArtworkResolverRevertedTrackAfterCancel(t *testing.T) {
	img := image.NewNRGBA(image.Rect(0, 0, 16, 16))
	var original bytes.Buffer
	if err := png.Encode(&original, img); err != nil {
		t.Fatal(err)
	}
	firstStarted := make(chan struct{})
	releaseFirst := make(chan struct{})
	calls := 0
	origin := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		calls++
		if calls == 1 {
			close(firstStarted)
			<-releaseFirst
		}
		w.Header().Set("Content-Type", "image/png")
		_, _ = w.Write(original.Bytes())
	}))
	defer origin.Close()

	u, _ := url.Parse(origin.URL)
	s := newState()
	a := makeTrack("local", "First", "Playing")
	a.artURL = origin.URL + "/a.png"
	s.put(a)

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	done := make(chan struct{})
	go func() {
		defer close(done)
		newArtworkResolver(newArtworkCache(), []string{u.Hostname()}).run(ctx, s)
	}()

	<-firstStarted
	b := makeTrack("local", "Second", "Playing")
	b.artURL = origin.URL + "/b.png"
	s.put(b)
	s.put(a)
	close(releaseFirst)

	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		if view := s.snapshot().Player; view != nil && view.Artwork != "" {
			cancel()
			<-done
			return
		}
		time.Sleep(10 * time.Millisecond)
	}
	t.Fatal("reverted track artwork was not resolved after cancel")
}
