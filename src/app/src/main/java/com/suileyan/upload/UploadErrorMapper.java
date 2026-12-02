package com.suileyan.upload;

import com.suileyan.cloud.CloudException;
import com.suileyan.cloud.RetryPolicy;

import java.io.FileNotFoundException;
import java.util.Locale;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;

/**
 * 失败分类：把底层异常映射为带错误码的结构化 {@link UploadError}。
 * 纯 Java，无 android 依赖，可被 harness 直接测试。
 */
public final class UploadErrorMapper {

    private UploadErrorMapper() {
    }

    /** 剥掉 CompletionException / ExecutionException 包装，取根因 */
    public static Throwable unwrap(Throwable t) {
        var cur = t;
        while ((cur instanceof CompletionException || cur instanceof ExecutionException)
                && cur.getCause() != null) {
            cur = cur.getCause();
        }
        return cur;
    }

    /**
     * 分类：
     * <ul>
     *   <li>{@code UploadException} → 原样返回其 error</li>
     *   <li>{@code FileNotFoundException} / 消息含 not found|ENOENT → {@code UPLOAD_SOURCE_MISSING}（不可重试）</li>
     *   <li>{@code CloudException.REMOTE/NETWORK} → {@code UPLOAD_REMOTE_ERROR}（按 RetryPolicy 判可重试，HTTP 5xx/429 为 true）</li>
     *   <li>其余 → {@code UPLOAD_PART_FAILED}</li>
     * </ul>
     */
    public static UploadError classify(Throwable cause, String taskId, String filePath, int partIndex) {
        var root = unwrap(cause);
        if (root instanceof UploadException ue) {
            return ue.error();
        }
        var msg = root == null || root.getMessage() == null ? "" : root.getMessage();
        var retryable = root instanceof Exception ex && RetryPolicy.isRetryable(ex);

        if (root instanceof FileNotFoundException || looksLikeSourceMissing(msg)) {
            return UploadError.sourceMissing(taskId, filePath, msg);
        }
        if (root instanceof CloudException ce) {
            if (ce.kind() == CloudException.Kind.REMOTE || ce.kind() == CloudException.Kind.NETWORK) {
                return UploadError.remoteError(taskId, filePath, partIndex, msg, retryable);
            }
            return UploadError.partFailed(taskId, filePath, partIndex, msg, retryable);
        }
        if (retryable) {
            return UploadError.remoteError(taskId, filePath, partIndex, msg, true);
        }
        return UploadError.partFailed(taskId, filePath, partIndex, msg, false);
    }

    private static boolean looksLikeSourceMissing(String msg) {
        var m = msg.toLowerCase(Locale.ROOT);
        if (m.contains("no such file") || m.contains("enoent")) {
            return true;
        }
        return m.contains("not found") && (m.contains("file") || m.contains("source"));
    }
}
