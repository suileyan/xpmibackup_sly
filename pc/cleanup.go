package main

import (
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"time"
)

// 只自动处理已知备份目标的接收残留。PID 仍在运行、无法确认或名称不明时留给人工检查。
func orphanReceiverTemp(name string) bool {
	m := staleTempName.FindStringSubmatch(name)
	if m == nil {
		return false
	}
	target := m[1]
	if target != "descript.xml" && target != "end" && !strings.HasSuffix(target, ".bak") && !strings.HasSuffix(target, inspectSuffix) && !inspectPart.MatchString(target) {
		return false
	}
	pid, err := strconv.ParseInt(m[2], 10, 32)
	return err == nil && receiverExited(int(pid))
}

func sweepReceiverTemps(root string, now time.Time) sessionCleanup {
	var result sessionCleanup
	if !filepath.IsAbs(root) || filepath.Dir(root) == root {
		return result
	}
	// WalkDir 不跟随链接。只对含接收残留的目录做二次检查，跳过已切换的备份目录。
	seen := make(map[string]bool)
	err := filepath.WalkDir(root, func(path string, e os.DirEntry, err error) error {
		if err != nil {
			result.Failed++
			return nil
		}
		if !e.Type().IsRegular() || !staleTempName.MatchString(e.Name()) {
			return nil
		}
		dir := filepath.Dir(path)
		if seen[dir] {
			return nil
		}
		seen[dir] = true
		rel, err := filepath.Rel(root, dir)
		if err != nil {
			result.Failed++
			return nil
		}
		davFS.mu.RLock()
		defer davFS.mu.RUnlock()
		if davFS.root != root {
			return filepath.SkipAll
		}
		c, err := cleanSessionTemps(root, filepath.ToSlash(rel), now, true, true)
		if err != nil && err != errSessionBusy {
			result.Failed++
		}
		result.Removed += c.Removed
		result.Bytes += c.Bytes
		result.Failed += c.Failed
		return nil
	})
	if err != nil {
		result.Failed++
	}
	return result
}

func maintainReceiverTemps() {
	for {
		c := sweepReceiverTemps(davRoot(), time.Now())
		if c.Removed > 0 || c.Failed > 0 {
			logf("自动回收过期接收临时文件 %d 个（%s），失败 %d 项", c.Removed, human(c.Bytes), c.Failed)
		}
		time.Sleep(6 * time.Hour)
	}
}
