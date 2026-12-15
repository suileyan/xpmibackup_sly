package main

import (
	"bytes"
	"crypto/sha256"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"testing"
	"time"
)

// 在临时目录和回环随机端口运行真实 HTTP 传输。默认跑小样本。
// 完整压力测试：MIBACK_STRESS=1 go test -count=1 -run TestDAVStress -timeout 20m .
func TestDAVStress(t *testing.T) {
	count, single := 32, int64(2<<20)
	if os.Getenv("MIBACK_STRESS") == "1" {
		count, single = 11200, (1<<30)+123
	}
	if os.Getenv("MIBACK_SOAK") == "1" {
		single = (2 << 30) + 123
	}
	dir := t.TempDir()
	davFS.mu.Lock()
	oldRoot := davFS.root
	davFS.root = dir
	davFS.mu.Unlock()
	oldLive := live
	live = newLiveTracker()
	defer func() {
		live = oldLive
		davFS.mu.Lock()
		davFS.root = oldRoot
		davFS.mu.Unlock()
	}()
	cfg := &Config{User: "test", Pass: "local"}
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { davHandler(w, r, cfg) }))
	defer server.Close()
	client := server.Client()
	client.Timeout = 3 * time.Minute
	const session = "20261215_123456"
	request := func(method, path string, body io.Reader, status int, w io.Writer) error {
		req, err := http.NewRequest(method, server.URL+"/dav/"+session+"/"+path, body)
		if err != nil {
			return err
		}
		req.SetBasicAuth(cfg.User, cfg.Pass)
		resp, err := client.Do(req)
		if err != nil {
			return err
		}
		defer resp.Body.Close()
		if resp.StatusCode != status {
			return fmt.Errorf("%s %s: %s", method, path, resp.Status)
		}
		_, err = io.Copy(w, resp.Body)
		return err
	}
	require := func(err error) {
		t.Helper()
		if err != nil {
			t.Fatal(err)
		}
	}
	put := func(name string, contents []byte) {
		t.Helper()
		require(request("PUT", name, bytes.NewReader(contents), 201, io.Discard))
	}
	read := func(name string) string {
		t.Helper()
		var buf bytes.Buffer
		require(request("GET", name, nil, 200, &buf))
		return buf.String()
	}

	// 中断一个已经开始接收的覆盖写，等待服务端收回临时文件，再检查旧文件和重试结果。
	const target = "retry.bak"
	put(target, []byte("original"))
	r, w := io.Pipe()
	defer r.Close()
	defer w.Close()
	failed := make(chan error, 1)
	go func() { failed <- request("PUT", target, r, 201, io.Discard) }()
	_, err := w.Write(make([]byte, 512<<10))
	require(err)
	waitFor := func(want bool) {
		t.Helper()
		deadline := time.Now().Add(10 * time.Second)
		for time.Now().Before(deadline) {
			matches, err := filepath.Glob(filepath.Join(dir, session, target+".mibackpart.*"))
			require(err)
			if (len(matches) > 0) == want {
				return
			}
			time.Sleep(10 * time.Millisecond)
		}
		t.Fatalf("temp file existence did not become %v", want)
	}
	waitFor(true)
	require(w.CloseWithError(errors.New("interrupted transfer")))
	if <-failed == nil {
		t.Fatal("interrupted PUT succeeded")
	}
	waitFor(false)
	if read(target) != "original" {
		t.Fatal("interrupted PUT damaged existing data")
	}
	put(target, []byte("retry"))
	if read(target) != "retry" {
		t.Fatal("retry not committed")
	}

	// 持续流式读写，校验下载数据，内存占用与文件大小无关。
	want, got := sha256.New(), sha256.New()
	require(request("PUT", "large.bak", io.TeeReader(io.LimitReader(stressBytes{}, single), want), 201, io.Discard))
	require(request("GET", "large.bak", nil, 200, got))
	if !bytes.Equal(want.Sum(nil), got.Sum(nil)) {
		t.Fatal("large file digest mismatch")
	}
	require(request("DELETE", "large.bak", nil, 204, io.Discard))

	// 多个并行连接交错上传，分片按编号填入不同内容，最后一片较短。
	const chunk = 4096
	payload := func(i int) []byte {
		n := chunk
		if i == count-1 {
			n = 23
		}
		return bytes.Repeat([]byte(fmt.Sprintf("%08d", i)), chunk/8)[:n]
	}
	name := func(i int) string { return fmt.Sprintf("media.bak.part%05d", i) }
	const workers = 4
	done := make(chan error, workers)
	for k := 0; k < workers; k++ {
		go func(start int) {
			for i := start; i < count; i += workers {
				if err := request("PUT", name(i), bytes.NewReader(payload(i)), 201, io.Discard); err != nil {
					done <- err
					return
				}
			}
			done <- nil
		}(k)
	}
	var errs []error
	for k := 0; k < workers; k++ {
		errs = append(errs, <-done)
	}
	require(errors.Join(errs...))
	for i := 0; i < count; i++ {
		data, err := os.ReadFile(filepath.Join(dir, session, name(i)))
		require(err)
		if !bytes.Equal(data, payload(i)) {
			t.Fatalf("part %d altered", i)
		}
	}
	require(request("HEAD", "end", nil, 404, io.Discard))
	manifest, err := json.Marshal(map[string]any{"version": 1, "name": "media.bak", "parts": count, "chunkSize": chunk, "size": (count-1)*chunk + 23})
	require(err)
	put("media.bak.mibak.json", manifest)
	put("descript.xml", []byte("<backup/>"))
	put("end", nil)
	if read("media.bak.mibak.json") != string(manifest) || read("descript.xml") != "<backup/>" || read("end") != "" {
		t.Fatal("metadata mismatch")
	}
	entries, err := os.ReadDir(filepath.Join(dir, session))
	require(err)
	for _, e := range entries {
		if strings.Contains(e.Name(), ".mibackpart.") {
			t.Fatal("leftover", e.Name())
		}
	}
	if len(entries) != count+4 {
		t.Fatalf("unexpected file count: %d", len(entries))
	}
	if len(live.snapshot()["active"].([]liveTransfer)) != 0 {
		t.Fatal("unfinished transfers")
	}
	t.Logf("verified %d bytes streamed both directions and %d concurrent PUT parts (%d workers)", single, count, workers)
}

type stressBytes struct{}

func (stressBytes) Read(p []byte) (int, error) {
	for i := range p {
		p[i] = byte(i)
	}
	return len(p), nil
}

// MIBACK_SOAK=1 go test -run TestDAVSoak -v -count=1 -timeout 1h .
// 每轮独立目录，子测试结束即回收，避免按轮数累积磁盘占用。
func TestDAVSoak(t *testing.T) {
	if os.Getenv("MIBACK_SOAK") != "1" {
		t.Skip("opt-in")
	}
	t.Setenv("MIBACK_STRESS", "0")
	baseline := runtime.NumGoroutine()
	var initial uint64
	for i := 0; i < 20; i++ {
		if !t.Run(fmt.Sprintf("cycle%02d", i), TestDAVStress) {
			return
		}
		runtime.GC()
		var m runtime.MemStats
		runtime.ReadMemStats(&m)
		if i == 0 {
			initial = m.HeapAlloc
		}
		t.Logf("goroutines=%d heap=%d", runtime.NumGoroutine(), m.HeapAlloc)
		if runtime.NumGoroutine() > baseline+16 || m.HeapAlloc > initial+64<<20 {
			t.Fatal("resource growth after cleanup")
		}
	}
}
