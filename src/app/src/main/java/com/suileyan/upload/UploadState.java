package com.suileyan.upload;

/**
 * 上传任务状态机（为未来 Transaction / Journal 机制预留）。
 *
 * <pre>
 *   UPLOADING ──► VERIFYING ──► COMMITTED        （允许删除本地源文件）
 *        │            │
 *        └────────────┴──────► FAILED             （保留本地源文件，等待重试）
 *
 *   删除侧：DELETE_PENDING（删除被挂起）──► DELETED
 * </pre>
 */
public enum UploadState {
    /** 分片上传中 */
    UPLOADING,
    /** 分片已全部上传，正在写 / 校验 manifest */
    VERIFYING,
    /** 上传 + manifest 均成功，允许删除本地源文件 */
    COMMITTED,
    /** 上传失败：保留本地源文件，不进入删除流程 */
    FAILED,
    /** 删除被挂起（上传未提交时收到删除请求） */
    DELETE_PENDING,
    /** 本地源文件已删除 */
    DELETED;

    /** 是否处于「上传进行中」（禁止删除源文件） */
    public boolean isActive() {
        return this == UPLOADING || this == VERIFYING;
    }

    /** 是否终态 */
    public boolean isTerminal() {
        return this == COMMITTED || this == FAILED || this == DELETED;
    }

    /** 是否允许删除本地源文件 */
    public boolean allowsDelete() {
        return this == COMMITTED || this == DELETED;
    }
}
