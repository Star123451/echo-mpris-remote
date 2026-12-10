package main

import (
	"bufio"
	"context"
	"fmt"
	"math"
	"os/exec"
	"strconv"
	"strings"
	"time"
)

type volumeState struct {
	Level int  `json:"level"`
	Muted bool `json:"muted"`
}

type volumeControl struct {
	state     *state
	wpctlPath string
	pactlPath string
}

func newVolumeControl(s *state) *volumeControl {
	wpctl, _ := exec.LookPath("wpctl")
	pactl, _ := exec.LookPath("pactl")
	return &volumeControl{state: s, wpctlPath: wpctl, pactlPath: pactl}
}

func (v *volumeControl) available() bool {
	return v.wpctlPath != "" || v.pactlPath != ""
}

func (v *volumeControl) run(ctx context.Context) {
	if !v.available() {
		return
	}
	v.refresh(ctx)
	if v.pactlPath == "" {
		ticker := time.NewTicker(2 * time.Second)
		defer ticker.Stop()
		for {
			select {
			case <-ctx.Done():
				return
			case <-ticker.C:
				v.refresh(ctx)
			}
		}
	}
	for ctx.Err() == nil {
		_ = v.watchPactl(ctx)
		select {
		case <-ctx.Done():
			return
		case <-time.After(time.Second):
		}
	}
}

func (v *volumeControl) watchPactl(ctx context.Context) error {
	cmd := exec.CommandContext(ctx, v.pactlPath, "subscribe")
	out, err := cmd.StdoutPipe()
	if err != nil {
		return err
	}
	if err := cmd.Start(); err != nil {
		return err
	}
	scanner := bufio.NewScanner(out)
	for scanner.Scan() {
		line := scanner.Text()
		if strings.Contains(line, " on sink ") || strings.Contains(line, " on server ") {
			v.refresh(ctx)
		}
	}
	return cmd.Wait()
}

func (v *volumeControl) refresh(ctx context.Context) {
	if vol, err := v.read(ctx); err == nil {
		v.state.setVolume(vol)
	}
}

func (v *volumeControl) read(ctx context.Context) (*volumeState, error) {
	callCtx, cancel := context.WithTimeout(ctx, 1500*time.Millisecond)
	defer cancel()
	if v.wpctlPath != "" {
		out, err := exec.CommandContext(callCtx, v.wpctlPath, "get-volume", "@DEFAULT_AUDIO_SINK@").Output()
		if err != nil {
			return nil, err
		}
		return parseWpctlVolume(string(out))
	}
	if v.pactlPath != "" {
		volOut, err := exec.CommandContext(callCtx, v.pactlPath, "get-sink-volume", "@DEFAULT_SINK@").Output()
		if err != nil {
			return nil, err
		}
		level, err := parsePactlVolume(string(volOut))
		if err != nil {
			return nil, err
		}
		muteOut, err := exec.CommandContext(callCtx, v.pactlPath, "get-sink-mute", "@DEFAULT_SINK@").Output()
		if err != nil {
			return nil, err
		}
		return &volumeState{Level: level, Muted: parsePactlMute(string(muteOut))}, nil
	}
	return nil, errUnsupported
}

func (v *volumeControl) apply(ctx context.Context, req controlRequest) error {
	if !v.available() {
		return errUnsupported
	}
	callCtx, cancel := context.WithTimeout(ctx, 2*time.Second)
	defer cancel()
	switch req.Action {
	case "mute":
		if err := v.setMute(callCtx, "toggle"); err != nil {
			return err
		}
	case "volume":
		if req.Delta != nil {
			delta := *req.Delta
			if delta > 0 {
				_ = v.setMute(callCtx, "0")
			}
			if err := v.adjustVolume(callCtx, delta); err != nil {
				return err
			}
		} else if req.Volume != nil {
			target := *req.Volume
			if err := v.setAbsoluteVolume(callCtx, target); err != nil {
				return err
			}
			if target > 0 {
				_ = v.setMute(callCtx, "0")
			}
		} else {
			return errUnsupported
		}
	default:
		return errUnsupported
	}
	v.refresh(callCtx)
	return nil
}

func (v *volumeControl) setMute(ctx context.Context, mode string) error {
	if v.wpctlPath != "" {
		return exec.CommandContext(ctx, v.wpctlPath, "set-mute", "@DEFAULT_AUDIO_SINK@", mode).Run()
	}
	pactlMode := mode
	if mode == "0" {
		pactlMode = "no"
	} else if mode == "1" {
		pactlMode = "yes"
	}
	return exec.CommandContext(ctx, v.pactlPath, "set-sink-mute", "@DEFAULT_SINK@", pactlMode).Run()
}

func (v *volumeControl) adjustVolume(ctx context.Context, delta int) error {
	if v.wpctlPath != "" {
		if delta > 0 {
			arg := fmt.Sprintf("%d%%+", delta)
			return exec.CommandContext(ctx, v.wpctlPath, "set-volume", "-l", "1.0", "@DEFAULT_AUDIO_SINK@", arg).Run()
		}
		arg := fmt.Sprintf("%d%%-", -delta)
		return exec.CommandContext(ctx, v.wpctlPath, "set-volume", "@DEFAULT_AUDIO_SINK@", arg).Run()
	}
	cur, err := v.read(ctx)
	if err != nil {
		return err
	}
	next := max(0, min(100, cur.Level+delta))
	return v.setAbsoluteVolume(ctx, next)
}

func (v *volumeControl) setAbsoluteVolume(ctx context.Context, level int) error {
	level = max(0, min(100, level))
	arg := fmt.Sprintf("%d%%", level)
	if v.wpctlPath != "" {
		return exec.CommandContext(ctx, v.wpctlPath, "set-volume", "-l", "1.0", "@DEFAULT_AUDIO_SINK@", arg).Run()
	}
	return exec.CommandContext(ctx, v.pactlPath, "set-sink-volume", "@DEFAULT_SINK@", arg).Run()
}

func parseWpctlVolume(out string) (*volumeState, error) {
	fields := strings.Fields(out)
	if len(fields) < 2 || fields[0] != "Volume:" {
		return nil, fmt.Errorf("unexpected wpctl output: %q", strings.TrimSpace(out))
	}
	val, err := strconv.ParseFloat(fields[1], 64)
	if err != nil || math.IsNaN(val) || val < 0 {
		return nil, fmt.Errorf("invalid wpctl volume: %q", fields[1])
	}
	level := int(math.Round(val * 100))
	muted := strings.Contains(out, "[MUTED]")
	return &volumeState{Level: level, Muted: muted}, nil
}

func parsePactlVolume(out string) (int, error) {
	for _, field := range strings.Fields(out) {
		if strings.HasSuffix(field, "%") {
			n, err := strconv.Atoi(strings.TrimSuffix(field, "%"))
			if err == nil && n >= 0 {
				return n, nil
			}
		}
	}
	return 0, fmt.Errorf("unexpected pactl volume output: %q", strings.TrimSpace(out))
}

func parsePactlMute(out string) bool {
	return strings.Contains(strings.ToLower(out), "yes")
}
