package main

import (
	"crypto/sha256"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"sync"
)

// 仅导出完整副本，不变更备份树中的任何文件。队列串行以限制磁盘竞争。
type mergeJob struct {
	root   string
	Path   string `json:"path"`
	Output string `json:"output"`
	Done   int64  `json:"done"`
	Total  int64  `json:"total"`
	Status string `json:"status"`
	Error  string `json:"error"`
}

type mergeQueue struct {
	mu            sync.Mutex
	pending       []*mergeJob
	current, last *mergeJob
}

var exports mergeQueue

func autoMerge(localManifest string) {
	if !strings.HasSuffix(localManifest, inspectSuffix) {
		return
	}
	root := davRoot()
	rel, err := filepath.Rel(root, strings.TrimSuffix(localManifest, inspectSuffix))
	if err == nil {
		err = exports.submit(root, rel)
	}
	if err != nil {
		logf("合并未入队 %s: %v", localManifest, err)
	}
}

func mergeHandler(w http.ResponseWriter, r *http.Request) {
	switch r.Method {
	case "GET":
		exports.mu.Lock()
		data, _ := json.Marshal(map[string]any{"queued": len(exports.pending), "current": exports.current, "last": exports.last})
		exports.mu.Unlock()
		w.Header().Set("Content-Type", "application/json; charset=utf-8")
		_, _ = w.Write(data)
	case "POST":
		var req struct{ Dir, Name string }
		if json.NewDecoder(http.MaxBytesReader(w, r.Body, 16384)).Decode(&req) != nil || !filepath.IsLocal(req.Name) || filepath.Base(req.Name) != req.Name || req.Name == "." || (req.Dir != "" && !filepath.IsLocal(req.Dir)) {
			http.Error(w, "无效合并路径", 400)
			return
		}
		if err := exports.submit(davRoot(), filepath.Join(req.Dir, req.Name)); err != nil {
			http.Error(w, err.Error(), 409)
			return
		}
		w.WriteHeader(http.StatusAccepted)
	default:
		http.Error(w, "method not allowed", 405)
	}
}

func (q *mergeQueue) submit(root, rel string) error {
	root = filepath.Clean(root)
	if !filepath.IsAbs(root) || filepath.Dir(root) == root || !filepath.IsLocal(rel) || rel == "." || strings.Contains(rel, ":") {
		return fmt.Errorf("请使用独立的备份目录和有效的相对路径")
	}
	path := filepath.ToSlash(rel)
	output := filepath.Join(root+"-merged", rel)
	q.mu.Lock()
	defer q.mu.Unlock()
	if q.current != nil && q.current.Output == output {
		return fmt.Errorf("正在合并")
	}
	for _, j := range q.pending {
		if j.Output == output {
			return fmt.Errorf("正在排队")
		}
	}
	if len(q.pending) >= 1024 {
		return fmt.Errorf("合并队列已满")
	}
	q.pending = append(q.pending, &mergeJob{root: root, Path: path, Output: output})
	if len(q.pending) == 1 && q.current == nil {
		go q.run()
	}
	return nil
}

func (q *mergeQueue) run() {
	for {
		q.mu.Lock()
		if len(q.pending) == 0 {
			q.mu.Unlock()
			return
		}
		j := q.pending[0]
		q.pending = q.pending[1:]
		q.current = j
		j.Status = "合并中"
		q.mu.Unlock()
		err := mergeFile(j.root, j.Path, func(done, total int64) { q.mu.Lock(); j.Done, j.Total = done, total; q.mu.Unlock() })
		q.mu.Lock()
		j.Status = "已合并"
		if err != nil {
			j.Status = "失败"
			j.Error = err.Error()
		}
		q.last, q.current = j, nil
		empty := len(q.pending) == 0
		q.mu.Unlock()
		logf("合并 %s %s %s", j.Status, j.Output, j.Error)
		if empty {
			return
		}
	}
}

// 逐级检查，避免越过源目录或跟随已有的输出目录链接。
func mergeDir(root, rel string, create bool) (string, error) {
	dir := filepath.Dir(root)
	for _, segment := range strings.Split(filepath.Join(filepath.Base(root), filepath.Dir(rel)), string(filepath.Separator)) {
		dir = filepath.Join(dir, segment)
		if create {
			if err := os.Mkdir(dir, 0700); err != nil && !os.IsExist(err) {
				return "", err
			}
		}
		info, err := os.Lstat(dir)
		if err != nil {
			return "", err
		}
		if !info.IsDir() || info.Mode()&os.ModeSymlink != 0 {
			return "", fmt.Errorf("不支持目录链接或非目录 %s", dir)
		}
	}
	return dir, nil
}

func mergeFile(root, rel string, progress func(int64, int64)) error {
	dir, err := mergeDir(root, rel, false)
	if err != nil {
		return err
	}
	name := filepath.Base(rel)
	manifest := filepath.Join(dir, name+inspectSuffix)
	before, err := os.Lstat(manifest)
	if err != nil {
		return err
	}
	m, err := readPartManifest(manifest)
	if err != nil {
		return err
	}
	progress(0, m.Size)
	dst, err := mergeDir(root+"-merged", rel, true)
	if err != nil {
		return err
	}
	final := filepath.Join(dst, name)
	if _, err := os.Lstat(final); err == nil {
		return fmt.Errorf("输出已存在，保留已有文件")
	} else if !os.IsNotExist(err) {
		return err
	}
	free, err := freeSpaceAt(dst)
	if err != nil {
		return err
	}
	if free < uint64(m.Size) {
		return fmt.Errorf("合并需要 %s，剩余 %s", human(m.Size), human(int64(free)))
	}
	part := func(i int) string { return filepath.Join(dir, fmt.Sprintf("%s.part%05d", name, i)) }
	// 在写入首字节前确认所有分片齐全，尤其避免大文件到最后才发现缺片。
	info := make([]os.FileInfo, m.Parts)
	for i := range info {
		st, err := os.Lstat(part(i))
		if err != nil {
			return err
		}
		if !st.Mode().IsRegular() || st.Size() != min(m.ChunkSize, m.Size-int64(i)*m.ChunkSize) {
			return fmt.Errorf("第 %d 片类型或大小异常", i)
		}
		info[i] = st
	}
	f, err := os.CreateTemp(dst, ".miback-*.merging")
	if err != nil {
		return err
	}
	defer os.Remove(f.Name())
	defer f.Close()
	buf := make([]byte, 1<<20)
	var done int64
	for i, st := range info {
		var out io.Writer = f
		hash := sha256.New()
		if len(m.Checksums) > 0 {
			out = io.MultiWriter(f, hash)
		}
		in, err := os.Open(part(i))
		if err != nil {
			return err
		}
		n, err := io.CopyBuffer(out, io.LimitReader(in, st.Size()+1), buf)
		in.Close()
		if err != nil {
			return err
		}
		if n != st.Size() {
			return fmt.Errorf("第 %d 片长度变化", i)
		}
		if len(m.Checksums) > 0 && !strings.EqualFold(fmt.Sprintf("%x", hash.Sum(nil)), m.Checksums[i]) {
			return fmt.Errorf("第 %d 片 SHA-256 不符", i)
		}
		done += n
		progress(done, m.Size)
	}
	if done != m.Size {
		return fmt.Errorf("文件长度不符")
	}
	if err := f.Sync(); err != nil {
		return err
	}
	if err := f.Close(); err != nil {
		return err
	}
	// v1 没有内容哈希，至少要求合并期间没有分片被重传替换。
	same := func(filename string, old os.FileInfo) bool {
		st, err := os.Lstat(filename)
		return err == nil && os.SameFile(old, st) && old.Size() == st.Size() && old.ModTime().Equal(st.ModTime())
	}
	for i, old := range info {
		if !same(part(i), old) {
			return fmt.Errorf("第 %d 片在合并期间变化", i)
		}
	}
	if !same(manifest, before) {
		return fmt.Errorf("合并期间清单变化，请重新检查")
	}
	return publishMerge(f.Name(), final)
}
