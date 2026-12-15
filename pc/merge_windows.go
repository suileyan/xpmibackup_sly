package main

import "syscall"

// MoveFile 不带覆盖标志，目标出现时直接失败，适用于无法创建硬链接的卷。
func publishMerge(temp, final string) error {
	from, err := syscall.UTF16PtrFromString(temp)
	if err != nil {
		return err
	}
	to, err := syscall.UTF16PtrFromString(final)
	if err != nil {
		return err
	}
	return syscall.MoveFile(from, to)
}
