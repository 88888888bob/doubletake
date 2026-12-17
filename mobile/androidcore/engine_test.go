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

	sps := []byte{0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0x00, 0x1f, 0xf8, 0x0a, 0x00, 0xb7, 0x20}
	pps := []byte{0x00, 0x00, 0x00, 0x01, 0x68, 0xce, 0x06, 0xe2}
	idr := []byte{0x00, 0x00, 0x00, 0x01, 0x65, 0x88, 0x84, 0x21, 0xa0}
	keyUnit := append(append(append([]byte(nil), sps...), pps...), idr...)
	pFrame := []byte{0x00, 0x00, 0x00, 0x01, 0x41, 0x9a, 0x24, 0x6c}
	pcm := make([]byte, 352*4)

	deadline := time.Now().Add(2 * time.Second)
	for i := 0; time.Now().Before(deadline); i++ {
		ts := time.Now().UnixNano()
		unit := pFrame
		if i%3 == 0 {
			unit = keyUnit
		}
		if err := engine.PushVideoFrame(unit, ts); err != nil {
			t.Fatalf("push video frame #%d: %v", i, err)
		}
		for j := 0; j < 2; j++ {
			_ = engine.PushAudioPCM(pcm, ts+int64(j)*8*int64(time.Millisecond), false)
		}
		stats := server.Stats()
		if stats.VideoPackets > 0 && stats.AudioPackets > 0 {
			break
		}
		time.Sleep(20 * time.Millisecond)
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
