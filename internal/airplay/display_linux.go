//go:build linux && !android

package airplay

import (
	"context"
	"fmt"
	"os"
	"os/exec"
)

func listDisplaysPlatform(ctx context.Context) ([]CaptureDisplay, error) {
	display := os.Getenv("DISPLAY")
	args := []string{"--query"}
	if display != "" {
		args = []string{"--display", display, "--query"}
	}
	out, err := exec.CommandContext(ctx, "xrandr", args...).Output()
	if err != nil {
		return nil, fmt.Errorf("xrandr --query failed (DISPLAY=%q): %w", display, err)
	}
	displays := parseXrandrOutputs(string(out))
	if len(displays) == 0 {
		return nil, fmt.Errorf("xrandr reported no active outputs")
	}
	return displays, nil
}
