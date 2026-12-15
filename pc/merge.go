package main

import (
	"crypto/sha256"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"reflect"
	"strings"
	"sync"
)

// 深度校验和导出均不变更备份树中的任何文件。队列串行以限制磁盘竞争。
type mergeJob struct {
	root                          string
	temp                          string
	autoRequests, checkedRequests uint64
	VerifyOnly                    bool   `json:"verifyOnly"`
	Path                          string `json:"path"`
	Output                        string `json:"output"`
	Done                          int64  `json:"done"`
	Total                         int64  `json:"total"`
	Status                        string `json:"status"`
	Error                         string `json:"error"`
}

type mergeQueue struct {
	mu            sync.Mutex
	journalDir    string
	spaceWarning  string
	freeSpace     func(string) (uint64, error)
	loaded        map[string]bool
	pending       []*mergeJob
	current, last *mergeJob
}

var exports = mergeQueue{journalDir: filepath.Dir(configPath())}

var errOutputConflict = errors.New("已有副本冲突，已保留原件")

type mergeProgress func(status string, done, total int64)

func autoMerge(localManifest string) {
	if !strings.HasSuffix(localManifest, inspectSuffix) {
		return
	}
	root := davRoot()
	rel, err := filepath.Rel(root, strings.TrimSuffix(localManifest, inspectSuffix))
	if err == nil {
		err = exports.enqueue(root, rel, false, true)
	}
	if err != nil {
		logf("合并未入队 %s: %v", localManifest, err)
	}
}

func mergeHandler(w http.ResponseWriter, r *http.Request) {
	switch r.Method {
	case "GET":
		exports.mu.Lock()
		data, _ := json.Marshal(map[string]any{"queued": len(exports.pending), "current": exports.current, "last": exports.last, "spaceWarning": exports.spaceWarning})
		exports.mu.Unlock()
		w.Header().Set("Content-Type", "application/json; charset=utf-8")
		_, _ = w.Write(data)
	case "POST":
		var req struct{ Dir, Name string }
		if json.NewDecoder(http.MaxBytesReader(w, r.Body, 16384)).Decode(&req) != nil || !filepath.IsLocal(req.Name) || filepath.Base(req.Name) != req.Name || req.Name == "." || (req.Dir != "" && !filepath.IsLocal(req.Dir)) {
			http.Error(w, "无效任务路径", 400)
			return
		}
		root, rel, verify := davRoot(), filepath.Join(req.Dir, req.Name), r.URL.Path == "/api/verify"
		message := ""
		if !verify {
			var err error
			message, err = exports.estimate(root, rel)
			if err != nil {
				http.Error(w, err.Error(), 409)
				return
			}
		}
		if err := exports.submit(root, rel, verify); err != nil {
			http.Error(w, err.Error(), 409)
			return
		}
		w.WriteHeader(http.StatusAccepted)
		if message != "" {
			_, _ = io.WriteString(w, message)
		}
	default:
		http.Error(w, "method not allowed", 405)
	}
}

func newMergeJob(root, rel string, verifyOnly bool) (*mergeJob, error) {
	rel = filepath.Clean(rel)
	if !filepath.IsAbs(root) || filepath.Dir(root) == root || !filepath.IsLocal(rel) || rel == "." || strings.Contains(rel, ":") {
		return nil, fmt.Errorf("请使用独立的备份目录和有效的相对路径")
	}
	path := filepath.ToSlash(rel)
	output := ""
	if !verifyOnly {
		output = filepath.Join(root+"-merged", rel)
	}
	return &mergeJob{root: root, Path: path, Output: output, VerifyOnly: verifyOnly}, nil
}

func (q *mergeQueue) submit(root, rel string, verifyOnly bool) error {
	return q.enqueue(root, rel, verifyOnly, false)
}

func (q *mergeQueue) enqueue(root, rel string, verifyOnly, automatic bool) error {
	root = filepath.Clean(root)
	job, err := newMergeJob(root, rel, verifyOnly)
	if err != nil {
		return err
	}
	duplicate := func(j *mergeJob) bool {
		return j != nil && j.root == root && j.Path == job.Path && j.VerifyOnly == verifyOnly
	}
	q.mu.Lock()
	defer q.mu.Unlock()
	if !verifyOnly {
		if err := q.restoreLocked(root); err != nil {
			return err
		}
	}
	if duplicate(q.current) {
		if automatic {
			// 当前任务已经持久化，重启时也会重读最新清单。
			q.current.autoRequests++
			return nil
		}
		return fmt.Errorf("任务正在执行")
	}
	for _, j := range q.pending {
		if duplicate(j) {
			if automatic {
				return nil
			}
			return fmt.Errorf("正在排队")
		}
	}
	if len(q.pending) >= 1024 {
		return fmt.Errorf("任务队列已满")
	}
	q.pending = append(q.pending, job)
	if !verifyOnly {
		if err := q.saveLocked(root); err != nil {
			q.pending = q.pending[:len(q.pending)-1]
			return fmt.Errorf("无法保存合并队列，任务未入队 %w", err)
		}
	}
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
		if j.VerifyOnly {
			j.Status = "深度校验中"
		}
		q.mu.Unlock()
		err := q.process(j, func(status string, done, total int64) {
			q.mu.Lock()
			j.Status, j.Done, j.Total = status, done, total
			q.mu.Unlock()
		})
		q.mu.Lock()
		if err != nil {
			j.Status = "失败"
			if j.VerifyOnly {
				j.Status = "深度校验失败"
			}
			if errors.Is(err, errOutputConflict) {
				j.Status = "副本冲突"
			}
			if errors.Is(err, errMergeSpace) {
				j.Status = "空间不足"
				q.spaceWarning = j.Output + " · " + err.Error()
			}
			j.Error = err.Error()
		} else if j.VerifyOnly {
			j.Status = "分片 SHA-256 校验通过"
		} else if j.Status == "合并中" {
			j.Status = "已合并"
		}
		q.last, q.current = j, nil
		// 最后一次核对覆盖了之前的相同清单。失败或核对后收到的新请求合为一次重跑。
		if j.autoRequests > 0 && (err != nil || j.autoRequests != j.checkedRequests) {
			q.pending = append(q.pending, &mergeJob{root: j.root, Path: j.Path, Output: j.Output})
		}
		if !j.VerifyOnly {
			if err := q.saveLocked(j.root); err != nil {
				j.Error += fmt.Sprintf(" 更新队列失败，重启后可能重复检查 %v", err)
			}
		}
		empty := len(q.pending) == 0
		q.mu.Unlock()
		if j.VerifyOnly {
			logf("深度校验 %s %s %s", j.Status, j.Path, j.Error)
		} else {
			logf("合并 %s %s %s", j.Status, j.Output, j.Error)
		}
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

func sameMergeInput(filename string, old os.FileInfo) bool {
	st, err := os.Lstat(filename)
	return err == nil && os.SameFile(old, st) && old.Size() == st.Size() && old.ModTime().Equal(st.ModTime())
}

// 只验证已有副本与本次清单是否一致。源分片的健康状况需另行检查。
func checkExistingExport(final string, old os.FileInfo, unchanged func() bool, m partManifest, progress mergeProgress) error {
	if !old.Mode().IsRegular() || old.Size() != m.Size {
		return fmt.Errorf("%w，文件类型或长度不符", errOutputConflict)
	}
	if len(m.Checksums) == 0 {
		progress("副本已存在，清单无哈希，未校验", 0, m.Size)
		if !unchanged() {
			return fmt.Errorf("校验期间清单变化，请重试")
		}
		return nil
	}
	progress("校验已有副本", 0, m.Size)
	f, err := os.Open(final)
	if err != nil {
		return err
	}
	defer f.Close()
	if st, err := f.Stat(); err != nil || !os.SameFile(st, old) {
		return fmt.Errorf("校验前副本变化，请重试")
	}
	buf := make([]byte, 1<<20)
	var done int64
	for i, want := range m.Checksums {
		h := sha256.New()
		size := min(m.ChunkSize, m.Size-done)
		n, err := io.CopyBuffer(h, io.LimitReader(f, size), buf)
		if err != nil {
			return err
		}
		if n != size || !strings.EqualFold(fmt.Sprintf("%x", h.Sum(nil)), want) {
			return fmt.Errorf("%w，第 %d 片 SHA-256 不符", errOutputConflict, i)
		}
		done += n
		progress("校验已有副本", done, m.Size)
	}
	if !sameMergeInput(final, old) || !unchanged() {
		return fmt.Errorf("校验期间副本或清单变化，请重试")
	}
	progress("副本已存在，校验一致", done, m.Size)
	return nil
}

func processParts(root, rel string, verifyOnly bool, progress mergeProgress) error {
	j, err := newMergeJob(filepath.Clean(root), rel, verifyOnly)
	if err != nil {
		return err
	}
	return (*mergeQueue)(nil).process(j, progress)
}

func (q *mergeQueue) process(j *mergeJob, progress mergeProgress) error {
	root, rel, verifyOnly := j.root, j.Path, j.VerifyOnly
	dir, err := mergeDir(root, rel, false)
	if err != nil {
		return err
	}
	name := filepath.Base(rel)
	manifest := filepath.Join(dir, name+inspectSuffix)
	m, err := readPartManifest(manifest)
	if err != nil {
		return err
	}
	// WebDAV PUT 会替换文件，Android 重发时 createdTime 也会变。
	// 比对所有解析并验证过的字段，包括每一片的摘要及其顺序。
	unchanged := func() bool {
		if q != nil {
			q.mu.Lock()
			j.checkedRequests = j.autoRequests
			q.mu.Unlock()
		}
		latest, err := readPartManifest(manifest)
		return err == nil && reflect.DeepEqual(latest, m)
	}
	status := "合并中"
	var dst, final string
	if verifyOnly {
		if len(m.Checksums) == 0 {
			return fmt.Errorf("清单没有 SHA-256，无法进行深度校验")
		}
		status = "深度校验中"
	} else {
		dst, err = mergeDir(root+"-merged", rel, true)
		if err != nil {
			return err
		}
		final = filepath.Join(dst, name)
		if j.temp != "" {
			if err := removeInterruptedMerge(dst, j.temp); err != nil {
				return err
			}
		}
		if existing, err := os.Lstat(final); err == nil {
			return checkExistingExport(final, existing, unchanged, m, progress)
		} else if !os.IsNotExist(err) {
			return err
		}
		if _, err = q.checkSpace(dst, m.Size, 0); err != nil {
			return err
		}
	}
	progress(status, 0, m.Size)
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
	var f *os.File
	if !verifyOnly {
		f, err = os.CreateTemp(dst, ".miback-*.merging")
		if err != nil {
			return err
		}
		defer os.Remove(f.Name())
		defer f.Close()
		if q != nil {
			q.mu.Lock()
			j.temp = filepath.Base(f.Name())
			err = q.saveLocked(root)
			q.mu.Unlock()
			if err != nil {
				return fmt.Errorf("无法记录合并临时文件 %w", err)
			}
		}
	}
	buf := make([]byte, 1<<20)
	var done int64
	guard := &mergeWriter{file: f, queue: q, dst: dst, size: m.Size}
	for i, st := range info {
		var out io.Writer = guard
		hash := sha256.New()
		if verifyOnly {
			out = hash
		} else if len(m.Checksums) > 0 {
			out = io.MultiWriter(guard, hash)
		}
		in, err := os.Open(part(i))
		if err != nil {
			return err
		}
		if opened, err := in.Stat(); err != nil || !os.SameFile(opened, st) {
			in.Close()
			return fmt.Errorf("第 %d 片在读取前变化", i)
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
		progress(status, done, m.Size)
	}
	if done != m.Size {
		return fmt.Errorf("文件长度不符")
	}
	if !verifyOnly {
		if err := f.Sync(); err != nil {
			return err
		}
		if err := f.Close(); err != nil {
			return err
		}
	}
	// 校验和合并均检查源文件是否被重传替换。
	for i, old := range info {
		if !sameMergeInput(part(i), old) {
			return fmt.Errorf("第 %d 片在读取期间变化", i)
		}
	}
	if !unchanged() {
		return fmt.Errorf("读取期间清单变化，请重新检查")
	}
	if verifyOnly {
		return nil
	}
	return publishMerge(f.Name(), final)
}
