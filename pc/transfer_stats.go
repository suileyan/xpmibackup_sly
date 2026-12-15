package main

import (
	"crypto/sha256"
	"encoding/json"
	"fmt"
	"net/http"
	"os"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"time"
)

// 只统计接收端实际确认的命中和错误。旧手机未上报的重试和 HEAD 期望摘要不推算。
type transferStats struct {
	Retries    int    `json:"retries"`
	Failures   int    `json:"failures"`
	FailedFile string `json:"failedFile,omitempty"`
	Reason     string `json:"reason,omitempty"`
	SameBytes  int64  `json:"sameBytes"`
	CrossBytes int64  `json:"crossBytes"`
	CloneBytes int64  `json:"cloneBytes"`
}

type retryCounter struct {
	ID    string
	Count int
}
type transferRecord struct {
	transferStats
	Recent  []retryCounter    `json:"recent,omitempty"`
	Seen    map[string][]byte `json:"seen,omitempty"`
	changes int
	timer   *time.Timer
}

type transferStore struct {
	mu      sync.Mutex
	dir     string
	pending map[string]*transferRecord
	// 保留最近一次更新的会话，重启后连续探测旧分片只需读盘一次。
	lastPath string
	last     *transferRecord
}

var transfers = &transferStore{dir: filepath.Dir(configPath())}
var retryID = regexp.MustCompile(`^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$`)

func (s *transferStore) path(root, dir string) string {
	return filepath.Join(s.dir, fmt.Sprintf("mibackpc-stats-%x.json", sha256.Sum256([]byte(filepath.Clean(root)+"\x00"+filepath.ToSlash(dir)))))
}
func (s *transferStore) load(path string) (*transferRecord, error) {
	if record := s.pending[path]; record != nil {
		return record, nil
	}
	if _, err := os.Lstat(path); os.IsNotExist(err) {
		return nil, nil
	}
	b, err := readInspectMetadata(path, 4<<20)
	if err != nil {
		return nil, err
	}
	record := new(transferRecord)
	if err = json.Unmarshal(b, record); err != nil {
		return nil, err
	}
	return record, nil
}
func (s *transferStore) snapshot(root, dir string) (*transferStats, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	record, err := s.load(s.path(root, dir))
	if record == nil {
		return nil, err
	}
	stats := record.transferStats
	return &stats, nil
}

func (s *transferStore) put(root, local string, r *http.Request, failure string) {
	retries, _ := strconv.Atoi(r.Header.Get("X-Miback-Retries"))
	id := r.Header.Get("X-Miback-Operation")
	if retries < 1 || retries > 3 || !retryID.MatchString(id) {
		retries = 0
	}
	name := filepath.Base(local)
	if retries == 0 && failure == "" && name != "end" {
		return
	}
	s.update(root, local, true, func(rec *transferRecord) bool {
		if failure != "" {
			rec.Failures++
			rec.FailedFile = name
			rec.Reason = failure
		}
		if retries == 0 {
			return true
		}
		// 同一 PUT 只累计最高重试序号。保留最近 32 笔，覆盖并发及重启后的迟到请求。
		for i := range rec.Recent {
			item := &rec.Recent[i]
			if item.ID == id {
				if retries > item.Count {
					rec.Retries += retries - item.Count
					item.Count = retries
				}
				return true
			}
		}
		rec.Retries += retries
		if len(rec.Recent) >= 32 {
			rec.Recent = rec.Recent[len(rec.Recent)-31:]
		}
		rec.Recent = append(rec.Recent, retryCounter{id, retries})
		return true
	})
}

// 一个目标分片只计首次命中。每个文件按序号分页，避免稀疏或超大序号耗尽内存。
func (s *transferStore) reuse(root, local, mode string, n int64) {
	name := filepath.Base(local)
	sep := strings.LastIndex(name, ".part")
	if sep <= 0 || n <= 0 {
		return
	}
	index, err := strconv.ParseUint(name[sep+5:], 10, 32)
	if err != nil {
		return
	}
	const pageBits = 1024
	key := fmt.Sprintf("%x-%d", sha256.Sum256([]byte(name[:sep])), index/pageBits)
	pos, mask := index%pageBits/8, byte(1<<(index%8))
	s.update(root, local, false, func(rec *transferRecord) bool {
		if rec.Seen == nil {
			rec.Seen = make(map[string][]byte)
		}
		page, ok := rec.Seen[key]
		if !ok {
			// 每页 JSON 不到 256 字节，保留空间给失败与重试记录。超出后不计新页。
			if len(rec.Seen) >= 15000 {
				return false
			}
			page = make([]byte, pageBits/8)
			rec.Seen[key] = page
		}
		if len(page) != pageBits/8 || page[pos]&mask != 0 {
			return false
		}
		page[pos] |= mask
		if mode == "same" {
			rec.SameBytes += n
			return true
		}
		rec.CrossBytes += n
		if mode == "clone" {
			rec.CloneBytes += n
		}
		return true
	})
}

// 每个会话单独落盘。失败、重试和 end 立即写入，复用命中按 64 次或 2 秒批量写入。
func (s *transferStore) update(root, local string, force bool, change func(*transferRecord) bool) {
	rel, err := filepath.Rel(root, filepath.Dir(local))
	if err != nil || !filepath.IsLocal(rel) {
		return
	}
	path := s.path(root, rel)
	s.mu.Lock()
	defer s.mu.Unlock()
	rec := s.last
	if path != s.lastPath || rec == nil {
		rec, err = s.load(path)
		if err != nil {
			logf("读取会话统计失败 %v", err)
			return
		}
		if rec == nil {
			rec = new(transferRecord)
		}
		s.lastPath, s.last = path, rec
	}
	if !change(rec) {
		return
	}
	rec.changes++
	if force || rec.changes >= 64 {
		s.flush(path, rec)
		return
	}
	if rec.timer == nil {
		if s.pending == nil {
			s.pending = make(map[string]*transferRecord)
		}
		s.pending[path] = rec
		var timer *time.Timer
		timer = time.AfterFunc(2*time.Second, func() {
			s.mu.Lock()
			defer s.mu.Unlock()
			if s.pending[path] == rec && rec.timer == timer {
				s.flush(path, rec)
			}
		})
		rec.timer = timer
	}
}
func (s *transferStore) flush(path string, rec *transferRecord) {
	if rec.timer != nil {
		rec.timer.Stop()
		rec.timer = nil
	}
	rec.changes = 0
	delete(s.pending, path)
	if err := writeTransferRecord(path, rec); err != nil {
		logf("保存会话统计失败 %v", err)
	}
}
func writeTransferRecord(path string, rec *transferRecord) error {
	f, err := os.CreateTemp(filepath.Dir(path), ".miback-stats-*")
	if err != nil {
		return err
	}
	defer os.Remove(f.Name())
	err = json.NewEncoder(f).Encode(rec)
	if closeErr := f.Close(); err == nil {
		err = closeErr
	}
	if err != nil {
		return err
	}
	return os.Rename(f.Name(), path)
}
