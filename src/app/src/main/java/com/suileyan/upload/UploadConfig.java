package com.suileyan.upload;

/**
 * 上传并发 / 租约策略。
 *
 * 默认串行（{@code maxConcurrentParts = 1}）——优先数据安全：规避云端 502（阿里云盘分片
 * 上传并发压力）与本地 IO 竞争。并发执行代码（线程池 + 背压信号量）保留在
 * {@link PartUploadEngine} 内，因此后续只需把并发上限调到 2/4 即可安全恢复并发，无需改代码。
 */
public final class UploadConfig {

    /** 默认分片并发上限：1 = 顺序上传（临时关闭分片并发） */
    public static final int DEFAULT_MAX_CONCURRENT_PARTS = 1;
    /** 并发上限钳制区间 */
    public static final int MIN_CONCURRENT_PARTS = 1;
    public static final int MAX_CONCURRENT_PARTS = 64;
    /** 租约默认存活时长：6h（对齐孤儿分片清理阈值 ORPHAN_PART_IDLE_MS） */
    public static final long DEFAULT_LEASE_TTL_MILLIS = 6L * 60 * 60 * 1000L;
    /** 失败 / 取消时等待在途分片任务结束的上限（秒） */
    public static final long DEFAULT_PART_STOP_WAIT_SECONDS = 15L;

    /**
     * 单文件「在途分片」的磁盘预算：并发片数 × 切片大小 不得超过此值。
     *
     * <p>为什么需要它：配置里并发与切片是两个独立字段，用户可以配出
     * 「并发 32 × 切片 500MB」这种组合——引擎按 poolSize+2 留片，磁盘上会同时存在
     * 34×500MB ≈ 17GB 临时分片，手机直接写爆。这里按预算反推并发上限，
     * 作为**最后一道闸**：配置再怎么填，峰值也不会超过约 1GB + 两片。
     */
    public static final long DEFAULT_INFLIGHT_BUDGET_BYTES = 1024L * 1024 * 1024;

    private final int maxConcurrentParts;
    private final long leaseTtlMillis;
    private final long partStopWaitSeconds;

    public UploadConfig(int maxConcurrentParts, long leaseTtlMillis, long partStopWaitSeconds) {
        this.maxConcurrentParts = clamp(maxConcurrentParts);
        this.leaseTtlMillis = leaseTtlMillis > 0 ? leaseTtlMillis : DEFAULT_LEASE_TTL_MILLIS;
        this.partStopWaitSeconds = partStopWaitSeconds > 0 ? partStopWaitSeconds : DEFAULT_PART_STOP_WAIT_SECONDS;
    }

    /** 按并发上限构造（租约 TTL / 等待上限用默认值） */
    public static UploadConfig of(int maxConcurrentParts) {
        return new UploadConfig(maxConcurrentParts, DEFAULT_LEASE_TTL_MILLIS, DEFAULT_PART_STOP_WAIT_SECONDS);
    }

    /**
     * 按并发上限 + 切片大小构造：用 {@link #DEFAULT_INFLIGHT_BUDGET_BYTES} 反推并发上限。
     * 例如切片 500MB → 并发最多 2；切片 64MB → 并发最多 16（再受用户配置上限约束）。
     */
    public static UploadConfig of(int maxConcurrentParts, long chunkSizeBytes) {
        var parts = maxConcurrentParts;
        if (chunkSizeBytes > 0) {
            var byBudget = (int) Math.max(1L, DEFAULT_INFLIGHT_BUDGET_BYTES / chunkSizeBytes);
            parts = Math.min(parts, byBudget);
        }
        return new UploadConfig(parts, DEFAULT_LEASE_TTL_MILLIS, DEFAULT_PART_STOP_WAIT_SECONDS);
    }

    /** 默认配置：串行 */
    public static UploadConfig defaults() {
        return of(DEFAULT_MAX_CONCURRENT_PARTS);
    }

    /** 把并发上限钳到 [1, 64] */
    public static int clamp(int value) {
        if (value < MIN_CONCURRENT_PARTS) {
            return MIN_CONCURRENT_PARTS;
        }
        return Math.min(value, MAX_CONCURRENT_PARTS);
    }

    public int maxConcurrentParts() {
        return maxConcurrentParts;
    }

    /** 是否为顺序执行（并发上限 1） */
    public boolean sequential() {
        return maxConcurrentParts <= 1;
    }

    /** 线程池大小：串行时为 1 → 单线程池 FIFO，严格按提交顺序执行 */
    public int poolSize() {
        return Math.max(1, maxConcurrentParts);
    }

    /** 背压：在途分片（已切好、尚未传完）上限，保留现有 poolSize + 2 语义 */
    public int inFlightLimit() {
        return poolSize() + 2;
    }

    public long leaseTtlMillis() {
        return leaseTtlMillis;
    }

    public long partStopWaitSeconds() {
        return partStopWaitSeconds;
    }
}
