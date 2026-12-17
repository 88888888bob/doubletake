package airplay

import (
	"context"
	"fmt"
	"sort"
	"strconv"
	"strings"
)

// AudioInputDevice describes an active local microphone/capture device.
type AudioInputDevice struct {
	Index   int    `json:"index"`
	ID      string `json:"id"`
	Name    string `json:"name"`
	Default bool   `json:"default"`
}

// ListMicrophones enumerates active local audio input devices, ordered with
// the default device first and assigned stable 1-based indices.
func ListMicrophones(ctx context.Context) ([]AudioInputDevice, error) {
	if ctx != nil {
		if err := ctx.Err(); err != nil {
			return nil, err
		}
	}
	raw, err := listMicrophonesPlatform(normalizeContext(ctx))
	if err != nil {
		return nil, err
	}
	mics := make([]AudioInputDevice, 0, len(raw))
	for _, m := range raw {
		m.ID = strings.TrimSpace(m.ID)
		m.Name = strings.TrimSpace(m.Name)
		if m.ID == "" && m.Name == "" {
			continue
		}
		if m.Name == "" {
			m.Name = m.ID
		}
		mics = append(mics, m)
	}
	if len(mics) == 0 {
		return nil, fmt.Errorf("no active microphones found")
	}
	sort.SliceStable(mics, func(i, j int) bool {
		return mics[i].Default && !mics[j].Default
	})
	for i := range mics {
		mics[i].Index = i + 1
	}
	dbg("[AUDIO] enumerated %d microphone(s)", len(mics))
	return mics, nil
}

// ResolveMicrophone selects one microphone from mics using selector.
// Empty selector or "default" selects the default device (or first); otherwise
// selector matches ID, 1-based index, or Name (case-insensitive).
func ResolveMicrophone(mics []AudioInputDevice, selector string) (AudioInputDevice, error) {
	if len(mics) == 0 {
		return AudioInputDevice{}, fmt.Errorf("no active microphones available")
	}
	sel := strings.TrimSpace(selector)
	if sel == "" || strings.EqualFold(sel, "default") {
		for _, m := range mics {
			if m.Default {
				return m, nil
			}
		}
		return mics[0], nil
	}
	for _, m := range mics {
		if m.ID != "" && strings.EqualFold(m.ID, sel) {
			return m, nil
		}
	}
	if idx, err := strconv.Atoi(sel); err == nil {
		for _, m := range mics {
			if m.Index == idx {
				return m, nil
			}
		}
	}
	for _, m := range mics {
		if m.Name != "" && strings.EqualFold(m.Name, sel) {
			return m, nil
		}
	}
	return AudioInputDevice{}, fmt.Errorf("microphone %q not found (available: %s)", selector, summarizeMicrophones(mics))
}

func summarizeMicrophones(mics []AudioInputDevice) string {
	parts := make([]string, 0, len(mics))
	for _, m := range mics {
		role := ""
		if m.Default {
			role = ",default"
		}
		label := m.Name
		if label == "" {
			label = m.ID
		}
		parts = append(parts, fmt.Sprintf("%d:%s%s", m.Index, label, role))
	}
	return strings.Join(parts, ", ")
}
