package airplay

import (
	"context"
	"fmt"
	"log"
	"runtime"
	"strconv"
)

func nativeDesktopSource(platform string, cursor bool, displayIndex int) gstStage {
	switch platform {
	case "darwin":
		return gstStage{"avfvideosrc", "capture-screen=true", "capture-screen-cursor=" + strconv.FormatBool(cursor)}
	case "windows":
		stage := gstStage{"d3d11screencapturesrc", "show-cursor=" + strconv.FormatBool(cursor)}
		if displayIndex > 0 {
			stage = append(stage, "monitor-index="+strconv.Itoa(displayIndex-1))
		}
		return stage
	default:
		return nil
	}
}

func startNativeDesktopCapture(startup, lifetime context.Context, cfg CaptureConfig, encoder encoderResult, timestamped bool) (*ScreenCapture, error) {
	displayIndex := 0
	if cfg.Display != "" {
		displays, err := ListDisplays(startup)
		if err != nil {
			return nil, fmt.Errorf("enumerate displays: %w", err)
		}
		selected, err := ResolveDisplay(displays, cfg.Display)
		if err != nil {
			return nil, err
		}
		displayIndex = selected.Index
		log.Printf("[CAPTURE] selected desktop display #%d %q (%s)", selected.Index, selected.Name, selected.ID)
	}
	ctx, cancel := context.WithCancel(lifetime)
	fps := cfg.FPS
	if fps <= 0 {
		fps = 30
	}
	stages := []gstStage{{"videorate", "drop-only=true", "max-rate=" + strconv.Itoa(fps)}, lowLatencyVideoQueueStage()}
	args := buildGstVideoPipeline(nativeDesktopSource(runtime.GOOS, cfg.ShowCursor, displayIndex), stages, nil, encoder, cfg.MaxWidth, cfg.MaxHeight, timestamped)
	pipeline, err := launchGStreamerPipeline(ctx, args, encoder, nil)
	if err != nil {
		cancel()
		return nil, err
	}
	capture := &ScreenCapture{
		stdout: pipeline.stdout, cancel: cancel, runtime: pipeline.runtime,
		waitCh: make(chan struct{}), format: captureFormat(cfg, encoder),
	}
	capture.enableAutomaticVideoRateControl(cfg)
	if timestamped {
		capture.frames = newRTPVideoAccessUnitReader(pipeline.stdout, encoder.codec)
	}
	go func() {
		capture.waitErr = <-pipeline.waitResult
		close(capture.waitCh)
	}()
	probeCtx, stopProbe := context.WithTimeout(startup, captureStartupProbeTimeout(fps))
	defer stopProbe()
	if err := probeVideoCaptureStartup(probeCtx, capture, encoder.codec, timestamped); err != nil {
		capture.Stop()
		return nil, fmt.Errorf("desktop capture: %w", capture.withPipelineError(err))
	}
	return capture, nil
}
