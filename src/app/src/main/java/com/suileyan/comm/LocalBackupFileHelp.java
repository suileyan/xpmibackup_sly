package com.suileyan.comm;

import android.os.ParcelFileDescriptor;
import android.system.Os;
import java.io.File;

/**
 * 小米备份本地临时文件工具
 */
public final class LocalBackupFileHelp {
    public static final String TEMP_BACKUP_ROOT = "/sdcard/MIUI/backup/AllBackupTemp/";
    private static final String TAG = "XpMiBackup";

    private LocalBackupFileHelp() {
    }

    /**
     * 解析小米备份已经写好的本地文件（返回宿主 AllBackupTemp 下的原始备份文件）。
     *
     * 返回值即上传源，调用方**不要**再整份复制：上传走"边切边传、每片传完即删"，
     * 分片落在 {@code AllBackupTemp/miback/} 而不是源文件目录，手机端峰值占用只跟分片数有关。
     */
    public static File resolveUploadFile(ParcelFileDescriptor pfd, String aidlPath) {
        var file = localBackupFile(aidlPath);
        if (file != null) {
            return file;
        }
        return localBackupFile(readFdPath(pfd));
    }

    /** 每个任务使用独立目录，重试不会覆盖旧线程仍在读取的文件。 */
    public static File createUploadDir() throws java.io.IOException {
        var dir = new File(new File(TEMP_BACKUP_ROOT, "miback"), java.util.UUID.randomUUID().toString());
        if (!dir.mkdirs()) throw new java.io.IOException("create upload dir failed: " + dir);
        return dir;
    }

    public static File createUploadTempFile(String fileName) throws java.io.IOException {
        if (fileName == null || fileName.isEmpty() || ".".equals(fileName) || "..".equals(fileName)
                || !fileName.equals(new File(fileName).getName())) {
            throw new java.io.IOException("invalid upload filename");
        }
        return new File(createUploadDir(), fileName);
    }
    public static void deleteFile(File file) {
        if (file == null) {
            return;
        }
        if (file.exists() && !file.delete()) {
            logError("delete local file failed", new IllegalStateException(file.getAbsolutePath()));
        }
    }

    /**
     * 从文件描述符反查真实路径，AIDL只传虚拟远端路径时使用
     */
    private static String readFdPath(ParcelFileDescriptor pfd) {
        if (pfd == null) {
            return "";
        }
        try {
            return Os.readlink("/proc/self/fd/" + pfd.getFd());
        } catch (Exception e) {
            logError("read upload fd path failed", e);
            return "";
        }
    }

    /**
     * 仅接受AllBackupTemp里的真实文件
     */
    private static File localBackupFile(String path) {
        if (path == null || path.isEmpty()) {
            return null;
        }
        var file = new File(path);
        if (!file.exists() || !file.isFile()) {
            return null;
        }
        return isUnderTempBackupRoot(file) ? file : null;
    }

    /**
     * 判断文件是否位于小米备份固定临时目录下
     */
    private static boolean isUnderTempBackupRoot(File file) {
        try {
            var rootPath = appendSlash(new File(TEMP_BACKUP_ROOT).getCanonicalPath());
            var filePath = file.getCanonicalPath();
            return filePath.startsWith(rootPath);
        } catch (Exception e) {
            logError("check local backup path failed", e);
            return false;
        }
    }

    /**
     * 给目录路径补齐结尾分隔符，用于目录边界判断
     */
    private static String appendSlash(String path) {
        if (path == null || path.endsWith(File.separator)) {
            return path;
        }
        return path + File.separator;
    }

    /**
     * 统一记录本地备份文件处理异常
     */
    private static void logError(String message, Throwable e) {
        LogHelp.e(TAG, message + ": " + e.getClass().getSimpleName() + ": " + e.getMessage(), e);
    }
}
