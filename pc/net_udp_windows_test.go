//go:build windows

// Windows 专用：发现端口的独占绑定回归测试。
//
// 存在的意义：issue #3「Win10 用不了备份」里，发现通道在 win 构建上永远绑不上，
// 而 CI 只在 ubuntu 上跑，windows 分支既没编译过也没运行过，这个 bug 才发得出去。
// 这里把「独占绑定可用」「同端口第二次绑定必须失败」固化成回归网，
// 并要求 CI 增加 windows-latest 任务来跑它。
package main

import (
	"net"
	"testing"
	"time"
)

// TestListenUDPExclusiveBinds：能绑上，且拿到的是 UDP socket
func TestListenUDPExclusiveBinds(t *testing.T) {
	port := freeUDPPort(t)
	conn, err := listenUDPExclusive(port)
	if err != nil {
		t.Fatalf("listenUDPExclusive(%d) 失败: %v（旧实现用 net.FileConn，Go 1.22 的 Windows 上会返回 "+
			"「not supported by windows」）", port, err)
	}
	defer conn.Close()
	if conn.LocalAddr() == nil {
		t.Fatal("LocalAddr 为空")
	}
}

// TestListenUDPExclusiveIsExclusive：独占语义——第二次绑定必须报错
func TestListenUDPExclusiveIsExclusive(t *testing.T) {
	port := freeUDPPort(t)
	first, err := listenUDPExclusive(port)
	if err != nil {
		t.Fatalf("首次绑定失败: %v", err)
	}
	defer first.Close()

	second, err := listenUDPExclusive(port)
	if err == nil {
		second.Close()
		t.Fatalf("同一端口 %d 第二次绑定成功了——SO_EXCLUSIVEADDRUSE 没生效，"+
			"会退回到「同端口多 socket → 投递未定义 → 发现失聪」的老故障", port)
	}
}

// TestListenUDPExclusiveSendRecv：单 socket 能发也能收（发现通道的核心约束）
func TestListenUDPExclusiveSendRecv(t *testing.T) {
	port := freeUDPPort(t)
	conn, err := listenUDPExclusive(port)
	if err != nil {
		t.Fatalf("绑定失败: %v", err)
	}
	defer conn.Close()

	peer, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatalf("对端 socket 创建失败: %v", err)
	}
	defer peer.Close()

	if _, err := peer.WriteToUDP([]byte("hello"), &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: port}); err != nil {
		t.Fatalf("发送失败: %v", err)
	}
	buf := make([]byte, 64)
	_ = conn.SetReadDeadline(time.Now().Add(3 * time.Second))
	n, _, err := conn.ReadFromUDP(buf)
	if err != nil {
		t.Fatalf("接收失败: %v", err)
	}
	if string(buf[:n]) != "hello" {
		t.Fatalf("收到 %q，期望 hello", buf[:n])
	}
}
