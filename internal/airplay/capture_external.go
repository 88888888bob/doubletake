package airplay

import (
	"context"
	"fmt"
	"io"
	"log"
	"sync"
	"time"
)

const externalVideoQueueCapacity = 8

// ExternalVideoCallbacks bridges AirPlay encoder runtime controls back to an
// external platform encoder such as Android MediaCodec.
type ExternalVideoCallbacks struct {
	OnBitrateKbps func(kbps int) error
	OnFrameRate   func(fps int) error
	OnKeyFrame    func() error
	OnStop        func()
}

// ExternalVideoSource accepts pre-encoded Annex-B video access units from an
// external encoder and exposes them as a timestamped ScreenCapture source.
type ExternalVideoSource struct {
	codec  VideoCodec
	cb     ExternalVideoCallbacks
	frames chan VideoAccessUnit
	done   chan struct{}

	mu         sync.Mutex
	closed     bool
	err        error
	closeOnce  sync.Once
	parameters [3][]byte // VPS (HEVC), SPS, PPS with Annex-B start codes
	dropped    uint64
}

// NewExternalVideoSource creates an external video source for the given codec.
func NewExternalVideoSource(codec VideoCodec, cb ExternalVideoCallbacks) *ExternalVideoSource {
	return &ExternalVideoSource{
		codec:  normalizeVideoCodec(codec),
		cb:     cb,
		frames: make(chan VideoAccessUnit, externalVideoQueueCapacity),
		done:   make(chan struct{}),
	}
}

// PushAccessUnit queues one complete Annex-B access unit with its capture PTS.
func (s *ExternalVideoSource) PushAccessUnit(annexB []byte, pts time.Time) error {
	if s == nil {
		return fmt.Errorf("external video source is nil")
	}
	if len(annexB) == 0 || len(annexB) > maxVideoAccessUnitBytes {
		return fmt.Errorf("invalid external video access unit size %d", len(annexB))
	}
	if pts.IsZero() {
		pts = time.Now()
	}

	s.mu.Lock()
	if s.closed {
		err := s.err
		s.mu.Unlock()
		if err != nil {
			return err
		}
		return io.ErrClosedPipe
	}
	frame := s.prepareAccessUnitLocked(annexB)
	s.mu.Unlock()

	unit := VideoAccessUnit{AnnexB: frame, PTS: pts}

	select {
	case <-s.done:
		return io.ErrClosedPipe
	case s.frames <- unit:
		return nil
	default:
	}

	// Keep latency bounded by dropping the oldest queued picture rather than
	// stalling the external hardware encoder callback thread.
	select {
	case <-s.frames:
		s.mu.Lock()
		s.dropped++
		dropped := s.dropped
		s.mu.Unlock()
		if dropped == 1 || dropped%30 == 0 {
			log.Printf("[ANDROID-VIDEO] dropped queued frame due to backpressure (total=%d)", dropped)
		}
	default:
	}

	select {
	case <-s.done:
		return io.ErrClosedPipe
	case s.frames <- unit:
		return nil
	default:
		return nil
	}
}

func (s *ExternalVideoSource) prepareAccessUnitLocked(annexB []byte) []byte {
	frame := append([]byte(nil), annexB...)
	hasRandom := false
	hasVPS, hasSPS, hasPPS := false, false, false

	for _, nal := range splitAnnexBAccessUnit(frame) {
		raw := stripStartCode(nal)
		if len(raw) == 0 {
			continue
		}
		if s.codec == VideoCodecHEVC {
			switch hevcNALType(raw) {
			case 32:
				hasVPS = true
				s.parameters[0] = append(s.parameters[0][:0], nal...)
			case 33:
				hasSPS = true
				s.parameters[1] = append(s.parameters[1][:0], nal...)
			case 34:
				hasPPS = true
				s.parameters[2] = append(s.parameters[2][:0], nal...)
			case 16, 17, 18, 19, 20, 21:
				hasRandom = true
			}
		} else {
			switch raw[0] & 0x1f {
			case 7:
				hasSPS = true
				s.parameters[1] = append(s.parameters[1][:0], nal...)
			case 8:
				hasPPS = true
				s.parameters[2] = append(s.parameters[2][:0], nal...)
			case 5:
				hasRandom = true
			}
		}
	}

	if !hasRandom {
		return frame
	}

	var prefix []byte
	if s.codec == VideoCodecHEVC {
		if (!hasVPS || !hasSPS || !hasPPS) && len(s.parameters[0]) > 0 && len(s.parameters[1]) > 0 && len(s.parameters[2]) > 0 {
			prefix = make([]byte, 0, len(s.parameters[0])+len(s.parameters[1])+len(s.parameters[2]))
			if !hasVPS {
				prefix = append(prefix, s.parameters[0]...)
			}
			if !hasSPS {
				prefix = append(prefix, s.parameters[1]...)
			}
			if !hasPPS {
				prefix = append(prefix, s.parameters[2]...)
			}
		}
	} else {
		if (!hasSPS || !hasPPS) && len(s.parameters[1]) > 0 && len(s.parameters[2]) > 0 {
			prefix = make([]byte, 0, len(s.parameters[1])+len(s.parameters[2]))
			if !hasSPS {
				prefix = append(prefix, s.parameters[1]...)
			}
			if !hasPPS {
				prefix = append(prefix, s.parameters[2]...)
			}
		}
	}
	if len(prefix) == 0 {
		return frame
	}
	combined := make([]byte, 0, len(prefix)+len(frame))
	combined = append(combined, prefix...)
	combined = append(combined, frame...)
	return combined
}

// Close terminates the external video source and notifies the producer callback.
func (s *ExternalVideoSource) Close(err error) {
	if s == nil {
		return
	}
	s.closeOnce.Do(func() {
		s.mu.Lock()
		s.closed = true
		s.err = err
		s.mu.Unlock()
		close(s.done)
		if s.cb.OnStop != nil {
			s.cb.OnStop()
		}
		log.Printf("[ANDROID-VIDEO] external video source closed (err=%v)", err)
	})
}

func (s *ExternalVideoSource) ReadVideoAccessUnit() (VideoAccessUnit, error) {
	select {
	case frame := <-s.frames:
		return frame, nil
	case <-s.done:
		select {
		case frame := <-s.frames:
			return frame, nil
		default:
		}
		s.mu.Lock()
		err := s.err
		s.mu.Unlock()
		if err != nil {
			return VideoAccessUnit{}, err
		}
		return VideoAccessUnit{}, io.EOF
	}
}

func (s *ExternalVideoSource) setBitrateKbps(kbps int) error {
	if s.cb.OnBitrateKbps == nil {
		return nil
	}
	return s.cb.OnBitrateKbps(kbps)
}

func (s *ExternalVideoSource) setFrameRate(fps int) error {
	if s.cb.OnFrameRate == nil {
		return nil
	}
	return s.cb.OnFrameRate(fps)
}

func (s *ExternalVideoSource) requestKeyFrame() error {
	if s.cb.OnKeyFrame == nil {
		return nil
	}
	return s.cb.OnKeyFrame()
}

func (s *ExternalVideoSource) stop() {
	s.Close(nil)
}

// NewExternalScreenCapture adapts an ExternalVideoSource into a ScreenCapture
// ready for BroadcastCapture and MirrorSession.StreamFrames.
func NewExternalScreenCapture(ctx context.Context, cfg CaptureConfig, src *ExternalVideoSource) (*ScreenCapture, error) {
	if src == nil {
		return nil, fmt.Errorf("external video source is nil")
	}
	if ctx == nil {
		ctx = context.Background()
	}
	captureCtx, cancel := context.WithCancel(ctx)
	cfg.VideoCodec = normalizeVideoCodec(cfg.VideoCodec)
	bitrate := captureBitrateKbps(cfg)
	enc := encoderResult{
		name:        "External Hardware Encoder",
		hardware:    true,
		bitrateKbps: bitrate,
		codec:       cfg.VideoCodec,
	}
	capture := &ScreenCapture{
		frames:  src,
		runtime: src,
		cancel:  cancel,
		waitCh:  make(chan struct{}),
		format:  captureFormat(cfg, enc),
	}
	capture.enableAutomaticVideoRateControl(cfg)

	go func() {
		select {
		case <-captureCtx.Done():
			src.Close(nil)
		case <-src.done:
		}
		<-src.done
		src.mu.Lock()
		capture.waitErr = src.err
		src.mu.Unlock()
		cancel()
		close(capture.waitCh)
	}()

	log.Printf("[ANDROID-VIDEO] external screen capture initialized (%dx%d@%dfps codec=%s bitrate=%dkbps)",
		capture.format.Width, capture.format.Height, capture.format.FPS, capture.format.Codec, capture.format.BitrateKbps)
	return capture, nil
}
