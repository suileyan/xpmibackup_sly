package main

import (
	"crypto/sha256"
	"fmt"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"
)

func TestTransferStatsDAV(t *testing.T) {
	root, config := t.TempDir(), t.TempDir()
	davFS.mu.Lock()
	previous := davFS.root
	davFS.root = root
	davFS.mu.Unlock()
	old := transfers
	transfers = &transferStore{dir: config}
	defer func() { transfers = old; davFS.mu.Lock(); davFS.root = previous; davFS.mu.Unlock() }()
	const dir = "MIUI/backup/20261215_170000"
	const part = "应用.bak.part00000"
	candidate := filepath.Join(root, "MIUI/backup/20261215_160000", part)
	if err := os.MkdirAll(filepath.Dir(candidate), 0700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(candidate, []byte("abc"), 0600); err != nil {
		t.Fatal(err)
	}
	request := func(method, name, content, digest, retry string, code int) *httptest.ResponseRecorder {
		t.Helper()
		r := httptest.NewRequest(method, "/dav/"+dir+"/"+name, strings.NewReader(content))
		r.SetBasicAuth("aa", "bb")
		if digest != "" {
			header := partDigestHeader
			if method == "POST" {
				header = "X-Miback-Reuse"
			}
			r.Header.Set(header, fmt.Sprintf("%x", sha256.Sum256([]byte(digest))))
		}
		if retry != "" {
			r.Header.Set("X-Miback-Retries", retry)
			r.Header.Set("X-Miback-Operation", "34f23aed-c341-43da-a3c8-a53d11e43941")
		}
		r.Header.Set("X-Miback-Part-Length", "3")
		w := httptest.NewRecorder()
		davHandler(w, r, &Config{User: "aa", Pass: "bb"})
		if w.Code != code {
			t.Fatalf("%s %s %d", method, name, w.Code)
		}
		return w
	}
	request("POST", part, "", "xyz", "", 404)
	sessions, _ := sessionHistory(root, time.Now())
	for _, s := range sessions {
		if s.Dir == dir && (s.Failures != 0 || s.Phase == "上传失败") {
			t.Fatal(s)
		}
	}
	resp := request("POST", part, "", "abc", "", 200)
	var clone int64
	if resp.Header().Get("X-Miback-Reuse-Mode") == "clone" {
		clone = 3
	}
	request("HEAD", part, "", "", "", 200)
	request("HEAD", part, "", "xyz", "", 200)
	request("HEAD", part, "", "abc", "", 200)
	if _, err := os.Stat(transfers.path(root, dir)); !os.IsNotExist(err) {
		t.Fatal("命中不应逐片写盘")
	}
	request("PUT", "retry.bak", "abc", "xyz", "1", 500)
	transfers = &transferStore{dir: config}
	request("HEAD", part, "", "abc", "", 200)
	const other = "应用.bak.part00001"
	request("PUT", other, "abc", "abc", "", 201)
	for i := 0; i < 10; i++ {
		request("HEAD", other, "", "abc", "", 200)
	}
	for _, n := range []string{"3", "2", "3", "4"} {
		request("PUT", "retry.bak", "abc", "abc", n, 201)
	}
	request("PUT", "end", "", "", "", 201)
	transfers = &transferStore{dir: config}
	sessions, warnings := sessionHistory(root, time.Now())
	if len(warnings) > 0 {
		t.Fatal(warnings)
	}
	if s, err := transfers.snapshot(root+"-other", dir); err != nil || s != nil {
		t.Fatal(s, err)
	}
	for _, s := range sessions {
		if s.Dir == dir {
			stats := s.Transfer
			if stats == nil || stats.Retries != 3 || stats.SameBytes != 3 || stats.CrossBytes != 3 || stats.CloneBytes != clone || stats.Failures != 1 || stats.FailedFile != "retry.bak" || !strings.Contains(stats.Reason, "SHA-256") {
				t.Fatalf("%+v", stats)
			}
			return
		}
	}
	t.Fatal("missing session")
}

func TestTransferStatsConcurrent(t *testing.T) {
	root := t.TempDir()
	s := &transferStore{dir: t.TempDir()}
	local := filepath.Join(root, "history", "app.bak.part00000")
	var wg sync.WaitGroup
	for i := 0; i < 8; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for i := 0; i < 16; i++ {
				s.reuse(root, local, "clone", 5)
			}
		}()
	}
	wg.Wait()
	s.put(root, filepath.Join(root, "history", "end"), httptest.NewRequest("PUT", "/", nil), "")
	saved := &transferStore{dir: s.dir}
	stats, err := saved.snapshot(root, "history")
	if err != nil || stats == nil || stats.CrossBytes != 5 || stats.CloneBytes != 5 {
		t.Fatal(stats, err)
	}
}

func TestTransferStatsLargeReplay(t *testing.T) {
	root := t.TempDir()
	s := &transferStore{dir: t.TempDir()}
	const parts = 44800
	const size = 16 << 20
	local := func(i int) string { return filepath.Join(root, "session", fmt.Sprintf("大文件.bak.part%05d", i)) }
	for i := 0; i < parts; i++ {
		s.reuse(root, local(i), "same", size)
	}
	s.put(root, filepath.Join(root, "session", "end"), httptest.NewRequest("PUT", "/", nil), "")
	info, err := os.Stat(s.path(root, "session"))
	if err != nil || info.Size() > 16<<10 {
		t.Fatal(info, err)
	}
	t.Logf("%d parts, %d bytes on disk", parts, info.Size())
	// 重启后倒序完整重放。重复请求不重写统计、不新建定时器。
	restarted := &transferStore{dir: s.dir}
	for i := parts - 1; i >= 0; i-- {
		restarted.reuse(root, local(i), "same", size)
	}
	restarted.mu.Lock()
	if restarted.last == nil || restarted.last.changes != 0 || restarted.last.timer != nil || len(restarted.pending) != 0 || restarted.last.SameBytes != int64(parts)*size {
		restarted.mu.Unlock()
		t.Fatal("replayed HEAD changed counters or scheduled a write")
	}
	restarted.mu.Unlock()
	restarted.reuse(root, filepath.Join(root, "session", "另一项.bak.part00000"), "copy", 11)
	restarted.reuse(root, filepath.Join(root, "session", "另一项.bak.part00000"), "same", 11)
	restarted.put(root, filepath.Join(root, "session", "end"), httptest.NewRequest("PUT", "/", nil), "")
	stats, err := s.snapshot(root, "session")
	if err != nil || stats == nil || stats.SameBytes != int64(parts)*size || stats.CrossBytes != 11 || stats.CloneBytes != 0 {
		t.Fatal(stats, err)
	}
}

func TestTransferStatsMove(t *testing.T) {
	root := t.TempDir()
	s := &transferStore{dir: t.TempDir()}
	local := filepath.Join(root, "session", "app.bak.part00000")
	s.reuse(root, local, "move", 11)
	s.reuse(root, local, "move", 11)
	s.put(root, filepath.Join(root, "session", "end"), httptest.NewRequest("PUT", "/", nil), "")
	stats, err := (&transferStore{dir: s.dir}).snapshot(root, "session")
	if err != nil || stats == nil || stats.CrossBytes != 11 || stats.CloneBytes != 0 || stats.SameBytes != 0 {
		t.Fatal(stats, err)
	}
}
