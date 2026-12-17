package airplay

import (
	"strings"
	"testing"
)

func TestResolveCamera(t *testing.T) {
	cameras := []CaptureCamera{
		{Index: 1, ID: `\\?\usb#vid_046d&pid_0825#1`, Name: "Logitech C270"},
		{Index: 2, ID: `\\?\usb#vid_0bda&pid_5689#2`, Name: "Integrated Webcam"},
	}

	got, err := ResolveCamera(cameras, "")
	if err != nil || got.Index != 1 {
		t.Fatalf("empty selector = (%+v, %v), want index 1", got, err)
	}

	got, err = ResolveCamera(cameras, "DEFAULT")
	if err != nil || got.Index != 1 {
		t.Fatalf("default selector = (%+v, %v), want index 1", got, err)
	}

	got, err = ResolveCamera(cameras, "2")
	if err != nil || got.Index != 2 {
		t.Fatalf("index selector = (%+v, %v), want index 2", got, err)
	}

	got, err = ResolveCamera(cameras, `\\?\USB#VID_0BDA&PID_5689#2`)
	if err != nil || got.Index != 2 {
		t.Fatalf("id selector = (%+v, %v), want index 2", got, err)
	}

	got, err = ResolveCamera(cameras, "integrated webcam")
	if err != nil || got.Index != 2 {
		t.Fatalf("name selector = (%+v, %v), want index 2", got, err)
	}

	if _, err := ResolveCamera(cameras, "missing"); err == nil || !strings.Contains(err.Error(), "Logitech C270") {
		t.Fatalf("missing selector err = %v, want available cameras summary", err)
	}

	if _, err := ResolveCamera(nil, "default"); err == nil {
		t.Fatal("empty camera list should fail")
	}
}
