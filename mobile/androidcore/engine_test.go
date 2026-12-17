package androidcore

import (
	"context"
	"encoding/json"
	"net"
	"strconv"
	"sync"
	"testing"
	"time"

	"doubletake/internal/airplay"
)

type testListener struct {
	mu          sync.Mutex
	states      []string
	configured  chan struct{}
	configOnce  sync.Once
	streaming   chan struct{}
	streamOnce  sync.Once
	videoWidth  int
	videoHeight int
	videoCodec  string
	pinPrompted chan string
	logs        []string
}

func newTestListener() *testListener {
	return &testListener{
		configured:  make(chan struct{}),
		streaming:   make(chan struct{}),
		pinPrompted: make(chan string, 4),
	}
}

func (l *testListener) OnStateChanged(state string, detail string) {
	l.mu.Lock()
	l.states = append(l.states, state+":"+detail)
	l.mu.Unlock()
	if state == "streaming" {
		l.streamOnce.Do(func() {
			close(l.streaming)
		})
	}
}

func (l *testListener) OnCredentialRequired(kind string) {
	select {
	case l.pinPrompted <- kind:
	default:
	}
}

func (l *testListener) OnVideoConfigured(width int, height int, fps int, bitrateKbps int, codec string) {
	l.mu.Lock()
	l.videoWidth = width
	l.videoHeight = height
	l.videoCodec = codec
	l.mu.Unlock()
	l.configOnce.Do(func() {
		close(l.configured)
	})
}

func (l *testListener) OnEncoderControl(bitrateKbps int, requestKeyFrame bool) {}
func (l *testListener) OnStats(statsJSON string)                               {}
func (l *testListener) OnLog(line string) {
	l.mu.Lock()
	l.logs = append(l.logs, line)
	l.mu.Unlock()
}

func TestEngineEndToEndMirror(t *testing.T) {
	server, err := airplay.NewReceiverServer(airplay.ReceiverConfig{
		ListenAddress: "127.0.0.1:0",
		Profile:       airplay.ReceiverProfileRoku,
		Auth:          airplay.ReceiverAuthNone,
	})
	if err != nil {
		t.Fatalf("new receiver server: %v", err)
	}
	srvCtx, srvCancel := context.WithCancel(context.Background())
	srvDone := make(chan error, 1)
	go func() { srvDone <- server.Serve(srvCtx) }()
	t.Cleanup(func() {
		srvCancel()
		_ = server.Close()
		<-srvDone
	})

	host, portStr, err := net.SplitHostPort(server.Addr().String())
	if err != nil {
		t.Fatalf("split receiver addr: %v", err)
	}
	port, err := strconv.Atoi(portStr)
	if err != nil {
		t.Fatalf("parse port: %v", err)
	}

	listener := newTestListener()
	engine, err := NewEngine(t.TempDir(), listener)
	if err != nil {
		t.Fatalf("new engine: %v", err)
	}
	defer func() { _ = engine.Stop() }()

	cfgRaw, err := json.Marshal(connectRequest{
		Host:        host,
		Port:        port,
		FPS:         30,
		BitrateKbps: 2000,
		Codec:       "h264",
		EnableAudio: true,
	})
	if err != nil {
		t.Fatalf("marshal config: %v", err)
	}
	if err := engine.StartMirror(string(cfgRaw)); err != nil {
		t.Fatalf("start mirror: %v", err)
	}

	select {
	case <-listener.configured:
	case <-time.After(3 * time.Second):
		t.Fatalf("timed out waiting for OnVideoConfigured")
	}
	select {
	case <-listener.streaming:
	case <-time.After(3 * time.Second):
		t.Fatalf("timed out waiting for streaming state")
	}

	sps := []byte{0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0xc0, 0x1e, 0xd9, 0x00, 0xa0, 0x47, 0xfe, 0xc8}
	pps := []byte{0x00, 0x00, 0x00, 0x01, 0x68, 0xce, 0x3c, 0x80}
	idr := []byte{0x00, 0x00, 0x00, 0x01, 0x65, 0x88, 0x84, 0x21, 0xa0}
	keyUnit := append(append(append([]byte(nil), sps...), pps...), idr...)
	pFrame := []byte{0x00, 0x00, 0x00, 0x01, 0x41, 0x9a, 0x24, 0x6c}

	baseNS := time.Now().UnixNano()
	if err := engine.PushVideoFrame(keyUnit, baseNS); err != nil {
		t.Fatalf("push keyframe: %v", err)
	}
	if err := engine.PushVideoFrame(pFrame, baseNS+int64(33*time.Millisecond)); err != nil {
		t.Fatalf("push p-frame: %v", err)
	}

	pcm := make([]byte, 352*4)
	for i := 0; i < 4; i++ {
		if err := engine.PushAudioPCM(pcm, baseNS+int64(i)*8*int64(time.Millisecond), false); err != nil {
			t.Fatalf("push audio pcm #%d: %v", i, err)
		}
	}

	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		stats := server.Stats()
		if stats.VideoPackets > 0 && stats.AudioPackets > 0 {
			break
		}
		time.Sleep(10 * time.Millisecond)
	}
	stats := server.Stats()
	if stats.VideoPackets == 0 {
		t.Fatalf("receiver received 0 video packets (stats=%+v)", stats)
	}
	if stats.AudioPackets == 0 {
		t.Fatalf("receiver received 0 audio packets (stats=%+v)", stats)
	}

	if err := engine.Stop(); err != nil {
		t.Fatalf("stop engine: %v", err)
	}
}
