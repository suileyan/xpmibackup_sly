package main

import (
	"io"
	"os"
	"runtime"
	"syscall"
	"unsafe"
)

func clonePart(src *os.File, tmp string, size int64) *os.File {
	// 64 KiB 对齐兼容 ReFS 的两种簇大小。每次只扩展当前范围，避免为
	// 整份文件预分配空间。在不支持的卷上第一段失败即回退。
	const alignment = 64 << 10
	aligned := size - size%alignment
	if aligned == 0 {
		return nil
	}
	out, err := os.OpenFile(tmp, os.O_CREATE|os.O_EXCL|os.O_RDWR, 0600)
	if err != nil {
		return nil
	}
	if !duplicateExtents(src, out, aligned, size) {
		out.Close()
		os.Remove(tmp)
		return nil
	}
	return out
}

func duplicateExtents(src, out *os.File, aligned, size int64) bool {
	const fsctlDuplicateExtentsToFile = 0x98344
	defer runtime.KeepAlive(src)
	defer runtime.KeepAlive(out)
	for pos, step := int64(0), int64(64<<10); pos < aligned; step = 16 << 20 {
		length := min(aligned-pos, step)
		if out.Truncate(pos+length) != nil {
			return false
		}
		// DUPLICATE_EXTENTS_DATA 的 HANDLE 后按 8 字节对齐。
		data := struct {
			SourceHandle                          uint64
			SourceOffset, TargetOffset, ByteCount int64
		}{uint64(src.Fd()), pos, pos, length}
		var returned uint32
		if syscall.DeviceIoControl(syscall.Handle(out.Fd()), fsctlDuplicateExtentsToFile, (*byte)(unsafe.Pointer(&data)), uint32(unsafe.Sizeof(data)), nil, 0, &returned, nil) != nil {
			return false
		}
		pos += length
	}
	if size == aligned {
		return true
	}
	// 只复制最后不足一个对齐单元的尾部。
	_, err := io.CopyN(io.NewOffsetWriter(out, aligned), io.NewSectionReader(src, aligned, size-aligned), size-aligned)
	return err == nil
}
