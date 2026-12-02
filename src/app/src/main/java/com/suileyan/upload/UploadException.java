package com.suileyan.upload;

/**
 * 携带 {@link UploadError} 的受检异常，供上层按错误码处理。
 */
public final class UploadException extends Exception {

    private final UploadError error;

    public UploadException(UploadError error) {
        super(error == null ? "upload error" : error.message());
        this.error = error == null ? fallback() : error;
    }

    public UploadException(UploadError error, Throwable cause) {
        super(error == null ? "upload error" : error.message(), cause);
        this.error = error == null ? fallback() : error;
    }

    public UploadError error() {
        return error;
    }

    private static UploadError fallback() {
        return new UploadError(UploadErrorCode.UPLOAD_PART_FAILED, "", "", -1, "", false);
    }
}
