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
	"sync"
	"sync/atomic"
)

// 克隆失败时查询目标卷剩余空间，测试可替换注入。
var reuseFreeSpace = freeSpaceAt

// 同一源分片串行复用，避免并发打开源文件导致 Windows 无法移除源路径。
var reuseLocks = struct {
	sync.Mutex
	bySrc map[string]*reuseLock
}{bySrc: make(map[string]*reuseLock)}

type reuseLock struct {
	sync.Mutex
	refs int
}

func lockReuseSource(src string) func() {
	key := filepath.Clean(src)
	reuseLocks.Lock()
	l := reuseLocks.bySrc[key]
	if l == nil {
		l = &reuseLock{}
		reuseLocks.bySrc[key] = l
	}
	l.refs++
	reuseLocks.Unlock()
	l.Lock()
	return func() {
		l.Unlock()
		reuseLocks.Lock()
		l.refs--
		if l.refs == 0 {
			delete(reuseLocks.bySrc, key)
		}
		reuseLocks.Unlock()
	}
}

// 正在接收数据的会话目录不允许迁走分片。
func reuseSourceActive(dir string) bool {
	dir = filepath.Clean(dir)
	sessionTrack.Lock()
	defer sessionTrack.Unlock()
	a := sessionTrack.byDir[dir]
	return a != nil && a.ActiveUploads > 0
}

// 只尝试同一备份根下最近三个未完成的旧会话。正常复用只读旧分片，低空间迁移会移除已迁移源文件。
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

// 克隆时返回独立的临时文件；克隆失败且空间充足时独立复制，
// 空间不足时改走低空间迁移。任一路径成功后目标都与源文件互不共享可写数据。
func copyMatchingPart(src, dst string, size int64, digest string, clone func(*os.File, string, int64) *os.File) string {
	unlock := lockReuseSource(src)
	defer unlock()
	st, err := os.Lstat(src)
	if err != nil || !st.Mode().IsRegular() || st.Size() != size {
		return ""
	}
	f, err := os.Open(src)
	if err != nil {
		return ""
	}
	defer f.Close()
	opened, err := f.Stat()
	if err != nil || !os.SameFile(st, opened) || opened.Size() != size {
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
		free, freeErr := reuseFreeSpace(filepath.Dir(dst))
		reserve := min(max(size/100, 64<<20), 1<<30)
		need := uint64(size) + uint64(reserve)
		if freeErr == nil && free < need {
			if reuseSourceActive(filepath.Dir(src)) {
				return ""
			}
			return moveMatchingPart(src, dst, size, digest, f, opened)
		}
		mode = "copy"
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

// 低空间时零额外数据占用：校验源摘要后硬链接到目标目录并无覆盖发布，
// 确认源路径仍指向同一 inode 后才移除源文件。失败时不留下目标或临时文件。
func moveMatchingPart(src, dst string, size int64, digest string, f *os.File, opened os.FileInfo) string {
	h := sha256.New()
	n, err := io.Copy(h, io.NewSectionReader(f, 0, size+1))
	closeErr := f.Close()
	if err != nil || closeErr != nil || n != size || !strings.EqualFold(hex.EncodeToString(h.Sum(nil)), digest) {
		return ""
	}
	tmp := fmt.Sprintf("%s.mibackpart.%d.%d", dst, os.Getpid(), atomic.AddUint64(&tmpSeq, 1))
	if err := os.Link(src, tmp); err != nil {
		return ""
	}
	linked, err := os.Lstat(tmp)
	if err != nil || !os.SameFile(opened, linked) {
		os.Remove(tmp)
		return ""
	}
	if err := publishMerge(tmp, dst); err != nil {
		os.Remove(tmp)
		return ""
	}
	if err := os.Remove(tmp); err != nil && !os.IsNotExist(err) {
		os.Remove(dst)
		return ""
	}
	if current, err := os.Lstat(src); err == nil && os.SameFile(opened, current) {
		if err := os.Remove(src); err != nil {
			os.Remove(dst)
			return ""
		}
	}
	return "move"
}
