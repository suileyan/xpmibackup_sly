package main

import (
	"bytes"
	"crypto/sha256"
	"encoding/json"
	"fmt"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

// MIBACK_METADATA=1 go test -run '^TestDAVCompletionScale$' -count=1 -timeout 15m -v .
// 700 GiB / 16 MiB = 44800 片。用一字节分片保留目录和 v2 清单的规模，
// 直接预置已传分片；最后一片、清单、列目录、描述文件回读、end 和检查走正式处理器。
func TestDAVCompletionScale(t *testing.T) {
	count, history := 16, 4
	if os.Getenv("MIBACK_METADATA") == "1" {
		count, history = 44800, 1000
	}
	root := t.TempDir()
	davFS.mu.Lock()
	prev := davFS.root
	davFS.root = root
	davFS.mu.Unlock()
	defer func() { davFS.mu.Lock(); davFS.root = prev; davFS.mu.Unlock() }()
	cfg := &Config{User: "test", Pass: "local"}
	require := func(err error) {
		t.Helper()
		if err != nil {
			t.Fatal(err)
		}
	}
	const rel = "MIUI/backup/20261215_170000"
	const name = "scale.bak"
	dir := filepath.Join(root, rel)
	start := time.Now()
	require(os.MkdirAll(dir, 0700))
	descriptor := []byte("<backup><bakFile>scale.bak</bakFile></backup>")
	payload := []byte("x")
	for i := 0; i < history; i++ {
		sibling := filepath.Join(filepath.Dir(dir), time.Unix(int64(i), 0).UTC().Format("20060102_150405"))
		require(os.Mkdir(sibling, 0700))
		require(os.WriteFile(filepath.Join(sibling, name), payload, 0600))
		require(os.WriteFile(filepath.Join(sibling, "descript.xml"), descriptor, 0600))
		require(os.WriteFile(filepath.Join(sibling, "end"), nil, 0600))
	}
	m := partManifest{Version: 2, Name: name, Size: int64(count), ChunkSize: 1, Parts: count, ChecksumAlgorithm: "SHA-256"}
	digest := fmt.Sprintf("%x", sha256.Sum256(payload))
	part := func(i int) string { return fmt.Sprintf("%s.part%05d", name, i) }
	for i := 0; i < count; i++ {
		m.Checksums = append(m.Checksums, digest)
		if i < count-1 {
			require(os.WriteFile(filepath.Join(dir, part(i)), payload, 0600))
		}
	}
	data, err := json.Marshal(m)
	require(err)
	t.Logf("预置 %d 个历史目录，%d 片，清单 %d 字节，耗时 %v", history, count, len(data), time.Since(start))
	dav := func(method, file string, body []byte, code int) []byte {
		t.Helper()
		r := httptest.NewRequest(method, "/dav/"+rel+"/"+file, bytes.NewReader(body))
		r.SetBasicAuth(cfg.User, cfg.Pass)
		w := httptest.NewRecorder()
		davHandler(w, r, cfg)
		if w.Code != code {
			t.Fatalf("%s %s HTTP %d", method, file, w.Code)
		}
		return w.Body.Bytes()
	}
	check := func(status, phase string, parts, issues int, end bool) sessionSummary {
		t.Helper()
		start := time.Now()
		r := httptest.NewRequest("GET", "http://127.0.0.1/api/sessions", nil)
		r.RemoteAddr = "127.0.0.1:12345"
		w := httptest.NewRecorder()
		controlHandler(w, r, cfg)
		if w.Code != 200 {
			t.Fatal(w.Code)
		}
		var response struct {
			Sessions []sessionSummary
			Warnings []string
		}
		require(json.Unmarshal(w.Body.Bytes(), &response))
		if len(response.Warnings) > 0 || len(response.Sessions) != history+1 {
			t.Fatalf("目录数 %d，警告 %v", len(response.Sessions), response.Warnings)
		}
		var current sessionSummary
		for _, s := range response.Sessions {
			if s.Dir == rel {
				current = s
				continue
			}
			if s.Status != "结构完整" || s.Phase != "已收尾" || s.IssueCount != 0 {
				t.Fatalf("历史异常 %+v", s)
			}
		}
		if current.Status != status || current.Phase != phase || current.Parts != parts || current.IssueCount != issues || current.End != end || !current.Descriptor || current.Manifests != 1 || current.Active {
			t.Fatalf("期望 %s %s，得到 %+v", status, phase, current)
		}
		t.Logf("%s，%s，检查 %d 个会话耗时 %v", status, phase, len(response.Sessions), time.Since(start))
		return current
	}
	last := part(count - 1)
	dav("PUT", last, payload, 201)
	dav("PUT", name+inspectSuffix, data, 201)
	start = time.Now()
	listing := dav("PROPFIND", "", nil, 207)
	if bytes.Count(listing, []byte("<D:response>")) != count+2 || !bytes.Contains(listing, []byte(last)) {
		t.Fatal("分片目录不完整")
	}
	t.Logf("PROPFIND %d 字节，耗时 %v", len(listing), time.Since(start))
	dav("PUT", "descript.xml", descriptor, 201)
	if !bytes.Equal(dav("GET", "descript.xml", nil, 200), descriptor) {
		t.Fatal("描述文件回读不一致")
	}
	check("等待收尾", "等待 end", count, 1, false)
	dav("PUT", "end", payload, 201)
	check("数据异常", "收尾异常", count, 1, true)
	require(os.Remove(filepath.Join(dir, last)))
	dav("PUT", "end", nil, 201)
	bad := check("存在缺失", "收尾异常", count-1, 1, true)
	if len(bad.Mergeable) != 0 || len(bad.Verifiable) != 0 || !strings.Contains(strings.Join(bad.Issues, ","), last) {
		t.Fatal(bad)
	}
	dav("PUT", last, payload, 201)
	dav("PUT", "end", nil, 201)
	ok := check("结构完整", "已收尾", count, 0, true)
	if len(ok.Mergeable) != 1 || ok.Mergeable[0] != name || len(ok.Verifiable) != 1 || ok.Verifiable[0] != name || ok.StaleTemps != 0 {
		t.Fatal(ok)
	}
}
