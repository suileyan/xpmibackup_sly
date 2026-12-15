package main

import (
	"os"
	"runtime"
	"syscall"
)

func clonePart(src *os.File, tmp string, _ int64) *os.File {
	// FICLONE = _IOW(0x94, 9, int)，MIPS 与 PowerPC 的方向位不同。
	var ficlone uintptr = 0x40049409
	switch runtime.GOARCH {
	case "mips", "mipsle", "mips64", "mips64le", "ppc64", "ppc64le":
		ficlone = 0x80049409
	}
	out, err := os.OpenFile(tmp, os.O_CREATE|os.O_EXCL|os.O_RDWR, 0600)
	if err != nil {
		return nil
	}
	_, _, errno := syscall.Syscall(syscall.SYS_IOCTL, out.Fd(), ficlone, src.Fd())
	runtime.KeepAlive(src)
	if errno != 0 {
		out.Close()
		os.Remove(tmp)
		return nil
	}
	return out
}
