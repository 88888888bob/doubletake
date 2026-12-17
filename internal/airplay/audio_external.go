package airplay

import (
	"context"
	"fmt"
	"io"
	"log"
	"sync"
	"time"
)

const externalAudioQueueCapacity = 32

// ExternalAudioSource accepts 44.1 kHz 16-bit stereo little-endian PCM blocks
// from an external platform capturer such as Android AudioPlaybackCapture.
type ExternalAudioSource struct {
	blocks chan nativePCMBlock
	done   chan struct{}

	mu        sync.Mutex
	closed    bool
	err       error
	closeOnce sync.Once
	dropped   uint64
}

// NewExternalAudioSource creates a bounded PCM queue for external audio input.
func NewExternalAudioSource() *ExternalAudioSource {
	return &ExternalAudioSource{
		blocks: make(chan nativePCMBlock, externalAudioQueueCapacity),
		done:   make(chan struct{}),
	}
}

// PushPCM enqueues one PCM block (whole 4-byte stereo S16LE frames) and its PTS.
func (s *ExternalAudioSource) PushPCM(samples []byte, pts time.Time, discontinuity bool) error {
	if s == nil {
		return fmt.Errorf("external audio source is nil")
	}
	if len(samples) == 0 || len(samples)%audioBytesPerSampleFrame != 0 {
		return fmt.Errorf("invalid external PCM block size %d", len(samples))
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
	s.mu.Unlock()

	block := nativePCMBlock{
		samples:       append([]byte(nil), samples...),
		pts:           pts,
		discontinuity: discontinuity,
	}

	select {
	case <-s.done:
		return io.ErrClosedPipe
	case s.blocks <- block:
		return nil
	default:
	}

	select {
	case <-s.blocks:
		s.mu.Lock()
		s.dropped++
		dropped := s.dropped
		s.mu.Unlock()
		if dropped == 1 || dropped%50 == 0 {
			log.Printf("[ANDROID-AUDIO] dropped queued PCM block due to backpressure (total=%d)", dropped)
		}
	default:
	}

	select {
	case <-s.done:
		return io.ErrClosedPipe
	case s.blocks <- block:
		return nil
	default:
		return nil
	}
}

// Close closes the external PCM source.
func (s *ExternalAudioSource) Close(err error) {
	if s == nil {
		return
	}
	s.closeOnce.Do(func() {
		s.mu.Lock()
		s.closed = true
		s.err = err
		s.mu.Unlock()
		close(s.done)
		log.Printf("[ANDROID-AUDIO] external audio source closed (err=%v)", err)
	})
}

func (s *ExternalAudioSource) readBlock() (nativePCMBlock, error) {
	select {
	case block := <-s.blocks:
		return block, nil
	case <-s.done:
		select {
		case block := <-s.blocks:
			return block, nil
		default:
		}
		s.mu.Lock()
		err := s.err
		s.mu.Unlock()
		if err != nil {
			return nativePCMBlock{}, err
		}
		return nativePCMBlock{}, io.EOF
	}
}

// StartExternalAudio creates an AudioCapture backed by an ExternalAudioSource.
func StartExternalAudio(ctx context.Context, codec AudioCodec, src *ExternalAudioSource) (*AudioCapture, error) {
	if src == nil {
		return nil, fmt.Errorf("external audio source is nil")
	}
	if codec != AudioCodecALAC && codec != AudioCodecAACELD {
		return nil, fmt.Errorf("unsupported audio codec %d", codec)
	}
	if ctx == nil {
		ctx = context.Background()
	}
	captureCtx, cancel := context.WithCancel(ctx)
	capture := &AudioCapture{
		codec:     codec,
		cancel:    cancel,
		waitCh:    make(chan struct{}),
		pcmFrames: &nativePCMFrames{read: src.readBlock},
	}
	if codec == AudioCodecAACELD {
		eld, err := newELDEncoder()
		if err != nil {
			cancel()
			return nil, err
		}
		capture.eld = eld
	} else {
		capture.alac = &alacEncoder{}
	}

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

	log.Printf("[ANDROID-AUDIO] external audio capture started (codec=%d)", codec)
	return capture, nil
}
