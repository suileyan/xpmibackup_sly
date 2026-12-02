package com.suileyan.upload;

/**
 * 上传 / 删除结构化错误码。
 */
public enum UploadErrorCode {
    /** 单个分片上传失败 */
    UPLOAD_PART_FAILED,
    /** 云端返回错误（HTTP 5xx / 429 / 网络等，通常可重试） */
    UPLOAD_REMOTE_ERROR,
    /** 本地源文件缺失 / 不可读 */
    UPLOAD_SOURCE_MISSING,
    /** 删除被在途上传阻止 */
    DELETE_BLOCKED_BY_UPLOAD,
    /** 备份被取消 */
    UPLOAD_CANCELLED
}
