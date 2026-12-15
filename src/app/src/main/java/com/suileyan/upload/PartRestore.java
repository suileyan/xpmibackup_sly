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

/** 有界预取，输出顺序与清单一致。异常时由最后退出的下载线程回收未消费文件。 */
public final class PartRestore {
    private PartRestore() {}

    @FunctionalInterface
    public interface Download {
        void fetch(long index, File file) throws Exception;
    }

    public static void merge(File parent, OutputStream out, long parts, long size, long chunkSize,
                             Download download) throws Exception {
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
                    while ((n = in.read(buffer)) != -1) out.write(buffer, 0, n);
                }
                if (!file.delete()) throw new IOException("cannot release part: " + file);
                files.remove();
            }
        } catch (ExecutionException e) {
            if (e.getCause() instanceof Exception cause) throw cause;
            throw e;
        } finally {
            pool.shutdownNow();
        }
    }
}
