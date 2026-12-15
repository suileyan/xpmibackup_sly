package main

import (
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestPartWindow(t *testing.T) {
	root := t.TempDir()
	davFS.mu.Lock()
	previous := davFS.root
	davFS.root = root
	davFS.mu.Unlock()
	defer func() { davFS.mu.Lock(); davFS.root = previous; davFS.mu.Unlock() }()
	probe := func(window string) string {
		t.Helper()
		req := httptest.NewRequest("OPTIONS", "/dav/media.bak", nil)
		req.Header.Set("X-Miback-Window", window)
		rec := httptest.NewRecorder()
		req.SetBasicAuth("test", "test")
		davHandler(rec, req, &Config{User: "test", Pass: "test"})
		if rec.Code != 200 {
			t.Fatal(rec.Code)
		}
		return rec.Header().Get("X-Miback-Presence")
	}
	if probe("v1:0") != strings.Repeat("0", 256) {
		t.Fatal("new upload")
	}
	for _, n := range []string{"00255", "00256"} {
		if err := os.WriteFile(filepath.Join(root, "media.bak.part"+n), []byte("abc"), 0600); err != nil {
			t.Fatal(err)
		}
	}
	if probe("v1:0") != strings.Repeat("0", 255)+"1" || probe("v1:256") != "1"+strings.Repeat("0", 255) {
		t.Fatal("window boundary")
	}
	for _, v := range []string{"", "v2:0", "v1:1", "v1:-256", "v1:100096"} {
		if probe(v) != "" {
			t.Fatal(v)
		}
	}
}
