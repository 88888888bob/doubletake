//go:build !(windows && cgo && no_gstreamer)

package airplay

import (
	"context"
	"fmt"
	"runtime"
)

func listCamerasPlatform(_ context.Context) ([]CaptureCamera, error) {
	return nil, fmt.Errorf("camera enumeration is currently supported only on native Windows builds (platform: %s)", runtime.GOOS)
}
