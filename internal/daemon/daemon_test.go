package daemon

import (
	"context"
	"net"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"doubletake/internal/airplay"
)

func TestNativeDaemonRejectsMediaPlaybackBeforeConnecting(t *testing.T) {
	if airplay.HasInProcessGStreamer() {
		t.Skip("requires a build without GStreamer")
	}
	d := &Daemon{}
	response := d.handleConnect(Request{Cmd: "play", MediaSource: filepath.Join(t.TempDir(), "missing.mkv")})
	if want := airplay.ErrMediaPlaybackRequiresGStreamer.Error(); response.OK || response.Error != want {
		t.Fatalf("play response = %+v, want error %q", response, want)
	}
}

func TestRunRejectsSecondDaemonWithoutRemovingLiveSocket(t *testing.T) {
	socketPath := filepath.Join(t.TempDir(), "doubletake.sock")
	lockFile, err := acquireInstanceLock(socketPath)
	if err != nil {
		t.Fatalf("acquire first daemon lock: %v", err)
	}

	// The first daemon's live socket is represented by a marker here. Run must
	// reject the second instance before it removes anything at the socket path.
	const marker = "owned by first daemon"
	if err := os.WriteFile(socketPath, []byte(marker), 0600); err != nil {
		releaseInstanceLock(lockFile)
		t.Fatalf("create socket marker: %v", err)
	}

	d := &Daemon{cfg: Config{SocketPath: socketPath}}
	err = d.Run(context.Background())
	if err == nil || !strings.Contains(err.Error(), "already running") {
		releaseInstanceLock(lockFile)
		t.Fatalf("second Daemon.Run error = %v, want already-running error", err)
	}
	contents, readErr := os.ReadFile(socketPath)
	if readErr != nil {
		releaseInstanceLock(lockFile)
		t.Fatalf("first daemon socket marker was removed: %v", readErr)
	}
	if string(contents) != marker {
		releaseInstanceLock(lockFile)
		t.Fatalf("socket marker = %q, want %q", contents, marker)
	}

	releaseInstanceLock(lockFile)
	reacquired, err := acquireInstanceLock(socketPath)
	if err != nil {
		t.Fatalf("lock was not released with first daemon: %v", err)
	}
	releaseInstanceLock(reacquired)
}

func shortTestSocketPath(t *testing.T) string {
	t.Helper()
	// Keep the pathname under the Unix socket limit on native CI runners.
	dir, err := os.MkdirTemp("", "dt-")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = os.RemoveAll(dir) })
	return filepath.Join(dir, "d.sock")
}

func TestRunRejectsLiveDaemonThatPredatesInstanceLock(t *testing.T) {
	socketPath := shortTestSocketPath(t)
	listener, err := net.Listen("unix", socketPath)
	if err != nil {
		t.Fatalf("listen as old daemon: %v", err)
	}
	defer listener.Close()

	d := &Daemon{cfg: Config{SocketPath: socketPath}}
	err = d.Run(context.Background())
	if err == nil || !strings.Contains(err.Error(), "already running") {
		t.Fatalf("Daemon.Run error = %v, want already-running error", err)
	}
	if _, statErr := os.Lstat(socketPath); statErr != nil {
		t.Fatalf("live old-daemon socket was removed: %v", statErr)
	}
}

func TestRemoveStaleControlSocket(t *testing.T) {
	socketPath := shortTestSocketPath(t)
	listener, err := net.ListenUnix("unix", &net.UnixAddr{Name: socketPath, Net: "unix"})
	if err != nil {
		t.Fatal(err)
	}
	listener.SetUnlinkOnClose(false)
	if err := listener.Close(); err != nil {
		t.Fatal(err)
	}
	if err := removeStaleSocket(socketPath); err != nil {
		t.Fatal(err)
	}
	if _, err := os.Lstat(socketPath); !os.IsNotExist(err) {
		t.Fatalf("stale socket still present: %v", err)
	}
}

func TestNewRejectsUnknownHWAccel(t *testing.T) {
	daemon, err := New(Config{HWAccel: "bogus"})
	if err == nil {
		if daemon != nil {
			t.Fatal("New returned a daemon for an unknown hwaccel value")
		}
		t.Fatal("New accepted an unknown hwaccel value")
	}
	if !strings.Contains(err.Error(), `unknown encoder "bogus"`) {
		t.Fatalf("New error = %q", err)
	}
}

func TestNewDefaultsVideoCodecToAuto(t *testing.T) {
	d, err := New(Config{CredFile: filepath.Join(t.TempDir(), "credentials.json")})
	if err != nil {
		t.Fatal(err)
	}
	if d.cfg.VideoCodec != airplay.VideoCodecAuto {
		t.Fatalf("default video codec = %s, want auto", d.cfg.VideoCodec)
	}
}

func TestNewRejectsIncompleteTargetResolution(t *testing.T) {
	for _, cfg := range []Config{
		{TargetWidth: 1920},
		{TargetHeight: 1080},
		{TargetWidth: -1, TargetHeight: 1080},
		{TargetWidth: 1, TargetHeight: 1},
	} {
		if daemon, err := New(cfg); err == nil {
			if daemon != nil {
				t.Fatal("New returned a daemon for an invalid target canvas")
			}
			t.Fatal("New accepted an invalid target canvas")
		}
	}
}

func TestMirrorStreamConfigIncludesDaemonPortRange(t *testing.T) {
	d := &Daemon{cfg: Config{
		FPS:          60,
		TargetWidth:  2560,
		TargetHeight: 1440,
		Bitrate:      8000,
		PortMin:      60000,
		PortMax:      60010,
		NoAudio:      true,
	}}

	want := airplay.StreamConfig{
		FPS:          60,
		TargetWidth:  2560,
		TargetHeight: 1440,
		Bitrate:      8000,
		PortMin:      60000,
		PortMax:      60010,
		NoAudio:      true,
	}
	if got := d.mirrorStreamConfig(""); got != want {
		t.Fatalf("mirror stream config = %+v, want %+v", got, want)
	}
}

func TestValidatePortRange(t *testing.T) {
	for _, test := range []struct {
		name       string
		portMin    int
		portMax    int
		wantErrSub string
	}{
		{name: "ephemeral"},
		{name: "three ports", portMin: 60000, portMax: 60002},
		{name: "larger range", portMin: 60000, portMax: 60010},
		{name: "minimum missing", portMax: 60010, wantErrSub: "out of bounds"},
		{name: "maximum missing", portMin: 60000, wantErrSub: "out of bounds"},
		{name: "reversed", portMin: 60010, portMax: 60000, wantErrSub: "out of bounds"},
		{name: "maximum too high", portMin: 60000, portMax: 65536, wantErrSub: "out of bounds"},
		{name: "too small", portMin: 60000, portMax: 60001, wantErrSub: "too small"},
	} {
		t.Run(test.name, func(t *testing.T) {
			err := validatePortRange(test.portMin, test.portMax)
			if test.wantErrSub == "" {
				if err != nil {
					t.Fatalf("validatePortRange(%d, %d): %v", test.portMin, test.portMax, err)
				}
				return
			}
			if err == nil || !strings.Contains(err.Error(), test.wantErrSub) {
				t.Fatalf("validatePortRange(%d, %d) error = %v, want substring %q", test.portMin, test.portMax, err, test.wantErrSub)
			}
		})
	}
}

func TestHandleDisplaysAndConnectDisplaySelection(t *testing.T) {
	d := &Daemon{
		cfg:     Config{Display: "secondary"},
		streams: make(map[string]*activeStream),
	}

	// Play rejects explicit Display selection.
	playResp := d.handleRequest(Request{Cmd: "play", MediaSource: "missing.mp4", Display: "2"})
	if playResp.OK || !strings.Contains(playResp.Error, "display selection") {
		t.Fatalf("play with display response = %+v, want display selection error", playResp)
	}

	// Key separation by display.
	primaryA := normalizedVideoCaptureKeyForDisplay(1920, 1080, "", airplay.VideoCodecH264)
	primaryB := normalizedVideoCaptureKeyForDisplay(1920, 1080, "PRIMARY", airplay.VideoCodecH264)
	secondary := normalizedVideoCaptureKeyForDisplay(1920, 1080, "secondary", airplay.VideoCodecH264)
	if primaryA != primaryB {
		t.Fatalf("empty and PRIMARY display keys differed: %+v vs %+v", primaryA, primaryB)
	}
	if primaryA == secondary {
		t.Fatalf("primary and secondary capture keys collided: %+v", primaryA)
	}

	// Status exposes per-stream and daemon-default display.
	d.streams["192.0.2.10"] = &activeStream{
		deviceIP: "192.0.2.10",
		state:    StateConnecting,
		display:  "2",
	}
	status := d.handleStatus()
	if status.Display != "secondary" {
		t.Fatalf("status default display = %q, want %q", status.Display, "secondary")
	}
	if len(status.Streams) != 1 || status.Streams[0].Display != "2" {
		t.Fatalf("status streams = %+v, want single stream with display \"2\"", status.Streams)
	}

	// Displays command returns daemon's configured display and either displays or a clean error on headless runners.
	dispResp := d.handleRequest(Request{Cmd: "displays"})
	if dispResp.Display != "secondary" {
		t.Fatalf("displays response default display = %q, want %q", dispResp.Display, "secondary")
	}
	if dispResp.OK && len(dispResp.Displays) == 0 {
		t.Fatalf("displays response returned OK with zero displays")
	}
}
