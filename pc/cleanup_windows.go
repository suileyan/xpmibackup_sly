//go:build windows

package main

import "syscall"

func receiverExited(pid int) bool {
	const queryLimitedInformation = 0x1000
	h, err := syscall.OpenProcess(queryLimitedInformation, false, uint32(pid))
	if err != nil {
		// ERROR_INVALID_PARAMETER 表示没有此 PID，拒绝访问等其他情况不能推断进程已退出。
		return err == syscall.Errno(87)
	}
	syscall.CloseHandle(h)
	return false
}
