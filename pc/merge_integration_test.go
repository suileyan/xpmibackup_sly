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

func TestMergeToggleAndManifestPUT(t *testing.T) {
	// go test 把配置放在其临时二进制旁。独占创建，仅清理本测试新建的文件。
	f, err := os.OpenFile(configPath(), os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
	if os.IsExist(err) {
		t.Skip("不覆盖已有配置")
	}
	if err != nil {
		t.Fatal(err)
	}
	defer os.Remove(f.Name())
	if err := f.Close(); err != nil {
		t.Fatal(err)
	}
	root := filepath.Join(t.TempDir(), "backup")
	davFS.mu.Lock()
	old := davFS.root
	davFS.root = root
	davFS.mu.Unlock()
	defer func() { davFS.mu.Lock(); davFS.root = old; davFS.mu.Unlock() }()
	c := &Config{Root: root, User: "test", Pass: "local"}
	control := func(method, url, body string) *httptest.ResponseRecorder {
		t.Helper()
		r := httptest.NewRequest(method, "http://127.0.0.1"+url, strings.NewReader(body))
		r.RemoteAddr = "127.0.0.1:12345"
		r.Header.Set(controlHeader, "1")
		r.Header.Set("Content-Type", "application/json")
		w := httptest.NewRecorder()
		controlHandler(w, r, c)
		if w.Code < 200 || w.Code >= 300 {
			t.Fatalf("%s %d %s", url, w.Code, w.Body.String())
		}
		return w
	}
	control("POST", "/api/merge/auto", `{"enabled":true}`)
	c = loadConfig()
	if c.Root != root || !c.AutoMerge {
		t.Fatal("自动合并设置未持久化")
	}
	const rel = "20261215_120000/app.bak"
	put := func(suffix, data string) {
		t.Helper()
		r := httptest.NewRequest("PUT", "/dav/"+rel+suffix, strings.NewReader(data))
		r.SetBasicAuth("test", "local")
		w := httptest.NewRecorder()
		davHandler(w, r, c)
		if w.Code != 201 {
			t.Fatalf("PUT %s %d %s", suffix, w.Code, w.Body.String())
		}
	}
	put(".part00001", "x")
	put(".part00000", "abcd")
	put(inspectSuffix, `{"version":1,"name":"app.bak","size":5,"chunkSize":4,"parts":2}`)
	final := filepath.Join(root+"-merged", rel)
	for deadline := time.Now().Add(5 * time.Second); ; {
		var state struct{ Last *mergeJob }
		if err := json.Unmarshal(control("GET", "/api/merge", "").Body.Bytes(), &state); err != nil {
			t.Fatal(err)
		}
		if state.Last != nil && state.Last.Output == final {
			if state.Last.Status != "已合并" || state.Last.Done != 5 || state.Last.Total != 5 {
				t.Fatalf("队列结果异常 %+v", state.Last)
			}
			break
		}
		if time.Now().After(deadline) {
			t.Fatal("上传清单后未完成自动合并")
		}
		time.Sleep(10 * time.Millisecond)
	}
	if data, err := os.ReadFile(final); err != nil || string(data) != "abcdx" {
		t.Fatalf("导出文件 %q %v", data, err)
	}
	control("POST", "/api/merge/auto", `{"enabled":false}`)
	if loadConfig().AutoMerge {
		t.Fatal("无法关闭自动合并")
	}
}
