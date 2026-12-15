package main

import (
	"archive/zip"
	"bufio"
	"bytes"
	"fmt"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"regexp"
	"strings"
)

// 只保留已知字段。路径、设备名、系统错误等自由文本均可能包含隐私。
var logStamp = regexp.MustCompile("^([0-9]{4}-[0-9]{2}-[0-9]{2} )?[0-9]{2}:[0-9]{2}:[0-9]{2} ")
var logPart = regexp.MustCompile("[.]part[0-9]{5,8}( |$)")
var logEvent = regexp.MustCompile("^(合并 (失败|已合并)|合并未入队|清理过期接收临时文件|PUT  (REJECT|FAIL|OK)|GET  OK|MKCOL FAIL|MKCOL|DEL|USB 通道状态变化|USB 通道已重新建立|USB 通道仍不可用|自动发现已就绪|自动发现自检|收到发现探测|发现应答发送失败|已允许手机|已拒绝手机|收到手机|控制面拒绝|备份目录设置|WebDAV 账号已更新|mibackpc 启动|局域网地址|adb reverse 建立失败)")

func diagnosticLine(line string) string {
	stamp := logStamp.FindString(line)
	event := logEvent.FindString(line[len(stamp):])
	if stamp == "" || event == "" {
		return stamp + "[已隐藏]"
	}
	label := ""
	if strings.HasPrefix(event, "PUT") || strings.HasPrefix(event, "GET") {
		switch {
		case strings.Contains(line, "/descript.xml "):
			label = " descript.xml"
		case strings.Contains(line, "/end "):
			label = " end"
		case strings.Contains(line, ".mibak.json "):
			label = " manifest"
		case logPart.MatchString(line):
			label = " " + strings.TrimSpace(logPart.FindString(line))
		}
		for _, reason := range []string{"空间不足", "incomplete body", "mkdir", "create", "unexpected EOF", "timeout", "access denied"} {
			if strings.Contains(line, reason) {
				label += " " + reason
				break
			}
		}
	}
	return stamp + event + label
}

// 复制日志快照后释放锁，再压缩和发送。Windows 上持有文件句柄会影响日志轮转。
func snapshotLogs() (map[string][]byte, error) {
	logMu.Lock()
	defer logMu.Unlock()
	files := map[string][]byte{"memory.log": []byte(strings.Join(logBuf, "\n"))}
	path := filepath.Join(filepath.Dir(configPath()), "logs", "mibackpc.log")
	if diskLog != nil {
		path = diskLog.path
	}
	for _, suffix := range []string{".1", ""} {
		name := path + suffix
		info, err := os.Lstat(name)
		if os.IsNotExist(err) {
			continue
		}
		if err != nil {
			return nil, err
		}
		if !info.Mode().IsRegular() || info.Size() > 20<<20 {
			continue
		}
		data, err := os.ReadFile(name)
		if err != nil {
			return nil, err
		}
		files["mibackpc.log"+suffix] = data
	}
	return files, nil
}

func writeDiagnosticLog(w io.Writer, data []byte) error {
	scan := bufio.NewScanner(bytes.NewReader(data))
	scan.Buffer(nil, len(data)+1)
	for scan.Scan() {
		if _, err := fmt.Fprintln(w, diagnosticLine(scan.Text())); err != nil {
			return err
		}
	}
	return scan.Err()
}

func exportLogs(w http.ResponseWriter, r *http.Request) {
	if !controlGuard(w, r) {
		return
	}
	if r.Method != http.MethodGet {
		w.Header().Set("Allow", "GET")
		http.Error(w, "GET only", http.StatusMethodNotAllowed)
		return
	}
	files, err := snapshotLogs()
	if err != nil {
		http.Error(w, "无法读取本机日志", http.StatusInternalServerError)
		return
	}
	raw := r.URL.Query().Get("raw") == "1"
	filename := "mibackpc-diagnostics.zip"
	if raw {
		filename = "mibackpc-raw-logs.zip"
	}
	w.Header().Set("Content-Type", "application/zip")
	w.Header().Set("Content-Disposition", "attachment; filename="+filename)
	w.Header().Set("Cache-Control", "no-store")
	z := zip.NewWriter(w)
	for name, data := range files {
		dst, err := z.Create(name)
		if err != nil {
			return
		}
		if raw {
			_, err = dst.Write(data)
		} else {
			err = writeDiagnosticLog(dst, data)
		}
		if err != nil {
			return
		}
	}
	if err := z.Close(); err != nil {
		logf("日志导出失败")
	}
}
