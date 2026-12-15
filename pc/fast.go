package main

import (
	"fmt"
	"net/http"
	"os"
	"path/filepath"
	"strconv"
	"strings"
)

// 配对客户端通过标准 OPTIONS 协商批量查询。缺省仍使用原有 DAV 行为。
func servePartWindow(w http.ResponseWriter, r *http.Request, rel string) bool {
	const width = 256
	window := r.Header.Get("X-Miback-Window")
	value, ok := strings.CutPrefix(window, "v1:")
	start, err := strconv.Atoi(value)
	if !ok || err != nil || start < 0 || start >= 100000 || start%width != 0 || rel == "/" {
		return false
	}
	base, err := safeJoin(rel)
	if err != nil || base == davRoot() {
		return false
	}
	dirs := earlierSessions(base)
	var presence [width]byte
	for i := range presence {
		presence[i] = '0'
		info, err := os.Lstat(fmt.Sprintf("%s.part%05d", base, start+i))
		if err == nil && info.Mode().IsRegular() {
			presence[i] = '1'
		} else if os.IsNotExist(err) {
			for _, dir := range dirs {
				candidate := filepath.Join(dir, fmt.Sprintf("%s.part%05d", filepath.Base(base), start+i))
				if st, e := os.Lstat(candidate); e == nil && st.Mode().IsRegular() {
					presence[i] = '2'
					break
				}
			}
		} else if err != nil {
			// 无法确认存在性，降级逐片检查。
			return false
		}
	}
	w.Header().Set("X-Miback-Window", window)
	w.Header().Set("X-Miback-Presence", string(presence[:]))
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(http.StatusOK)
	return true
}
