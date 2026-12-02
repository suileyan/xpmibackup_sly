package com.suileyan.upload;

/**
 * 结构化上传错误：必须携带 taskId / filePath / partIndex / cause / retryable。
 */
public final class UploadError {

    private final UploadErrorCode code;
    private final String taskId;
    private final String filePath;
    private final int partIndex;
    private final String cause;
    private final boolean retryable;

    public UploadError(UploadErrorCode code, String taskId, String filePath,
                       int partIndex, String cause, boolean retryable) {
        this.code = code == null ? UploadErrorCode.UPLOAD_PART_FAILED : code;
        this.taskId = taskId == null ? "" : taskId;
        this.filePath = filePath == null ? "" : filePath;
        this.partIndex = partIndex;
        this.cause = cause == null ? "" : cause;
        this.retryable = retryable;
    }

    public UploadErrorCode code() {
        return code;
    }

    public String taskId() {
        return taskId;
    }

    public String filePath() {
        return filePath;
    }

    public int partIndex() {
        return partIndex;
    }

    public String cause() {
        return cause;
    }

    public boolean retryable() {
        return retryable;
    }

    /** 单行可读描述，日志直接可用 */
    public String message() {
        return "code=" + code
                + " taskId=" + taskId
                + " file=" + filePath
                + " part=" + partIndex
                + " retryable=" + retryable
                + (cause.isEmpty() ? "" : " cause=" + cause);
    }

    @Override
    public String toString() {
        return message();
    }

    public static UploadError partFailed(String taskId, String filePath, int partIndex,
                                         String cause, boolean retryable) {
        return new UploadError(UploadErrorCode.UPLOAD_PART_FAILED, taskId, filePath, partIndex, cause, retryable);
    }

    public static UploadError remoteError(String taskId, String filePath, int partIndex,
                                          String cause, boolean retryable) {
        return new UploadError(UploadErrorCode.UPLOAD_REMOTE_ERROR, taskId, filePath, partIndex, cause, retryable);
    }

    public static UploadError sourceMissing(String taskId, String filePath, String cause) {
        return new UploadError(UploadErrorCode.UPLOAD_SOURCE_MISSING, taskId, filePath, -1, cause, false);
    }

    public static UploadError deleteBlockedByUpload(String filePath, String taskId) {
        return new UploadError(UploadErrorCode.DELETE_BLOCKED_BY_UPLOAD, taskId, filePath, -1,
                "file has active upload lease", false);
    }

    public static UploadError cancelled(String taskId, String filePath) {
        return new UploadError(UploadErrorCode.UPLOAD_CANCELLED, taskId, filePath, -1, "backup cancelled", true);
    }
}
