package main

import (
	"crypto/sha256"
	"encoding/hex"
	"fmt"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync/atomic"
)

// 只尝试同一备份根下最近三个未完成的旧会话。旧文件永不移动或原地修改。
func earlierSessions(local string) []string {
	dir := filepath.Dir(local)
	stamp := filepath.Base(dir)
	root := davRoot()
	rel, err := filepath.Rel(root, dir)
	if err != nil || !filepath.IsLocal(rel) || !inspectDate.MatchString(stamp) {
		return nil
	}
	parent, err := mergeDir(root, rel, false)
	if err != nil {
		return nil
	}
	entries, err := os.ReadDir(parent)
	if err != nil {
		return nil
	}
	var dirs []string
	for i := len(entries) - 1; i >= 0 && len(dirs) < 3; i-- {
		e := entries[i]
		if !e.IsDir() || !inspectDate.MatchString(e.Name()) || e.Name() >= stamp {
			continue
		}
		old := filepath.Join(parent, e.Name())
		if _, err := os.Lstat(filepath.Join(old, "end")); os.IsNotExist(err) {
			dirs = append(dirs, old)
		}
	}
	return dirs
}

func serveReuse(w http.ResponseWriter, r *http.Request, rel string) {
	local, err := safeJoin(rel)
	digest := r.Header.Get("X-Miback-Reuse")
	length := r.Header.Get("X-Miback-Part-Length")
	size, parseErr := strconv.ParseInt(length, 10, 64)
	_, digestErr := hex.DecodeString(digest)
	if err != nil || !inspectPart.MatchString(filepath.Base(local)) || len(digest) != 64 || digestErr != nil || parseErr != nil || size <= 0 || size > 1<<40 || r.ContentLength != 0 {
		w.WriteHeader(400)
		return
	}
	dirs := earlierSessions(local)
	path, err := filepath.Rel(davRoot(), local)
	if len(dirs) == 0 || err != nil || !filepath.IsLocal(path) {
		w.WriteHeader(404)
		return
	}
	if _, err = mergeDir(davRoot(), path, true); err != nil {
		w.WriteHeader(409)
		return
	}
	if _, err = os.Lstat(local); !os.IsNotExist(err) {
		w.WriteHeader(409)
		return
	}
	// 候选失效时客户端改走 PUT，探测本身不计上传失败。
	finish := beginSessionTransfer(local, true)
	hit := false
	defer func() { finish(hit) }()
	for _, dir := range dirs {
		if r.Context().Err() != nil {
			return
		}
		if mode := copyMatchingPart(filepath.Join(dir, filepath.Base(local)), local, size, digest, clonePart); mode != "" {
			hit = true
			transfers.reuse(davRoot(), local, mode, size)
			w.Header().Set("X-Miback-Reuse-Mode", mode)
			w.Header().Set(partDigestHeader, digest)
			w.Header().Set("X-Miback-Part-Length", length)
			w.WriteHeader(200)
			logf("跨会话复用 %s %s %s", mode, rel, human(size))
			return
		}
	}
	w.WriteHeader(404)
}

// clone 成功时返回独立的临时文件，失败时只清理自己创建的文件。
// 不允许用源文件的硬链接替代，任一会话的写入都不能修改另一份备份。
func copyMatchingPart(src, dst string, size int64, digest string, clone func(*os.File, string, int64) *os.File) string {
	st, err := os.Lstat(src)
	if err != nil || !st.Mode().IsRegular() || st.Size() != size {
		return ""
	}
	f, err := os.Open(src)
	if err != nil {
		return ""
	}
	defer f.Close()
	if opened, err := f.Stat(); err != nil || !os.SameFile(st, opened) || opened.Size() != size {
		return ""
	}
	tmp := fmt.Sprintf("%s.mibackpart.%d.%d", dst, os.Getpid(), atomic.AddUint64(&tmpSeq, 1))
	h := sha256.New()
	mode := "clone"
	out := clone(f, tmp, size)
	var n int64
	if out != nil {
		defer os.Remove(tmp)
		// 直接校验克隆结果，旧会话并发更新也不会影响摘要。
		n, err = io.Copy(h, io.NewSectionReader(out, 0, size+1))
	} else {
		mode = "copy"
		if free, e := freeSpaceAt(filepath.Dir(dst)); e == nil && uint64(size) > free {
			return ""
		}
		out, err = os.OpenFile(tmp, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
		if err != nil {
			return ""
		}
		defer os.Remove(tmp)
		n, err = io.Copy(io.MultiWriter(out, h), io.NewSectionReader(f, 0, size+1))
	}
	if out.Close() != nil || err != nil || n != size || !strings.EqualFold(hex.EncodeToString(h.Sum(nil)), digest) || publishMerge(tmp, dst) != nil {
		return ""
	}
	return mode
}
