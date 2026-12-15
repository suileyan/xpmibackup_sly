package main

import (
	"errors"
	"os"
	"os/exec"
	"path/filepath"
	"sync"
	"testing"
	"time"
)

func TestMergeJournalRestart(t *testing.T) {
	const key = "MIBACK_MERGE_RESTART_FIXTURE"
	if base := os.Getenv(key); base != "" {
		root := filepath.Join(base, "backup")
		active, err := newMergeJob(root, "会话/微信.bak", false)
		if err != nil {
			t.Fatal(err)
		}
		q := mergeQueue{journalDir: base, current: active}
		if err = q.submit(root, "会话/微信.bak", true); err != nil {
			t.Fatal(err)
		}
		if err = q.submit(root, "下一次/微信.bak", false); err != nil {
			t.Fatal(err)
		}
		err = q.process(active, func(_ string, done, _ int64) {
			if done > 0 {
				os.Exit(22)
			}
		})
		t.Fatalf("未能模拟进程中断 %v", err)
	}
	root, rel := mergeFixture(t, 2)
	base := filepath.Dir(root)
	if err := os.Mkdir(filepath.Join(root, "下一次"), 0700); err != nil {
		t.Fatal(err)
	}
	for _, suffix := range []string{inspectSuffix, ".part00000", ".part00001"} {
		data, err := os.ReadFile(filepath.Join(root, rel) + suffix)
		if err != nil {
			t.Fatal(err)
		}
		if err = os.WriteFile(filepath.Join(root, "下一次/微信.bak")+suffix, data, 0600); err != nil {
			t.Fatal(err)
		}
	}
	cmd := exec.Command(os.Args[0], "-test.run=^TestMergeJournalRestart$")
	cmd.Env = append(os.Environ(), key+"="+base)
	var exit *exec.ExitError
	if out, err := cmd.CombinedOutput(); !errors.As(err, &exit) || exit.ExitCode() != 22 {
		t.Fatalf("%v %s", err, out)
	}
	dir := filepath.Dir(filepath.Join(root+"-merged", rel))
	leftovers, err := os.ReadDir(dir)
	if err != nil || len(leftovers) != 1 || !mergeTempName.MatchString(leftovers[0].Name()) {
		t.Fatal(err, leftovers)
	}
	other := filepath.Join(dir, ".miback-00000000000000000000.merging")
	if err = os.WriteFile(other, []byte("keep"), 0600); err != nil {
		t.Fatal(err)
	}
	q := mergeQueue{journalDir: base}
	q.start(root + "-other")
	if _, err = os.Stat(q.journal(root)); err != nil {
		t.Fatal(err)
	}
	var wg sync.WaitGroup
	for i := 0; i < 8; i++ {
		wg.Add(1)
		go func() { defer wg.Done(); q.start(root) }()
	}
	wg.Wait()
	for until := time.Now().Add(10 * time.Second); ; {
		q.mu.Lock()
		idle := q.current == nil && len(q.pending) == 0
		last := q.last
		q.mu.Unlock()
		if idle {
			if last == nil || last.Status != "已合并" || last.Path != "下一次/微信.bak" {
				t.Fatalf("%+v", last)
			}
			break
		}
		if time.Now().After(until) {
			t.Fatal("恢复超时")
		}
		time.Sleep(10 * time.Millisecond)
	}
	for _, name := range []string{rel, "下一次/微信.bak"} {
		if b, err := os.ReadFile(filepath.Join(root+"-merged", name)); err != nil || string(b) != "abcdxyz" {
			t.Fatalf("%s %q %v", name, b, err)
		}
	}
	for _, path := range []string{q.journal(root), filepath.Join(dir, leftovers[0].Name())} {
		if _, err = os.Stat(path); !os.IsNotExist(err) {
			t.Fatal(path, err)
		}
	}
	if b, err := os.ReadFile(other); err != nil || string(b) != "keep" {
		t.Fatal(err, string(b))
	}
}

func TestMergeJournalErrors(t *testing.T) {
	root, rel := mergeFixture(t, 2)
	q := mergeQueue{journalDir: filepath.Join(t.TempDir(), "missing")}
	if err := q.submit(root, rel, false); err == nil || len(q.pending) != 0 {
		t.Fatal("无法持久化时不应接收任务")
	}
	for _, input := range []string{"[", `[{"path":"../a.bak"}]`, `[{"path":"a.bak","temp":"x.bak"}]`, `[{"path":"a.bak"},{"path":"a.bak"}]`} {
		bad := mergeQueue{journalDir: t.TempDir()}
		if err := os.WriteFile(bad.journal(root), []byte(input), 0600); err != nil {
			t.Fatal(err)
		}
		if err := bad.submit(root, rel, false); err == nil {
			t.Fatal(input)
		}
		if b, err := os.ReadFile(bad.journal(root)); err != nil || string(b) != input {
			t.Fatal(input, err)
		}
	}
}
