package airplay

import (
	"strings"
	"testing"
)

func TestResolveDisplay(t *testing.T) {
	displays := []CaptureDisplay{
		{Index: 1, ID: `\\.\DISPLAY1`, Name: "Built-in Display", Primary: true, X: 0, Y: 0, Width: 1920, Height: 1080},
		{Index: 2, ID: `\\.\DISPLAY2`, Name: "Virtual Display", Primary: false, X: 1920, Y: 0, Width: 1920, Height: 1080},
	}

	tests := []struct {
		name     string
		displays []CaptureDisplay
		selector string
		wantID   string
		wantErr  string
	}{
		{name: "empty defaults to primary", displays: displays, selector: "", wantID: `\\.\DISPLAY1`},
		{name: "primary keyword case-insensitive", displays: displays, selector: "PRIMARY", wantID: `\\.\DISPLAY1`},
		{name: "secondary keyword case-insensitive", displays: displays, selector: "Secondary", wantID: `\\.\DISPLAY2`},
		{name: "by 1-based index", displays: displays, selector: "2", wantID: `\\.\DISPLAY2`},
		{name: "by exact ID case-insensitive", displays: displays, selector: `\\.\display2`, wantID: `\\.\DISPLAY2`},
		{name: "by name case-insensitive", displays: displays, selector: "virtual display", wantID: `\\.\DISPLAY2`},
		{name: "single display secondary errors", displays: displays[:1], selector: "secondary", wantErr: "no secondary display"},
		{name: "unknown selector errors with summary", displays: displays, selector: "HDMI-9", wantErr: "not found"},
		{name: "empty displays list errors", displays: nil, selector: "primary", wantErr: "no active displays"},
	}

	for _, tc := range tests {
		t.Run(tc.name, func(t *testing.T) {
			got, err := ResolveDisplay(tc.displays, tc.selector)
			if tc.wantErr != "" {
				if err == nil {
					t.Fatalf("expected error containing %q, got nil", tc.wantErr)
				}
				if !strings.Contains(err.Error(), tc.wantErr) {
					t.Fatalf("error %q does not contain %q", err.Error(), tc.wantErr)
				}
				return
			}
			if err != nil {
				t.Fatalf("unexpected error: %v", err)
			}
			if got.ID != tc.wantID {
				t.Fatalf("got ID %q, want %q", got.ID, tc.wantID)
			}
		})
	}
}

func TestParseXrandrOutputs(t *testing.T) {
	sample := `Screen 0: minimum 8 x 8, current 3840 x 1080, maximum 32767 x 32767
eDP-1 connected primary 1920x1080+0+0 (normal left inverted right x axis y axis) 309mm x 174mm
   1920x1080     60.00*+
DP-1 disconnected (normal left inverted right x axis y axis)
HDMI-1 connected 1920x1080+1920+0 (normal left inverted right x axis y axis) 527mm x 296mm
   1920x1080     60.00*+
`
	got := parseXrandrOutputs(sample)
	if len(got) != 2 {
		t.Fatalf("got %d outputs, want 2: %+v", len(got), got)
	}
	if got[0].ID != "eDP-1" || !got[0].Primary || got[0].X != 0 || got[0].Y != 0 || got[0].Width != 1920 || got[0].Height != 1080 {
		t.Fatalf("unexpected primary output: %+v", got[0])
	}
	if got[1].ID != "HDMI-1" || got[1].Primary || got[1].X != 1920 || got[1].Y != 0 || got[1].Width != 1920 || got[1].Height != 1080 {
		t.Fatalf("unexpected secondary output: %+v", got[1])
	}
}
