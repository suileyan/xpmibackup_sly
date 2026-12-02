package com.suileyan.comm;

import java.util.Locale;

/**
 * 实时传输速率统计（上传侧）。
 *
 * <p>数据来源：{@code ListenerProgressCallback.onProgress} 收到字节增量时调 {@link #add(long)}，
 * 进度页角标按秒调 {@link #text()}。
 *
 * <p><b>算法（2026-12-03 第二版，第一版有 bug）：</b>
 * 各协议的进度上报粒度差别极大——139 每 200ms 一次，夸克是「每传完一个 10MB 分片报一次」，
 * 实测间隔 0.3~15 秒不等。第一版用「读取时窗口内首尾采样点相减」来算，
 * 稀疏上报时窗口里常常只有一个采样点，增量恒为 0 → 界面永远显示 "--"，就是用户看到的现象。
 *
 * <p>正确做法是<b>在写入侧算</b>：每来一次增量，用「本次增量 ÷ 距上次增量的真实间隔」
 * 得到这一段的平均速率，再做指数平滑；读取侧只负责在合理时间内保持这个值。
 * 这样稀疏上报会被自然摊平（10MB/6s = 1.7MB/s，不会算成 10MB/1s 的假峰值），
 * 真正停传时（超过 2 倍上报间隔、且不少于 3 秒没有增量）才归零。
 */
public final class TransferSpeed {

    private static final String TAG = "XpMiBackup";

    /** 保持时长下限：少于这个时间没有新字节也不清零（避免每秒读一次时闪 "--"） */
    private static final long HOLD_MIN_MS = 3000L;
    /** 保持时长上限：再长就该认为停了 */
    private static final long HOLD_MAX_MS = 30000L;
    /** 间隔太小（同一批回调）不参与计算，避免 dt≈0 把速率算爆 */
    private static final long MIN_INTERVAL_MS = 100L;
    /** 空闲超过这个时间视为新的一轮传输，平滑值重置 */
    private static final long RESTART_MS = 60000L;

    private static final Object LOCK = new Object();
    private static long totalBytes;
    private static long lastAddAt;
    private static long lastIntervalMs;
    private static long smoothedBps;
    /** 诊断节流：每 10 次增量打一行，便于没有界面时核对速率是否算出来 */
    private static int addCount;

    private TransferSpeed() {
    }

    /** 传输推进时累加增量字节（任意线程可调） */
    public static void add(long bytes) {
        if (bytes <= 0L) {
            return;
        }
        synchronized (LOCK) {
            var now = android.os.SystemClock.elapsedRealtime();
            totalBytes += bytes;
            if (lastAddAt > 0L) {
                var dt = now - lastAddAt;
                if (dt > RESTART_MS) {
                    // 中间断了很久（换文件 / 等额度）：重新起算，别把空档折进速率
                    smoothedBps = 0L;
                } else if (dt >= MIN_INTERVAL_MS) {
                    var instant = bytes * 1000L / dt;
                    smoothedBps = smoothedBps == 0L ? instant : (smoothedBps * 2L + instant) / 3L;
                    lastIntervalMs = dt;
                }
            }
            lastAddAt = now;
            if (++addCount % 10 == 0) {
                LogHelp.d(TAG, "speed sample +" + human(bytes) + " dt=" + lastIntervalMs
                        + "ms -> " + human(smoothedBps) + "/s");
            }
        }
    }

    /** 速率（字节/秒）；未开始或已停止返回 0 */
    public static long bytesPerSecond() {
        try {
            synchronized (LOCK) {
                if (lastAddAt == 0L) {
                    return 0L;
                }
                var now = android.os.SystemClock.elapsedRealtime();
                // 保持时长 = 2 倍上报间隔（稀疏上报也别闪），夹在 [3s, 30s]
                var hold = lastIntervalMs <= 0L ? HOLD_MIN_MS
                        : Math.max(HOLD_MIN_MS, Math.min(HOLD_MAX_MS, lastIntervalMs * 2L));
                if (now - lastAddAt > hold) {
                    return 0L;
                }
                return smoothedBps;
            }
        } catch (Throwable e) {
            return 0L;
        }
    }

    /** 人类可读速率文本，如 "12.3 MB/s"；空闲或未开始返回 "--" */
    public static String text() {
        var bps = bytesPerSecond();
        return bps <= 0L ? "--" : human(bps) + "/s";
    }

    /** 字节数人类可读化（B / KB / MB / GB） */
    public static String human(long bytes) {
        if (bytes >= 1073741824L) {
            return String.format(Locale.ROOT, "%.2f GB", bytes / 1073741824.0);
        }
        if (bytes >= 1048576L) {
            return String.format(Locale.ROOT, "%.1f MB", bytes / 1048576.0);
        }
        if (bytes >= 1024L) {
            return String.format(Locale.ROOT, "%.0f KB", bytes / 1024.0);
        }
        return bytes + " B";
    }
}
