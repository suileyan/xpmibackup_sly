package com.suileyan.comm;

import com.suileyan.cloud.RetryPolicy;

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

    // 小米 DFS 的 204 是远端磁盘错误。NAS 服务会直接处理此错误，通用 -1 则会重新提交上传。
    public static int hostFailureCode(Throwable cause) {
        int status = RetryPolicy.failedPutStatus(cause);
        if (status == 507) return 204;
        // PUT 已经按策略重试完毕。DFS 的服务不可用回调使小米暂停并允许用户重试。
        // 具体 HTTP 原因保留在消息和日志中。非 WebDAV 错误沿用原有处理。
        return status >= 400 && status < 600 ? -10003 : -1;
    }

    /** 租约状态已更新。只有成功通知送达且宿主未取消时才允许后续清理。 */
    public static boolean notifyHost(boolean committed, String failure, Throwable cause,
                                     BooleanSupplier cancelled, Finish finish) {
        if (finish == null || cancelled.getAsBoolean()) return false;
        if (!committed) {
            if (failure != null) finish.send(hostFailureCode(cause), failure);
            return false;
        }
        return finish.send(0, "success") && !cancelled.getAsBoolean();
    }
}
