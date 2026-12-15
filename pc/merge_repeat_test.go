package main

import (
	"crypto/sha256"
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func replaceMergeFixture(t *testing.T, path string, data []byte) {
	t.Helper()
	if err := os.WriteFile(path+".new", data, 0600); err != nil {
		t.Fatal(err)
	}
	if err := os.Rename(path+".new", path); err != nil {
		t.Fatal(err)
	}
}

func TestMergeRetransmittedManifest(t *testing.T) {
	for _, scenario := range []string{"merge", "verify", "existing", "changed", "part"} {
		t.Run(scenario, func(t *testing.T) {
			root, rel := mergeFixture(t, 2)
			manifest := filepath.Join(root, rel) + inspectSuffix
			data, err := os.ReadFile(manifest)
			if err != nil {
				t.Fatal(err)
			}
			if scenario == "existing" {
				if err = processParts(root, rel, false, func(string, int64, int64) {}); err != nil {
					t.Fatal(err)
				}
			}
			replaced := false
			err = processParts(root, rel, scenario == "verify", func(_ string, n, total int64) {
				if n != total || replaced {
					return
				}
				replaced = true
				if scenario == "changed" {
					m, err := readPartManifest(manifest)
					if err != nil {
						t.Fatal(err)
					}
					m.Checksums[1] = m.Checksums[0]
					data, err = json.Marshal(m)
					if err != nil {
						t.Fatal(err)
					}
				} else {
					data = append([]byte(`{"createdTime":123,`), data[1:]...)
				}
				replaceMergeFixture(t, manifest, data)
				if scenario == "part" {
					replaceMergeFixture(t, filepath.Join(root, rel)+".part00000", []byte("abcd"))
				}
			})
			if !replaced {
				t.Fatal("未执行重传")
			}
			if scenario == "changed" || scenario == "part" {
				if err == nil || !strings.Contains(err.Error(), "变化") {
					t.Fatal(err)
				}
				if _, err = os.Stat(filepath.Join(root+"-merged", rel)); !os.IsNotExist(err) {
					t.Fatal("错误发布副本")
				}
			} else if err != nil {
				t.Fatal(err)
			}
		})
	}
}

func TestMergeOverlapRequests(t *testing.T) {
	for _, changed := range []bool{false, true} {
		root, rel := mergeFixture(t, 2)
		j, err := newMergeJob(root, rel, false)
		if err != nil {
			t.Fatal(err)
		}
		q := mergeQueue{journalDir: t.TempDir(), pending: []*mergeJob{j}}
		checks := 0
		// 在读出清单之后、开始写入前模拟新的自动请求。
		q.freeSpace = func(string) (uint64, error) {
			checks++
			if checks == 1 {
				name := filepath.Join(root, rel) + inspectSuffix
				m, err := readPartManifest(name)
				if err != nil {
					t.Fatal(err)
				}
				if changed {
					replaceMergeFixture(t, filepath.Join(root, rel)+".part00001", []byte("new"))
					m.Checksums[1] = fmt.Sprintf("%x", sha256.Sum256([]byte("new")))
				}
				b, err := json.Marshal(m)
				if err != nil {
					t.Fatal(err)
				}
				replaceMergeFixture(t, name, b)
				if err = q.submit(root, rel, false); err == nil {
					t.Fatal("手工重复提交应提示正在执行")
				}
				for i := 0; i < 5; i++ {
					if err = q.enqueue(root, rel, false, true); err != nil {
						t.Fatal(err)
					}
				}
			}
			return 1 << 30, nil
		}
		q.run()
		want, runs := "abcdxyz", 1
		if changed {
			want, runs = "abcdnew", 2
		}
		b, err := os.ReadFile(j.Output)
		if err != nil || string(b) != want || checks != runs || q.last.Status != "已合并" {
			t.Fatalf("%s checks=%d status=%s err=%v", b, checks, q.last.Status, err)
		}
	}
}
