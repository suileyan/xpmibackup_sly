package com.suileyan.upload;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayDeque;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** 有界预取，输出顺序与清单一致。返回前等待下载线程回收本次请求的未消费文件。 */
public final class PartRestore {
    private PartRestore() {}

    @FunctionalInterface
    public interface Download {
        void fetch(long index, File file) throws Exception;
    }

    public static void merge(File parent, OutputStream out, long parts, long size, long chunkSize,
                             Download download) throws Exception {
        merge(parent, out, parts, size, chunkSize, java.util.Collections.emptyList(), download);
    }

    public static void merge(File parent, OutputStream out, long parts, long size, long chunkSize,
                             java.util.List<String> hashes, Download download) throws Exception {
        var digest = hashes.isEmpty() ? null : java.security.MessageDigest.getInstance("SHA-256");
        var files = new ArrayDeque<File>();
        var pending = new ArrayDeque<Future<?>>();
        var pool = new ThreadPoolExecutor(3, 3, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>()) {
            @Override protected void terminated() {
                for (var file : files) file.delete();
            }
        };
        var buffer = new byte[1024 * 1024];
        try {
            long next = 0;
            for (long i = 0; i < parts; i++) {
                while (next < parts && pending.size() < 3) {
                    var index = next++;
                    var file = File.createTempFile("mibak_part", ".tmp", parent);
                    files.add(file);
                    pending.add(pool.submit(() -> {
                        download.fetch(index, file);
                        return null;
                    }));
                }
                pending.remove().get();
                var file = files.element();
                if (size > 0 && chunkSize > 0 && file.length() != Math.min(chunkSize, size - i * chunkSize)) {
                    throw new IOException("invalid part length: " + i);
                }
                try (var in = new FileInputStream(file)) {
                    int n;
                    while ((n = in.read(buffer)) != -1) {
                        if (digest != null) digest.update(buffer, 0, n);
                        out.write(buffer, 0, n);
                    }
                }
                if (digest != null && !PartHashes.hex(digest).equalsIgnoreCase(hashes.get((int) i))) {
                    throw new IOException("SHA-256 mismatch for part " + i);
                }
                if (!file.delete()) throw new IOException("cannot release part: " + file);
                files.remove();
            }
        } catch (ExecutionException e) {
            if (e.getCause() instanceof Exception cause) throw cause;
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw e;
        } finally {
            pool.shutdownNow();
            // 宿主可能返回即退出，必须等待 terminated() 完成。超时的下载仍由其线程
            // 退出时清理，不能抢先删除仍被写入的路径，也不扫描其他恢复任务的文件。
            var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            boolean interrupted = Thread.interrupted();
            try {
                while (!pool.isTerminated()) {
                    var remaining = deadline - System.nanoTime();
                    if (remaining <= 0) break;
                    try {
                        if (pool.awaitTermination(remaining, TimeUnit.NANOSECONDS)) break;
                    } catch (InterruptedException e) {
                        interrupted = true;
                    }
                }
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
        }
    }
}
