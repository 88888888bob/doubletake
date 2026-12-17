package airplay

import (
	"context"
	"fmt"
	"strconv"
	"strings"
)

// CaptureCamera describes an active local camera device available for capture.
type CaptureCamera struct {
	Index int    `json:"index"`
	ID    string `json:"id"`
	Name  string `json:"name"`
}

// ListCameras enumerates active local cameras and assigns stable 1-based indices.
func ListCameras(ctx context.Context) ([]CaptureCamera, error) {
	if ctx != nil {
		if err := ctx.Err(); err != nil {
			return nil, err
		}
	}
	raw, err := listCamerasPlatform(normalizeContext(ctx))
	if err != nil {
		return nil, err
	}
	cameras := make([]CaptureCamera, 0, len(raw))
	for _, c := range raw {
		c.ID = strings.TrimSpace(c.ID)
		c.Name = strings.TrimSpace(c.Name)
		if c.ID == "" && c.Name == "" {
			continue
		}
		if c.Name == "" {
			c.Name = c.ID
		}
		cameras = append(cameras, c)
	}
	if len(cameras) == 0 {
		return nil, fmt.Errorf("no active cameras found")
	}
	for i := range cameras {
		cameras[i].Index = i + 1
	}
	dbg("[CAMERA] enumerated %d camera(s)", len(cameras))
	return cameras, nil
}

// ResolveCamera selects one camera from cameras using selector.
// Empty selector or "default" selects the first camera; otherwise selector
// matches ID, 1-based index, or Name (case-insensitive).
func ResolveCamera(cameras []CaptureCamera, selector string) (CaptureCamera, error) {
	if len(cameras) == 0 {
		return CaptureCamera{}, fmt.Errorf("no active cameras available")
	}
	sel := strings.TrimSpace(selector)
	if sel == "" || strings.EqualFold(sel, "default") {
		return cameras[0], nil
	}
	for _, c := range cameras {
		if c.ID != "" && strings.EqualFold(c.ID, sel) {
			return c, nil
		}
	}
	if idx, err := strconv.Atoi(sel); err == nil {
		for _, c := range cameras {
			if c.Index == idx {
				return c, nil
			}
		}
	}
	for _, c := range cameras {
		if c.Name != "" && strings.EqualFold(c.Name, sel) {
			return c, nil
		}
	}
	return CaptureCamera{}, fmt.Errorf("camera %q not found (available: %s)", selector, summarizeCameras(cameras))
}

func summarizeCameras(cameras []CaptureCamera) string {
	parts := make([]string, 0, len(cameras))
	for _, c := range cameras {
		label := c.Name
		if label == "" {
			label = c.ID
		}
		parts = append(parts, fmt.Sprintf("%d:%s", c.Index, label))
	}
	return strings.Join(parts, ", ")
}
