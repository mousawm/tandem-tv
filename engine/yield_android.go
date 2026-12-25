package main

import (
	"os"
	"runtime"
	"syscall"
)

// yield starts the engine again at a lower priority. The player, which may be another app, then
// always gets the processor first when both want it.
func yield() {
	if os.Getenv("TANDEM_YIELDS") != "" {
		return
	}
	runtime.LockOSThread()
	defer runtime.UnlockOSThread()
	self, err := os.Executable()
	if err == nil && syscall.Setpriority(syscall.PRIO_PROCESS, 0, 10) == nil {
		syscall.Exec(self, os.Args, append(os.Environ(), "TANDEM_YIELDS=1"))
	}
}

// flush writes a file's data out to storage.
func flush(f *os.File) { syscall.Fdatasync(int(f.Fd())) }
