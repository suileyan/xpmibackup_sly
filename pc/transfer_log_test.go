package main

import (
	"os"
	"path/filepath"
	"testing"
)

func TestTransferLogRotation(t *testing.T) {
	path := filepath.Join(t.TempDir(), "logs", "mibackpc.log")
	for _, line := range []string{"one", "two", "three", "four", "five"} {
		l := transferLog{path: path, limit: 8}
		if err := l.write(line); err != nil {
			t.Fatal(err)
		}
	}
	for file, expected := range map[string]string{path: "five\n", path + ".1": "three\nfour\n"} {
		data, err := os.ReadFile(file)
		if err != nil || string(data) != expected {
			t.Fatalf("%s %q %v", file, data, err)
		}
	}
}
