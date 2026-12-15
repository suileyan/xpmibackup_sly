//go:build !windows

package main

import "syscall"

func receiverExited(pid int) bool {
	return syscall.Kill(pid, 0) == syscall.ESRCH
}
