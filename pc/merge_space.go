package main

import (
	"errors"
	"fmt"
	"os"
	"path/filepath"
)

var errMergeSpace = errors.New("合并空间不足")

// 使用目标卷的当前可用空间，每个任务独立预估。给并行上传和临时文件留出 1%，
// 至少 64 MiB，至多 1 GiB。这是余量检查，无法阻止其他进程同时占用磁盘。
func (q *mergeQueue) checkSpace(dst string, size, done int64) (string, error) {
	query := freeSpaceAt
	if q != nil && q.freeSpace != nil {
		query = q.freeSpace
	}
	free, err := query(dst)
	if err != nil {
		return "", fmt.Errorf("无法读取合并目录剩余空间 %w", err)
	}
	reserve := min(max(size/100, 64<<20), 1<<30)
	need := size - done + reserve
	summary := fmt.Sprintf("本次还需写入 %s，预留 %s，当前可用 %s", human(size-done), human(reserve), human(int64(free)))
	if free < uint64(need) {
		return "", fmt.Errorf("%w，%s，请腾出至少 %s 后重试。原始分片保留", errMergeSpace, summary, human(need-int64(free)))
	}
	return summary, nil
}

// 手动合并在入队前立即反馈。自动合并和重启恢复统一在实际执行时检查。
func (q *mergeQueue) estimate(root, rel string) (string, error) {
	job, err := newMergeJob(root, rel, false)
	if err != nil {
		return "", err
	}
	if _, err = mergeDir(root, job.Path, false); err != nil {
		return "", err
	}
	m, err := readPartManifest(filepath.Join(root, job.Path) + inspectSuffix)
	if err != nil {
		return "", err
	}
	dst, err := mergeDir(root+"-merged", job.Path, true)
	if err != nil {
		return "", err
	}
	if _, err = os.Lstat(job.Output); err == nil {
		return "已有副本，已排队检查，无需额外副本空间", nil
	} else if !os.IsNotExist(err) {
		return "", err
	}
	summary, err := q.checkSpace(dst, m.Size, 0)
	if err != nil {
		return "", err
	}
	return "已加入合并队列，" + summary, nil
}

// 单个分片也可能非常大，每写入 64 MiB 后重新读取可用空间。
type mergeWriter struct {
	file                *os.File
	queue               *mergeQueue
	dst                 string
	size, done, checked int64
}

func (w *mergeWriter) Write(p []byte) (int, error) {
	if w.done-w.checked >= 64<<20 {
		if _, err := w.queue.checkSpace(w.dst, w.size, w.done); err != nil {
			return 0, err
		}
		w.checked = w.done
	}
	n, err := w.file.Write(p)
	w.done += int64(n)
	return n, err
}
