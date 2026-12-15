package main

import (
	"encoding/json"
	"fmt"
	"net/http"
	"os"
	"path/filepath"
	"regexp"
	"sort"
	"strings"
	"sync"
	"time"
)

const sessionIdle = 10 * time.Minute

// 历史来自文件目录，内存只保存进程内的传输事件，避免为每个分片写一条状态文件。
type sessionActivity struct {
	ActiveUploads   int    `json:"activeUploads"`
	Failures        int    `json:"failures"`
	LastFile        string `json:"lastFile"`
	last            time.Time
	failed, resumed bool
}

var sessionTrack = struct {
	sync.Mutex
	byDir map[string]*sessionActivity
}{byDir: make(map[string]*sessionActivity)}

func beginSessionPUT(local string) func(bool) {
	return beginSessionTransfer(local, false)
}

func beginSessionTransfer(local string, probe bool) func(bool) {
	dir := filepath.Dir(local)
	sessionTrack.Lock()
	a := sessionTrack.byDir[dir]
	now := time.Now()
	if a == nil {
		if len(sessionTrack.byDir) >= 1024 {
			var oldest string
			for name, state := range sessionTrack.byDir {
				if state.ActiveUploads == 0 && (oldest == "" || state.last.Before(sessionTrack.byDir[oldest].last)) {
					oldest = name
				}
			}
			delete(sessionTrack.byDir, oldest)
		}
		a = &sessionActivity{}
		sessionTrack.byDir[dir] = a
	} else if !probe && a.ActiveUploads == 0 && (a.failed || now.Sub(a.last) > sessionIdle) {
		a.resumed = true
	}
	a.ActiveUploads++
	if !probe {
		a.LastFile = filepath.Base(local)
		a.last = now
	}
	sessionTrack.Unlock()
	return func(ok bool) {
		sessionTrack.Lock()
		defer sessionTrack.Unlock()
		a.ActiveUploads--
		if probe && !ok {
			return
		}
		a.last = time.Now()
		a.LastFile = filepath.Base(local)
		if !ok {
			a.Failures++
			a.failed = true
			a.resumed = false
		} else if a.resumed || a.LastFile == "end" {
			a.failed = false
		}
	}
}

type sessionSummary struct {
	Transfer *transferStats `json:"transfer,omitempty"`
	backupReport
	sessionActivity
	Phase      string `json:"phase"`
	Hint       string `json:"hint"`
	StaleTemps int    `json:"staleTemps"`
}

func (s *sessionSummary) describe(now time.Time) {
	if s.last.Unix() > s.Updated {
		s.Updated = s.last.Unix()
	}
	switch {
	case s.ActiveUploads > 0:
		s.Active = true
		s.Mergeable = []string{}
		s.Verifiable = nil
		s.Phase = "正在接收"
		if s.resumed {
			s.Phase = "继续上传"
		}
		s.Hint = "等待手机提交清单和结束标记"
	case s.Active:
		s.Phase = "正在传输"
		s.Hint = "传输结束后再检查"
	case s.failed:
		s.Phase = "上传失败"
		s.Hint = "检查日志和剩余空间，保留分片并从手机重试"
	case s.Status == "结构完整":
		s.Phase = "已收尾"
		s.Hint = "结构检查通过，仍可进一步校验内容"
	case s.End:
		s.Phase = "收尾异常"
		s.Hint = "已收到 end，请检查缺失或异常文件"
	case s.Updated > 0 && now.Sub(time.Unix(s.Updated, 0)) > sessionIdle:
		s.Phase = "疑似中断"
		s.Hint = "超过 10 分钟未收到数据，请检查手机状态。同目录重试时可复用校验通过的分片"
	case s.Descriptor:
		s.Phase = "等待 end"
		s.Hint = "检查手机是否已发送结束标记"
	default:
		s.Phase = "等待后续文件"
		s.Hint = "保留现有数据，等待手机传输描述文件"
	}
}

func sessionHistory(root string, now time.Time) ([]sessionSummary, []string) {
	reports, warnings := inspectBackups(root)
	sessionTrack.Lock()
	events := map[string]sessionActivity{}
	for dir, state := range sessionTrack.byDir {
		rel, err := filepath.Rel(root, dir)
		if err == nil && filepath.IsLocal(rel) {
			events[filepath.ToSlash(rel)] = *state
		}
	}
	sessionTrack.Unlock()
	result := make([]sessionSummary, 0, len(reports))
	for _, report := range reports {
		s := sessionSummary{backupReport: report, sessionActivity: events[report.Dir]}
		delete(events, report.Dir)
		s.describe(now)
		if !s.Active {
			if count, err := sessionTemps(root, s.Dir, now, false); err == nil {
				s.StaleTemps = count.Removed
			}
		}
		result = append(result, s)
	}
	for dir, a := range events {
		// mkdir 或空间预检失败时磁盘上还没有备份目录。
		if a.ActiveUploads == 0 && !a.failed {
			continue
		}
		s := sessionSummary{backupReport: backupReport{Dir: dir, Status: "未确认", Issues: []string{}, Mergeable: []string{}}, sessionActivity: a}
		s.describe(now)
		result = append(result, s)
	}
	for i := range result {
		stats, err := transfers.snapshot(root, result[i].Dir)
		if err != nil {
			warnings = append(warnings, "无法读取传输统计 "+result[i].Dir)
		}
		result[i].Transfer = stats
	}
	sort.SliceStable(result, func(i, j int) bool { return result[i].Updated > result[j].Updated })
	return result, warnings
}

func sessionsHandler(w http.ResponseWriter, r *http.Request) {
	root := davRoot()
	if root == "" {
		http.Error(w, "未配置备份目录", 400)
		return
	}
	sessions, warnings := sessionHistory(root, time.Now())
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	_ = json.NewEncoder(w).Encode(map[string]any{"sessions": sessions, "warnings": warnings})
}

var staleTempName = regexp.MustCompile("^(.+)[.]mibackpart[.]([1-9][0-9]*)[.][1-9][0-9]*$")
var errSessionBusy = fmt.Errorf("目录正在接收数据")

type sessionCleanup struct {
	Removed int   `json:"removed"`
	Bytes   int64 `json:"bytes"`
	Failed  int   `json:"failed"`
}

// 只处理选中目录的接收临时文件，不递归，不跟随链接，也不删除 .partNNNNN。
func sessionTemps(root, rel string, now time.Time, remove bool) (sessionCleanup, error) {
	return cleanSessionTemps(root, rel, now, remove, false)
}

func cleanSessionTemps(root, rel string, now time.Time, remove, automatic bool) (sessionCleanup, error) {
	var result sessionCleanup
	if !filepath.IsAbs(root) || !filepath.IsLocal(rel) || strings.ContainsAny(rel, "\\:") || filepath.ToSlash(filepath.Clean(rel)) != rel {
		return result, fmt.Errorf("无效备份目录")
	}
	dir := filepath.Join(root, filepath.FromSlash(rel))
	resolvedRoot, rootErr := filepath.EvalSymlinks(root)
	resolved, err := filepath.EvalSymlinks(dir)
	if rootErr != nil || err != nil || resolved != filepath.Join(resolvedRoot, filepath.FromSlash(rel)) {
		return result, fmt.Errorf("目录不可用或包含链接")
	}
	entries, err := os.ReadDir(dir)
	if err != nil {
		return result, fmt.Errorf("无法读取目录")
	}
	cutoff := now.Add(-24 * time.Hour)
	for _, e := range entries {
		if !staleTempName.MatchString(e.Name()) || !e.Type().IsRegular() {
			continue
		}
		if automatic && !orphanReceiverTemp(e.Name()) {
			continue
		}
		name := filepath.Join(dir, e.Name())
		sessionTrack.Lock()
		if a := sessionTrack.byDir[dir]; a != nil && a.ActiveUploads > 0 {
			sessionTrack.Unlock()
			return result, errSessionBusy
		}
		st, err := os.Lstat(name)
		if err == nil && st.Mode().IsRegular() && st.ModTime().Before(cutoff) {
			if remove && os.Remove(name) != nil {
				result.Failed++
			} else {
				result.Removed++
				result.Bytes += st.Size()
			}
		}
		sessionTrack.Unlock()
	}
	return result, nil
}

func sessionCleanupHandler(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		http.Error(w, "仅支持 POST", 405)
		return
	}
	if !controlGuard(w, r) {
		return
	}
	rel := r.URL.Query().Get("dir")
	result, err := sessionTemps(davRoot(), rel, time.Now(), true)
	if err != nil {
		http.Error(w, err.Error(), 409)
		return
	}
	logf("清理过期接收临时文件 %q，删除 %d 个，失败 %d 个", rel, result.Removed, result.Failed)
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	_ = json.NewEncoder(w).Encode(result)
}
