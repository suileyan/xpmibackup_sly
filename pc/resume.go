package main

import (
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"io"
	"net/http"
	"os"
	"strconv"
	"strings"
)

const partDigestHeader = "X-Miback-SHA256"

var errPartDigest = errors.New("SHA-256 mismatch")

// 校验成功后调用方才会将临时文件重命名。旧版客户端不携带摘要，沿用原来的 PUT。
func receivePart(w http.ResponseWriter, r *http.Request, dst io.Writer, connKey string) (int64, error) {
	expected := r.Header.Get(partDigestHeader)
	ctrl := http.NewResponseController(w)
	if expected == "" {
		return copyReporting(dst, r.Body, connKey, ctrl)
	}
	h := sha256.New()
	n, err := copyReporting(io.MultiWriter(dst, h), r.Body, connKey, ctrl)
	if err == nil && !strings.EqualFold(hex.EncodeToString(h.Sum(nil)), expected) {
		return n, errPartDigest
	}
	return n, err
}

// 仅显式请求时读取已有分片。长度不同则客户端直接重传，同长也必须对比实际内容。
func servePartDigest(w http.ResponseWriter, r *http.Request, f *os.File, st os.FileInfo) bool {
	if r.Method != http.MethodHead || !st.Mode().IsRegular() || !inspectPart.MatchString(st.Name()) ||
		r.Header.Get("X-Miback-Part-Length") != strconv.FormatInt(st.Size(), 10) {
		return false
	}
	h := sha256.New()
	n, err := io.Copy(h, f)
	if err != nil || n != st.Size() {
		w.WriteHeader(http.StatusInternalServerError)
		return true
	}
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("Content-Length", strconv.FormatInt(n, 10))
	digest := hex.EncodeToString(h.Sum(nil))
	w.Header().Set(partDigestHeader, digest)
	if strings.EqualFold(r.Header.Get(partDigestHeader), digest) {
		transfers.reuse(davRoot(), f.Name(), "same", n)
	}
	w.WriteHeader(http.StatusOK)
	return true
}
