package com.suileyan.cloud;

import java.util.Locale;

/**
 * 云盘容量信息（已用 / 总量），用于「云盘账号」页在「凭证有效」后面显示。
 *
 * <p>约束：**拿不到就不显示**。各家配额接口形态差异很大（有的返回字节数、有的返回
 * 带单位的字符串、有的只在写满时才在错误报文里给出），Provider 层测绘清楚之前一律返回 null，
 * 绝不显示猜测的数值——假数据比没有数据更糟。
 */
public final class CloudQuota {

    /** 已用字节；未知时 -1 */
    public final long usedBytes;
    /** 总容量字节；0 或负数表示"无限/未知上限"（如 Google Workspace 的 limit 缺省） */
    public final long totalBytes;

    public CloudQuota(long usedBytes, long totalBytes) {
        this.usedBytes = usedBytes;
        this.totalBytes = totalBytes;
    }

    /** 是否有可用的总量（用于判断能否显示 "已用/总量"） */
    public boolean hasTotal() {
        return totalBytes > 0L;
    }

    /** 形如 "9.51/10.0 GB"；没有总量时退化为 "已用 9.51 GB" */
    public String display() {
        var used = human(usedBytes < 0L ? 0L : usedBytes);
        if (!hasTotal()) {
            return used;
        }
        return used + "/" + human(totalBytes);
    }

    /** 已用占比（0~1）；无总量返回 -1 */
    public float ratio() {
        if (!hasTotal() || usedBytes < 0L) {
            return -1f;
        }
        return Math.min(1f, (float) usedBytes / (float) totalBytes);
    }

    private static String human(long bytes) {
        if (bytes >= 1073741824L) {
            var g = bytes / 1073741824.0;
            // 总量常见 10/100 GiB，保留 1 位；已用也统一 1 位，避免 "9.5/10.0 GB" 与 "9/10 GB" 混排
            return String.format(Locale.ROOT, g >= 100 ? "%.0f GB" : "%.1f GB", g);
        }
        if (bytes >= 1048576L) {
            return String.format(Locale.ROOT, "%.0f MB", bytes / 1048576.0);
        }
        return String.format(Locale.ROOT, "%.0f KB", bytes / 1024.0);
    }
}
