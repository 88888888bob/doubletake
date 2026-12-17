package airplay

import (
	"strings"
	"testing"
)

func TestValidateAudioSourceMic(t *testing.T) {
	for _, valid := range []string{"", "monitor", "output", "mic"} {
		if err := ValidateAudioSource(valid); err != nil {
			t.Fatalf("ValidateAudioSource(%q) unexpected error: %v", valid, err)
		}
	}
	if err := ValidateAudioSource("invalid"); err == nil {
		t.Fatal("ValidateAudioSource(\"invalid\") should fail")
	}
}

func TestResolveMicrophone(t *testing.T) {
	mics := []AudioInputDevice{
		{Index: 1, ID: "{0.0.1.00000000}.{aaa}", Name: "USB Microphone", Default: false},
		{Index: 2, ID: "{0.0.1.00000000}.{bbb}", Name: "Headset Mic", Default: true},
	}

	got, err := ResolveMicrophone(mics, "")
	if err != nil || got.Index != 2 {
		t.Fatalf("empty selector = (%+v, %v), want default index 2", got, err)
	}

	got, err = ResolveMicrophone(mics, "default")
	if err != nil || got.Index != 2 {
		t.Fatalf("default selector = (%+v, %v), want default index 2", got, err)
	}

	got, err = ResolveMicrophone(mics, "1")
	if err != nil || got.Index != 1 {
		t.Fatalf("index selector = (%+v, %v), want index 1", got, err)
	}

	got, err = ResolveMicrophone(mics, "{0.0.1.00000000}.{AAA}")
	if err != nil || got.Index != 1 {
		t.Fatalf("id selector = (%+v, %v), want index 1", got, err)
	}

	got, err = ResolveMicrophone(mics, "usb microphone")
	if err != nil || got.Index != 1 {
		t.Fatalf("name selector = (%+v, %v), want index 1", got, err)
	}

	if _, err := ResolveMicrophone(mics, "missing"); err == nil || !strings.Contains(err.Error(), "Headset Mic") {
		t.Fatalf("missing selector err = %v, want available microphones summary", err)
	}

	if _, err := ResolveMicrophone(nil, "default"); err == nil {
		t.Fatal("empty mic list should fail")
	}
}
