package com.suileyan.upload;

/**
 * 上传租约：上传任务持有期间，禁止删除对应本地源文件。
 * 上传任务生命周期与本地文件删除生命周期由此绑定，消除「上传中源文件被提前删除」竞态。
 */
public final class UploadLease {

    private final String filePath;
    private final String taskId;
    private final long createTime;
    private final long expireTime;

    public UploadLease(String filePath, String taskId, long createTime, long expireTime) {
        this.filePath = filePath;
        this.taskId = taskId;
        this.createTime = createTime;
        this.expireTime = expireTime;
    }

    public String filePath() {
        return filePath;
    }

    public String taskId() {
        return taskId;
    }

    public long createTime() {
        return createTime;
    }

    public long expireTime() {
        return expireTime;
    }

    /** 租约是否已过期（进程被杀后残留的陈旧租约据此判定，避免永久阻塞删除） */
    public boolean isExpired(long now) {
        return now >= expireTime;
    }

    /** 续期，返回新的租约快照 */
    public UploadLease renew(long now, long ttlMillis) {
        return new UploadLease(filePath, taskId, now, now + ttlMillis);
    }

    @Override
    public String toString() {
        return "UploadLease{file=" + filePath + ", taskId=" + taskId
                + ", create=" + createTime + ", expire=" + expireTime + "}";
    }
}
