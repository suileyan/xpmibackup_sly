package com.suileyan.comm;

import java.util.ArrayDeque;
import java.util.Locale;

/**
 * 实时传输速率统计（上传侧）。
 *
 * <p>数据来源：{@code ListenerProgressCallback.onProgress} 收到字节增量时调 {@link #add(long)}，
 * 进度页角标按秒调 {@link #text()}。
 *
 * <p><b>为什么用滑动窗口，而不是「本次读取 - 上次读取」：</b>
 * 进度回调的粒度由各协议自己决定——139 每 200ms 报一次，有些协议只在分片或整文件传完时报一次。
 * 旧实现拿相邻两次读取的差值当瞬时速率，于是出现两种极端：
 * 长时间没有回调时一直显示 "--"；积压的几 GB 在一秒内集中到账时瞬间算出几百 MB/s。
 * 现在保留最近 {@link #WINDOW_MS} 内的采样点，用「窗口内总增量 ÷ 真实时间跨度」计算，
 * 稀疏上报被摊平，密集上报也不会抖动；超过 {@link #IDLE_RESET_MS} 没有任何推进才归零。
 */
public final class TransferSpeed {

    /** 速率统计窗口：取窗口内首尾采样求平均 */
    private static final long WINDOW_MS = 3000L;
    /** 空闲判定：超过这么久没有新字节就认为传输停了（界面显示 "--"） */
    private static final long IDLE_RESET_MS = 2500L;
    /** 窗口内最多保留的采样点数，防止某个狂刷回调的协议把内存撑爆 */
    private static final int MAX_SAMPLES = 64;
    /** 采样跨度下限：太小的跨度会把速率算爆 */
    private static final long MIN_SPAN_MS = 200L;

    private static final Object LOCK = new Object();
    /** 采样点：{时间戳, 该时刻的累计字节} */
    private static final ArrayDeque<long[]> SAMPLES = new ArrayDeque<>();
    private static long totalBytes;
    private static long lastAddAt;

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
            lastAddAt = now;
            SAMPLES.addLast(new long[]{now, totalBytes});
            while (SAMPLES.size() > MAX_SAMPLES) {
                SAMPLES.removeFirst();
            }
        }
    }

    /** 速率（字节/秒）；窗口内无推进或已空闲返回 0 */
    public static long bytesPerSecond() {
        try {
            synchronized (LOCK) {
                var now = android.os.SystemClock.elapsedRealtime();
                if (lastAddAt == 0L) {
                    return 0L;
                }
                if (now - lastAddAt > IDLE_RESET_MS) {
                    // 真的停了（等额度、切分、云端无响应）：清空窗口，
                    // 否则恢复传输后会把这段空档算进分母，速率被永久拉低
                    SAMPLES.clear();
                    return 0L;
                }
                while (SAMPLES.size() > 1 && now - SAMPLES.peekFirst()[0] > WINDOW_MS) {
                    SAMPLES.removeFirst();
                }
                var first = SAMPLES.peekFirst();
                if (first == null) {
                    return 0L;
                }
                var span = Math.max(MIN_SPAN_MS, now - first[0]);
                var delta = totalBytes - first[1];
                if (delta <= 0L) {
                    return 0L;
                }
                return delta * 1000L / span;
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
