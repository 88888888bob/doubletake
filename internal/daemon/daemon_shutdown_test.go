package daemon_test

import (
	"context"
	"net"
	"os"
	"path/filepath"
	"testing"
	"time"

	"doubletake/internal/daemon"
	"doubletake/internal/daemon/daemoncli"
	"doubletake/internal/daemon/daemonclient"
)

func startTestDaemonForShutdown(t *testing.T) (socketPath string, done <-chan error) {
	t.Helper()
	dir, err := os.MkdirTemp("", "dt-stop-")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = os.RemoveAll(dir) })
	socketPath = filepath.Join(dir, "d.sock")
	credFile := filepath.Join(dir, "creds.json")

	d, err := daemon.New(daemon.Config{
		SocketPath: socketPath,
		CredFile:   credFile,
		TestMode:   true,
	})
	if err != nil {
		t.Fatalf("daemon.New: %v", err)
	}

	ctx, cancel := context.WithCancel(context.Background())
	runDone := make(chan error, 1)
	go func() {
		runDone <- d.Run(ctx)
	}()
	t.Cleanup(func() {
		cancel()
		d.Shutdown()
	})

	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		conn, dialErr := net.DialTimeout("unix", socketPath, 200*time.Millisecond)
		if dialErr == nil {
			_ = conn.Close()
			return socketPath, runDone
		}
		time.Sleep(20 * time.Millisecond)
	}
	t.Fatalf("daemon socket %s did not become ready in time", socketPath)
	return "", nil
}

func TestDaemonShutdownViaClient(t *testing.T) {
	socketPath, done := startTestDaemonForShutdown(t)

	resp, err := daemonclient.New(socketPath).Shutdown()
	if err != nil {
		t.Fatalf("client.Shutdown: %v", err)
	}
	if !resp.OK {
		t.Fatalf("shutdown response = %+v, want OK=true", resp)
	}

	select {
	case runErr := <-done:
		if runErr != nil {
			t.Fatalf("Daemon.Run returned error: %v", runErr)
		}
	case <-time.After(5 * time.Second):
		t.Fatal("daemon did not exit after shutdown command")
	}

	if _, statErr := os.Lstat(socketPath); !os.IsNotExist(statErr) {
		t.Fatalf("socket %s still exists after shutdown (statErr=%v)", socketPath, statErr)
	}
}

func TestDaemonStopViaCLI(t *testing.T) {
	for _, cmd := range []string{"shutdown", "stop"} {
		t.Run(cmd, func(t *testing.T) {
			socketPath, done := startTestDaemonForShutdown(t)

			code := daemoncli.Run("doubletake ctl", []string{"-socket", socketPath, cmd})
			if code != 0 {
				t.Fatalf("daemoncli.Run(%q) exit code = %d, want 0", cmd, code)
			}

			select {
			case runErr := <-done:
				if runErr != nil {
					t.Fatalf("Daemon.Run returned error: %v", runErr)
				}
			case <-time.After(5 * time.Second):
				t.Fatalf("daemon did not exit after %q command", cmd)
			}
		})
	}
}
