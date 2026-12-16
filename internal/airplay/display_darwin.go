//go:build darwin && cgo

package airplay

/*
#cgo LDFLAGS: -framework CoreGraphics
#include <CoreGraphics/CoreGraphics.h>
#include <stdint.h>

static int dt_mac_list_displays(uint32_t *ids, int max_ids, uint32_t *main_id) {
	uint32_t count = 0;
	if (CGGetActiveDisplayList((uint32_t)max_ids, ids, &count) != kCGErrorSuccess) {
		return -1;
	}
	*main_id = CGMainDisplayID();
	return (int)count;
}

static void dt_mac_display_bounds(uint32_t display_id, int *x, int *y, int *w, int *h) {
	CGRect bounds = CGDisplayBounds(display_id);
	*x = (int)bounds.origin.x;
	*y = (int)bounds.origin.y;
	*w = (int)CGDisplayPixelsWide(display_id);
	*h = (int)CGDisplayPixelsHigh(display_id);
}
*/
import "C"

import (
	"context"
	"fmt"
	"strconv"
)

func listDisplaysPlatform(_ context.Context) ([]CaptureDisplay, error) {
	const maxDisplays = 32
	var ids [maxDisplays]C.uint32_t
	var mainID C.uint32_t
	count := C.dt_mac_list_displays(&ids[0], C.int(maxDisplays), &mainID)
	if count < 0 {
		return nil, fmt.Errorf("CGGetActiveDisplayList failed")
	}
	displays := make([]CaptureDisplay, 0, int(count))
	for i := 0; i < int(count); i++ {
		id := ids[i]
		var x, y, w, h C.int
		C.dt_mac_display_bounds(id, &x, &y, &w, &h)
		idStr := strconv.FormatUint(uint64(id), 10)
		name := fmt.Sprintf("Display %s", idStr)
		if id == mainID {
			name = fmt.Sprintf("Display %s (Primary)", idStr)
		}
		displays = append(displays, CaptureDisplay{
			ID:      idStr,
			Name:    name,
			Primary: id == mainID,
			X:       int(x),
			Y:       int(y),
			Width:   int(w),
			Height:  int(h),
		})
	}
	return displays, nil
}
