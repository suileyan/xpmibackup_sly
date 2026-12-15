package main

import (
	"os"
	"runtime"
	"syscall"
	"unsafe"
)

func clonePart(src *os.File, tmp string, _ int64) *os.File {
	// macOS fclonefileat 从已打开的源文件创建独立副本，目标已存在时失败。
	const sysFclonefileat = 517
	const atFDCWD = ^uintptr(1) // -2
	path, err := syscall.BytePtrFromString(tmp)
	if err != nil {
		return nil
	}
	_, _, errno := syscall.Syscall6(sysFclonefileat, src.Fd(), atFDCWD, uintptr(unsafe.Pointer(path)), 0, 0, 0)
	runtime.KeepAlive(src)
	if errno != 0 {
		return nil
	}
	out, err := os.Open(tmp)
	if err != nil || out.Chmod(0600) != nil {
		if out != nil {
			out.Close()
		}
		os.Remove(tmp)
		return nil
	}
	return out
}
