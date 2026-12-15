package main

import (
	"fmt"
	"net/http/httptest"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

func receiverRootForTest(t *testing.T) string {
	root := t.TempDir()
	davFS.mu.Lock()
	old := davFS.root
	davFS.root = root
	davFS.mu.Unlock()
	t.Cleanup(func() { davFS.mu.Lock(); davFS.root = old; davFS.mu.Unlock() })
	return root
}

func TestSweepReceiverTemps(t *testing.T) {
	root := receiverRootForTest(t)
	cmd := exec.Command(os.Args[0], "-test.run=^$")
	if err := cmd.Run(); err != nil {
		t.Fatal(err)
	}
	suffix := fmt.Sprintf(".mibackpart.%d.42", cmd.Process.Pid)
	now := time.Now()
	dir := filepath.Join(root, "手机", "20261215_000000")
	if err := os.MkdirAll(dir, 0700); err != nil {
		t.Fatal(err)
	}
	files := []string{"a.bak.part00001" + suffix, "descript.xml" + suffix, "end" + suffix, "a.bak.part00001", "a.bak.mibak.json", "notes.txt" + suffix, "a.bak" + suffix + ".keep", fmt.Sprintf("a.bak.mibackpart.%d.1", os.Getpid()), "a.bak.mibackpart.999999999999.1"}
	for i, name := range files {
		path := filepath.Join(dir, name)
		if err := os.WriteFile(path, []byte("123"), 0600); err != nil {
			t.Fatal(err)
		}
		old := now.Add(-25 * time.Hour)
		if i == 2 {
			old = now.Add(-23 * time.Hour)
		}
		if err := os.Chtimes(path, old, old); err != nil {
			t.Fatal(err)
		}
	}
	finish := beginSessionPUT(filepath.Join(dir, "a.bak"))
	if got := sweepReceiverTemps(root, now); got != (sessionCleanup{}) {
		t.Fatal(got)
	}
	finish(true)
	if got := sweepReceiverTemps(root, now); got != (sessionCleanup{Removed: 2, Bytes: 6}) {
		t.Fatal(got)
	}
	if got := sweepReceiverTemps(root, now); got != (sessionCleanup{}) {
		t.Fatal(got)
	}
	for i, name := range files {
		_, err := os.Stat(filepath.Join(dir, name))
		if (i < 2 && !os.IsNotExist(err)) || (i >= 2 && err != nil) {
			t.Fatal(name, err)
		}
	}
}

func TestReceiverTempCollision(t *testing.T) {
	root := receiverRootForTest(t)
	existing := filepath.Join(root, fmt.Sprintf("a.bak.mibackpart.%d.%d", os.Getpid(), atomic.LoadUint64(&tmpSeq)+1))
	if err := os.WriteFile(existing, []byte("keep"), 0600); err != nil {
		t.Fatal(err)
	}
	c := &Config{Root: root, User: "tester", Pass: "local"}
	r := httptest.NewRequest("PUT", "/dav/a.bak", strings.NewReader("new"))
	r.SetBasicAuth(c.User, c.Pass)
	w := httptest.NewRecorder()
	davHandler(w, r, c)
	if w.Code != 201 {
		t.Fatal(w.Code)
	}
	for path, want := range map[string]string{existing: "keep", filepath.Join(root, "a.bak"): "new"} {
		if data, err := os.ReadFile(path); err != nil || string(data) != want {
			t.Fatal(path, err)
		}
	}
}
