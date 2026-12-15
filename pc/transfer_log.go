package main

import (
	"os"
	"path/filepath"
)

// 由 logMu 串行写入，保留当前文件和上一卷。仅启动程序时启用。
var diskLog *transferLog

type transferLog struct {
	path  string
	limit int64
}

func (l *transferLog) write(line string) error {
	info, err := os.Stat(l.path)
	switch {
	case os.IsNotExist(err):
		if err := os.MkdirAll(filepath.Dir(l.path), 0700); err != nil {
			return err
		}
	case err != nil:
		return err
	case info.Size() >= l.limit:
		if err := os.Rename(l.path, l.path+".1"); err != nil {
			return err
		}
	}
	f, err := os.OpenFile(l.path, os.O_CREATE|os.O_APPEND|os.O_WRONLY, 0600)
	if err != nil {
		return err
	}
	_, err = f.WriteString(line + "\n")
	closeErr := f.Close()
	if err != nil {
		return err
	}
	return closeErr
}
