//go:build windows

package airplay

import (
	"context"
	"fmt"
	"sync"
	"syscall"
	"unsafe"
)

const monitorInfoFlagPrimary = 1

type winRect struct {
	Left   int32
	Top    int32
	Right  int32
	Bottom int32
}

type monitorInfoExW struct {
	cbSize    uint32
	rcMonitor winRect
	rcWork    winRect
	dwFlags   uint32
	szDevice  [32]uint16
}

type displayDeviceW struct {
	cb           uint32
	DeviceName   [32]uint16
	DeviceString [128]uint16
	StateFlags   uint32
	DeviceID     [128]uint16
	DeviceKey    [128]uint16
}

var (
	user32DLL               = syscall.NewLazyDLL("user32.dll")
	procSetProcessDPIAware  = user32DLL.NewProc("SetProcessDPIAware")
	procEnumDisplayMonitors = user32DLL.NewProc("EnumDisplayMonitors")
	procGetMonitorInfoW     = user32DLL.NewProc("GetMonitorInfoW")
	procEnumDisplayDevicesW = user32DLL.NewProc("EnumDisplayDevicesW")
)

var (
	winMonitorEnumMu      sync.Mutex
	winMonitorEnumResults []CaptureDisplay
)

var winMonitorEnumCallback = syscall.NewCallback(func(hMonitor uintptr, _ uintptr, _ uintptr, _ uintptr) uintptr {
	var info monitorInfoExW
	info.cbSize = uint32(unsafe.Sizeof(info))
	r, _, _ := procGetMonitorInfoW.Call(hMonitor, uintptr(unsafe.Pointer(&info)))
	if r == 0 {
		return 1
	}
	id := syscall.UTF16ToString(info.szDevice[:])
	name := queryWinDisplayName(&info.szDevice[0])
	if name == "" {
		name = id
	}
	winMonitorEnumResults = append(winMonitorEnumResults, CaptureDisplay{
		ID:      id,
		Name:    name,
		Primary: (info.dwFlags & monitorInfoFlagPrimary) != 0,
		X:       int(info.rcMonitor.Left),
		Y:       int(info.rcMonitor.Top),
		Width:   int(info.rcMonitor.Right - info.rcMonitor.Left),
		Height:  int(info.rcMonitor.Bottom - info.rcMonitor.Top),
	})
	return 1
})

func queryWinDisplayName(deviceName *uint16) string {
	var dd displayDeviceW
	dd.cb = uint32(unsafe.Sizeof(dd))
	r, _, _ := procEnumDisplayDevicesW.Call(
		uintptr(unsafe.Pointer(deviceName)),
		0,
		uintptr(unsafe.Pointer(&dd)),
		0,
	)
	if r == 0 {
		return ""
	}
	return syscall.UTF16ToString(dd.DeviceString[:])
}

func listDisplaysPlatform(_ context.Context) ([]CaptureDisplay, error) {
	if err := procSetProcessDPIAware.Find(); err == nil {
		_, _, _ = procSetProcessDPIAware.Call()
	}
	winMonitorEnumMu.Lock()
	defer winMonitorEnumMu.Unlock()
	winMonitorEnumResults = nil
	r, _, callErr := procEnumDisplayMonitors.Call(
		0,
		0,
		winMonitorEnumCallback,
		0,
	)
	if r == 0 {
		winMonitorEnumResults = nil
		return nil, fmt.Errorf("EnumDisplayMonitors failed: %w", callErr)
	}
	displays := winMonitorEnumResults
	winMonitorEnumResults = nil
	return displays, nil
}
