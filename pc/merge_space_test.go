package main

import (
	"errors"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestMergeSpace(t *testing.T) {
	root, rel := mergeFixture(t, 2)
	final := filepath.Join(root+"-merged", rel)
	var free uint64 = 64<<20 + 7
	q := mergeQueue{journalDir: t.TempDir(), freeSpace: func(dir string) (uint64, error) {
		if dir != filepath.Dir(final) {
			t.Fatal("目标卷错误", dir)
		}
		return free, nil
	}}
	if msg, err := q.estimate(root, rel); err != nil || !strings.Contains(msg, "预留") {
		t.Fatal(msg, err)
	}
	free--
	if _, err := q.estimate(root, rel); !errors.Is(err, errMergeSpace) || !strings.Contains(err.Error(), "至少 1 B") {
		t.Fatal(err)
	}
	j, err := newMergeJob(root, rel, false)
	if err != nil {
		t.Fatal(err)
	}
	q.pending = []*mergeJob{j}
	q.run()
	if q.last.Status != "空间不足" || !strings.Contains(q.spaceWarning, final) {
		t.Fatal(q.last, q.spaceWarning)
	}
	if entries, err := os.ReadDir(filepath.Dir(final)); err != nil || len(entries) != 0 {
		t.Fatal(entries, err)
	}
	if err = os.WriteFile(final, []byte("abcdxyz"), 0600); err != nil {
		t.Fatal(err)
	}
	q.freeSpace = func(string) (uint64, error) { t.Fatal("无需写入时不应检查剩余空间"); return 0, nil }
	if _, err = q.estimate(root, rel); err != nil {
		t.Fatal(err)
	}
	for _, verify := range []bool{true, false} {
		j, err = newMergeJob(root, rel, verify)
		if err != nil {
			t.Fatal(err)
		}
		if err = q.process(j, func(string, int64, int64) {}); err != nil {
			t.Fatal(err)
		}
	}
}
func TestMergeSpaceConcurrentConsumption(t *testing.T) {
	q := mergeQueue{freeSpace: func(string) (uint64, error) { return 64 << 20, nil }}
	w := mergeWriter{queue: &q, size: 64<<20 + 1, done: 64 << 20}
	if n, err := w.Write([]byte{1}); n != 0 || !errors.Is(err, errMergeSpace) {
		t.Fatal(n, err)
	}
	q.freeSpace = func(string) (uint64, error) { return 701 << 30, nil }
	if _, err := q.checkSpace("", 700<<30, 0); err != nil {
		t.Fatal(err)
	}
	q.freeSpace = func(string) (uint64, error) { return 0, os.ErrPermission }
	if _, err := q.checkSpace("", 1, 0); !errors.Is(err, os.ErrPermission) {
		t.Fatal(err)
	}
}
