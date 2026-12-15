package com.suileyan.comm;

import java.io.File;
import java.util.concurrent.Callable;
import java.util.function.BooleanSupplier;

/** end 前的描述文件核对，以及提交后仅通知一次宿主的收尾规则。 */
public final class BackupCompletion {
    private BackupCompletion() {}

    public static void beforeEnd(File end, File descriptor, boolean remotePresent,
                                 Callable<Boolean> matches, Callable<Boolean> upload) throws Exception {
        if (!end.isFile() || end.length() != 0) {
            throw new IllegalStateException("end 必须是零字节文件");
        }
        if (!descriptor.exists() && remotePresent) return;
        if (!descriptor.isFile() || descriptor.length() == 0) {
            throw new IllegalStateException("未确认非空 descript.xml，暂不上传 end");
        }
        if (remotePresent && matches.call()) return;
        if (!upload.call()) throw new IllegalStateException("补传 descript.xml 失败，暂不上传 end");
        // 即使首次上传也须回读，避免目录枚举失败或远端写入未生效时错误收尾。
        if (!matches.call()) throw new IllegalStateException("远端 descript.xml 内容不一致，暂不上传 end");
    }

    public interface Finish {
        boolean send(int code, String message);
    }

    /** 租约状态已更新。只有成功通知送达且宿主未取消时才允许后续清理。 */
    public static boolean notifyHost(boolean committed, String failure, BooleanSupplier cancelled, Finish finish) {
        if (finish == null || cancelled.getAsBoolean()) return false;
        if (!committed) {
            if (failure != null) finish.send(-1, failure);
            return false;
        }
        return finish.send(0, "success") && !cancelled.getAsBoolean();
    }
}
