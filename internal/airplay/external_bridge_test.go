package airplay

import (
	"bytes"
	"context"
	"encoding/binary"
	"errors"
	"io"
	"sync/atomic"
	"testing"
	"time"
)

func TestExternalVideoSourceParameterSetInjection(t *testing.T) {
	src := NewExternalVideoSource(VideoCodecH264, ExternalVideoCallbacks{})
	defer src.Close(nil)

	sps := []byte{0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0x00, 0x1e}
	pps := []byte{0x00, 0x00, 0x00, 0x01, 0x68, 0xce, 0x3c, 0x80}
	idr := []byte{0x00, 0x00, 0x00, 0x01, 0x65, 0x88, 0x84, 0x21}

	first := append(append(append([]byte(nil), sps...), pps...), idr...)
	t0 := time.Now()
	if err := src.PushAccessUnit(first, t0); err != nil {
		t.Fatalf("push first keyframe: %v", err)
	}
	// Second IDR omits SPS/PPS, mimicking MediaCodec subsequent keyframes.
	if err := src.PushAccessUnit(idr, t0.Add(33*time.Millisecond)); err != nil {
		t.Fatalf("push second keyframe: %v", err)
	}

	got1, err := src.ReadVideoAccessUnit()
	if err != nil {
		t.Fatalf("read first unit: %v", err)
	}
	if !bytes.Equal(got1.AnnexB, first) {
		t.Fatalf("first access unit modified unexpectedly")
	}

	got2, err := src.ReadVideoAccessUnit()
	if err != nil {
		t.Fatalf("read second unit: %v", err)
	}
	want2 := append(append(append([]byte(nil), sps...), pps...), idr...)
	if !bytes.Equal(got2.AnnexB, want2) {
		t.Fatalf("second keyframe did not prepend cached SPS/PPS: got %x, want %x", got2.AnnexB, want2)
	}
}

func TestExternalVideoRuntimeCallbacks(t *testing.T) {
	var bitrateGot int32
	var fpsGot int32
	var keyframeCount int32
	var stopped int32

	src := NewExternalVideoSource(VideoCodecH264, ExternalVideoCallbacks{
		OnBitrateKbps: func(kbps int) error {
			atomic.StoreInt32(&bitrateGot, int32(kbps))
			return nil
		},
		OnFrameRate: func(fps int) error {
			atomic.StoreInt32(&fpsGot, int32(fps))
			return nil
		},
		OnKeyFrame: func() error {
			atomic.AddInt32(&keyframeCount, 1)
			return nil
		},
		OnStop: func() {
			atomic.StoreInt32(&stopped, 1)
		},
	})

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	capture, err := NewExternalScreenCapture(ctx, CaptureConfig{
		FPS:        30,
		Bitrate:    3000,
		MaxWidth:   1280,
		MaxHeight:  720,
		VideoCodec: VideoCodecH264,
	}, src)
	if err != nil {
		t.Fatalf("new external screen capture: %v", err)
	}

	if err := capture.SetBitrateKbps(5000); err != nil {
		t.Fatalf("set bitrate: %v", err)
	}
	if err := capture.SetFrameRate(60); err != nil {
		t.Fatalf("set frame rate: %v", err)
	}
	if err := capture.RequestKeyFrame(); err != nil {
		t.Fatalf("request keyframe: %v", err)
	}
	capture.Stop()

	if atomic.LoadInt32(&bitrateGot) != 5000 {
		t.Fatalf("bitrate callback = %d, want 5000", bitrateGot)
	}
	if atomic.LoadInt32(&fpsGot) != 60 {
		t.Fatalf("fps callback = %d, want 60", fpsGot)
	}
	if atomic.LoadInt32(&keyframeCount) != 1 {
		t.Fatalf("keyframe callback count = %d, want 1", keyframeCount)
	}
	if atomic.LoadInt32(&stopped) != 1 {
		t.Fatalf("stop callback = %d, want 1", stopped)
	}
	if _, err := src.ReadVideoAccessUnit(); !errors.Is(err, io.EOF) {
		t.Fatalf("read after stop = %v, want EOF", err)
	}
}

func TestExternalAudioSourceFraming(t *testing.T) {
	src := NewExternalAudioSource()
	defer src.Close(nil)

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	capture, err := StartExternalAudio(ctx, AudioCodecALAC, src)
	if err != nil {
		t.Fatalf("start external audio: %v", err)
	}
	defer capture.Stop()

	// 352 stereo S16LE samples = 1408 bytes, pushed in two uneven chunks.
	pcm := make([]byte, alacScreenFrameSamples*audioBytesPerSampleFrame)
	for i := 0; i < len(pcm); i += 2 {
		binary.LittleEndian.PutUint16(pcm[i:], uint16(i))
	}
	t0 := time.Now()
	if err := src.PushPCM(pcm[:512], t0, false); err != nil {
		t.Fatalf("push first pcm chunk: %v", err)
	}
	if err := src.PushPCM(pcm[512:], t0.Add(audioSamplesDuration(128)), false); err != nil {
		t.Fatalf("push second pcm chunk: %v", err)
	}

	buf := make([]byte, 4096)
	n, err := capture.ReadFrame(buf)
	if err != nil {
		t.Fatalf("read encoded ALAC frame: %v", err)
	}
	if n == 0 {
		t.Fatal("encoded ALAC frame payload is empty")
	}
}

func TestExternalBridgeEndToEndWithReceiver(t *testing.T) {
	server, client, ctx := newReceiverServerTestPair(t, ReceiverConfig{
		Profile: ReceiverProfileRoku,
		Auth:    ReceiverAuthNone,
	})

	if err := client.Pair(ctx, ""); err != nil {
		t.Fatalf("pair: %v", err)
	}
	if client.info.SupportsFairPlaySAP() {
		if err := client.FairPlaySetup(ctx); err != nil {
			t.Fatalf("FairPlay setup: %v", err)
		}
	}

	videoSrc := NewExternalVideoSource(VideoCodecH264, ExternalVideoCallbacks{})
	var capture *ScreenCapture
	var broadcast *BroadcastCapture
	var broadcastErrCh chan error

	streamCfg := StreamConfig{
		FPS:        30,
		Bitrate:    2500,
		VideoCodec: VideoCodecH264,
	}
	session, err := client.SetupMirrorWithCalibratedVideoPreparation(ctx, streamCfg, func(width, height int, codec VideoCodec) (VideoPreparationResult, error) {
		var err error
		capture, err = NewExternalScreenCapture(ctx, CaptureConfig{
			FPS:        30,
			Bitrate:    2500,
			MaxWidth:   width,
			MaxHeight:  height,
			VideoCodec: codec,
		}, videoSrc)
		if err != nil {
			return VideoPreparationResult{}, err
		}
		broadcast = NewBroadcastCaptureWithFrameRate(capture, 30)
		broadcastErrCh = make(chan error, 1)
		go func() {
			broadcastErrCh <- broadcast.Run()
		}()
		return VideoPreparationResult{}, nil
	})
	if err != nil {
		t.Fatalf("setup mirror: %v", err)
	}
	defer func() {
		if capture != nil {
			capture.Stop()
		}
		if broadcastErrCh != nil {
			<-broadcastErrCh
		}
		_ = session.Close()
	}()

	sink, err := broadcast.AddBackpressuredSink()
	if err != nil {
		t.Fatalf("add video sink: %v", err)
	}
	defer sink.Close()

	streamCtx, cancelStream := context.WithCancel(ctx)
	defer cancelStream()
	videoDone := make(chan error, 1)
	go func() {
		videoDone <- session.StreamFrames(streamCtx, sink.AsCapture(), 0)
	}()

	var audioDone chan error
	if session.HasAudio() {
		audioSrc := NewExternalAudioSource()
		audioCap, err := StartExternalAudio(streamCtx, session.AudioCodec(), audioSrc)
		if err != nil {
			t.Fatalf("start external audio: %v", err)
		}
		defer audioCap.Stop()
		audioDone = make(chan error, 1)
		go func() {
			audioDone <- session.StreamAudio(streamCtx, audioCap, session.AudioStream())
		}()
		pcm := make([]byte, alacScreenFrameSamples*audioBytesPerSampleFrame)
		for i := 0; i < 4; i++ {
			_ = audioSrc.PushPCM(pcm, time.Now().Add(time.Duration(i)*8*time.Millisecond), false)
		}
	}

	// Valid minimal baseline SPS + PPS + IDR + non-IDR Annex-B frames.
	sps := []byte{0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0xc0, 0x1e, 0xd9, 0x00, 0xa0, 0x47, 0xfe, 0xc8}
	pps := []byte{0x00, 0x00, 0x00, 0x01, 0x68, 0xce, 0x3c, 0x80}
	idr := []byte{0x00, 0x00, 0x00, 0x01, 0x65, 0x88, 0x84, 0x21, 0xa0}
	pFrame := []byte{0x00, 0x00, 0x00, 0x01, 0x41, 0x9a, 0x24, 0x6c}

	keyUnit := append(append(append([]byte(nil), sps...), pps...), idr...)
	now := time.Now()
	if err := videoSrc.PushAccessUnit(keyUnit, now); err != nil {
		t.Fatalf("push keyframe: %v", err)
	}
	if err := videoSrc.PushAccessUnit(pFrame, now.Add(33*time.Millisecond)); err != nil {
		t.Fatalf("push p-frame: %v", err)
	}

	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		stats := server.Stats()
		if stats.VideoPackets > 0 && (!session.HasAudio() || stats.AudioPackets > 0) {
			break
		}
		time.Sleep(10 * time.Millisecond)
	}
	stats := server.Stats()
	if stats.VideoPackets == 0 {
		t.Fatalf("receiver got 0 video packets (stats=%+v)", stats)
	}
	if session.HasAudio() && stats.AudioPackets == 0 {
		t.Fatalf("receiver got 0 audio packets (stats=%+v)", stats)
	}

	cancelStream()
	videoSrc.Close(nil)
	<-videoDone
	if audioDone != nil {
		<-audioDone
	}
}
