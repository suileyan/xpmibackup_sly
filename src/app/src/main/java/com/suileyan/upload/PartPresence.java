package com.suileyan.upload;

import java.util.LinkedHashMap;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;

/** 同一批的并发请求只探测一次。批量结果只能免去 HEAD，跳过 PUT 仍需内容一致。 */
public final class PartPresence {
    public static final int WIDTH = 256;
    private final LinkedHashMap<String, FutureTask<String>> windows = new LinkedHashMap<>();

    public boolean needsDigest(String key, int offset, Callable<String> probe) throws java.io.IOException {
        return state(key, offset, probe) != '0';
    }

    // 0 缺失，1 当前目录或旧端待确认，2 旧会话候选，仍须校验摘要。
    public char state(String key, int offset, Callable<String> probe) throws java.io.IOException {
        FutureTask<String> task;
        synchronized (windows) {
            task = windows.get(key);
            if (task == null) {
                task = new FutureTask<>(probe);
                windows.put(key, task);
                if (windows.size() > 64) windows.remove(windows.keySet().iterator().next());
            }
        }
        task.run(); // FutureTask 仅执行一次，网络等待不占用 windows 锁。
        try {
            String bits = task.get();
            return bits == null || bits.length() != WIDTH ? '1' : bits.charAt(offset);
        } catch (ExecutionException e) {
            return '1';
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new java.io.InterruptedIOException("part probe interrupted");
        }
    }
}
