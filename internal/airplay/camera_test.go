package airplay

import (
	"strings"
	"testing"
)

func TestResolveCamera(t *testing.T) {
	cameras := []CaptureCamera{
		{Index: 1, ID: `\\?\usb#vid_046d&pid_0825#1`, Name: "Logitech C270"},
		{Index: 2, ID: `\\?\usb#vid_0bda&pid_5689#2`, Name: "Integrated Webcam"},
		{Index: 3, ID: `dshow:@device:sw:{860BB310-5D01-11D0-BD3B-00A0C911CE86}\{A3FCE0F5-3493-419F-958A-ABA1250EC20B}`, Name: "OBS Virtual Camera"},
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

	got, err = ResolveCamera(cameras, "obs virtual camera")
	if err != nil || got.Index != 3 {
		t.Fatalf("virtual camera name selector = (%+v, %v), want index 3", got, err)
	}

	got, err = ResolveCamera(cameras, `dshow:@device:sw:{860bb310-5d01-11d0-bd3b-00a0c911ce86}\{a3fce0f5-3493-419f-958a-aba1250ec20b}`)
	if err != nil || got.Index != 3 {
		t.Fatalf("dshow id selector = (%+v, %v), want index 3", got, err)
	}

	if _, err := ResolveCamera(cameras, "missing"); err == nil || !strings.Contains(err.Error(), "Logitech C270") {
		t.Fatalf("missing selector err = %v, want available cameras summary", err)
	}

	if _, err := ResolveCamera(nil, "default"); err == nil {
		t.Fatal("empty camera list should fail")
	}
}
