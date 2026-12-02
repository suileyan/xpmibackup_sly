package com.suileyan.upload;

/**
 * 删除守卫决策结果。
 */
public enum DeleteDecision {
    /** 允许删除本地源文件 */
    ALLOW,
    /** 被在途上传阻止（禁止删除） */
    DELETE_BLOCKED_BY_UPLOAD,
    /** 延后删除（上传失败等，保留本地文件等待重试） */
    DELETE_DEFERRED
}
