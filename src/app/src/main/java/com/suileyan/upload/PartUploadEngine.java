package com.suileyan.upload;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 分片上传调度引擎（由 {@code CloudFileHelp.uploadChunked} 的并发代码**搬迁**而来，非重写）。
 *
 * <p>保留线程池 + 背压信号量，因此 {@link UploadConfig#maxConcurrentParts()} 从 1 调到
 * 2/4 即可安全恢复并发；默认 1 → 单线程池 FIFO，严格按提交顺序执行（part0 → part1 → …）。
 *
 * <p>失败 / 取消时 {@link #stopAndAwait()} 必须先于删除分片文件调用，避免读取线程与 unlink
 * 撞车（Android sdcardfs/FUSE 在 read/close 上抛 EIO）。
 *
 * <p>纯 Java，无 android 依赖；上传动作由调用方以 {@link PartUploader} lambda 注入，
 * 因此生产调度路径可被 harness 用假上传器覆盖。
 */
public final class PartUploadEngine implements AutoCloseable {

    /** 单分片上传动作（生产传真实 uploadSingle，测试传假实现） */
    @FunctionalInterface
    public interface PartUploader {
        void upload(PartTask task) throws Exception;
    }

    /** 取消信号（通常接 BackupCancel.isCancelledFor(requestAt)） */
    @FunctionalInterface
    public interface CancelSignal {
        boolean isCancelled();
    }

    /** 分片完成回调（可选） */
    @FunctionalInterface
    public interface PartDoneSink {
        void onPartDone(PartTask task);
    }

    /** 背压等待切片（毫秒）：期间响应取消，不使用固定休眠 */
    private static final long BACKPRESSURE_POLL_MILLIS = 200L;

    private final UploadConfig config;
    private final String taskId;
    private final String filePath;
    private final Semaphore inFlight;
    private final ExecutorService executor;
    private final List<Future<?>> futures = new ArrayList<>();
    private final AtomicReference<UploadException> firstError = new AtomicReference<>();
    private volatile boolean stopped;

    public PartUploadEngine(UploadConfig config, String taskId, String filePath) {
        this.config = config == null ? UploadConfig.defaults() : config;
        this.taskId = taskId == null ? "" : taskId;
        this.filePath = filePath == null ? "" : filePath;
        this.inFlight = new Semaphore(this.config.inFlightLimit());
        this.executor = Executors.newFixedThreadPool(this.config.poolSize());
    }

    public int inFlightLimit() {
        return config.inFlightLimit();
    }

    /**
     * 提交一个分片任务（含背压等待 + 取消感知）。
     *
     * @return true 已提交；false 表示已取消 / 被中断（调用方应停止切分，并自行删除该分片文件）
     */
    public boolean submit(PartTask task, PartUploader uploader, CancelSignal cancel, PartDoneSink done) {
        if (stopped || task == null || uploader == null) {
            return false;
        }
        if (!acquireSlot(cancel)) {
            return false;
        }
        var submitted = false;
        try {
            futures.add(executor.submit(() -> {
                try {
                    // 排队期间备份被取消：直接放弃这一片
                    if (cancel != null && cancel.isCancelled()) {
                        return;
                    }
                    uploader.upload(task);
                    if (done != null) {
                        done.onPartDone(task);
                    }
                } catch (Exception ex) {
                    recordError(ex, task.index());
                    throw new CompletionException(ex);
                } finally {
                    inFlight.release();
                }
            }));
            submitted = true;
            return true;
        } catch (RejectedExecutionException ex) {
            recordError(ex, task.index());
            return false;
        } finally {
            // 未成功提交：归还背压额度，避免泄漏
            if (!submitted) {
                inFlight.release();
            }
        }
    }

    /** 等待全部分片完成；任一失败则停止其余任务并抛出结构化错误 */
    public void awaitAll() throws UploadException {
        try {
            for (var f : futures) {
                f.get();
            }
        } catch (Exception e) {
            stopAndAwait();
            throw firstErrorOr(e);
        }
    }

    /**
     * 取消全部在途分片任务并等待其真正结束——**删除分片文件之前必须调用**。
     * 幂等：重复调用安全。
     */
    public void stopAndAwait() {
        stopped = true;
        for (var f : futures) {
            f.cancel(true);
        }
        try {
            executor.shutdownNow();
            executor.awaitTermination(config.partStopWaitSeconds(), TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void close() {
        executor.shutdown();
    }

    private boolean acquireSlot(CancelSignal cancel) {
        try {
            while (!inFlight.tryAcquire(BACKPRESSURE_POLL_MILLIS, TimeUnit.MILLISECONDS)) {
                if (cancel != null && cancel.isCancelled()) {
                    return false;
                }
            }
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private void recordError(Throwable ex, int partIndex) {
        var mapped = UploadErrorMapper.classify(ex, taskId, filePath, partIndex);
        firstError.compareAndSet(null, new UploadException(mapped, ex));
    }

    private UploadException firstErrorOr(Exception fallback) {
        var recorded = firstError.get();
        if (recorded != null) {
            return recorded;
        }
        return new UploadException(UploadErrorMapper.classify(fallback, taskId, filePath, -1), fallback);
    }
}
