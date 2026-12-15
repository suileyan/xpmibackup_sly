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
	finish := beginSessionPUT(local)
	ok := false
	defer func() { finish(ok) }()
	for _, dir := range dirs {
		if r.Context().Err() != nil {
			return
		}
		if copyMatchingPart(filepath.Join(dir, filepath.Base(local)), local, size, digest) {
			ok = true
			w.Header().Set(partDigestHeader, digest)
			w.Header().Set("X-Miback-Part-Length", length)
			w.WriteHeader(200)
			logf("跨会话复用 %s %s", rel, human(size))
			return
		}
	}
	w.WriteHeader(404)
}

func copyMatchingPart(src, dst string, size int64, digest string) bool {
	st, err := os.Lstat(src)
	if err != nil || !st.Mode().IsRegular() || st.Size() != size {
		return false
	}
	f, err := os.Open(src)
	if err != nil {
		return false
	}
	defer f.Close()
	// 本地复制保证源和目标相互独立。摘要只覆盖实际写入新文件的字节。
	tmp := fmt.Sprintf("%s.mibackpart.%d.%d", dst, os.Getpid(), atomic.AddUint64(&tmpSeq, 1))
	out, err := os.OpenFile(tmp, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
	if err != nil {
		return false
	}
	defer os.Remove(tmp)
	h := sha256.New()
	n, err := io.Copy(io.MultiWriter(out, h), io.LimitReader(f, size+1))
	if out.Close() != nil || err != nil || n != size || !strings.EqualFold(hex.EncodeToString(h.Sum(nil)), digest) {
		return false
	}
	return publishMerge(tmp, dst) == nil
}
