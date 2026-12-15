package main

import (
	"bytes"
	"crypto/sha256"
	"fmt"
	"net/http/httptest"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"testing"
)

func TestCrossSession(t *testing.T) {
	root := t.TempDir()
	davFS.mu.Lock()
	prev := davFS.root
	davFS.root = root
	davFS.mu.Unlock()
	defer func() { davFS.mu.Lock(); davFS.root = prev; davFS.mu.Unlock() }()
	old := filepath.Join(root, "20261210_123456")
	os.Mkdir(old, 0700)
	const part = "应用.bak.part00000"
	src := filepath.Join(old, part)
	dst := filepath.Join(root, "20261215_100000", part)
	if e := os.WriteFile(src, []byte("abc"), 0600); e != nil {
		t.Fatal(e)
	}
	probe := func(method, hash string) *httptest.ResponseRecorder {
		path := "/dav/20261215_100000/应用.bak"
		if method == "POST" {
			path += ".part00000"
		}
		r := httptest.NewRequest(method, path, nil)
		r.SetBasicAuth("aa", "bb")
		r.Header.Set("X-Miback-Window", "v1:0")
		r.Header.Set("X-Miback-Reuse", fmt.Sprintf("%x", sha256.Sum256([]byte(hash))))
		r.Header.Set("X-Miback-Part-Length", "3")
		w := httptest.NewRecorder()
		davHandler(w, r, &Config{User: "aa", Pass: "bb"})
		return w
	}
	if probe("OPTIONS", "").Header().Get("X-Miback-Presence")[0] != '2' || probe("POST", "bad").Code != 404 {
		t.Fatal("candidate")
	}
	result := probe("POST", "abc")
	if mode := result.Header().Get("X-Miback-Reuse-Mode"); mode != "clone" && mode != "copy" {
		t.Fatalf("unexpected reuse mode %q", mode)
	}
	if result.Code != 200 || probe("POST", "abc").Code != 409 {
		t.Fatal("publish")
	}
	os.WriteFile(src, []byte("xyz"), 0600)
	if b, _ := os.ReadFile(dst); string(b) != "abc" {
		t.Fatal("linked")
	}
	os.Remove(dst)
	os.WriteFile(filepath.Join(old, "end"), nil, 0600)
	if probe("POST", "xyz").Code != 404 {
		t.Fatal("complete session")
	}
}

func TestReuseSnapshotValidation(t *testing.T) {
	dir := t.TempDir()
	src, dst := filepath.Join(dir, "src"), filepath.Join(dir, "dst")
	if err := os.WriteFile(src, []byte("abc"), 0600); err != nil {
		t.Fatal(err)
	}
	digest := fmt.Sprintf("%x", sha256.Sum256([]byte("abc")))
	// 即使本机不支持克隆，也要验证实际读取的是快照，不能仅校验源。
	snapshot := func(content string) func(*os.File, string, int64) *os.File {
		return func(_ *os.File, tmp string, _ int64) *os.File {
			f, err := os.OpenFile(tmp, os.O_CREATE|os.O_EXCL|os.O_RDWR, 0600)
			if err != nil {
				t.Fatal(err)
			}
			if _, err = f.WriteString(content); err != nil {
				f.Close()
				t.Fatal(err)
			}
			return f
		}
	}
	for _, bad := range []string{"abd", "ab", "abcd"} {
		if mode := copyMatchingPart(src, dst, 3, digest, snapshot(bad)); mode != "" {
			t.Fatalf("bad snapshot %q was published", bad)
		}
	}
	if mode := copyMatchingPart(src, dst, 3, digest, snapshot("abc")); mode != "clone" {
		t.Fatalf("valid snapshot: %q", mode)
	}
	if err := os.WriteFile(dst, []byte("existing"), 0600); err != nil {
		t.Fatal(err)
	}
	if mode := copyMatchingPart(src, dst, 3, digest, snapshot("abc")); mode != "" {
		t.Fatal("overwrote existing destination")
	}
	if b, err := os.ReadFile(dst); err != nil || string(b) != "existing" {
		t.Fatal(err, string(b))
	}
	if err := os.Remove(dst); err != nil {
		t.Fatal(err)
	}
	fallback := func(*os.File, string, int64) *os.File { return nil }
	if mode := copyMatchingPart(src, dst, 3, digest, fallback); mode != "copy" {
		t.Fatalf("fallback: %q", mode)
	}
	if files, err := os.ReadDir(dir); err != nil || len(files) != 2 {
		t.Fatalf("temporary files remain %v %v", files, err)
	}
}

func TestReuseConcurrentPublication(t *testing.T) {
	dir := t.TempDir()
	src, dst := filepath.Join(dir, "old"), filepath.Join(dir, "new")
	// 跨越 Windows 克隆对齐边界并留下非对齐尾部。
	data := append(bytes.Repeat([]byte("12345678"), 32768), 1, 2, 3)
	if err := os.WriteFile(src, data, 0600); err != nil {
		t.Fatal(err)
	}
	digest := fmt.Sprintf("%x", sha256.Sum256(data))
	results := make(chan string, 4)
	for i := 0; i < 4; i++ {
		go func() { results <- copyMatchingPart(src, dst, int64(len(data)), digest, clonePart) }()
	}
	winners := 0
	for i := 0; i < 4; i++ {
		if mode := <-results; mode != "" {
			t.Log("filesystem reuse mode", mode)
			winners++
		}
	}
	if winners != 1 {
		t.Fatalf("%d publications", winners)
	}
	if err := os.WriteFile(dst, []byte("new content"), 0600); err != nil {
		t.Fatal(err)
	}
	if b, err := os.ReadFile(src); err != nil || !bytes.Equal(b, data) {
		t.Fatal("changed source", err)
	}
	if err := os.Remove(src); err != nil {
		t.Fatal(err)
	}
	if b, err := os.ReadFile(dst); err != nil || string(b) != "new content" {
		t.Fatal("lost destination", err)
	}
	if files, err := os.ReadDir(dir); err != nil || len(files) != 1 {
		t.Fatalf("temporary files remain %v %v", files, err)
	}
}

func injectReuseFreeSpace(t *testing.T, free uint64) {
	t.Helper()
	previous := reuseFreeSpace
	reuseFreeSpace = func(string) (uint64, error) { return free, nil }
	t.Cleanup(func() { reuseFreeSpace = previous })
}

func reuseTempFiles(t *testing.T, dir string) []string {
	t.Helper()
	entries, err := os.ReadDir(dir)
	if err != nil {
		t.Fatal(err)
	}
	var temps []string
	for _, e := range entries {
		if strings.Contains(e.Name(), ".mibackpart.") {
			temps = append(temps, e.Name())
		}
	}
	return temps
}

func TestReuseLowSpaceMovesVerifiedPart(t *testing.T) {
	dir := t.TempDir()
	src, dst := filepath.Join(dir, "old"), filepath.Join(dir, "new")
	data := []byte("move-verified-part")
	if err := os.WriteFile(src, data, 0600); err != nil {
		t.Fatal(err)
	}
	digest := fmt.Sprintf("%x", sha256.Sum256(data))
	injectReuseFreeSpace(t, 0)
	fallback := func(*os.File, string, int64) *os.File { return nil }
	if mode := copyMatchingPart(src, dst, int64(len(data)), digest, fallback); mode != "move" {
		t.Fatalf("mode %q", mode)
	}
	if b, err := os.ReadFile(dst); err != nil || !bytes.Equal(b, data) {
		t.Fatal("destination", err)
	}
	if _, err := os.Lstat(src); !os.IsNotExist(err) {
		t.Fatal("source was not removed", err)
	}
	if temps := reuseTempFiles(t, dir); len(temps) != 0 {
		t.Fatal("temporary files remain", temps)
	}
}

func TestReuseHighSpaceCopiesAndKeepsSource(t *testing.T) {
	dir := t.TempDir()
	src, dst := filepath.Join(dir, "old"), filepath.Join(dir, "new")
	data := []byte("copy-verified-part")
	if err := os.WriteFile(src, data, 0600); err != nil {
		t.Fatal(err)
	}
	digest := fmt.Sprintf("%x", sha256.Sum256(data))
	injectReuseFreeSpace(t, 1<<40)
	fallback := func(*os.File, string, int64) *os.File { return nil }
	if mode := copyMatchingPart(src, dst, int64(len(data)), digest, fallback); mode != "copy" {
		t.Fatalf("mode %q", mode)
	}
	if b, err := os.ReadFile(src); err != nil || !bytes.Equal(b, data) {
		t.Fatal("source changed", err)
	}
	if b, err := os.ReadFile(dst); err != nil || !bytes.Equal(b, data) {
		t.Fatal("destination", err)
	}
	if temps := reuseTempFiles(t, dir); len(temps) != 0 {
		t.Fatal("temporary files remain", temps)
	}
}

func TestReuseMoveRejectsDigestMismatch(t *testing.T) {
	dir := t.TempDir()
	src, dst := filepath.Join(dir, "old"), filepath.Join(dir, "new")
	if err := os.WriteFile(src, []byte("abc"), 0600); err != nil {
		t.Fatal(err)
	}
	digest := fmt.Sprintf("%x", sha256.Sum256([]byte("abd")))
	injectReuseFreeSpace(t, 0)
	if mode := copyMatchingPart(src, dst, 3, digest, func(*os.File, string, int64) *os.File { return nil }); mode != "" {
		t.Fatalf("mode %q", mode)
	}
	if b, err := os.ReadFile(src); err != nil || string(b) != "abc" {
		t.Fatal("source changed", err)
	}
	if _, err := os.Lstat(dst); !os.IsNotExist(err) {
		t.Fatal("destination was created", err)
	}
	if temps := reuseTempFiles(t, dir); len(temps) != 0 {
		t.Fatal("temporary files remain", temps)
	}
}

func TestReuseMoveDoesNotOverwriteExisting(t *testing.T) {
	dir := t.TempDir()
	src, dst := filepath.Join(dir, "old"), filepath.Join(dir, "new")
	if err := os.WriteFile(src, []byte("abc"), 0600); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(dst, []byte("existing"), 0600); err != nil {
		t.Fatal(err)
	}
	digest := fmt.Sprintf("%x", sha256.Sum256([]byte("abc")))
	injectReuseFreeSpace(t, 0)
	if mode := copyMatchingPart(src, dst, 3, digest, func(*os.File, string, int64) *os.File { return nil }); mode != "" {
		t.Fatalf("mode %q", mode)
	}
	if b, err := os.ReadFile(dst); err != nil || string(b) != "existing" {
		t.Fatal("destination overwritten", err)
	}
	if b, err := os.ReadFile(src); err != nil || string(b) != "abc" {
		t.Fatal("source removed", err)
	}
	if temps := reuseTempFiles(t, dir); len(temps) != 0 {
		t.Fatal("temporary files remain", temps)
	}
}

func TestReuseConcurrentMoveSingleWinner(t *testing.T) {
	dir := t.TempDir()
	src, dst := filepath.Join(dir, "old"), filepath.Join(dir, "new")
	data := bytes.Repeat([]byte("move-contention"), 4096)
	if err := os.WriteFile(src, data, 0600); err != nil {
		t.Fatal(err)
	}
	digest := fmt.Sprintf("%x", sha256.Sum256(data))
	injectReuseFreeSpace(t, 0)
	fallback := func(*os.File, string, int64) *os.File { return nil }
	const workers = 6
	results := make(chan string, workers)
	for i := 0; i < workers; i++ {
		go func() {
			results <- copyMatchingPart(src, dst, int64(len(data)), digest, fallback)
		}()
	}
	winners := 0
	for i := 0; i < workers; i++ {
		switch mode := <-results; mode {
		case "move":
			winners++
		case "":
		default:
			t.Fatalf("unexpected mode %q", mode)
		}
	}
	if winners != 1 {
		t.Fatalf("%d move winners", winners)
	}
	if b, err := os.ReadFile(dst); err != nil || !bytes.Equal(b, data) {
		t.Fatal("destination", err)
	}
	if _, err := os.Lstat(src); !os.IsNotExist(err) {
		t.Fatal("source was not removed", err)
	}
	if temps := reuseTempFiles(t, dir); len(temps) != 0 {
		t.Fatal("temporary files remain", temps)
	}
}

func TestReuseMoveRollsBackWhenSourceRemovalFails(t *testing.T) {
	if runtime.GOOS != "windows" {
		t.Skip("依赖 Windows 打开句柄阻止删除源的语义")
	}
	dir := t.TempDir()
	src, dst := filepath.Join(dir, "old"), filepath.Join(dir, "new")
	if err := os.WriteFile(src, []byte("abc"), 0600); err != nil {
		t.Fatal(err)
	}
	hold, err := os.Open(src)
	if err != nil {
		t.Fatal(err)
	}
	defer hold.Close()
	digest := fmt.Sprintf("%x", sha256.Sum256([]byte("abc")))
	injectReuseFreeSpace(t, 0)
	if mode := copyMatchingPart(src, dst, 3, digest, func(*os.File, string, int64) *os.File { return nil }); mode != "" {
		t.Fatalf("mode %q", mode)
	}
	if _, err := os.Lstat(dst); !os.IsNotExist(err) {
		t.Fatal("destination was not rolled back", err)
	}
	if b, err := os.ReadFile(src); err != nil || string(b) != "abc" {
		t.Fatal("source changed", err)
	}
	if temps := reuseTempFiles(t, dir); len(temps) != 0 {
		t.Fatal("temporary files remain", temps)
	}
}

func TestReuseMoveSkipsActiveSource(t *testing.T) {
	root := t.TempDir()
	dir := filepath.Join(root, "20261210_123456")
	if err := os.Mkdir(dir, 0700); err != nil {
		t.Fatal(err)
	}
	src := filepath.Join(dir, "应用.bak.part00000")
	dst := filepath.Join(root, "20261215_100000", "应用.bak.part00000")
	if err := os.Mkdir(filepath.Dir(dst), 0700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(src, []byte("abc"), 0600); err != nil {
		t.Fatal(err)
	}
	sessionTrack.Lock()
	sessionTrack.byDir[filepath.Clean(dir)] = &sessionActivity{ActiveUploads: 1}
	sessionTrack.Unlock()
	t.Cleanup(func() {
		sessionTrack.Lock()
		delete(sessionTrack.byDir, filepath.Clean(dir))
		sessionTrack.Unlock()
	})
	digest := fmt.Sprintf("%x", sha256.Sum256([]byte("abc")))
	injectReuseFreeSpace(t, 0)
	if mode := copyMatchingPart(src, dst, 3, digest, func(*os.File, string, int64) *os.File { return nil }); mode != "" {
		t.Fatalf("active source migrated with mode %q", mode)
	}
	if b, err := os.ReadFile(src); err != nil || string(b) != "abc" {
		t.Fatal("active source changed", err)
	}
	if _, err := os.Lstat(dst); !os.IsNotExist(err) {
		t.Fatal("destination was created", err)
	}
	if temps := reuseTempFiles(t, filepath.Dir(dst)); len(temps) != 0 {
		t.Fatal("temporary files remain", temps)
	}
	if temps := reuseTempFiles(t, dir); len(temps) != 0 {
		t.Fatal("temporary files remain in source", temps)
	}
}
