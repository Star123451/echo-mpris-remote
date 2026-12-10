package main

import (
	"context"
	"fmt"
	"log"
	"math"
	"slices"
	"strings"
	"time"

	"github.com/godbus/dbus/v5"
)

const (
	mprisPrefix          = "org.mpris.MediaPlayer2."
	rootIface            = "org.mpris.MediaPlayer2"
	playIface            = mprisPrefix + "Player"
	playerPath           = dbus.ObjectPath("/org/mpris/MediaPlayer2")
	propsIface           = "org.freedesktop.DBus.Properties"
	busIface             = "org.freedesktop.DBus"
	positionPollInterval = 750 * time.Millisecond
)

type mprisPlayer struct {
	name, owner, label, family string
	processID                  uint32
	priority                   int
}

func (p mprisPlayer) id() string {
	return p.name + "@" + p.owner
}

type mprisCommand struct {
	ctx      context.Context
	expected player
	control  controlRequest
	reply    chan error
}

type mprisMonitor struct {
	state    *state
	commands chan mprisCommand
}

func newMPRIS(s *state) *mprisMonitor {
	return &mprisMonitor{s, make(chan mprisCommand)}
}

func (m *mprisMonitor) run(ctx context.Context) {
	for ctx.Err() == nil {
		if err := m.session(ctx); err != nil && ctx.Err() == nil {
			log.Printf("MPRIS session unavailable: %v", err)
		}
		select {
		case <-ctx.Done():
		case <-time.After(time.Second):
		}
	}
}

func (m *mprisMonitor) session(ctx context.Context) error {
	bus, err := dbus.ConnectSessionBus()
	if err != nil {
		return err
	}
	defer bus.Close()
	signals := make(chan *dbus.Signal, 64)
	bus.Signal(signals)
	for _, match := range [][]dbus.MatchOption{
		{dbus.WithMatchInterface(busIface), dbus.WithMatchMember("NameOwnerChanged"), dbus.WithMatchSender(busIface)},
		{dbus.WithMatchInterface(propsIface), dbus.WithMatchMember("PropertiesChanged"), dbus.WithMatchObjectPath(playerPath)},
		{dbus.WithMatchInterface(playIface), dbus.WithMatchMember("Seeked"), dbus.WithMatchObjectPath(playerPath)},
	} {
		if err := bus.AddMatchSignalContext(ctx, match...); err != nil {
			return err
		}
	}
	players := make(map[string]mprisPlayer)
	defer func() {
		for _, p := range players {
			m.state.remove(p.id())
		}
	}()
	if err := m.list(ctx, bus, players); err != nil {
		return err
	}
	ticker := time.NewTicker(3 * time.Second)
	defer ticker.Stop()
	positionTicker := time.NewTicker(positionPollInterval)
	defer positionTicker.Stop()
	for {
		select {
		case <-ctx.Done():
			return nil
		case <-bus.Context().Done():
			return bus.Context().Err()
		case <-ticker.C:
			if err := m.list(ctx, bus, players); err != nil {
				return err
			}
		case <-positionTicker.C:
			name, _, _ := strings.Cut(m.state.activePlayerID(), "@")
			if p, exists := players[name]; exists {
				m.refresh(ctx, bus, p, nil)
			}
		case sig, open := <-signals:
			if !open {
				return bus.Context().Err()
			}
			switch sig.Name {
			case busIface + ".NameOwnerChanged":
				if len(sig.Body) == 3 {
					name, nameOK := sig.Body[0].(string)
					owner, ownerOK := sig.Body[2].(string)
					if nameOK && ownerOK && isPlayerName(name) {
						m.reconcile(ctx, bus, players, name, owner)
					}
				}
			case propsIface + ".PropertiesChanged", playIface + ".Seeked":
				var seekPosition *int64
				if sig.Name == playIface+".Seeked" && len(sig.Body) == 1 {
					if ms := microsToMillis(sig.Body[0]); ms >= 0 {
						seekPosition = &ms
					}
				}
				for _, p := range players {
					if p.owner == sig.Sender {
						m.refresh(ctx, bus, p, seekPosition)
					}
				}
			}
		case cmd := <-m.commands:
			cmd.reply <- m.execute(cmd.ctx, bus, players, cmd)
		}
	}
}

func isPlayerName(name string) bool {
	return strings.HasPrefix(name, mprisPrefix) && name != mprisPrefix+"playerctld"
}

func (m *mprisMonitor) list(ctx context.Context, bus *dbus.Conn, players map[string]mprisPlayer) error {
	callCtx, cancel := context.WithTimeout(ctx, 1500*time.Millisecond)
	defer cancel()
	var names []string
	err := bus.BusObject().CallWithContext(callCtx, busIface+".ListNames", 0).Store(&names)
	if err != nil {
		return err
	}
	slices.Sort(names)
	present := make(map[string]bool)
	for _, name := range names {
		if !isPlayerName(name) {
			continue
		}
		present[name] = true
		if p, exists := players[name]; exists {
			m.refresh(ctx, bus, p, nil)
			continue
		}
		var owner string
		if bus.BusObject().CallWithContext(callCtx, busIface+".GetNameOwner", 0, name).Store(&owner) == nil {
			m.reconcile(ctx, bus, players, name, owner)
		}
	}
	for name, p := range players {
		if !present[name] {
			delete(players, name)
			m.state.remove(p.id())
		}
	}
	return nil
}

func (m *mprisMonitor) reconcile(ctx context.Context, bus *dbus.Conn, players map[string]mprisPlayer, name, owner string) {
	if p, exists := players[name]; exists {
		if p.owner == owner {
			return
		}
		m.state.remove(p.id())
		delete(players, name)
	}
	if owner == "" {
		return
	}
	p := mprisPlayer{name: name, owner: owner, label: strings.TrimPrefix(name, mprisPrefix)}
	callCtx, cancel := context.WithTimeout(ctx, 1200*time.Millisecond)
	defer cancel()
	var identity dbus.Variant
	obj := bus.Object(owner, playerPath)
	if obj.CallWithContext(callCtx, propsIface+".Get", 0, rootIface, "Identity").Store(&identity) == nil {
		if label, ok := identity.Value().(string); ok && strings.TrimSpace(label) != "" {
			p.label = label
		}
	}
	_ = bus.BusObject().CallWithContext(callCtx, busIface+".GetConnectionUnixProcessID", 0, owner).Store(&p.processID)
	lowerName := strings.ToLower(p.label + " " + name)
	switch {
	case strings.Contains(lowerName, "plasma-browser-integration"):
		if strings.Contains(lowerName, "chrom") || strings.Contains(lowerName, "helium") {
			p.family, p.priority = "chromium", 1
		}
	case strings.HasPrefix(name, mprisPrefix+"chromium"), strings.HasPrefix(name, mprisPrefix+"helium"),
		strings.HasPrefix(name, mprisPrefix+"chrome"):
		p.family = "chromium"
	}
	players[name] = p
	m.refresh(ctx, bus, p, nil)
}

func (m *mprisMonitor) refresh(ctx context.Context, bus *dbus.Conn, p mprisPlayer, seekPosition *int64) {
	if latest, _, err := readPlayer(ctx, bus, p); err == nil {
		latest.seekPosition = seekPosition
		m.state.put(latest)
	}
}

func readPlayer(ctx context.Context, bus *dbus.Conn, p mprisPlayer) (player, dbus.ObjectPath, error) {
	ctx, cancel := context.WithTimeout(ctx, 1400*time.Millisecond)
	defer cancel()
	obj := bus.Object(p.owner, playerPath)
	var props map[string]dbus.Variant
	if err := obj.CallWithContext(ctx, propsIface+".GetAll", 0, playIface).Store(&props); err != nil {
		return player{}, "", err
	}
	if _, exists := props["Position"]; !exists {
		var position dbus.Variant
		if obj.CallWithContext(ctx, propsIface+".Get", 0, playIface, "Position").Store(&position) == nil {
			props["Position"] = position
		}
	}
	current, track := parsePlayer(p, props, time.Now())
	return current, track, nil
}

func parsePlayer(p mprisPlayer, props map[string]dbus.Variant, measuredAt time.Time) (player, dbus.ObjectPath) {
	meta, _ := props["Metadata"].Value().(map[string]dbus.Variant)
	str := func(v dbus.Variant) string {
		s, _ := v.Value().(string)
		return strings.TrimSpace(s)
	}
	boolean := func(key string) bool {
		val, _ := props[key].Value().(bool)
		return val
	}
	ms := func(v dbus.Variant) int64 {
		return microsToMillis(v.Value())
	}
	trackID, _ := meta["mpris:trackid"].Value().(dbus.ObjectPath)
	if !trackID.IsValid() || trackID == "/org/mpris/MediaPlayer2/TrackList/NoTrack" {
		trackID = ""
	}
	rate, _ := props["Rate"].Value().(float64)
	if rate <= 0 || rate > 16 || math.IsNaN(rate) {
		rate = 1
	}
	artist := metaText(meta["xesam:artist"])
	if artist == "" {
		artist = metaText(meta["xesam:albumArtist"])
	}
	status := str(props["PlaybackStatus"])
	if status != "Playing" && status != "Paused" {
		status = "Stopped"
	}
	canControl := boolean("CanControl")
	latest := player{
		playerView: playerView{
			ID: p.id(), Label: p.label, Status: status,
			Title: str(meta["xesam:title"]), Artist: artist, Album: str(meta["xesam:album"]),
			PositionMS: ms(props["Position"]), DurationMS: ms(meta["mpris:length"]), Rate: rate,
			CanPlay: canControl && boolean("CanPlay"), CanPause: canControl && boolean("CanPause"),
			CanPrevious: canControl && boolean("CanGoPrevious"), CanNext: canControl && boolean("CanGoNext"),
			CanSeek: canControl && boolean("CanSeek") && trackID != "",
		},
		artURL: str(meta["mpris:artUrl"]), mediaURL: str(meta["xesam:url"]),
		owner: p.owner, processID: p.processID, family: p.family, priority: p.priority, measuredAt: measuredAt,
	}
	// When Navidrome has no active Media Session, Chromium publishes the page
	// title, favicon, and an unusable clock. The browser adapter supplies all three.
	if p.family == "chromium" && strings.HasSuffix(latest.Title, " - Navidrome") &&
		latest.Artist == "" && latest.Album == "" && latest.DurationMS <= 0 {
		latest.artURL = ""
		latest.PositionMS = -1
		latest.DurationMS = -1
		latest.CanSeek = false
	}
	// Chromium and some other players reuse their MPRIS object path for different tracks.
	// Use track metadata too, without tying identity to delayed artwork or duration.
	latest.identity = strings.Join([]string{string(trackID), latest.mediaURL, latest.Title, latest.Artist, latest.Album}, "\x00")
	if latest.artURL == "" {
		latest.priority = 0
	}
	return latest, trackID
}

func microsToMillis(value any) int64 {
	switch us := value.(type) {
	case int64:
		if us < 0 {
			return -1
		}
		return us / 1000
	case uint64:
		if us > math.MaxInt64 {
			return -1
		}
		return int64(us) / 1000
	default:
		return -1
	}
}

func metaText(v dbus.Variant) string {
	switch val := v.Value().(type) {
	case string:
		return strings.TrimSpace(val)
	case []string:
		var parts []string
		for _, item := range val {
			if trimmed := strings.TrimSpace(item); trimmed != "" {
				parts = append(parts, trimmed)
			}
		}
		return strings.Join(parts, ", ")
	default:
		return ""
	}
}

func (m *mprisMonitor) control(ctx context.Context, p player, req controlRequest) error {
	ctx, cancel := context.WithTimeout(ctx, 4*time.Second)
	defer cancel()
	command := mprisCommand{ctx, p, req, make(chan error, 1)}
	select {
	case m.commands <- command:
	case <-ctx.Done():
		return ctx.Err()
	}
	select {
	case err := <-command.reply:
		return err
	case <-ctx.Done():
		return ctx.Err()
	}
}

func (m *mprisMonitor) execute(ctx context.Context, bus *dbus.Conn, players map[string]mprisPlayer, cmd mprisCommand) error {
	name, _, _ := strings.Cut(cmd.expected.ID, "@")
	p, exists := players[name]
	if !exists || p.id() != cmd.expected.ID {
		return errStale
	}
	current, trackID, err := readPlayer(ctx, bus, p)
	if err != nil {
		return err
	}
	m.state.put(current)
	if _, err := m.state.target(cmd.control); err != nil {
		return err
	}
	if !current.allows(cmd.control) {
		return errUnsupported
	}
	ctx, cancel := context.WithTimeout(ctx, 1500*time.Millisecond)
	defer cancel()
	obj := bus.Object(p.owner, playerPath)
	method := map[string]string{"play": "Play", "pause": "Pause", "previous": "Previous", "next": "Next"}[cmd.control.Action]
	if cmd.control.Action == "seek" {
		err = obj.CallWithContext(ctx, playIface+".SetPosition", 0, trackID, *cmd.control.PositionMS*1000).Err
	} else {
		err = obj.CallWithContext(ctx, playIface+"."+method, 0).Err
	}
	if err != nil {
		return fmt.Errorf("MPRIS command: %w", err)
	}
	m.refresh(ctx, bus, p, nil)
	return nil
}
