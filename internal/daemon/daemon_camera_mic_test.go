package daemon

import (
	"path/filepath"
	"testing"

	"doubletake/internal/airplay"
)

func TestNewDaemonCameraMicValidation(t *testing.T) {
	credFile := filepath.Join(t.TempDir(), "creds.json")

	if _, err := New(Config{CredFile: credFile, Camera: "default", Display: "primary"}); err == nil {
		t.Fatal("expected error when both Camera and Display are set")
	}
	if _, err := New(Config{CredFile: credFile, Mic: "default", NoAudio: true}); err == nil {
		t.Fatal("expected error when both Mic and NoAudio are set")
	}
	if _, err := New(Config{CredFile: credFile, Mic: "default", AudioSource: airplay.AudioSourceMonitor}); err == nil {
		t.Fatal("expected error when Mic is paired with non-mic AudioSource")
	}

	d, err := New(Config{CredFile: credFile, Mic: "USB Mic"})
	if err != nil {
		t.Fatalf("New with Mic failed: %v", err)
	}
	if d.cfg.AudioSource != airplay.AudioSourceMic {
		t.Fatalf("AudioSource = %q, want %q", d.cfg.AudioSource, airplay.AudioSourceMic)
	}
}

func TestHandleConnectCameraAndMicValidation(t *testing.T) {
	d := &Daemon{
		cfg: Config{
			Display:     "primary",
			AudioSource: airplay.DefaultAudioSource,
		},
		devices: []airplay.AirPlayDevice{
			{
				Name:     "Speaker",
				IP:       "192.168.1.20",
				Port:     7000,
				RAOPOnly: true,
				RAOP:     &airplay.RAOPAdvertisement{IP: "192.168.1.20", Port: 7000},
			},
		},
		streams: make(map[string]*activeStream),
	}

	if resp := d.handleConnect(Request{Cmd: "connect", Target: "192.168.1.10", Display: "1", Camera: "1"}); resp.OK {
		t.Fatalf("expected error for display+camera, got %+v", resp)
	}

	noAudio := true
	if resp := d.handleConnect(Request{Cmd: "connect", Target: "192.168.1.10", Mic: "default", NoAudio: &noAudio}); resp.OK {
		t.Fatalf("expected error for mic+no_audio, got %+v", resp)
	}

	if resp := d.handleConnect(Request{Cmd: "connect", Target: "192.168.1.10", Mic: "default", AudioSource: "monitor"}); resp.OK {
		t.Fatalf("expected error for mic+monitor, got %+v", resp)
	}

	if resp := d.handleConnect(Request{Cmd: "connect", Target: "192.168.1.10", AudioSource: "invalid"}); resp.OK {
		t.Fatalf("expected error for invalid audio_source, got %+v", resp)
	}

	if resp := d.handleConnect(Request{Cmd: "connect", Target: "192.168.1.20", Camera: "default"}); resp.OK {
		t.Fatalf("expected error for camera on audio-only receiver, got %+v", resp)
	}
}

func TestVideoCaptureKeySeparatesDisplayAndCamera(t *testing.T) {
	dispKey := normalizedVideoCaptureKeyForSource(1920, 1080, "2", "", airplay.VideoCodecH264)
	camKey := normalizedVideoCaptureKeyForSource(1920, 1080, "2", "1", airplay.VideoCodecH264)
	camKeyUpper := normalizedVideoCaptureKeyForSource(1920, 1080, "", " 1 ", airplay.VideoCodecH264)
	camKeyOther := normalizedVideoCaptureKeyForSource(1920, 1080, "", "2", airplay.VideoCodecH264)

	if dispKey == camKey {
		t.Fatalf("display key %+v must differ from camera key %+v", dispKey, camKey)
	}
	if camKey != camKeyUpper {
		t.Fatalf("camera key normalization mismatch: %+v != %+v", camKey, camKeyUpper)
	}
	if camKey == camKeyOther {
		t.Fatalf("distinct cameras produced identical key %+v", camKey)
	}
}

func TestHandleCamerasAndMicsBenignErrorsReturnOK(t *testing.T) {
	d := &Daemon{}

	camResp := d.handleCameras()
	if !camResp.OK {
		t.Fatalf("handleCameras failed unexpectedly: %+v", camResp)
	}
	if camResp.Cameras == nil {
		t.Fatal("handleCameras returned nil slice")
	}

	micResp := d.handleMics()
	if !micResp.OK {
		t.Fatalf("handleMics failed unexpectedly: %+v", micResp)
	}
	if micResp.Microphones == nil {
		t.Fatal("handleMics returned nil slice")
	}
}

func TestGetAudioCapturePoolSeparatesSources(t *testing.T) {
	d := &Daemon{
		cfg: Config{AudioSource: airplay.AudioSourceMonitor},
	}

	mon := d.getAudioCapture(airplay.AudioSourceMonitor, "")
	monDefault := d.getAudioCapture("", "")
	if mon != monDefault || mon != &d.audioCapture {
		t.Fatal("default monitor source should reuse d.audioCapture")
	}

	mic1 := d.getAudioCapture(airplay.AudioSourceMic, "1")
	mic1Again := d.getAudioCapture(airplay.AudioSourceMic, " 1 ")
	mic2 := d.getAudioCapture(airplay.AudioSourceMic, "2")
	if mic1 == mon {
		t.Fatal("mic capture must not reuse monitor capture")
	}
	if mic1 != mic1Again {
		t.Fatal("same mic selector should reuse pooled SharedAudioCapture")
	}
	if mic1 == mic2 {
		t.Fatal("different mic selectors should use separate SharedAudioCapture instances")
	}
}
