//go:build cgo && no_gstreamer

package airplay

/*
#cgo LDFLAGS: -lole32 -luuid -lavrt
#include <stdint.h>
#include <stdlib.h>
typedef struct DTLoopback DTLoopback;
typedef struct DTWinAudioDevice {
	char *id;
	char *name;
	int is_default;
} DTWinAudioDevice;
int32_t dt_win_mic_list(DTWinAudioDevice **out_items, int *out_count);
void dt_win_mic_list_free(DTWinAudioDevice *items, int count);
DTLoopback *dt_loopback_open(int32_t *status, const char **stage, uint32_t *scheduler_error);
DTLoopback *dt_mic_open(const char *device_id, int32_t *status, const char **stage, uint32_t *scheduler_error);
int32_t dt_loopback_pull(DTLoopback *capture, const void **bytes, int *size,
    int64_t *age, int *timestamp_valid, int *discontinuity);
void dt_loopback_close(DTLoopback *capture);
*/
import "C"

import (
	"context"
	"fmt"
	"io"
	"runtime"
	"time"
	"unsafe"
)

func init() {
	openNativeMonitor = openWindowsMonitor
	openNativeMic = openWindowsMic
}

func listMicrophonesPlatform(ctx context.Context) ([]AudioInputDevice, error) {
	type result struct {
		mics []AudioInputDevice
		err  error
	}
	ch := make(chan result, 1)
	go func() {
		runtime.LockOSThread()
		defer runtime.UnlockOSThread()
		var items *C.DTWinAudioDevice
		var count C.int
		status := C.dt_win_mic_list(&items, &count)
		if status < 0 {
			ch <- result{err: fmt.Errorf("enumerate Windows microphones: HRESULT 0x%08x", uint32(status))}
			return
		}
		defer C.dt_win_mic_list_free(items, count)
		if count <= 0 || items == nil {
			ch <- result{mics: nil}
			return
		}
		slice := unsafe.Slice(items, int(count))
		mics := make([]AudioInputDevice, 0, len(slice))
		for _, item := range slice {
			var id, name string
			if item.id != nil {
				id = C.GoString(item.id)
			}
			if item.name != nil {
				name = C.GoString(item.name)
			}
			mics = append(mics, AudioInputDevice{
				ID:      id,
				Name:    name,
				Default: item.is_default != 0,
			})
		}
		ch <- result{mics: mics}
	}()
	select {
	case <-ctx.Done():
		return nil, ctx.Err()
	case res := <-ch:
		return res.mics, res.err
	}
}

func openWindowsMonitor(lifetime context.Context) (nativePCMInput, error) {
	return openWindowsAudio(lifetime, false, "")
}

func openWindowsMic(lifetime context.Context, deviceID string) (nativePCMInput, error) {
	return openWindowsAudio(lifetime, true, deviceID)
}

func openWindowsAudio(lifetime context.Context, isMic bool, deviceID string) (nativePCMInput, error) {
	label := "loopback"
	if isMic {
		label = "microphone"
	}
	ctx, cancel := context.WithCancel(lifetime)
	started := make(chan error, 1)
	ended := make(chan struct{})
	blocks := make(chan nativePCMBlock, 24)
	var failure error
	go func() {
		defer close(ended)
		runtime.LockOSThread()
		defer runtime.UnlockOSThread()

		var status C.int32_t
		var stage *C.char
		var schedulerError C.uint32_t
		var capture *C.DTLoopback
		if isMic {
			var cID *C.char
			if deviceID != "" {
				cID = C.CString(deviceID)
			}
			capture = C.dt_mic_open(cID, &status, &stage, &schedulerError)
			if cID != nil {
				C.free(unsafe.Pointer(cID))
			}
		} else {
			capture = C.dt_loopback_open(&status, &stage, &schedulerError)
		}
		if capture == nil {
			started <- fmt.Errorf("start WASAPI %s: %s (HRESULT 0x%08x)", label, C.GoString(stage), uint32(status))
			return
		}
		defer C.dt_loopback_close(capture)
		if schedulerError != 0 {
			dbg("[AUDIO] WASAPI %s multimedia scheduling unavailable (Windows error %d)", label, uint32(schedulerError))
		} else {
			dbg("[AUDIO] WASAPI %s capture registered with Windows multimedia scheduling", label)
		}
		started <- nil

		var nextPTS time.Time
		lastPacket := time.Now()
		for ctx.Err() == nil {
			var data unsafe.Pointer
			var size C.int
			var age C.int64_t
			var timestampValid, discontinuity C.int
			status := C.dt_loopback_pull(capture, &data, &size, &age, &timestampValid, &discontinuity)
			if status < 0 {
				failure = fmt.Errorf("read WASAPI %s: HRESULT 0x%08x", label, uint32(status))
				return
			}

			now := time.Now()
			var block nativePCMBlock
			if size > 0 {
				samples := C.GoBytes(data, size)
				duration := audioSamplesDuration(uint64(len(samples) / audioBytesPerSampleFrame))
				pts := nextPTS
				if timestampValid != 0 {
					pts = now.Add(-time.Duration(age) * 100)
				} else if pts.IsZero() || discontinuity != 0 {
					pts = now.Add(-duration)
				}
				block = nativePCMBlock{samples: samples, pts: pts, discontinuity: discontinuity != 0}
				lastPacket = now
			} else {
				// The Windows audio engine may suspend a quiet endpoint.
				// Keep an established stream clock running through silence.
				if now.Sub(lastPacket) < 40*time.Millisecond {
					continue
				}
				pts := nextPTS
				if pts.IsZero() || now.Sub(pts) > 40*time.Millisecond {
					pts = now.Add(-10 * time.Millisecond)
				}
				if now.Before(pts.Add(10 * time.Millisecond)) {
					continue
				}
				block = nativePCMBlock{samples: make([]byte, audioSampleRate/100*audioBytesPerSampleFrame), pts: pts}
			}
			nextPTS = block.pts.Add(audioSamplesDuration(uint64(len(block.samples) / audioBytesPerSampleFrame)))
			select {
			case blocks <- block:
			default:
				select {
				case <-blocks:
				default:
				}
				blocks <- block
			}
		}
	}()
	select {
	case err := <-started:
		if err != nil {
			cancel()
			return nativePCMInput{}, err
		}
	case <-ctx.Done():
		cancel()
		return nativePCMInput{}, ctx.Err()
	}
	return nativePCMInput{
		read: func() (nativePCMBlock, error) {
			select {
			case <-ctx.Done():
				return nativePCMBlock{}, ctx.Err()
			case block := <-blocks:
				return block, nil
			case <-ended:
				if failure == nil {
					return nativePCMBlock{}, io.EOF
				}
				return nativePCMBlock{}, failure
			}
		},
		close: func() {
			cancel()
			<-ended
		},
	}, nil
}
