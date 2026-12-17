//go:build !windows && !darwin && (!linux || android)

package airplay

import (
	"context"
	"fmt"
	"runtime"
)

func listDisplaysPlatform(_ context.Context) ([]CaptureDisplay, error) {
	return nil, fmt.Errorf("display enumeration is not supported on %s", runtime.GOOS)
}
