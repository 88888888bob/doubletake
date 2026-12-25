//go:build cgo && no_gstreamer

package airplay

/*
#cgo LDFLAGS: -lmfplat -lmf -lmfreadwrite -lmfuuid -lole32 -loleaut32 -luser32 -lgdi32
#include <stdint.h>
#include <stdlib.h>
typedef struct DTWinVideo DTWinVideo;
typedef struct DTWinCameraInfo {
	char *id;
	char *name;
} DTWinCameraInfo;
typedef struct DTWinVideoStats {
	uint64_t cap_frames;
	uint64_t cam_new_frames;
	uint64_t cam_dup_frames;
	uint64_t cam_ds_received;
	uint64_t cam_ds_dropped;
	uint64_t cap_us_total;
	uint64_t cap_us_max;
	uint64_t enc_in_us_total;
	uint64_t enc_in_us_max;
	uint64_t enc_out_us_total;
	uint64_t enc_out_us_max;
	uint64_t enc_packets;
	uint64_t enc_bytes;
	uint64_t input_pool_hits;
	uint64_t input_pool_misses;
	int32_t cam_w;
	int32_t cam_h;
	int32_t cam_fmt;
	int32_t cam_mode;
	int32_t timer_1ms;
	int32_t reserved;
} DTWinVideoStats;
void dt_win_dimensions(int *width, int *height);
int32_t dt_win_camera_list(DTWinCameraInfo **out_items, int *out_count);
void dt_win_camera_list_free(DTWinCameraInfo *items, int count);
DTWinVideo *dt_win_video_open(int width, int height, int fps, int bitrate,
	int test, int cursor, int gop, int src_x, int src_y, int src_w, int src_h,
	const char *camera_id, int32_t *status);
void dt_win_video_close(DTWinVideo *video);
int32_t dt_win_video_input(DTWinVideo *video, int64_t pts, int64_t duration, int number);
int32_t dt_win_video_output(DTWinVideo *video, const void **data, uint32_t *size, int64_t *pts,
	const void **config, uint32_t *config_size);
int32_t dt_win_bitrate(DTWinVideo *video, int bits);
int32_t dt_win_gop(DTWinVideo *video, int gop);
int32_t dt_win_keyframe(DTWinVideo *video);
void dt_win_video_stats(DTWinVideo *video, DTWinVideoStats *out);
*/
import "C"

import (
	"context"
	"fmt"
	"io"
	"log"
	"runtime"
	"time"
	"unsafe"
)

func init() { openNativeVideo = startWindowsVideo }

func winBool(v bool) C.int {
	if v {
		return 1
	}
	return 0
}

type windowsVideoControl struct {
	apply func(*C.DTWinVideo, *int, *time.Ticker) error
	done  chan error
}

type windowsVideo struct {
	ctx        context.Context
	cancel     context.CancelFunc
	control    chan windowsVideoControl
	frames     chan VideoAccessUnit
	done       chan struct{}
	err        error
	rawPTSBase int64
	haveRawPTS bool
	parameters [2][]byte // SPS and PPS for receivers that attach after the first IDR
}

func listCamerasPlatform(ctx context.Context) ([]CaptureCamera, error) {
	type result struct {
		cameras []CaptureCamera
		err     error
	}
	ch := make(chan result, 1)
	go func() {
		runtime.LockOSThread()
		defer runtime.UnlockOSThread()
		var items *C.DTWinCameraInfo
		var count C.int
		status := C.dt_win_camera_list(&items, &count)
		if status < 0 {
			ch <- result{err: fmt.Errorf("enumerate Windows cameras: HRESULT 0x%08x", uint32(status))}
			return
		}
		defer C.dt_win_camera_list_free(items, count)
		if count <= 0 || items == nil {
			ch <- result{cameras: nil}
			return
		}
		slice := unsafe.Slice(items, int(count))
		cameras := make([]CaptureCamera, 0, len(slice))
		for _, item := range slice {
			var id, name string
			if item.id != nil {
				id = C.GoString(item.id)
			}
			if item.name != nil {
				name = C.GoString(item.name)
			}
			cameras = append(cameras, CaptureCamera{ID: id, Name: name})
		}
		ch <- result{cameras: cameras}
	}()
	select {
	case <-ctx.Done():
		return nil, ctx.Err()
	case res := <-ch:
		return res.cameras, res.err
	}
}

func startWindowsVideo(startup, lifetime context.Context, cfg CaptureConfig, test bool) (*ScreenCapture, error) {
	if cfg.FPS <= 0 {
		cfg.FPS = 30
	}
	if cfg.FPS > 240 {
		return nil, fmt.Errorf("native capture supports up to 240 fps")
	}
	var srcX, srcY, srcW, srcH int
	var cameraID string
	if !test && cfg.Camera != "" {
		cameras, err := ListCameras(startup)
		if err != nil {
			return nil, fmt.Errorf("enumerate cameras: %w", err)
		}
		selected, err := ResolveCamera(cameras, cfg.Camera)
		if err != nil {
			return nil, err
		}
		cameraID = selected.ID
		log.Printf("[CAPTURE] selected Windows camera #%d %q (%s)", selected.Index, selected.Name, selected.ID)
		if cfg.MaxWidth <= 0 || cfg.MaxHeight <= 0 {
			cfg.MaxWidth, cfg.MaxHeight = 1280, 720
		}
	} else if !test {
		displays, err := ListDisplays(startup)
		if err != nil {
			if cfg.Display != "" {
				return nil, fmt.Errorf("enumerate displays: %w", err)
			}
			log.Printf("[CAPTURE] warning: display enumeration failed (%v); using primary screen metrics", err)
		} else {
			selected, err := ResolveDisplay(displays, cfg.Display)
			if err != nil {
				return nil, err
			}
			srcX, srcY, srcW, srcH = selected.X, selected.Y, selected.Width, selected.Height
			log.Printf("[CAPTURE] selected Windows display #%d %q (%s) at (%d,%d) %dx%d",
				selected.Index, selected.Name, selected.ID, srcX, srcY, srcW, srcH)
		}
	}
	if cfg.MaxWidth <= 0 || cfg.MaxHeight <= 0 {
		if srcW > 0 && srcH > 0 {
			cfg.MaxWidth, cfg.MaxHeight = srcW, srcH
		} else {
			w, h := C.int(testCaptureWidth), C.int(testCaptureHeight)
			if !test {
				C.dt_win_dimensions(&w, &h)
			}
			cfg.MaxWidth, cfg.MaxHeight = int(w), int(h)
		}
	}
	cfg.MaxWidth, cfg.MaxHeight = cfg.MaxWidth&^1, cfg.MaxHeight&^1
	if cfg.MaxWidth < 16 || cfg.MaxHeight < 16 || cfg.MaxWidth > 4096 || cfg.MaxHeight > 4096 {
		return nil, fmt.Errorf("unsupported Media Foundation dimensions %dx%d", cfg.MaxWidth, cfg.MaxHeight)
	}
	bitrate := captureBitrateKbps(cfg)
	if bitrate <= 0 || bitrate > (1<<31-1)/1000 {
		return nil, fmt.Errorf("bitrate is outside the Media Foundation range")
	}
	ctx, cancel := context.WithCancel(lifetime)
	source := &windowsVideo{
		ctx: ctx, cancel: cancel, control: make(chan windowsVideoControl),
		frames: make(chan VideoAccessUnit, 8), done: make(chan struct{}),
	}
	started := make(chan error, 1)
	go source.run(cfg, test, bitrate, srcX, srcY, srcW, srcH, cameraID, started)
	probe, done := context.WithTimeout(startup, captureStartupProbeTimeout(cfg.FPS))
	defer done()
	select {
	case err := <-started:
		if err != nil {
			cancel()
			return nil, err
		}
	case <-probe.Done():
		cancel()
		return nil, probe.Err()
	}
	enc := encoderResult{name: "Media Foundation H.264", bitrateKbps: bitrate, codec: cfg.VideoCodec}
	capture := &ScreenCapture{frames: source, runtime: source, cancel: cancel, waitCh: make(chan struct{}), format: captureFormat(cfg, enc)}
	capture.enableAutomaticVideoRateControl(cfg)
	go func() {
		<-source.done
		capture.waitErr = source.err
		close(capture.waitCh)
	}()
	if err := probeVideoCaptureStartup(probe, capture, cfg.VideoCodec, true); err != nil {
		capture.Stop()
		return nil, fmt.Errorf("native Windows video startup: %w", err)
	}
	return capture, nil
}

const (
	winMFENotAccepting  = C.int32_t(-1072875851) // MF_E_NOTACCEPTING (0xC00D36B5)
	winStatsLogInterval = 5 * time.Second
)

func winCamModeName(mode int32) string {
	switch mode {
	case 1:
		return "mf-cam"
	case 2:
		return "dshow-cb"
	case 3:
		return "dshow-poll"
	default:
		return "screen"
	}
}

func winCamFmtName(fmtID int32) string {
	switch fmtID {
	case 0:
		return "RGB24"
	case 1:
		return "RGB32"
	case 2:
		return "NV12"
	case 3:
		return "YUY2"
	case 4:
		return "I420"
	default:
		return fmt.Sprintf("fmt%d", fmtID)
	}
}

func (s *windowsVideo) logStats(encoder *C.DTWinVideo, prev *C.DTWinVideoStats, lastAt *time.Time, dropped, notAccepting *uint64, prevDropped, prevNotAccepting *uint64) {
	now := time.Now()
	elapsed := now.Sub(*lastAt).Seconds()
	if elapsed <= 0 {
		return
	}
	var cur C.DTWinVideoStats
	C.dt_win_video_stats(encoder, &cur)

	dCap := uint64(cur.cap_frames - prev.cap_frames)
	dEnc := uint64(cur.enc_packets - prev.enc_packets)
	dBytes := uint64(cur.enc_bytes - prev.enc_bytes)
	dDrop := *dropped - *prevDropped
	dNA := *notAccepting - *prevNotAccepting
	dCapUs := uint64(cur.cap_us_total - prev.cap_us_total)
	dInUs := uint64(cur.enc_in_us_total - prev.enc_in_us_total)
	dOutUs := uint64(cur.enc_out_us_total - prev.enc_out_us_total)
	dPoolHits := uint64(cur.input_pool_hits - prev.input_pool_hits)
	dPoolMiss := uint64(cur.input_pool_misses - prev.input_pool_misses)

	var capAvgMs, inAvgMs, outAvgMs float64
	if dCap > 0 {
		capAvgMs = float64(dCapUs) / float64(dCap) / 1000.0
		inAvgMs = float64(dInUs) / float64(dCap) / 1000.0
		outAvgMs = float64(dOutUs) / float64(dCap) / 1000.0
	}
	bitrateKbps := float64(dBytes) * 8.0 / elapsed / 1000.0

	if cur.cam_mode != 0 {
		dNew := uint64(cur.cam_new_frames - prev.cam_new_frames)
		dDup := uint64(cur.cam_dup_frames - prev.cam_dup_frames)
		dDsDrop := uint64(cur.cam_ds_dropped - prev.cam_ds_dropped)
		log.Printf("[CAPTURE] Windows video stats (%.1fs, %s %dx%d %s): cap=%.1ffps enc=%.1ffps drop=%d notAccept=%d bitrate=%.0fkbps capAvg=%.2fms(max=%.2f) inAvg=%.2fms(max=%.2f) outAvg=%.2fms(max=%.2f) camNew=%d camDup=%d dsDrop=%d pool=%d/%d",
			elapsed, winCamModeName(int32(cur.cam_mode)), int32(cur.cam_w), int32(cur.cam_h), winCamFmtName(int32(cur.cam_fmt)),
			float64(dCap)/elapsed, float64(dEnc)/elapsed, dDrop, dNA, bitrateKbps,
			capAvgMs, float64(cur.cap_us_max)/1000.0,
			inAvgMs, float64(cur.enc_in_us_max)/1000.0,
			outAvgMs, float64(cur.enc_out_us_max)/1000.0,
			dNew, dDup, dDsDrop, dPoolHits, dPoolHits+dPoolMiss)
	} else {
		log.Printf("[CAPTURE] Windows video stats (%.1fs): cap=%.1ffps enc=%.1ffps drop=%d notAccept=%d bitrate=%.0fkbps capAvg=%.2fms(max=%.2f) inAvg=%.2fms(max=%.2f) outAvg=%.2fms(max=%.2f) pool=%d/%d",
			elapsed, float64(dCap)/elapsed, float64(dEnc)/elapsed, dDrop, dNA, bitrateKbps,
			capAvgMs, float64(cur.cap_us_max)/1000.0,
			inAvgMs, float64(cur.enc_in_us_max)/1000.0,
			outAvgMs, float64(cur.enc_out_us_max)/1000.0,
			dPoolHits, dPoolHits+dPoolMiss)
	}

	*prev = cur
	*lastAt = now
	*prevDropped = *dropped
	*prevNotAccepting = *notAccepting
}

func (s *windowsVideo) run(cfg CaptureConfig, test bool, bitrate, srcX, srcY, srcW, srcH int, cameraID string, started chan<- error) {
	defer close(s.done)
	runtime.LockOSThread()
	defer runtime.UnlockOSThread()

	fps := cfg.FPS
	gop := keyframeIntervalFrames(fps)
	var status C.int32_t
	var cCameraID *C.char
	if !test && cameraID != "" {
		cCameraID = C.CString(cameraID)
		defer C.free(unsafe.Pointer(cCameraID))
	}
	encoder := C.dt_win_video_open(C.int(cfg.MaxWidth), C.int(cfg.MaxHeight), C.int(fps), C.int(bitrate*1000),
		winBool(test), winBool(cfg.ShowCursor), C.int(gop),
		C.int(srcX), C.int(srcY), C.int(srcW), C.int(srcH), cCameraID, &status)
	if encoder == nil {
		if !test && cameraID != "" {
			started <- fmt.Errorf("start Media Foundation camera/H.264 capture: HRESULT 0x%08x", uint32(status))
		} else {
			started <- fmt.Errorf("start Media Foundation H.264 encoder: HRESULT 0x%08x", uint32(status))
		}
		return
	}
	defer C.dt_win_video_close(encoder)

	var initStats C.DTWinVideoStats
	C.dt_win_video_stats(encoder, &initStats)
	modeName := "screen"
	if test {
		modeName = "test"
	} else if cameraID != "" {
		modeName = winCamModeName(int32(initStats.cam_mode))
	}
	log.Printf("[CAPTURE] Windows native video started: mode=%s %dx%d@%dfps bitrate=%dkbps gop=%d timer1ms=%v",
		modeName, cfg.MaxWidth, cfg.MaxHeight, fps, bitrate, gop, initStats.timer_1ms != 0)
	started <- nil

	var origin time.Time
	sessionStart := time.Now()
	statsAt := sessionStart
	var prevStats C.DTWinVideoStats
	var dropped, prevDropped uint64
	var notAccepting, prevNotAccepting uint64
	loggedNotAccepting := false

	defer func() {
		var endStats C.DTWinVideoStats
		C.dt_win_video_stats(encoder, &endStats)
		totalSec := time.Since(sessionStart).Seconds()
		var avgCapFPS, avgEncFPS float64
		if totalSec > 0 {
			avgCapFPS = float64(endStats.cap_frames) / totalSec
			avgEncFPS = float64(endStats.enc_packets) / totalSec
		}
		log.Printf("[CAPTURE] Windows native video stopped: mode=%s dur=%.1fs cap=%d(%.1ffps) enc=%d(%.1ffps) drop=%d notAccept=%d err=%v",
			modeName, totalSec, uint64(endStats.cap_frames), avgCapFPS, uint64(endStats.enc_packets), avgEncFPS, dropped, notAccepting, s.err)
	}()

	tick := time.NewTicker(time.Second / time.Duration(fps))
	defer tick.Stop()
	number := 0
	for {
		select {
		case <-s.ctx.Done():
			return
		case request := <-s.control:
			request.done <- request.apply(encoder, &fps, tick)
		case <-tick.C:
			if len(s.frames) == cap(s.frames) {
				dropped++
				if time.Since(statsAt) >= winStatsLogInterval {
					s.logStats(encoder, &prevStats, &statsAt, &dropped, &notAccepting, &prevDropped, &prevNotAccepting)
				}
				continue // skip raw capture while the receiver is backpressured
			}
			if origin.IsZero() {
				origin = time.Now()
			}
			duration := time.Second / time.Duration(fps)
			if number%keyframeIntervalFrames(fps) == 0 {
				_ = C.dt_win_keyframe(encoder)
			}
			pts := C.int64_t(time.Since(origin) / 100)
			dur := C.int64_t(duration / 100)
			status := C.dt_win_video_input(encoder, pts, dur, C.int(number))
			if status == winMFENotAccepting {
				notAccepting++
				if !loggedNotAccepting {
					loggedNotAccepting = true
					log.Printf("[CAPTURE] Media Foundation encoder returned MF_E_NOTACCEPTING (0x%08x); draining before retry", uint32(status))
				}
				if err := s.drain(encoder, origin, &fps, tick); err != nil {
					s.err = err
					return
				}
				status = C.dt_win_video_input(encoder, pts, dur, C.int(number))
				if status == winMFENotAccepting {
					dropped++
					if time.Since(statsAt) >= winStatsLogInterval {
						s.logStats(encoder, &prevStats, &statsAt, &dropped, &notAccepting, &prevDropped, &prevNotAccepting)
					}
					continue
				}
			}
			if status < 0 {
				s.err = fmt.Errorf("capture or submit Windows video: HRESULT 0x%08x", uint32(status))
				return
			}
			number++
			if err := s.drain(encoder, origin, &fps, tick); err != nil {
				s.err = err
				return
			}
			if time.Since(statsAt) >= winStatsLogInterval {
				s.logStats(encoder, &prevStats, &statsAt, &dropped, &notAccepting, &prevDropped, &prevNotAccepting)
			}
		}
	}
}

func (s *windowsVideo) drain(encoder *C.DTWinVideo, origin time.Time, fps *int, tick *time.Ticker) error {
	for changes := 0; ; {
		var data, configuration unsafe.Pointer
		var length, configLength C.uint32_t
		var pts C.int64_t
		status := C.dt_win_video_output(encoder, &data, &length, &pts, &configuration, &configLength)
		if status < 0 {
			return fmt.Errorf("read Media Foundation H.264: HRESULT 0x%08x", uint32(status))
		}
		if status == 2 && changes < 2 {
			changes++
			log.Printf("[CAPTURE] Media Foundation output stream changed; renegotiated (#%d)", changes)
			continue
		}
		if status == 1 {
			return nil
		}
		if length == 0 || length > maxVideoAccessUnitBytes || configLength > maxVideoAccessUnitBytes-length {
			return fmt.Errorf("invalid Media Foundation H.264 access unit size %d", length)
		}
		// Inspect NAL units on the C buffer directly so IDR prefixing allocates once.
		rawView := unsafe.Slice((*byte)(data), int(length))
		idr, sps, pps := false, false, false
		for _, nal := range splitAnnexBAccessUnit(rawView) {
			switch raw := stripStartCode(nal); {
			case len(raw) == 0:
			case raw[0]&0x1f == 5:
				idr = true
			case raw[0]&0x1f == 7:
				sps = true
				s.parameters[0] = append(s.parameters[0][:0], nal...)
			case raw[0]&0x1f == 8:
				pps = true
				s.parameters[1] = append(s.parameters[1][:0], nal...)
			}
		}
		var frame []byte
		if idr && (!sps || !pps) && len(s.parameters[0]) != 0 && len(s.parameters[1]) != 0 {
			frame = make([]byte, 0, len(s.parameters[0])+len(s.parameters[1])+len(rawView))
			frame = append(frame, s.parameters[0]...)
			frame = append(frame, s.parameters[1]...)
			frame = append(frame, rawView...)
		} else if idr && (!sps || !pps) && configLength != 0 && configuration != nil {
			cfgView := unsafe.Slice((*byte)(configuration), int(configLength))
			frame = make([]byte, 0, len(cfgView)+len(rawView))
			frame = append(frame, cfgView...)
			frame = append(frame, rawView...)
		} else {
			frame = C.GoBytes(data, C.int(length))
		}
		// Match the first encoded picture to the capture clock. An
		// encoder may return sample times in its own nonzero epoch.
		if !s.haveRawPTS {
			s.rawPTSBase, s.haveRawPTS = int64(pts), true
		}
		unit := VideoAccessUnit{AnnexB: frame, PTS: origin.Add(time.Duration(int64(pts)-s.rawPTSBase) * 100)}
		delivered := false
		for !delivered {
			select {
			case <-s.ctx.Done():
				return nil
			case request := <-s.control:
				request.done <- request.apply(encoder, fps, tick)
			case s.frames <- unit:
				delivered = true
			}
		}
	}
}

func (s *windowsVideo) ReadVideoAccessUnit() (VideoAccessUnit, error) {
	select {
	case frame := <-s.frames:
		return frame, nil
	case <-s.done:
		if s.err != nil {
			return VideoAccessUnit{}, s.err
		}
		return VideoAccessUnit{}, io.EOF
	}
}

func (s *windowsVideo) request(apply func(*C.DTWinVideo, *int, *time.Ticker) error) error {
	request := windowsVideoControl{apply: apply, done: make(chan error, 1)}
	select {
	case s.control <- request:
		return <-request.done
	case <-s.done:
		return io.ErrClosedPipe
	}
}

func (s *windowsVideo) setBitrateKbps(kbps int) error {
	if kbps <= 0 || kbps > (1<<31-1)/1000 {
		return fmt.Errorf("bitrate is outside the Media Foundation range")
	}
	return s.request(func(handle *C.DTWinVideo, _ *int, _ *time.Ticker) error {
		if status := C.dt_win_bitrate(handle, C.int(kbps*1000)); status < 0 {
			return fmt.Errorf("Media Foundation bitrate update failed (HRESULT 0x%08x)", uint32(status))
		}
		return nil
	})
}

func (s *windowsVideo) setFrameRate(fps int) error {
	if fps <= 0 || fps > 240 {
		return fmt.Errorf("frame rate is outside the native capture range")
	}
	return s.request(func(handle *C.DTWinVideo, current *int, tick *time.Ticker) error {
		*current = fps
		tick.Reset(time.Second / time.Duration(fps))
		if status := C.dt_win_gop(handle, C.int(keyframeIntervalFrames(fps))); status < 0 {
			log.Printf("[CAPTURE] warning: Media Foundation GOP update failed for %dfps (HRESULT 0x%08x)", fps, uint32(status))
		}
		return nil
	})
}

func (s *windowsVideo) requestKeyFrame() error {
	return s.request(func(handle *C.DTWinVideo, _ *int, _ *time.Ticker) error {
		if status := C.dt_win_keyframe(handle); status < 0 {
			return fmt.Errorf("Media Foundation key-frame request failed (HRESULT 0x%08x)", uint32(status))
		}
		return nil
	})
}

func (s *windowsVideo) stop() { s.cancel() }
