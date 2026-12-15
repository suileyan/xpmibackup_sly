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

func TestSessionHistory(t *testing.T) {
	root := t.TempDir()
	dir := filepath.Join(root, "20261216_010203")
	if err := os.Mkdir(dir, 0700); err != nil {
		t.Fatal(err)
	}
	now := time.Now()
	phase := func(want string) {
		t.Helper()
		s, w := sessionHistory(root, now)
		if len(s) != 1 || len(w) > 0 || s[0].Phase != want {
			t.Fatalf("want %s, got %+v %v", want, s, w)
		}
		b, err := json.Marshal(s)
		if err != nil || !strings.Contains(string(b), "activeUploads") {
			t.Fatal(string(b), err)
		}
	}
	local := filepath.Join(dir, "a.bak")
	finish := beginSessionPUT(local)
	phase("正在接收")
	finish(false)
	phase("上传失败")
	finish = beginSessionPUT(local)
	phase("继续上传")
	if err := os.WriteFile(local, []byte("test"), 0600); err != nil {
		t.Fatal(err)
	}
	finish(true)
	phase("等待后续文件")
	if err := os.WriteFile(filepath.Join(dir, "descript.xml"), []byte("<backup><bakFile>a.bak</bakFile></backup>"), 0600); err != nil {
		t.Fatal(err)
	}
	phase("等待 end")
	now = now.Add(time.Hour)
	phase("疑似中断")
	if err := os.WriteFile(filepath.Join(dir, "end"), nil, 0600); err != nil {
		t.Fatal(err)
	}
	phase("已收尾")
	sessionTrack.Lock()
	delete(sessionTrack.byDir, dir)
	sessionTrack.Unlock()
	phase("已收尾")
}

func TestSessionCleanup(t *testing.T) {
	root := t.TempDir()
	now := time.Now()
	old := now.Add(-25 * time.Hour)
	files := []string{"data.bak.mibackpart.123.42", "data.bak.part00001", "data.bak.mibackpart.123.42.keep", "data.bak.mibackpart.123.43"}
	for i, file := range files {
		p := filepath.Join(root, file)
		if err := os.WriteFile(p, []byte("abc"), 0600); err != nil {
			t.Fatal(err)
		}
		if i < 3 {
			if err := os.Chtimes(p, old, old); err != nil {
				t.Fatal(err)
			}
		}
	}
	finish := beginSessionPUT(filepath.Join(root, "data.bak"))
	if _, err := sessionTemps(root, ".", now, true); err == nil {
		t.Error("active cleanup must refuse")
	}
	finish(true)
	for _, rel := range []string{"..", "../hello", "", "a/../."} {
		if _, err := sessionTemps(root, rel, now, true); err == nil {
			t.Fatal(rel)
		}
	}
	for _, remove := range []bool{false, true} {
		got, err := sessionTemps(root, ".", now, remove)
		if err != nil || got.Removed != 1 || got.Bytes != 3 || got.Failed != 0 {
			t.Fatalf("%+v %v", got, err)
		}
	}
	for i, name := range files {
		_, err := os.Stat(filepath.Join(root, name))
		if (i == 0 && !os.IsNotExist(err)) || (i != 0 && err != nil) {
			t.Fatal(name, err)
		}
	}
	w := httptest.NewRecorder()
	r := httptest.NewRequest("POST", "/api/sessions/cleanup?dir=.", nil)
	sessionCleanupHandler(w, r)
	if w.Code != 403 {
		t.Fatal(w.Code)
	}
}
