package airplay

import (
	"context"
	"fmt"
	"sort"
	"strconv"
	"strings"
)

// CaptureDisplay describes an active local display available for capture.
type CaptureDisplay struct {
	Index   int    `json:"index"`
	ID      string `json:"id"`
	Name    string `json:"name"`
	Primary bool   `json:"primary"`
	X       int    `json:"x"`
	Y       int    `json:"y"`
	Width   int    `json:"width"`
	Height  int    `json:"height"`
}

// ListDisplays enumerates active local displays, ordered with the primary
// display first and assigned stable 1-based indices.
func ListDisplays(ctx context.Context) ([]CaptureDisplay, error) {
	if ctx != nil {
		if err := ctx.Err(); err != nil {
			return nil, err
		}
	}
	raw, err := listDisplaysPlatform(normalizeContext(ctx))
	if err != nil {
		return nil, err
	}
	displays := make([]CaptureDisplay, 0, len(raw))
	for _, d := range raw {
		if d.Width <= 0 || d.Height <= 0 {
			continue
		}
		if d.Name == "" {
			d.Name = d.ID
		}
		displays = append(displays, d)
	}
	if len(displays) == 0 {
		return nil, fmt.Errorf("no active displays found")
	}
	sort.SliceStable(displays, func(i, j int) bool {
		return displays[i].Primary && !displays[j].Primary
	})
	for i := range displays {
		displays[i].Index = i + 1
	}
	dbg("[DISPLAY] enumerated %d display(s)", len(displays))
	return displays, nil
}

// ResolveDisplay selects one display from displays using selector.
// Empty selector or "primary" selects the primary display; "secondary" selects
// the first non-primary display; otherwise selector matches ID, 1-based index,
// or Name.
func ResolveDisplay(displays []CaptureDisplay, selector string) (CaptureDisplay, error) {
	if len(displays) == 0 {
		return CaptureDisplay{}, fmt.Errorf("no active displays available")
	}
	sel := strings.TrimSpace(selector)
	if sel == "" || strings.EqualFold(sel, "primary") {
		for _, d := range displays {
			if d.Primary {
				return d, nil
			}
		}
		return displays[0], nil
	}
	if strings.EqualFold(sel, "secondary") {
		for _, d := range displays {
			if !d.Primary {
				return d, nil
			}
		}
		return CaptureDisplay{}, fmt.Errorf("no secondary display available (found %d display(s): %s)", len(displays), summarizeDisplays(displays))
	}
	for _, d := range displays {
		if d.ID != "" && strings.EqualFold(d.ID, sel) {
			return d, nil
		}
	}
	if idx, err := strconv.Atoi(sel); err == nil {
		for _, d := range displays {
			if d.Index == idx {
				return d, nil
			}
		}
	}
	for _, d := range displays {
		if d.Name != "" && strings.EqualFold(d.Name, sel) {
			return d, nil
		}
	}
	return CaptureDisplay{}, fmt.Errorf("display %q not found (available: %s)", selector, summarizeDisplays(displays))
}

func summarizeDisplays(displays []CaptureDisplay) string {
	parts := make([]string, 0, len(displays))
	for _, d := range displays {
		role := ""
		if d.Primary {
			role = ",primary"
		}
		label := d.ID
		if label == "" {
			label = d.Name
		}
		parts = append(parts, fmt.Sprintf("%d:%s(%dx%d%s)", d.Index, label, d.Width, d.Height, role))
	}
	return strings.Join(parts, ", ")
}

// parseXrandrOutputs parses `xrandr --query` output into CaptureDisplay entries.
func parseXrandrOutputs(output string) []CaptureDisplay {
	var displays []CaptureDisplay
	for _, line := range strings.Split(output, "\n") {
		if !strings.Contains(line, " connected") {
			continue
		}
		fields := strings.Fields(line)
		if len(fields) < 3 {
			continue
		}
		id := fields[0]
		primary := false
		for _, f := range fields[1:] {
			if f == "primary" {
				primary = true
				break
			}
		}
		if x, y, w, h, ok := parseXrandrGeometry(line); ok {
			displays = append(displays, CaptureDisplay{
				ID:      id,
				Name:    id,
				Primary: primary,
				X:       x,
				Y:       y,
				Width:   w,
				Height:  h,
			})
		}
	}
	return displays
}
