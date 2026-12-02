package com.suileyan.upload;

import java.io.File;

/**
 * 路径规范化。
 *
 * 上传侧（acquire 租约）与删除侧（{@link DeleteGuard}）必须使用同一套 key，
 * 否则 Android 上 {@code /sdcard/...} 与 {@code /storage/emulated/0/...} 会被当成
 * 两个不同路径，删除守卫失效。
 */
public final class UploadPaths {

    private UploadPaths() {
    }

    public static String canonical(File file) {
        if (file == null) {
            return "";
        }
        return canonical(file.getAbsolutePath());
    }

    public static String canonical(String path) {
        if (path == null || path.isEmpty()) {
            return "";
        }
        try {
            return new File(path).getCanonicalPath();
        } catch (Exception e) {
            return new File(path).getAbsolutePath();
        }
    }
}
