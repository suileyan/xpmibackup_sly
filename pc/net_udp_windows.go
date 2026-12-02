//go:build windows

// Windows UDP 绑定。零 CGO，走 net.ListenConfig + syscall。
//
// listenUDPExclusive：SO_EXCLUSIVEADDRUSE —— 独占发现端口，任何第三方进程
// （含本程序的第二个实例、dist 里的旧构建）都无法再绑同一端口，
// 从根上杜绝「同端口多 socket → 投递未定义 → 发现通道失聪」。
//
// 刻意**不提供** SO_REUSEADDR 版本：共享绑定会把上述故障静默复现，
// 明确失败并让监督器退避重试 + 告警，才是可诊断的行为。
//
// 实现方式（2026-12 修正，对应 issue #3「Win10 用不了备份」）：
// 旧版是「syscall.Socket → Setsockopt → Bind → os.NewFile → net.FileConn」，
// 但 **Go 1.22 及更早的 net/file_windows.go 里 fileConn 只是个 TODO 占位**，
// 直接 return syscall.EWINDOWS，于是 win 构建永远绑不上 8322，日志刷
// `自动发现(UDP 8322)绑定失败：file file+net udp4: not supported by windows`。
// （Windows 上的 FileConn 是 Go 1.25 之后才真正实现的，不能再依赖它。）
//
// 现在改用 net.ListenConfig.Control：Control 回调在 **bind 之前**执行，
// 在里面设 SO_EXCLUSIVEADDRUSE 即可，既保留了独占语义，又不碰 FileConn，
// 对 1.22 ~ 当前所有版本都成立。
package main

import (
	"net"
	"strconv"
	"syscall"
)

// SO_EXCLUSIVEADDRUSE 在 Windows 上等价于 ~SO_REUSEADDR（0xFFFFFFFB），
// Go 的 syscall 未导出该常量，此处直接给出。
const soExclusiveAddrUse = ^syscall.SO_REUSEADDR

// listenUDPExclusive 独占绑定（Options 在 bind 之前设置，不可与 SO_REUSEADDR 同用）
func listenUDPExclusive(port int) (*net.UDPConn, error) {
	lc := net.ListenConfig{
		Control: func(network, address string, rc syscall.RawConn) error {
			var setErr error
			if err := rc.Control(func(fd uintptr) {
				setErr = syscall.SetsockoptInt(syscall.Handle(fd), syscall.SOL_SOCKET, soExclusiveAddrUse, 1)
			}); err != nil {
				return err
			}
			return setErr
		},
	}
	pc, err := lc.ListenPacket(nil, "udp4", ":"+strconv.Itoa(port))
	if err != nil {
		return nil, err
	}
	udp, ok := pc.(*net.UDPConn)
	if !ok {
		_ = pc.Close()
		return nil, net.UnknownNetworkError("not a UDP socket")
	}
	return udp, nil
}
