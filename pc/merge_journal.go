package main

import (
	"crypto/sha256"
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"regexp"
)

// 每个备份目录使用独立快照。只记相对路径，恢复时重新推导输出并复核清单。
// 当前任务始终在快照首位。若已发布副本但尚未更新快照，重启后会走已有副本校验。
type savedMerge struct {
	Path string `json:"path"`
	Temp string `json:"temp,omitempty"`
}

const journalLimit = 16 << 20

var mergeTempName = regexp.MustCompile(`^[.]miback-[0-9]+[.]merging$`)

func (q *mergeQueue) journal(root string) string {
	return filepath.Join(q.journalDir, fmt.Sprintf("mibackpc-merge-%x.json", sha256.Sum256([]byte(root))))
}

func (q *mergeQueue) start(root string) {
	q.mu.Lock()
	defer q.mu.Unlock()
	if err := q.restoreLocked(filepath.Clean(root)); err != nil {
		logf("合并队列恢复失败 %v", err)
		q.last = &mergeJob{Status: "合并队列恢复失败", Error: err.Error()}
	}
}

func (q *mergeQueue) restoreLocked(root string) error {
	if q.loaded[root] {
		return nil
	}
	if q.loaded == nil {
		q.loaded = make(map[string]bool)
	}
	path := q.journal(root)
	if _, err := os.Lstat(path); os.IsNotExist(err) {
		q.loaded[root] = true
		return nil
	}
	data, err := readInspectMetadata(path, journalLimit)
	if err != nil {
		return fmt.Errorf("无法读取队列 %s %w", path, err)
	}
	var entries []savedMerge
	if err = json.Unmarshal(data, &entries); err != nil || len(entries) == 0 || len(entries) > 1025 {
		return fmt.Errorf("合并队列损坏或超出限制，已保留原文件 %s", path)
	}
	jobs := make([]*mergeJob, 0, len(entries))
	seen := make(map[string]bool)
	for i, entry := range entries {
		j, err := newMergeJob(root, entry.Path, false)
		if err != nil || j.Path != entry.Path || seen[entry.Path] || (entry.Temp != "" && (i != 0 || !mergeTempName.MatchString(entry.Temp) || filepath.Base(j.Path) == entry.Temp)) {
			return fmt.Errorf("合并队列任务异常，已保留原文件 %s", path)
		}
		seen[j.Path] = true
		j.temp = entry.Temp
		jobs = append(jobs, j)
	}
	idle := q.current == nil && len(q.pending) == 0
	q.loaded[root] = true
	q.pending = append(q.pending, jobs...)
	if idle {
		go q.run()
	}
	return nil
}

func (q *mergeQueue) saveLocked(root string) error {
	var entries []savedMerge
	add := func(j *mergeJob) {
		if j != nil && j.root == root && !j.VerifyOnly {
			entries = append(entries, savedMerge{Path: j.Path, Temp: j.temp})
		}
	}
	add(q.current)
	for _, j := range q.pending {
		add(j)
	}
	path := q.journal(root)
	if len(entries) == 0 {
		if err := os.Remove(path); err != nil && !os.IsNotExist(err) {
			return err
		}
		return nil
	}
	data, err := json.Marshal(entries)
	if err != nil {
		return err
	}
	if len(data) > journalLimit {
		return fmt.Errorf("合并队列文件超出限制")
	}
	f, err := os.CreateTemp(q.journalDir, ".miback-queue-*")
	if err != nil {
		return err
	}
	defer os.Remove(f.Name())
	if _, err = f.Write(data); err == nil {
		err = f.Sync()
	}
	if closeErr := f.Close(); err == nil {
		err = closeErr
	}
	if err != nil {
		return err
	}
	return os.Rename(f.Name(), path)
}

// 只回收快照中记录的同目录合并临时文件，不扫描或删除其他任务的文件。
func removeInterruptedMerge(dir, name string) error {
	path := filepath.Join(dir, name)
	info, err := os.Lstat(path)
	if os.IsNotExist(err) {
		return nil
	}
	if err != nil {
		return err
	}
	if !info.Mode().IsRegular() {
		return fmt.Errorf("合并临时文件类型异常 %s", path)
	}
	return os.Remove(path)
}
