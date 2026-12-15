package main

import (
	"encoding/json"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestDeepVerifyControl(t *testing.T) {
	root, rel := mergeFixture(t, 2)
	davFS.mu.Lock()
	old := davFS.root
	davFS.root = root
	davFS.mu.Unlock()
	defer func() { davFS.mu.Lock(); davFS.root = old; davFS.mu.Unlock() }()
	reports, _ := inspectBackups(root)
	if len(reports) != 1 || len(reports[0].Verifiable) != 1 || reports[0].Verifiable[0] != filepath.Base(rel) {
		t.Fatal(reports)
	}
	call := func(method string, guard bool, code int) *httptest.ResponseRecorder {
		r := httptest.NewRequest(method, "http://127.0.0.1/api/verify", strings.NewReader(`{"dir":"会话","name":"微信.bak"}`))
		r.RemoteAddr = "127.0.0.1:31337"
		if guard {
			r.Header.Set(controlHeader, "1")
		}
		w := httptest.NewRecorder()
		controlHandler(w, r, &Config{Root: root})
		if w.Code != code {
			t.Fatalf("%d %s", w.Code, w.Body.String())
		}
		return w
	}
	call("POST", false, 403)
	run := func() mergeJob {
		call("POST", true, 202)
		for deadline := time.Now().Add(5 * time.Second); ; {
			var state struct {
				Last, Current *mergeJob
				Queued        int
			}
			if err := json.Unmarshal(call("GET", false, 200).Body.Bytes(), &state); err != nil {
				t.Fatal(err)
			}
			if state.Current == nil && state.Queued == 0 && state.Last != nil {
				return *state.Last
			}
			if time.Now().After(deadline) {
				t.Fatal("校验任务超时")
			}
			time.Sleep(time.Millisecond * 10)
		}
	}
	if j := run(); j.Status != "分片 SHA-256 校验通过" || j.Output != "" || j.Path != rel || !j.VerifyOnly || j.Done != 7 || j.Total != 7 || j.Error != "" {
		t.Fatal(j)
	}
	if err := os.WriteFile(filepath.Join(root, rel)+".part00001", []byte("bad"), 0600); err != nil {
		t.Fatal(err)
	}
	if j := run(); j.Status != "深度校验失败" || j.Done != 4 || !strings.Contains(j.Error, "第 1 片 SHA-256 不符") {
		t.Fatal(j)
	}
	if _, err := os.Stat(root + "-merged"); !os.IsNotExist(err) {
		t.Fatal("校验不应创建导出目录", err)
	}
}

func TestDeepVerifyRejectsUnverifiable(t *testing.T) {
	root, rel := mergeFixture(t, 1)
	reports, _ := inspectBackups(root)
	if len(reports) != 1 || len(reports[0].Verifiable) > 0 {
		t.Fatal(reports)
	}
	if err := processParts(root, rel, true, func(string, int64, int64) {}); err == nil || !strings.Contains(err.Error(), "清单没有 SHA-256") {
		t.Fatal(err)
	}
	root, rel = mergeFixture(t, 2)
	err := processParts(root, rel, true, func(status string, n, total int64) {
		if status != "深度校验中" {
			t.Fatal(status)
		}
		if n == total {
			if err := os.Remove(filepath.Join(root, rel) + ".part00000"); err != nil {
				t.Fatal(err)
			}
		}
	})
	if err == nil || !strings.Contains(err.Error(), "读取期间变化") {
		t.Fatal(err)
	}
}
