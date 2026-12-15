package main

import (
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

func mergeFixture(t *testing.T, v int) (root, rel string) {
	t.Helper()
	root = filepath.Join(t.TempDir(), "backup")
	rel = "会话/微信.bak"
	path := filepath.Join(root, rel)
	if err := os.MkdirAll(filepath.Dir(path), 0700); err != nil {
		t.Fatal(err)
	}
	m := partManifest{Version: v, Name: filepath.Base(rel), Size: 7, Parts: 2, ChunkSize: 4}
	for i, data := range []string{"abcd", "xyz"} {
		if err := os.WriteFile(fmt.Sprintf("%s.part%05d", path, i), []byte(data), 0600); err != nil {
			t.Fatal(err)
		}
		if v == 2 {
			m.ChecksumAlgorithm = "SHA-256"
			m.Checksums = append(m.Checksums, fmt.Sprintf("%x", sha256.Sum256([]byte(data))))
		}
	}
	payload, err := json.Marshal(m)
	if err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(path+inspectSuffix, payload, 0600); err != nil {
		t.Fatal(err)
	}
	return root, rel
}

func TestMergePreservesInputs(t *testing.T) {
	for _, v := range []int{1, 2} {
		root, rel := mergeFixture(t, v)
		done := int64(0)
		update := func(_ string, n, total int64) {
			if n < done || total != 7 {
				t.Fatal(n, total)
			}
			done = n
		}
		if err := processParts(root, rel, false, update); err != nil {
			t.Fatal(err)
		}
		final := filepath.Join(root+"-merged", rel)
		if payload, err := os.ReadFile(final); err != nil || string(payload) != "abcdxyz" || done != 7 {
			t.Fatalf("合并失败 %q %d %v", payload, done, err)
		}
		files, err := os.ReadDir(filepath.Dir(filepath.Join(root, rel)))
		if err != nil || len(files) != 3 {
			t.Fatalf("原始文件变化 %v %v", files, err)
		}
		before, err := os.Stat(final)
		if err != nil {
			t.Fatal(err)
		}
		var status string
		if err := processParts(root, rel, false, func(s string, n, total int64) { status, done = s, n }); err != nil {
			t.Fatal(err)
		}
		if !sameMergeInput(final, before) || (v == 1 && (status != "副本已存在，清单无哈希，未校验" || done != 0)) || (v == 2 && (status != "副本已存在，校验一致" || done != 7)) {
			t.Fatal("重复输出处理异常", v, status, done)
		}
	}
}

func TestMergeRejectBadInput(t *testing.T) {
	for _, scenario := range []string{"missing", "short", "corrupt", "changed", "exists"} {
		t.Run(scenario, func(t *testing.T) {
			root, rel := mergeFixture(t, 2)
			second := filepath.Join(root, rel) + ".part00001"
			final := filepath.Join(root+"-merged", rel)
			switch scenario {
			case "missing":
				if err := os.Remove(second); err != nil {
					t.Fatal(err)
				}
			case "short", "corrupt":
				data := "xx"
				if scenario == "corrupt" {
					data = "xxx"
				}
				if err := os.WriteFile(second, []byte(data), 0600); err != nil {
					t.Fatal(err)
				}
			}
			err := processParts(root, rel, false, func(_ string, n, total int64) {
				if n != total {
					return
				}
				if scenario == "exists" {
					if err := os.WriteFile(final, []byte("keep"), 0600); err != nil {
						t.Fatal(err)
					}
				}
				if scenario == "changed" {
					if err := os.WriteFile(second, []byte("replaced"), 0600); err != nil {
						t.Fatal(err)
					}
				}
			})
			if err == nil {
				t.Fatal("合并应失败")
			}
			if scenario == "corrupt" && !strings.Contains(err.Error(), "SHA-256") {
				t.Fatal(err)
			}
			files, err := os.ReadDir(filepath.Dir(final))
			if err != nil {
				t.Fatal(err)
			}
			if scenario == "exists" {
				data, err := os.ReadFile(final)
				if err != nil || string(data) != "keep" || len(files) != 1 {
					t.Fatalf("同名文件被覆盖 %q %v %v", data, files, err)
				}
			} else if len(files) != 0 {
				t.Fatalf("残留文件 %v", files)
			}
		})
	}
}

func TestMergeControl(t *testing.T) {
	root, rel := mergeFixture(t, 2)
	davFS.mu.Lock()
	old := davFS.root
	davFS.root = root
	davFS.mu.Unlock()
	defer func() { davFS.mu.Lock(); davFS.root = old; davFS.mu.Unlock() }()
	call := func(method, body string, want int) *httptest.ResponseRecorder {
		rec := httptest.NewRecorder()
		mergeHandler(rec, httptest.NewRequest(method, "/api/merge", strings.NewReader(body)))
		if rec.Code != want {
			t.Fatalf("得到 %d %s", rec.Code, rec.Body.String())
		}
		return rec
	}
	call("POST", `{"dir":"..","name":"x.bak"}`, 400)
	call("POST", `{"dir":"会话","name":"微信.bak"}`, 202)
	wait := func(status string) {
		for deadline := time.Now().Add(5 * time.Second); time.Now().Before(deadline); {
			var state struct {
				Last, Current *mergeJob
				Queued        int
			}
			rec := call("GET", "", 200)
			if err := json.Unmarshal(rec.Body.Bytes(), &state); err != nil {
				t.Fatal(err)
			}
			if state.Last != nil && state.Last.Path == rel && state.Current == nil && state.Queued == 0 && state.Last.Status == status {
				return
			}
			time.Sleep(time.Millisecond * 10)
		}
		t.Fatal("合并队列超时", status)
	}
	wait("已合并")
	autoMerge(filepath.Join(root, rel) + inspectSuffix)
	wait("副本已存在，校验一致")
	final := filepath.Join(root+"-merged", rel)
	if err := os.WriteFile(final, []byte("abcdxyZ"), 0600); err != nil {
		t.Fatal(err)
	}
	autoMerge(filepath.Join(root, rel) + inspectSuffix)
	wait("副本冲突")
	if data, err := os.ReadFile(final); err != nil || string(data) != "abcdxyZ" {
		t.Fatal("冲突副本被覆盖", err)
	}
}

func TestExistingExportChangedDuringCheck(t *testing.T) {
	root, rel := mergeFixture(t, 2)
	if err := processParts(root, rel, false, func(string, int64, int64) {}); err != nil {
		t.Fatal(err)
	}
	err := processParts(root, rel, false, func(status string, n, total int64) {
		if status == "校验已有副本" && n == total {
			if err := os.WriteFile(filepath.Join(root, rel)+inspectSuffix, []byte("{}"), 0600); err != nil {
				t.Fatal(err)
			}
		}
	})
	if err == nil || !strings.Contains(err.Error(), "清单变化") {
		t.Fatal(err)
	}
}
