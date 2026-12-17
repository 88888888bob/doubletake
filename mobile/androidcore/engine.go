package androidcore

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"

	"doubletake/internal/airplay"
)

// EngineListener receives asynchronous lifecycle, authentication, encoder
// control, telemetry, and log events from the Go AirPlay core.
// Parameter and return types follow gomobile bind constraints.
type EngineListener interface {
	OnStateChanged(state string, detail string)
	OnCredentialRequired(kind string)
	OnVideoConfigured(width int, height int, fps int, bitrateKbps int, codec string)
	OnEncoderControl(bitrateKbps int, requestKeyFrame bool)
	OnStats(statsJSON string)
	OnLog(line string)
}

type connectRequest struct {
	Host        string            `json:"host"`
	Port        int               `json:"port"`
	DeviceID    string            `json:"device_id,omitempty"`
	Name        string            `json:"name,omitempty"`
	Model       string            `json:"model,omitempty"`
	Width       int               `json:"width,omitempty"`
	Height      int               `json:"height,omitempty"`
	FPS         int               `json:"fps,omitempty"`
	BitrateKbps int               `json:"bitrate_kbps,omitempty"`
	Codec       string            `json:"codec,omitempty"`
	EnableAudio bool              `json:"enable_audio"`
	VolumeDB    *float64          `json:"volume_db,omitempty"`
	ForcePair   bool              `json:"force_pair,omitempty"`
	Debug       bool              `json:"debug,omitempty"`
	RawTXT      map[string]string `json:"raw_txt,omitempty"`
}

type discoveredDeviceDTO struct {
	Name            string            `json:"name"`
	HostName        string            `json:"host_name,omitempty"`
	Model           string            `json:"model,omitempty"`
	IP              string            `json:"ip"`
	Port            int               `json:"port"`
	DeviceID        string            `json:"device_id,omitempty"`
	ProtocolVersion string            `json:"protocol_version,omitempty"`
	SupportsScreen  bool              `json:"supports_screen"`
	RawTXT          map[string]string `json:"raw_txt,omitempty"`
}

type streamStatsDTO struct {
	Width                  int    `json:"width"`
	Height                 int    `json:"height"`
	FPS                    int    `json:"fps"`
	BitrateKbps            int    `json:"bitrate_kbps"`
	Codec                  string `json:"codec"`
	Adaptive               bool   `json:"adaptive"`
	EstimatedBandwidthKbps int    `json:"estimated_bandwidth_kbps"`
}

type listenerLogWriter struct {
	mu       sync.Mutex
	buf      bytes.Buffer
	listener EngineListener
}

func (w *listenerLogWriter) Write(p []byte) (int, error) {
	_, _ = os.Stderr.Write(p)
	if w.listener == nil {
		return len(p), nil
	}
	w.mu.Lock()
	_, _ = w.buf.Write(p)
	var lines []string
	for {
		data := w.buf.Bytes()
		idx := bytes.IndexByte(data, '\n')
		if idx < 0 {
			break
		}
		line := strings.TrimRight(string(data[:idx]), "\r")
		w.buf.Next(idx + 1)
		if line != "" {
			lines = append(lines, line)
		}
	}
	w.mu.Unlock()
	for _, line := range lines {
		w.listener.OnLog(line)
	}
	return len(p), nil
}

type ptsMapper struct {
	mu        sync.Mutex
	ready     bool
	baseNanos int64
	baseWall  time.Time
}

func (m *ptsMapper) toTime(ns int64) time.Time {
	now := time.Now()
	if ns <= 0 {
		return now
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	if !m.ready {
		m.ready = true
		m.baseNanos = ns
		m.baseWall = now
		return now
	}
	delta := time.Duration(ns - m.baseNanos)
	if delta < -time.Hour || delta > 24*time.Hour {
		m.baseNanos = ns
		m.baseWall = now
		return now
	}
	return m.baseWall.Add(delta)
}

type activeMirrorSession struct {
	cancel   context.CancelFunc
	done     chan struct{}
	credCh   chan string
	videoSrc *airplay.ExternalVideoSource
	audioSrc *airplay.ExternalAudioSource
	session  *airplay.MirrorSession
	client   *airplay.AirPlayClient
	capture  *airplay.ScreenCapture
	videoPTS ptsMapper
	audioPTS ptsMapper
	mu       sync.Mutex
}

// Engine coordinates AirPlay discovery, pairing, session setup, and external
// audio/video streaming for Android.
type Engine struct {
	configDir string
	credFile  string
	credStore *airplay.CredentialStore
	listener  EngineListener

	mu     sync.Mutex
	active *activeMirrorSession
}

// NewEngine initializes the AirPlay engine and loads the persistent credential store.
func NewEngine(configDir string, listener EngineListener) (*Engine, error) {
	if strings.TrimSpace(configDir) == "" {
		return nil, fmt.Errorf("configDir must not be empty")
	}
	if err := os.MkdirAll(configDir, 0o700); err != nil {
		return nil, fmt.Errorf("create config dir %s: %w", configDir, err)
	}
	credFile := filepath.Join(configDir, "credentials.json")
	credStore, err := airplay.NewCredentialStore(credFile)
	if err != nil {
		return nil, fmt.Errorf("open credential store %s: %w", credFile, err)
	}

	log.SetFlags(log.Ltime | log.Lmicroseconds)
	if listener != nil {
		log.SetOutput(&listenerLogWriter{listener: listener})
	}
	log.Printf("[ANDROID-CORE] engine initialized (configDir=%s, savedCreds=%d)", configDir, credStore.Len())

	return &Engine{
		configDir: configDir,
		credFile:  credFile,
		credStore: credStore,
		listener:  listener,
	}, nil
}

// DiscoverDevices runs an mDNS scan from Go and returns JSON-encoded receivers.
func (e *Engine) DiscoverDevices(timeoutMs int) (string, error) {
	if timeoutMs <= 0 {
		timeoutMs = 3000
	}
	ctx, cancel := context.WithTimeout(context.Background(), time.Duration(timeoutMs)*time.Millisecond)
	defer cancel()

	devices, err := airplay.DiscoverAirPlayDevices(ctx)
	if err != nil {
		log.Printf("[ANDROID-CORE] Go mDNS discovery error: %v", err)
		return "", err
	}

	out := make([]discoveredDeviceDTO, 0, len(devices))
	for _, dev := range devices {
		out = append(out, discoveredDeviceDTO{
			Name:            dev.Name,
			HostName:        dev.HostName,
			Model:           dev.Model,
			IP:              dev.IP,
			Port:            dev.Port,
			DeviceID:        dev.DeviceID,
			ProtocolVersion: dev.ProtocolVersion,
			SupportsScreen:  dev.SupportsScreen(),
			RawTXT:          dev.RawTXT,
		})
	}
	raw, err := json.Marshal(out)
	if err != nil {
		return "", fmt.Errorf("marshal discovered devices: %w", err)
	}
	log.Printf("[ANDROID-CORE] Go mDNS discovery found %d device(s)", len(out))
	return string(raw), nil
}

// StartMirror parses configJSON and starts an asynchronous AirPlay mirroring session.
func (e *Engine) StartMirror(configJSON string) error {
	var req connectRequest
	if err := json.Unmarshal([]byte(configJSON), &req); err != nil {
		return fmt.Errorf("invalid connect config JSON: %w", err)
	}
	req.Host = strings.TrimSpace(req.Host)
	if req.Host == "" {
		return fmt.Errorf("receiver host is required")
	}
	if req.Port <= 0 {
		req.Port = 7000
	}
	if req.FPS <= 0 {
		req.FPS = 30
	}
	if (req.Width == 0) != (req.Height == 0) {
		req.Width, req.Height = 0, 0
	}
	if req.Codec == "" {
		req.Codec = string(airplay.VideoCodecH264)
	}
	if err := airplay.ValidateVideoCodec(req.Codec); err != nil {
		return err
	}

	// Stop any previous session cleanly before starting a new one.
	if err := e.Stop(); err != nil {
		log.Printf("[ANDROID-CORE] warning stopping previous session: %v", err)
	}

	airplay.SetDebugMode(req.Debug)
	ctx, cancel := context.WithCancel(context.Background())
	sess := &activeMirrorSession{
		cancel: cancel,
		done:   make(chan struct{}),
		credCh: make(chan string, 1),
	}

	e.mu.Lock()
	e.active = sess
	e.mu.Unlock()

	log.Printf("[ANDROID-CORE] starting mirror to %s:%d (name=%q, deviceID=%q, target=%dx%d@%dfps, codec=%s, audio=%t)",
		req.Host, req.Port, req.Name, req.DeviceID, req.Width, req.Height, req.FPS, req.Codec, req.EnableAudio)
	e.emitState("connecting", fmt.Sprintf("Connecting to %s:%d", req.Host, req.Port))

	go e.runSession(ctx, sess, req)
	return nil
}

// SubmitCredential delivers a user-entered PIN or password to an active pairing prompt.
func (e *Engine) SubmitCredential(secret string) error {
	e.mu.Lock()
	sess := e.active
	e.mu.Unlock()
	if sess == nil {
		return fmt.Errorf("no active mirroring session")
	}
	select {
	case sess.credCh <- secret:
		log.Printf("[ANDROID-CORE] credential submitted (len=%d)", len(secret))
		return nil
	default:
		// Replace stale unread credential if any.
		select {
		case <-sess.credCh:
		default:
		}
		select {
		case sess.credCh <- secret:
			return nil
		case <-sess.done:
			return fmt.Errorf("session already closed")
		}
	}
}

// PushVideoFrame feeds one complete Annex-B access unit from MediaCodec.
func (e *Engine) PushVideoFrame(annexB []byte, ptsNanos int64) error {
	e.mu.Lock()
	sess := e.active
	e.mu.Unlock()
	if sess == nil {
		return fmt.Errorf("no active mirroring session")
	}
	sess.mu.Lock()
	src := sess.videoSrc
	sess.mu.Unlock()
	if src == nil {
		return fmt.Errorf("video source is not ready")
	}
	return src.PushAccessUnit(annexB, sess.videoPTS.toTime(ptsNanos))
}

// PushAudioPCM feeds one 44.1kHz stereo S16LE PCM block from AudioRecord.
func (e *Engine) PushAudioPCM(pcm []byte, ptsNanos int64, discontinuity bool) error {
	e.mu.Lock()
	sess := e.active
	e.mu.Unlock()
	if sess == nil {
		return fmt.Errorf("no active mirroring session")
	}
	sess.mu.Lock()
	src := sess.audioSrc
	sess.mu.Unlock()
	if src == nil {
		return fmt.Errorf("audio source is not active")
	}
	return src.PushPCM(pcm, sess.audioPTS.toTime(ptsNanos), discontinuity)
}

// SetVolumeDB updates the receiver playback volume in decibels (-30..0 or -144 mute).
func (e *Engine) SetVolumeDB(db float64) error {
	e.mu.Lock()
	sess := e.active
	e.mu.Unlock()
	if sess == nil {
		return fmt.Errorf("no active mirroring session")
	}
	sess.mu.Lock()
	mirror := sess.session
	sess.mu.Unlock()
	if mirror == nil {
		return fmt.Errorf("mirror session is not connected yet")
	}
	if err := mirror.SetReceiverVolume(db); err != nil {
		log.Printf("[ANDROID-CORE] SetReceiverVolume(%.1f) failed: %v", db, err)
		return err
	}
	log.Printf("[ANDROID-CORE] receiver volume updated to %.1f dB", db)
	return nil
}

// Stop terminates the active mirroring session and waits briefly for cleanup.
func (e *Engine) Stop() error {
	e.mu.Lock()
	sess := e.active
	e.mu.Unlock()
	if sess == nil {
		return nil
	}

	log.Printf("[ANDROID-CORE] stopping mirror session")
	sess.cancel()
	sess.mu.Lock()
	if sess.videoSrc != nil {
		sess.videoSrc.Close(nil)
	}
	if sess.audioSrc != nil {
		sess.audioSrc.Close(nil)
	}
	if sess.capture != nil {
		sess.capture.Stop()
	}
	if sess.session != nil {
		_ = sess.session.Close()
	}
	if sess.client != nil {
		_ = sess.client.Close()
	}
	sess.mu.Unlock()

	select {
	case <-sess.done:
	case <-time.After(3 * time.Second):
		log.Printf("[ANDROID-CORE] warning: timed out waiting for session teardown")
	}

	e.mu.Lock()
	if e.active == sess {
		e.active = nil
	}
	e.mu.Unlock()
	return nil
}

func (e *Engine) emitState(state, detail string) {
	if e.listener != nil {
		e.listener.OnStateChanged(state, detail)
	}
}

func (e *Engine) runSession(ctx context.Context, sess *activeMirrorSession, req connectRequest) {
	defer close(sess.done)

	finalState := "idle"
	finalDetail := "Disconnected"
	defer func() {
		sess.mu.Lock()
		if sess.videoSrc != nil {
			sess.videoSrc.Close(nil)
		}
		if sess.audioSrc != nil {
			sess.audioSrc.Close(nil)
		}
		if sess.capture != nil {
			sess.capture.Stop()
		}
		if sess.session != nil {
			_ = sess.session.Close()
		}
		if sess.client != nil {
			_ = sess.client.Close()
		}
		sess.mu.Unlock()

		e.mu.Lock()
		if e.active == sess {
			e.active = nil
		}
		e.mu.Unlock()
		e.emitState(finalState, finalDetail)
	}()

	fail := func(err error) {
		if ctx.Err() != nil {
			finalState = "idle"
			finalDetail = "Stopped"
			return
		}
		log.Printf("[ANDROID-CORE] session error: %v", err)
		finalState = "error"
		finalDetail = err.Error()
	}

	newClient := func() *airplay.AirPlayClient {
		if len(req.RawTXT) > 0 || req.DeviceID != "" || req.Name != "" {
			adv := airplay.AirPlayDevice{
				Name:     req.Name,
				Model:    req.Model,
				IP:       req.Host,
				Port:     req.Port,
				DeviceID: req.DeviceID,
				RawTXT:   req.RawTXT,
			}
			return airplay.NewAirPlayClientForDevice(adv)
		}
		return airplay.NewAirPlayClient(req.Host, req.Port)
	}

	client := newClient()
	if err := client.Connect(ctx); err != nil {
		fail(fmt.Errorf("connect to %s:%d: %w", req.Host, req.Port, err))
		return
	}
	sess.mu.Lock()
	sess.client = client
	sess.mu.Unlock()

	info, err := client.GetInfo()
	if err != nil {
		fail(fmt.Errorf("get receiver info: %w", err))
		return
	}
	log.Printf("[ANDROID-CORE] connected receiver=%q model=%q deviceID=%q features=0x%x",
		info.Name, info.Model, info.DeviceID, info.Features)

	reconnect := func() error {
		_ = client.Close()
		next := newClient()
		if err := next.Connect(ctx); err != nil {
			return fmt.Errorf("reconnect to %s:%d: %w", req.Host, req.Port, err)
		}
		sess.mu.Lock()
		sess.client = next
		sess.mu.Unlock()
		client = next
		if _, err := client.GetInfo(); err != nil {
			return fmt.Errorf("refresh receiver info: %w", err)
		}
		return nil
	}

	promptCredential := func(kind string, triggerPIN bool) (string, error) {
		if triggerPIN {
			if pinErr := client.StartPINDisplay(); pinErr != nil {
				log.Printf("[ANDROID-CORE] warning: StartPINDisplay failed: %v", pinErr)
			}
		}
		// Drain any old unread secret before prompting.
		select {
		case <-sess.credCh:
		default:
		}
		e.emitState("pin_required", kind)
		if e.listener != nil {
			e.listener.OnCredentialRequired(kind)
		}
		select {
		case secret := <-sess.credCh:
			if strings.TrimSpace(secret) == "" {
				return "", fmt.Errorf("credential cannot be empty")
			}
			return secret, nil
		case <-ctx.Done():
			return "", ctx.Err()
		}
	}

	var credential string
	if info.RequiresPassword() {
		secret, err := promptCredential("password", false)
		if err != nil {
			fail(err)
			return
		}
		credential = secret
		client.SetPassword(credential)
	}

	if err := e.authenticateClient(ctx, client, info, req, &credential, reconnect, promptCredential); err != nil {
		fail(err)
		return
	}

	if client.FpEkey == nil {
		if err := client.FairPlaySetup(ctx); err != nil {
			if !errors.Is(err, airplay.ErrFairPlayUnsupported) {
				fail(fmt.Errorf("FairPlay setup: %w", err))
				return
			}
			log.Printf("[ANDROID-CORE] FairPlay SAP unsupported (%v); using pair-verify DataStream keys", err)
		}
	}

	var capture *airplay.ScreenCapture
	var broadcast *airplay.BroadcastCapture
	var broadcastDone chan error
	var startedCodec airplay.VideoCodec

	streamCfg := airplay.StreamConfig{
		FPS:          req.FPS,
		TargetWidth:  req.Width,
		TargetHeight: req.Height,
		Bitrate:      req.BitrateKbps,
		VideoCodec:   airplay.VideoCodec(req.Codec),
		NoAudio:      !req.EnableAudio,
		// Android MediaCodec supports hardware HEVC when requested explicitly or auto.
		AutomaticHEVCAvailable: strings.EqualFold(req.Codec, string(airplay.VideoCodecHEVC)) ||
			strings.EqualFold(req.Codec, string(airplay.VideoCodecAuto)),
	}

	prepareVideo := func(width, height int, codec airplay.VideoCodec) (airplay.VideoPreparationResult, error) {
		if capture != nil {
			if codec != startedCodec {
				return airplay.VideoPreparationResult{}, fmt.Errorf("receiver changed video codec from %s to %s during setup", startedCodec, codec)
			}
			return airplay.VideoPreparationResult{}, nil
		}
		videoSrc := airplay.NewExternalVideoSource(codec, airplay.ExternalVideoCallbacks{
			OnBitrateKbps: func(kbps int) error {
				if e.listener != nil {
					e.listener.OnEncoderControl(kbps, false)
				}
				return nil
			},
			OnKeyFrame: func() error {
				if e.listener != nil {
					e.listener.OnEncoderControl(0, true)
				}
				return nil
			},
		})
		capCfg := airplay.CaptureConfig{
			FPS:        req.FPS,
			Bitrate:    req.BitrateKbps,
			MaxWidth:   width,
			MaxHeight:  height,
			VideoCodec: codec,
		}
		startedCap, err := airplay.NewExternalScreenCapture(ctx, capCfg, videoSrc)
		if err != nil {
			videoSrc.Close(err)
			return airplay.VideoPreparationResult{}, err
		}
		bc := airplay.NewBroadcastCaptureWithFrameRate(startedCap, req.FPS)
		done := make(chan error, 1)
		go func() {
			done <- bc.Run()
		}()

		capture = startedCap
		broadcast = bc
		broadcastDone = done
		startedCodec = codec

		sess.mu.Lock()
		sess.videoSrc = videoSrc
		sess.capture = startedCap
		sess.mu.Unlock()

		fmtInfo := startedCap.Format()
		if e.listener != nil {
			e.listener.OnVideoConfigured(fmtInfo.Width, fmtInfo.Height, fmtInfo.FPS, fmtInfo.BitrateKbps, string(fmtInfo.Codec))
		}
		log.Printf("[ANDROID-CORE] video configured: %dx%d@%dfps codec=%s bitrate=%dkbps",
			fmtInfo.Width, fmtInfo.Height, fmtInfo.FPS, fmtInfo.Codec, fmtInfo.BitrateKbps)
		return airplay.VideoPreparationResult{}, nil
	}

	session, err := client.SetupMirrorWithCalibratedVideoPreparation(ctx, streamCfg, prepareVideo)
	if errors.Is(err, airplay.ErrCredentialsRequired) {
		secret, promptErr := promptCredential("password", false)
		if promptErr != nil {
			fail(promptErr)
			return
		}
		credential = secret
		client.SetPassword(credential)
		session, err = client.SetupMirrorWithCalibratedVideoPreparation(ctx, streamCfg, prepareVideo)
	}
	if err != nil {
		fail(fmt.Errorf("mirror setup: %w", err))
		return
	}
	sess.mu.Lock()
	sess.session = session
	sess.mu.Unlock()

	defer func() {
		if capture != nil {
			capture.Stop()
		}
		if broadcastDone != nil {
			<-broadcastDone
		}
	}()

	if req.VolumeDB != nil {
		if err := session.SetReceiverVolume(*req.VolumeDB); err != nil {
			log.Printf("[ANDROID-CORE] warning setting initial volume %.1f dB: %v", *req.VolumeDB, err)
		}
	}

	var audioDone chan error
	if req.EnableAudio && session.HasAudio() {
		audioSrc := airplay.NewExternalAudioSource()
		audioCap, err := airplay.StartExternalAudio(ctx, session.AudioCodec(), audioSrc)
		if err != nil {
			audioSrc.Close(err)
			log.Printf("[ANDROID-CORE] warning: external audio start failed (%v); continuing video-only", err)
		} else {
			sess.mu.Lock()
			sess.audioSrc = audioSrc
			sess.mu.Unlock()
			audioDone = make(chan error, 1)
			go func() {
				defer audioCap.Stop()
				audioDone <- session.StreamAudio(ctx, audioCap, session.AudioStream())
			}()
		}
	}

	sink, err := broadcast.AddBackpressuredSink()
	if err != nil {
		fail(fmt.Errorf("attach video stream: %w", err))
		return
	}
	defer sink.Close()

	// Ensure the hardware encoder emits a fresh IDR after the sink's startSequence.
	if capture != nil {
		_ = capture.RequestKeyFrame()
	}

	e.emitState("streaming", fmt.Sprintf("Mirroring to %s", info.Name))

	statsDone := make(chan struct{})
	go func() {
		defer close(statsDone)
		ticker := time.NewTicker(2 * time.Second)
		defer ticker.Stop()
		for {
			select {
			case <-ctx.Done():
				return
			case <-ticker.C:
				if e.listener == nil || capture == nil {
					continue
				}
				f := capture.Format()
				raw, err := json.Marshal(streamStatsDTO{
					Width:                  f.Width,
					Height:                 f.Height,
					FPS:                    f.FPS,
					BitrateKbps:            f.BitrateKbps,
					Codec:                  string(f.Codec),
					Adaptive:               f.Adaptive,
					EstimatedBandwidthKbps: f.EstimatedBandwidthKbps,
				})
				if err == nil {
					e.listener.OnStats(string(raw))
				}
			}
		}
	}()

	err = session.StreamFrames(ctx, sink.AsCapture(), 0)
	sess.cancel()
	<-statsDone
	if audioDone != nil {
		if audioErr := <-audioDone; audioErr != nil && !errors.Is(audioErr, io.EOF) && ctx.Err() == nil {
			log.Printf("[ANDROID-CORE] audio stream ended with error: %v", audioErr)
		}
	}
	if err != nil && !errors.Is(err, io.EOF) && ctx.Err() == nil {
		fail(fmt.Errorf("video stream: %w", err))
		return
	}
	finalState = "idle"
	finalDetail = "Stream ended"
}

func (e *Engine) authenticateClient(
	ctx context.Context,
	client *airplay.AirPlayClient,
	info *airplay.ReceiverInfo,
	req connectRequest,
	credential *string,
	reconnect func() error,
	promptCredential func(kind string, triggerPIN bool) (string, error),
) error {
	saveCredentials := func() {
		receiver := client.ReceiverIdentity()
		if client.PairKeys == nil || receiver == nil || info.DeviceID == "" {
			return
		}
		if err := e.credStore.SavePairing(info.DeviceID, client.PairingID,
			client.PairKeys.Ed25519Public, client.PairKeys.Ed25519Private,
			client.PairingProtocol(), receiver); err != nil {
			log.Printf("[ANDROID-CORE] warning: failed to save pairing credentials: %v", err)
		} else {
			log.Printf("[ANDROID-CORE] saved pairing credentials for %s", info.DeviceID)
		}
	}

	pairWithCode := func(kind string, triggerPIN bool) error {
		code := *credential
		if code == "" || triggerPIN {
			secret, err := promptCredential(kind, triggerPIN)
			if err != nil {
				return err
			}
			code = secret
			*credential = secret
		}
		client.SetPassword(code)
		if err := client.PairWithCode(ctx, code); err != nil {
			return err
		}
		saveCredentials()
		return nil
	}

	pairFresh := func() error {
		switch info.RequiredPairingCredential() {
		case airplay.PairingCredentialPassword:
			return pairWithCode("password", false)
		case airplay.PairingCredentialPIN:
			return pairWithCode("pin", true)
		default:
			if err := client.Pair(ctx, ""); err != nil {
				if info.RequiresPassword() {
					return fmt.Errorf("transient pairing failed for password-protected receiver: %w", err)
				}
				log.Printf("[ANDROID-CORE] transient pairing failed (%v); retrying with explicit pairing code", err)
				if recErr := reconnect(); recErr != nil {
					return recErr
				}
				secret, promptErr := promptCredential("pin", true)
				if promptErr != nil {
					return promptErr
				}
				*credential = secret
				if err := client.Pair(ctx, secret); err != nil {
					return err
				}
				saveCredentials()
			}
			return nil
		}
	}

	savedCreds, err := e.credStore.LookupReceiver(req.DeviceID, info.DeviceID)
	if err != nil {
		return err
	}
	if req.ForcePair {
		if info.RequiresPassword() && info.RequiredPairingCredential() == airplay.PairingCredentialNone {
			return client.Pair(ctx, "")
		}
		kind := "pin"
		triggerPIN := true
		if info.RequiresPassword() {
			kind = "password"
			triggerPIN = false
		}
		return pairWithCode(kind, triggerPIN)
	}

	if savedCreds.HasPairingCredentials() {
		var verifyErr error
		step := airplay.AfterSavedPairing(savedCreds, func() error {
			verifyErr = client.RestorePairingCredentials(savedCreds)
			if verifyErr == nil {
				verifyErr = client.PairVerify(ctx)
			}
			return verifyErr
		})
		switch step {
		case airplay.SavedPairingVerified:
			log.Printf("[ANDROID-CORE] restored saved pairing for %s", info.DeviceID)
			return nil
		case airplay.SavedPairingRefuse:
			return fmt.Errorf("saved pairing verification refused: %w", verifyErr)
		case airplay.SavedPairingPairAsNew:
			if verifyErr != nil {
				if recErr := reconnect(); recErr != nil {
					return recErr
				}
			}
			return pairFresh()
		default:
			if verifyErr != nil {
				log.Printf("[ANDROID-CORE] saved pair-verify failed (%v); re-pairing with code", verifyErr)
				if recErr := reconnect(); recErr != nil {
					return recErr
				}
			}
			if info.RequiredPairingCredential() == airplay.PairingCredentialPassword {
				return pairWithCode("password", false)
			}
			*credential = ""
			return pairWithCode("pin", true)
		}
	}

	return pairFresh()
}
