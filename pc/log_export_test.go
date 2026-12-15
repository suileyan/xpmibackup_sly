package main

import (
	"archive/zip"
	"bytes"
	"io"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestExportLogs(t *testing.T) {
	path := filepath.Join(t.TempDir(), "mibackpc.log")
	for _, suffix := range []string{"", ".1", ".config"} {
		if err := os.WriteFile(path+suffix, []byte("2026-12-15 11:39:02 PUT  OK   SecretPath/secret.bak.part00125  64MB\n"), 0600); err != nil {
			t.Fatal(err)
		}
	}
	logMu.Lock()
	prev, old := diskLog, logBuf
	diskLog, logBuf = &transferLog{path: path}, []string{"11:35:03 收到手机「SecretPhone」连接请求（10.1.2.3）", "11:35:02 PUT  OK   SecretPath/end  0 B", "unknown private message"}
	logMu.Unlock()
	defer func() { logMu.Lock(); diskLog, logBuf = prev, old; logMu.Unlock() }()
	for _, query := range []string{"", "?raw=true", "?raw=1"} {
		req := httptest.NewRequest("GET", "http://localhost/api/log/export"+query, nil)
		req.RemoteAddr = "127.0.0.1:4444"
		res := httptest.NewRecorder()
		exportLogs(res, req)
		if res.Code != 200 || res.Header().Get("Cache-Control") != "no-store" {
			t.Fatal(res.Code)
		}
		z, err := zip.NewReader(bytes.NewReader(res.Body.Bytes()), int64(res.Body.Len()))
		if err != nil || len(z.File) != 3 {
			t.Fatal(err)
		}
		for _, f := range z.File {
			if f.Name != "memory.log" && f.Name != "mibackpc.log" && f.Name != "mibackpc.log.1" {
				t.Fatal(f.Name)
			}
			r, err := f.Open()
			if err != nil {
				t.Fatal(err)
			}
			data, err := io.ReadAll(r)
			r.Close()
			if err != nil {
				t.Fatal(err)
			}
			text := string(data)
			if query == "?raw=1" {
				if !strings.Contains(text, "Secret") {
					t.Fatal(text)
				}
			} else if strings.Contains(text, "Secret") || strings.Contains(text, "10.1.2.3") || strings.Contains(text, "private") || (!strings.Contains(text, "part00125") && !strings.Contains(text, " end")) {
				t.Fatal(text)
			}
		}
	}
	req := httptest.NewRequest("GET", "http://localhost/api/log/export", nil)
	res := httptest.NewRecorder()
	exportLogs(res, req)
	if res.Code != 403 {
		t.Fatal(res.Code)
	}
	req.RemoteAddr = "127.0.0.1:4444"
	req.Method = "POST"
	req.Header.Set(controlHeader, "1")
	res = httptest.NewRecorder()
	exportLogs(res, req)
	if res.Code != 405 {
		t.Fatal(res.Code)
	}
}
