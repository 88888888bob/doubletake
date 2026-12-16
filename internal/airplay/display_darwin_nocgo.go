//go:build darwin && !cgo

package airplay

import (
	"context"
	"fmt"
)

func listDisplaysPlatform(_ context.Context) ([]CaptureDisplay, error) {
	return nil, fmt.Errorf("display enumeration on macOS requires a CGO-enabled build")
}
