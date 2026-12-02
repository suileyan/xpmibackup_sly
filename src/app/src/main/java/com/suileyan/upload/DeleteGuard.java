package com.suileyan.upload;

import java.io.File;

/**
 * 删除守卫（对应任务书的 Delete Manager）：删除本地源文件前，先检查是否有在途上传租约。
 *
 * <p>只做纯决策，不触碰文件系统 —— 真正的删除由调用方在 {@link DeleteDecision#ALLOW} 时执行。
 * 这样守卫逻辑可被 harness 在纯 JVM 上测试，Android 触碰点只有一处。
 */
public final class DeleteGuard {

    private static final DeleteGuard SHARED = new DeleteGuard(UploadLeaseManager.shared());

    public static DeleteGuard shared() {
        return SHARED;
    }

    private final UploadLeaseManager leases;

    public DeleteGuard(UploadLeaseManager leases) {
        this.leases = leases;
    }

    public DeleteDecision check(File file) {
        if (file == null) {
            return DeleteDecision.ALLOW;
        }
        return check(UploadPaths.canonical(file));
    }

    /**
     * 决策表：
     * <ul>
     *   <li>未跟踪 → ALLOW（向后兼容：历史 / 非分片上传）</li>
     *   <li>UPLOADING / VERIFYING（未过期）→ DELETE_BLOCKED_BY_UPLOAD</li>
     *   <li>陈旧在途租约（已过期）→ DELETE_DEFERRED（保留本地，等待重试）</li>
     *   <li>FAILED / DELETE_PENDING → DELETE_DEFERRED</li>
     *   <li>COMMITTED / DELETED → ALLOW</li>
     * </ul>
     */
    public DeleteDecision check(String filePath) {
        var key = UploadPaths.canonical(filePath);
        if (key.isEmpty()) {
            return DeleteDecision.ALLOW;
        }
        var state = leases.stateOf(key);
        if (state == null) {
            return DeleteDecision.ALLOW;
        }
        if (state.isActive()) {
            // 经 isFileUploading 判定：过期租约按陈旧处理，不永久阻塞
            return leases.isFileUploading(key)
                    ? DeleteDecision.DELETE_BLOCKED_BY_UPLOAD
                    : DeleteDecision.DELETE_DEFERRED;
        }
        if (state == UploadState.FAILED || state == UploadState.DELETE_PENDING) {
            return DeleteDecision.DELETE_DEFERRED;
        }
        return DeleteDecision.ALLOW;
    }
}
