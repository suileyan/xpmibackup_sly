package main

import (
	"bytes"
	"encoding/hex"
	"encoding/json"
	"encoding/xml"
	"fmt"
	"io"
	"net/http"
	"os"
	"path"
	"path/filepath"
	"regexp"
	"sort"
	"strings"
)

const inspectSuffix = ".mibak.json"

var inspectPart = regexp.MustCompile("^(.+)[.]part[0-9]{5,}$")
var inspectDate = regexp.MustCompile("^[0-9]{8}_[0-9]{6}$")

type partManifest struct {
	Version           int      `json:"version"`
	Name              string   `json:"name"`
	Size              int64    `json:"size"`
	ChunkSize         int64    `json:"chunkSize"`
	Parts             int      `json:"parts"`
	Checksums         []string `json:"checksums,omitempty"`
	ChecksumAlgorithm string   `json:"checksumAlgorithm,omitempty"`
}

type backupReport struct {
	Dir        string   `json:"dir"`
	Status     string   `json:"status"`
	Issues     []string `json:"issues"`
	IssueCount int      `json:"issueCount"`
	Bytes      int64    `json:"bytes"`
	Parts      int      `json:"parts"`
	Manifests  int      `json:"manifests"`
	Files      int      `json:"files"`
	Descriptor bool     `json:"descriptor"`
	End        bool     `json:"end"`
	Active     bool     `json:"active"`
	Mergeable  []string `json:"mergeable"`
	Verifiable []string `json:"verifiable,omitempty"`
	Updated    int64    `json:"updated"`
}

func readInspectMetadata(filename string, limit int64) ([]byte, error) {
	st, err := os.Lstat(filename)
	if err != nil || !st.Mode().IsRegular() || st.Size() > limit {
		return nil, fmt.Errorf("文件不可读或过大")
	}
	f, err := os.Open(filename)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	data, err := io.ReadAll(io.LimitReader(f, limit+1))
	if err != nil || int64(len(data)) != st.Size() {
		return nil, fmt.Errorf("文件读取失败或大小已变")
	}
	return data, nil
}

func readPartManifest(filename string) (partManifest, error) {
	var m partManifest
	data, err := readInspectMetadata(filename, 16<<20)
	if err != nil {
		return m, err
	}
	if err = json.Unmarshal(data, &m); err != nil {
		return m, fmt.Errorf("清单 JSON 损坏")
	}
	if m.Name == "" || m.Name == "." || m.Name == ".." || strings.ContainsAny(m.Name, "/\\:") || m.Name+inspectSuffix != filepath.Base(filename) {
		return m, fmt.Errorf("清单文件名不匹配")
	}
	if m.Version != 1 && m.Version != 2 {
		return m, fmt.Errorf("不支持清单版本 %d", m.Version)
	}
	if m.Size <= 0 || m.Size > 1<<40 || m.ChunkSize <= 0 || m.Parts <= 0 || m.Parts > 100000 || (m.Size-1)/m.ChunkSize+1 != int64(m.Parts) {
		return m, fmt.Errorf("清单长度、分片大小或数量不一致")
	}
	if m.Version == 2 || len(m.Checksums) > 0 {
		if len(m.Checksums) != m.Parts || ((m.Version == 2 || m.ChecksumAlgorithm != "") && !strings.EqualFold(m.ChecksumAlgorithm, "SHA-256")) {
			return m, fmt.Errorf("校验算法或校验值数量异常")
		}
		for i, h := range m.Checksums {
			if _, err := hex.DecodeString(h); len(h) != 64 || err != nil {
				return m, fmt.Errorf("第 %d 片校验值格式异常", i)
			}
		}
	}
	return m, nil
}

func inspectRefs(filename string) ([]string, error) {
	data, err := readInspectMetadata(filename, 32<<20)
	if err != nil {
		return nil, err
	}
	d := xml.NewDecoder(bytes.NewReader(bytes.TrimPrefix(data, []byte{239, 187, 191})))
	var refs []string
	depth, roots := 0, 0
	for {
		token, err := d.Token()
		if err == io.EOF {
			break
		}
		if err != nil {
			return nil, err
		}
		switch t := token.(type) {
		case xml.StartElement:
			if depth == 0 {
				roots++
			}
			if t.Name.Local == "bakFile" || t.Name.Local == "splitFile" {
				var name string
				if err := d.DecodeElement(&name, &t); err != nil {
					return nil, err
				}
				if name = strings.TrimSpace(name); name != "" {
					refs = append(refs, strings.ReplaceAll(name, "\\", "/"))
				}
			} else {
				depth++
			}
		case xml.EndElement:
			depth--
		case xml.CharData:
			if depth == 0 && len(bytes.TrimSpace(t)) != 0 {
				return nil, fmt.Errorf("XML 根节点外有数据")
			}
		}
	}
	if roots != 1 {
		return nil, fmt.Errorf("XML 根节点异常")
	}
	return refs, nil
}

// 结构检查只读清单和描述文件，分片仅查元数据。缺片很多时只展开前 100 条。
func (r *backupReport) issue(msg string) {
	r.IssueCount++
	if len(r.Issues) < 100 {
		r.Issues = append(r.Issues, msg)
	}
}
func inspectDirectory(dir, rel string, entries []os.DirEntry, active bool) backupReport {
	r := backupReport{Dir: rel, Active: active, Issues: []string{}, Mergeable: []string{}}
	sizes := map[string]int64{}
	logical := map[string]bool{}
	groups := map[string]int{}
	invalid := false
	missing := false
	for _, e := range entries {
		if e.IsDir() {
			continue
		}
		name := e.Name()
		info, err := e.Info()
		if err != nil || !info.Mode().IsRegular() {
			r.issue("无法检查非常规或不可读文件 " + name)
			invalid = true
			continue
		}
		if info.ModTime().Unix() > r.Updated {
			r.Updated = info.ModTime().Unix()
		}
		sizes[name] = info.Size()
		r.Bytes += info.Size()
		switch {
		case name == "descript.xml":
			r.Descriptor = true
		case name == "end":
			r.End = true
			if info.Size() != 0 {
				r.issue("end 应为零字节")
				invalid = true
			}
		case strings.Contains(name, ".mibackpart.") || strings.HasSuffix(name, ".merging") || strings.HasSuffix(name, ".mibak.uploading.json"):
			r.issue("未完成的临时文件 " + name)
			missing = true
		case strings.HasSuffix(name, inspectSuffix):
			r.Manifests++
		case inspectPart.MatchString(name):
			r.Parts++
			groups[inspectPart.FindStringSubmatch(name)[1]]++
		default:
			logical[name] = true
			if info.Size() == 0 && strings.HasSuffix(name, ".bak") {
				r.issue("空备份文件 " + name)
				invalid = true
			}
		}
	}
	for _, e := range entries {
		name := e.Name()
		if _, ok := sizes[name]; !ok || !strings.HasSuffix(name, inspectSuffix) {
			continue
		}
		base := strings.TrimSuffix(name, inspectSuffix)
		count := groups[base]
		delete(groups, base)
		m, err := readPartManifest(filepath.Join(dir, name))
		if err != nil {
			invalid = true
			r.issue(name + " " + err.Error())
			continue
		}
		logical[base] = true
		valid := true
		matched := 0
		for i := 0; i < m.Parts; i++ {
			part := fmt.Sprintf("%s.part%05d", base, i)
			n, ok := sizes[part]
			if !ok {
				missing = true
				valid = false
				r.issue("缺少分片 " + part)
				continue
			}
			matched++
			expected := min(m.ChunkSize, m.Size-int64(i)*m.ChunkSize)
			if n != expected {
				invalid = true
				valid = false
				r.issue(fmt.Sprintf("分片 %s 应为 %d 字节，实际 %d 字节", part, expected, n))
			}
		}
		if count != matched {
			invalid = true
			valid = false
			r.issue(fmt.Sprintf("%s 多出 %d 个分片或编号不规范", base, count-matched))
		}
		if valid && !active && len(m.Checksums) > 0 {
			r.Verifiable = append(r.Verifiable, base)
		}
		if n, ok := sizes[base]; ok {
			if n != m.Size {
				invalid = true
				r.issue("完整文件和清单长度冲突 " + base)
			}
		} else if valid && !active {
			r.Mergeable = append(r.Mergeable, base)
		}
	}
	for name := range groups {
		missing = true
		r.issue("缺少清单 " + name + inspectSuffix)
	}
	r.Files = len(logical)
	unknown := false
	if !r.Descriptor {
		missing = true
		r.issue("缺少 descript.xml")
	} else if refs, err := inspectRefs(filepath.Join(dir, "descript.xml")); err != nil {
		invalid = true
		r.issue("描述文件无法解析 " + err.Error())
	} else if len(refs) == 0 {
		unknown = true
		r.issue("描述文件中没有可识别的文件引用")
	} else {
		for _, ref := range refs {
			if !logical[ref] {
				missing = true
				r.issue("缺少描述文件引用的文件 " + ref)
			}
		}
	}
	if !r.End {
		r.issue("尚未收到 end")
	}
	switch {
	case active:
		r.Status = "传输中"
	case invalid:
		r.Status = "数据异常"
	case missing:
		r.Status = "存在缺失"
	case unknown:
		r.Status = "未确认"
	case !r.End:
		r.Status = "等待收尾"
	default:
		r.Status = "结构完整"
	}
	return r
}

func inspectBackups(root string) ([]backupReport, []string) {
	reports := []backupReport{}
	warnings := []string{}
	active := map[string]bool{}
	live.mu.Lock()
	for _, tr := range live.byConn {
		active[path.Dir(strings.TrimLeft(tr.Path, "/"))] = true
	}
	live.mu.Unlock()
	var visit func(string, string)
	visit = func(dir, rel string) {
		entries, err := os.ReadDir(dir)
		if err != nil {
			warnings = append(warnings, "无法读取目录 "+rel)
			return
		}
		candidate := inspectDate.MatchString(filepath.Base(dir))
		for _, e := range entries {
			name := e.Name()
			if e.IsDir() {
				visit(filepath.Join(dir, name), path.Join(rel, name))
				continue
			}
			if name == "descript.xml" || name == "end" || strings.HasSuffix(name, inspectSuffix) || inspectPart.MatchString(name) || strings.Contains(name, ".mibackpart.") {
				candidate = true
			}
		}
		if candidate {
			reports = append(reports, inspectDirectory(dir, rel, entries, active[rel]))
		}
	}
	visit(root, ".")
	sort.SliceStable(reports, func(i, j int) bool { return reports[i].Updated > reports[j].Updated })
	return reports, warnings
}

func inspectHandler(w http.ResponseWriter, r *http.Request) {
	root := davRoot()
	if root == "" {
		http.Error(w, "未配置备份目录", http.StatusBadRequest)
		return
	}
	reports, warnings := inspectBackups(root)
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	_ = json.NewEncoder(w).Encode(map[string]any{"backups": reports, "warnings": warnings})
}
