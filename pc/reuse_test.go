package main

import (
	"crypto/sha256"
	"fmt"
	"net/http/httptest"
	"os"
	"path/filepath"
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
	if probe("POST", "abc").Code != 200 || probe("POST", "abc").Code != 409 {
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
