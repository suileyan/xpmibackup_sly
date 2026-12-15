package main

import (
	"crypto/sha256"
	"fmt"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestResumeDAV(t *testing.T) {
	root := t.TempDir()
	davFS.mu.Lock()
	previous := davFS.root
	davFS.root = root
	davFS.mu.Unlock()
	defer func() {
		davFS.mu.Lock()
		davFS.root = previous
		davFS.mu.Unlock()
	}()
	cfg := &Config{User: "test", Pass: "test"}
	const name = "example.bak.part00000"
	hash := func(data string) string { return fmt.Sprintf("%x", sha256.Sum256([]byte(data))) }
	request := func(method, body, length, digest string, code int) string {
		t.Helper()
		req := httptest.NewRequest(method, "/dav/"+name, strings.NewReader(body))
		req.SetBasicAuth(cfg.User, cfg.Pass)
		req.Header.Set("X-Miback-Part-Length", length)
		req.Header.Set(partDigestHeader, digest)
		rec := httptest.NewRecorder()
		davHandler(rec, req, cfg)
		if rec.Code != code {
			t.Fatalf("%s expected %d got %d", method, code, rec.Code)
		}
		return rec.Header().Get(partDigestHeader)
	}
	head := func(length, expected string) {
		t.Helper()
		if actual := request("HEAD", "", length, "", 200); actual != expected {
			t.Fatalf("HEAD digest %q expected %q", actual, expected)
		}
	}
	request("HEAD", "", "3", "", 404)
	request("PUT", "abc", "", "", 201) // 旧版上传
	head("", "")
	head("4", "")
	head("3", hash("abc"))
	request("PUT", "xyz", "", hash("abc"), 500)
	head("3", hash("abc")) // SHA-256 不符时保留原文件
	request("PUT", "xyz", "", hash("xyz"), 201)
	head("3", hash("xyz"))
	if err := os.WriteFile(filepath.Join(root, name), []byte("uvw"), 0600); err != nil {
		t.Fatal(err)
	}
	head("3", hash("uvw")) // 同名、同长度，手动改写后不可沿用旧摘要
	if entries, err := os.ReadDir(root); err != nil || len(entries) != 1 {
		t.Fatalf("temporary files left: %v %v", entries, err)
	}
}
