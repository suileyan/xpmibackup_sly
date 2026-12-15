package main

import (
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestInspectBackups(t *testing.T) {
	root := t.TempDir()
	rel := "设备/20261215_120000"
	dir := filepath.Join(root, rel)
	if err := os.MkdirAll(dir, 0700); err != nil {
		t.Fatal(err)
	}
	put := func(name, s string) {
		t.Helper()
		if err := os.WriteFile(filepath.Join(dir, name), []byte(s), 0600); err != nil {
			t.Fatal(err)
		}
	}
	expect := func(status string) backupReport {
		t.Helper()
		reports, warnings := inspectBackups(root)
		if len(reports) != 1 || len(warnings) != 0 || reports[0].Dir != rel || reports[0].Status != status {
			t.Fatalf("expected %s, got %+v %v", status, reports, warnings)
		}
		return reports[0]
	}
	manifest := partManifest{Version: 1, Name: "应用.bak", Size: 5, ChunkSize: 3, Parts: 2}
	writeManifest := func() {
		data, err := json.Marshal(manifest)
		if err != nil {
			t.Fatal(err)
		}
		put("应用.bak.mibak.json", string(data))
	}
	put("descript.xml", "<backup><bakFile>应用.bak</bakFile><splitFile>base.apk</splitFile></backup>")
	put("应用.bak.part00000", "abc")
	put("应用.bak.part00001", "de")
	r := expect("存在缺失")
	if !strings.Contains(strings.Join(r.Issues, " "), "缺少清单") {
		t.Fatal(r)
	}
	writeManifest()
	expect("存在缺失")
	put("base.apk", "123")
	expect("等待收尾")
	put("end", "")
	r = expect("结构完整")
	if r.Parts != 2 || r.Manifests != 1 || len(r.Mergeable) != 1 || r.Files != 2 || r.IssueCount != 0 {
		t.Fatal(r)
	}
	if _, err := os.Stat(filepath.Join(dir, "应用.bak")); !os.IsNotExist(err) {
		t.Fatal("inspection must not merge")
	}
	manifest.Version = 2
	manifest.Checksums = []string{strings.Repeat("a", 64), strings.Repeat("b", 64)}
	writeManifest()
	expect("数据异常")
	manifest.ChecksumAlgorithm = "SHA-256"
	writeManifest()
	expect("结构完整")
	manifest.Checksums[0] = "bad"
	writeManifest()
	expect("数据异常")
	manifest.Version = 1
	manifest.Checksums = nil
	writeManifest()
	put("应用.bak.part00001", "d")
	r = expect("数据异常")
	if len(r.Mergeable) > 0 {
		t.Fatal(r)
	}
	if err := os.Remove(filepath.Join(dir, "应用.bak.part00001")); err != nil {
		t.Fatal(err)
	}
	r = expect("存在缺失")
	if !strings.Contains(strings.Join(r.Issues, " "), "part00001") {
		t.Fatal(r)
	}
	put("应用.bak.part00001", "de")
	put("descript.xml", "<backup>")
	expect("数据异常")
	put("descript.xml", "<backup/>")
	expect("未确认")
	put("应用.bak.part00002", "f")
	expect("数据异常")
}

func TestInspectBoundedDiagnostics(t *testing.T) {
	root := t.TempDir()
	m := partManifest{Version: 1, Name: "app.bak", Size: 700 << 30, ChunkSize: 64 << 20, Parts: 11200}
	data, _ := json.Marshal(m)
	if err := os.WriteFile(filepath.Join(root, "app.bak.mibak.json"), data, 0600); err != nil {
		t.Fatal(err)
	}
	reports, _ := inspectBackups(root)
	if len(reports) != 1 || reports[0].IssueCount != 11202 || len(reports[0].Issues) != 100 {
		t.Fatal(reports)
	}
}
