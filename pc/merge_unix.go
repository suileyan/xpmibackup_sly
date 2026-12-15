//go:build !windows

package main

import "os"

// 同目录创建硬链接后由调用方释放临时文件名，目标已存在时不会覆盖。
func publishMerge(temp, final string) error { return os.Link(temp, final) }
