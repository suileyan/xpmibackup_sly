package com.suileyan.upload;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 上传租约注册表（进程内单例）。
 *
 * <p>上传任务开始时 {@link #acquire}，成功 {@link #commit}、失败 / 取消 {@link #release}；
 * 删除侧通过 {@link #isFileUploading(String)} 判定是否禁止删除本地源文件。
 *
 * <p>同一路径可能存在并发上传（宿主重复发起），用 refCount 引用计数：只有全部持有者
 * 都结束后，路径才允许删除。
 *
 * <p>上传与删除都在宿主 {@code com.miui.backup} 进程内，故进程内单例即可，无需跨进程。
 */
public final class UploadLeaseManager {

    private static final UploadLeaseManager SHARED = new UploadLeaseManager(Clock.SYSTEM);

    public static UploadLeaseManager shared() {
        return SHARED;
    }

    private final Clock clock;
    private final Map<String, Entry> entries = new ConcurrentHashMap<>();

    public UploadLeaseManager(Clock clock) {
        this.clock = clock == null ? Clock.SYSTEM : clock;
    }

    private static final class Entry {
        volatile UploadLease lease;
        volatile UploadState state;
        volatile UploadError lastError;
        final AtomicInteger refCount = new AtomicInteger(0);

        Entry(UploadLease lease) {
            this.lease = lease;
            this.state = UploadState.UPLOADING;
        }
    }

    /**
     * 取得（或续期）某路径的上传租约；返回本次租约快照。
     * 若已有未过期的在途租约，则引用计数 +1 并续期。
     */
    public UploadLease acquire(String filePath, String taskId, long ttlMillis) {
        var key = UploadPaths.canonical(filePath);
        var now = clock.now();
        if (key.isEmpty()) {
            return new UploadLease("", taskId, now, now + ttlMillis);
        }
        sweepExpired(now);
        var entry = entries.compute(key, (k, existing) -> {
            if (existing != null && existing.state.isActive() && !existing.lease.isExpired(now)) {
                existing.refCount.incrementAndGet();
                existing.lease = existing.lease.renew(now, ttlMillis);
                return existing;
            }
            var created = new Entry(new UploadLease(key, taskId, now, now + ttlMillis));
            created.refCount.set(1);
            return created;
        });
        return entry.lease;
    }

    /** 标记进入 manifest 校验阶段（VERIFYING） */
    public void markVerifying(String filePath) {
        var entry = entries.get(UploadPaths.canonical(filePath));
        if (entry != null && entry.state == UploadState.UPLOADING) {
            entry.state = UploadState.VERIFYING;
        }
    }

    /** 上传成功提交；引用计数归零后置 COMMITTED（此后允许删除） */
    public void commit(String filePath) {
        release0(filePath, UploadState.COMMITTED, null);
    }

    /** 上传失败 / 取消：释放租约并记录结构化错误（保留本地源文件） */
    public void release(String filePath, UploadError error) {
        release0(filePath, UploadState.FAILED, error);
    }

    public void release(String filePath) {
        release0(filePath, UploadState.FAILED, null);
    }

    private void release0(String filePath, UploadState terminal, UploadError error) {
        var entry = entries.get(UploadPaths.canonical(filePath));
        if (entry == null) {
            return;
        }
        if (error != null) {
            entry.lastError = error;
        }
        var remaining = entry.refCount.decrementAndGet();
        if (remaining > 0) {
            return;
        }
        // 已 COMMITTED 的路径不被后到的 FAILED 降级（先提交后释放的竞态）
        if (terminal == UploadState.COMMITTED || entry.state != UploadState.COMMITTED) {
            entry.state = terminal;
        }
        if (entry.state == UploadState.FAILED && error != null) {
            entry.lastError = error;
        }
    }

    /**
     * 该路径是否有在途上传（禁止删除）。
     * 陈旧租约（进程被杀后残留、已过期）视为 FAILED，避免永久阻塞删除。
     */
    public boolean isFileUploading(String filePath) {
        var entry = entries.get(UploadPaths.canonical(filePath));
        if (entry == null) {
            return false;
        }
        if (entry.state.isActive() && entry.lease.isExpired(clock.now())) {
            entry.state = UploadState.FAILED;
            entry.refCount.set(0);
            return false;
        }
        return entry.state.isActive();
    }

    /** 未跟踪返回 null */
    public UploadState stateOf(String filePath) {
        var entry = entries.get(UploadPaths.canonical(filePath));
        return entry == null ? null : entry.state;
    }

    public UploadError lastErrorFor(String filePath) {
        var entry = entries.get(UploadPaths.canonical(filePath));
        return entry == null ? null : entry.lastError;
    }

    /** 删除成功后回收条目 */
    public void clear(String filePath) {
        entries.remove(UploadPaths.canonical(filePath));
    }

    /** 当前在途上传数（诊断用） */
    public int activeCount() {
        var n = 0;
        for (var e : entries.values()) {
            if (e.state.isActive()) {
                n++;
            }
        }
        return n;
    }

    /** 回收「引用计数已归零且租约过期」的终态条目，避免内存无界增长 */
    private void sweepExpired(long now) {
        for (var e : entries.entrySet()) {
            var entry = e.getValue();
            if (entry.refCount.get() <= 0 && entry.state.isTerminal() && entry.lease.isExpired(now)) {
                entries.remove(e.getKey(), entry);
            }
        }
    }
}
