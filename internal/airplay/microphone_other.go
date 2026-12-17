//go:build !(windows && cgo && no_gstreamer)

package airplay

import (
	"context"
	"fmt"
	"runtime"
)

func listMicrophonesPlatform(_ context.Context) ([]AudioInputDevice, error) {
	return nil, fmt.Errorf("microphone enumeration is currently supported only on native Windows builds (platform: %s)", runtime.GOOS)
}
