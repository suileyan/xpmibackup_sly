import com.suileyan.cloud.CloudException;
import com.suileyan.cloud.RetryPolicy;
import com.suileyan.upload.UploadErrorMapper;
import com.suileyan.upload.Clock;
import com.suileyan.upload.DeleteDecision;
import com.suileyan.upload.DeleteGuard;
import com.suileyan.upload.PartTask;
import com.suileyan.upload.PartUploadEngine;
import com.suileyan.upload.UploadConfig;
import com.suileyan.upload.UploadErrorCode;
import com.suileyan.upload.UploadException;
import com.suileyan.upload.UploadLeaseManager;
import com.suileyan.upload.UploadState;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 分片上传可靠性测试（纯 Java，零 android 依赖，复用 pc/harness 约定）。
 *
 * 覆盖任务书 Test 1–4，外加配置钳制与租约过期（Crash Recovery 雏形）：
 *   Test 1 顺序上传：10 parts 按 part0..part9 顺序完成，并发峰值 1
 *   Test 2 上传中触发删除：删除被阻止，文件仍在
 *   Test 3 分片 502 失败：本地文件保留、任务失败、错误可重试
 *   Test 4 上传成功：commit 后允许删除
 *
 * 用法：bash pc/harness/run-upload.sh
 */
public class UploadReliabilityT {

    static int passed = 0, failed = 0;

    static void check(String name, boolean ok, String detail) {
        System.out.println((ok ? "PASS  " : "FAIL  ") + name + (detail.isEmpty() ? "" : "   [" + detail + "]"));
        if (ok) {
            passed++;
        } else {
            failed++;
        }
    }

    static void check(String name, boolean ok) {
        check(name, ok, "");
    }

    /** 假钟：可手动推进，驱动租约过期判定 */
    static final class FakeClock implements Clock {
        long t = 1_000_000L;

        @Override
        public long now() {
            return t;
        }

        void advance(long ms) {
            t += ms;
        }
    }

    /** 记录完成顺序与并发峰值的假上传器；可按 index 注入失败 */
    static final class RecordingUploader implements PartUploadEngine.PartUploader {
        final List<Integer> order = Collections.synchronizedList(new ArrayList<Integer>());
        final AtomicInteger current = new AtomicInteger(0);
        final AtomicInteger maxConcurrent = new AtomicInteger(0);
        int failAt = -1;

        @Override
        public void upload(PartTask task) throws Exception {
            var c = current.incrementAndGet();
            maxConcurrent.accumulateAndGet(c, Math::max);
            try {
                if (task.index() == failAt) {
                    throw new CloudException(CloudException.Kind.REMOTE,
                            "阿里云盘分片上传 HTTP 502: ServiceUnavailable");
                }
                order.add(task.index());
            } finally {
                current.decrementAndGet();
            }
        }
    }

    public static void main(String[] args) throws Exception {
        test1Sequential();
        test2DeleteBlockedDuringUpload();
        test3PartFailedKeepsLocalFile();
        test4CommitAllowsDelete();
        testConfigClamp();
        testConfigBudget();
        testLeaseExpiry();
        testFailFast();
        testLargeSchedule();
        testWebdavPut();
        testRestore();
        testRestoreAbort();
        testPartHashes();

        System.out.println();
        System.out.println("通过 " + passed + " / 失败 " + failed);
        System.exit(failed == 0 ? 0 : 1);
    }

    /** Test 1：顺序上传（并发上限 1）→ 严格按 part0..part9 顺序完成，并发峰值 1 */
    static void test1Sequential() throws Exception {
        var config = UploadConfig.of(1);
        check("Test1 config.sequential()==true", config.sequential());
        var engine = new PartUploadEngine(config, "task-seq", "/tmp/seq.bin");
        var up = new RecordingUploader();
        for (var i = 0; i < 10; i++) {
            engine.submit(new PartTask(i, new File("/tmp/seq.bin.part" + i), 1024L), up, () -> false, null);
        }
        engine.awaitAll();
        engine.close();

        var expected = new ArrayList<Integer>();
        for (var i = 0; i < 10; i++) {
            expected.add(i);
        }
        check("Test1 完成顺序 part0..part9", up.order.equals(expected), up.order.toString());
        check("Test1 并发峰值 == 1", up.maxConcurrent.get() == 1, "max=" + up.maxConcurrent.get());
    }

    /** Test 2：上传运行中触发删除 → 删除被阻止、文件仍在 */
    static void test2DeleteBlockedDuringUpload() throws Exception {
        var clock = new FakeClock();
        var leases = new UploadLeaseManager(clock);
        var guard = new DeleteGuard(leases);
        var file = File.createTempFile("upload-lease", ".bin");
        try {
            leases.acquire(file.getAbsolutePath(), "task-del", UploadConfig.DEFAULT_LEASE_TTL_MILLIS);
            var decision = guard.check(file);
            check("Test2 在途上传 → DELETE_BLOCKED_BY_UPLOAD",
                    decision == DeleteDecision.DELETE_BLOCKED_BY_UPLOAD, decision.toString());
            check("Test2 isFileUploading == true", leases.isFileUploading(file.getAbsolutePath()));
            // 模拟删除动作：仅当 ALLOW 才执行
            if (decision == DeleteDecision.ALLOW) {
                file.delete();
            }
            check("Test2 文件仍存在（未被删除）", file.exists());
        } finally {
            leases.clear(file.getAbsolutePath());
            file.delete();
        }
    }

    /** Test 3：分片 5 返回 HTTP 502 → 任务失败、本地文件保留、错误可重试 */
    static void test3PartFailedKeepsLocalFile() throws Exception {
        var clock = new FakeClock();
        var leases = new UploadLeaseManager(clock);
        var guard = new DeleteGuard(leases);
        var file = File.createTempFile("upload-502", ".bin");
        var path = file.getAbsolutePath();
        leases.acquire(path, "task-502", UploadConfig.DEFAULT_LEASE_TTL_MILLIS);

        var engine = new PartUploadEngine(UploadConfig.of(1), "task-502", path);
        var up = new RecordingUploader();
        up.failAt = 5;
        for (var i = 0; i < 10; i++) {
            engine.submit(new PartTask(i, new File(path + ".part" + i), 1024L), up, () -> false, null);
        }
        var caught = (UploadException) null;
        try {
            engine.awaitAll();
        } catch (UploadException e) {
            caught = e;
        }
        engine.close();

        check("Test3 抛出 UploadException", caught != null);
        if (caught != null) {
            check("Test3 错误码 == UPLOAD_REMOTE_ERROR",
                    caught.error().code() == UploadErrorCode.UPLOAD_REMOTE_ERROR, String.valueOf(caught.error().code()));
            check("Test3 partIndex == 5", caught.error().partIndex() == 5, "part=" + caught.error().partIndex());
            check("Test3 retryable == true", caught.error().retryable());
            check("Test3 含 taskId", "task-502".equals(caught.error().taskId()));
            check("Test3 含 filePath", caught.error().filePath().contains("upload-502"));
            check("Test3 message 含错误码与 part",
                    caught.error().message().contains("UPLOAD_REMOTE_ERROR") && caught.error().message().contains("part=5"),
                    caught.error().message());
        }

        // 失败 → release（保留本地源文件）
        leases.release(path, caught != null ? caught.error() : null);
        check("Test3 本地源文件保留", file.exists());
        check("Test3 失败后不进入删除流程（决策非 ALLOW）",
                guard.check(file) != DeleteDecision.ALLOW, String.valueOf(guard.check(file)));
        check("Test3 lastError 已记录", leases.lastErrorFor(path) != null);

        // 可重试：再次 acquire 成功
        leases.acquire(path, "task-502-retry", UploadConfig.DEFAULT_LEASE_TTL_MILLIS);
        check("Test3 可重试（再次 acquire 成功）", leases.isFileUploading(path));
        leases.clear(path);
        file.delete();
    }

    /** Test 4：上传成功 → commit → 允许删除 */
    static void test4CommitAllowsDelete() throws Exception {
        var clock = new FakeClock();
        var leases = new UploadLeaseManager(clock);
        var guard = new DeleteGuard(leases);
        var file = File.createTempFile("upload-commit", ".bin");
        var path = file.getAbsolutePath();
        leases.acquire(path, "task-ok", UploadConfig.DEFAULT_LEASE_TTL_MILLIS);

        var engine = new PartUploadEngine(UploadConfig.of(1), "task-ok", path);
        var up = new RecordingUploader();
        for (var i = 0; i < 3; i++) {
            engine.submit(new PartTask(i, new File(path + ".part" + i), 512L), up, () -> false, null);
        }
        engine.awaitAll();
        engine.close();

        leases.commit(path);
        check("Test4 commit 后 state == COMMITTED",
                leases.stateOf(path) == UploadState.COMMITTED, String.valueOf(leases.stateOf(path)));
        var decision = guard.check(file);
        check("Test4 commit 后允许删除", decision == DeleteDecision.ALLOW, decision.toString());
        var deleted = decision == DeleteDecision.ALLOW && file.delete();
        check("Test4 文件已删除", deleted && !file.exists());
        leases.clear(path);
    }

    /** 配置钳制：默认 1、区间 [1,64]、inFlightLimit = poolSize + 2（保留背压） */
    static void testConfigClamp() {
        check("UploadConfig 默认 1", UploadConfig.defaults().maxConcurrentParts() == 1);
        check("UploadConfig 钳下界 0→1", UploadConfig.of(0).maxConcurrentParts() == 1);
        check("UploadConfig 钳上界 999→64", UploadConfig.of(999).maxConcurrentParts() == 64);
        check("UploadConfig 2 → 非顺序", UploadConfig.of(2).maxConcurrentParts() == 2 && !UploadConfig.of(2).sequential());
        check("UploadConfig inFlightLimit == poolSize+2", UploadConfig.of(1).inFlightLimit() == 3);
    }

    /** 磁盘预算：并发 × 切片不得超 1GB，防止「32 并发 × 500MB 切片 = 17GB 临时分片」 */
    static void testConfigBudget() {
        var mb = 1024L * 1024L;
        check("预算 32 并发 × 500MB → 2", UploadConfig.of(32, 500 * mb).maxConcurrentParts() == 2);
        check("预算 32 并发 × 64MB → 16", UploadConfig.of(32, 64 * mb).maxConcurrentParts() == 16);
        check("预算 1 并发 × 500MB → 1", UploadConfig.of(1, 500 * mb).maxConcurrentParts() == 1);
        check("预算 0 切片 → 保留原并发", UploadConfig.of(8, 0).maxConcurrentParts() == 8);
        check("预算 8 并发 × 8MB → 8（不超用户配置）", UploadConfig.of(8, 8 * mb).maxConcurrentParts() == 8);
    }

    /** 租约过期：进程被杀残留的陈旧租约不得永久阻塞删除（Crash Recovery 雏形） */
    static void testLeaseExpiry() {
        var clock = new FakeClock();
        var leases = new UploadLeaseManager(clock);
        var guard = new DeleteGuard(leases);
        var path = new File(System.getProperty("java.io.tmpdir"), "expired-lease.bin").getAbsolutePath();
        leases.acquire(path, "task-stale", 1000L);
        check("租约未过期 → 阻止删除", guard.check(path) == DeleteDecision.DELETE_BLOCKED_BY_UPLOAD);
        clock.advance(2000L);
        check("租约过期 → 不再视为在途上传", !leases.isFileUploading(path));
        check("租约过期 → 决策不再是 BLOCKED",
                guard.check(path) != DeleteDecision.DELETE_BLOCKED_BY_UPLOAD, String.valueOf(guard.check(path)));
        leases.clear(path);
    }

    static void testLargeSchedule() throws Exception {
        var bytes = new java.util.concurrent.atomic.AtomicLong();
        try (var engine = new PartUploadEngine(UploadConfig.of(4), "700GiB", "source")) {
            for (int i = 0; i < 11200; i++) {
                if (!engine.submit(new PartTask(i, new File("part" + i), 64L << 20),
                        task -> bytes.addAndGet(task.size()), null, null)) throw new AssertionError(i);
            }
            engine.awaitAll();
            check("11200 parts, 64-bit total", bytes.get() == (700L << 30));
        }
    }

    static void testFailFast() throws Exception {
        var engine = new PartUploadEngine(UploadConfig.of(2), "first-error", "source");
        var blocked = new java.util.concurrent.CountDownLatch(1);
        var entered = new java.util.concurrent.CountDownLatch(1);
        try {
            engine.submit(new PartTask(0, new File("a"), 1), task -> {
                entered.countDown();
                if (!blocked.await(5, java.util.concurrent.TimeUnit.SECONDS)) blocked.countDown();
            }, null, null);
            check("worker started", entered.await(2, java.util.concurrent.TimeUnit.SECONDS));
            engine.submit(new PartTask(1, new File("b"), 1), task -> {
                throw new java.io.IOException("disk full");
            }, null, null);
            try {
                engine.awaitAll();
                check("expected failure", false);
            } catch (UploadException e) {
                check("later error bypasses blocked part", e.error().partIndex() == 1 && blocked.getCount() == 1
                        && entered.getCount() == 0);
                check("no more submissions", !engine.submit(new PartTask(2, new File("c"), 1), t -> {}, null, null));
            }
        } finally {
            check("workers stopped", engine.stopAndAwait());
            blocked.countDown();
        }
        var cancelled = new PartUploadEngine(UploadConfig.of(1), "cancel", "source");
        try {
            cancelled.submit(new PartTask(0, new File("a"), 1), t -> {}, null, null);
            check("cancel during await", !cancelled.awaitAll(() -> true));
        } finally {
            cancelled.stopAndAwait();
        }
    }

    static void testPartHashes() throws Exception {
        var dir = java.nio.file.Files.createTempDirectory("hashrestore").toFile();
        var hashes = List.of("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                "18ac3e7343f016890c510e93f935261169d9e3f565436429830faf0934f4f8e4");
        com.suileyan.upload.PartHashes.validate(1, 2, "", List.of());
        com.suileyan.upload.PartHashes.validate(2, 2, "SHA-256", hashes);
        var out = new java.io.ByteArrayOutputStream();
        com.suileyan.upload.PartRestore.merge(dir, out, 2, 4, 3, hashes,
                (idx, file) -> java.nio.file.Files.writeString(file.toPath(), idx == 0 ? "abc" : "d"));
        check("v2 valid SHA-256", out.toString().equals("abcd"));
        try {
            com.suileyan.upload.PartRestore.merge(dir, out, 2, 4, 3, hashes,
                    (idx, file) -> java.nio.file.Files.writeString(file.toPath(), idx == 0 ? "abc" : "x"));
            check("same-length corruption", false);
        } catch (java.io.IOException e) {
            check("same-length corruption", e.getMessage().contains("SHA-256 mismatch for part 1"));
        }
        try {
            com.suileyan.upload.PartHashes.validate(2, 2, "SHA-256", List.of());
            check("missing v2 hashes", false);
        } catch (java.io.IOException expected) {
            check("missing v2 hashes", true);
        }
        for (var algorithm : List.of("", "MD5", "SHA-256")) {
            try {
                com.suileyan.upload.PartHashes.validate(2, 2, algorithm,
                        algorithm.equals("SHA-256") ? List.of(hashes.get(0), "bad") : hashes);
                check("invalid digest or algorithm accepted", false);
            } catch (java.io.IOException expected) {
                check("reject invalid digest or algorithm " + algorithm, true);
            }
        }
        dir.delete();
    }

    static void testWebdavPut() throws Exception {
        var calls = new AtomicInteger();
        RetryPolicy.webdavPut(() -> false, () -> {
            if (calls.incrementAndGet() == 1) throw new java.io.IOException("unexpected end of stream on http://pc/");
            return 201;
        });
        check("WebDAV transient PUT recovered", calls.get() == 2);
        calls.set(0);
        try {
            RetryPolicy.webdavPut(() -> false, () -> {
                calls.incrementAndGet();
                throw new java.io.IOException("unexpected end of stream on http://pc/");
            });
            throw new AssertionError();
        } catch (CloudException e) {
            check("WebDAV exhausted PUT stays retryable", calls.get() == 4
                    && e.kind() == CloudException.Kind.NETWORK
                    && UploadErrorMapper.classify(e, "task", "demo", 4).retryable());
        }
        for (int code : new int[]{401, 403, 405, 409, 507}) {
            calls.set(0);
            try {
                RetryPolicy.webdavPut(() -> false, () -> { calls.incrementAndGet(); return code; });
                throw new AssertionError();
            } catch (CloudException e) {
                check("WebDAV permanent HTTP " + code, calls.get() == 1 && !RetryPolicy.isRetryable(e));
            }
        }
        calls.set(0);
        try {
            RetryPolicy.webdavPut(() -> calls.get() > 0, () -> { calls.incrementAndGet(); return 503; });
            throw new AssertionError();
        } catch (CloudException e) {
            check("WebDAV cancel before replay", calls.get() == 1 && e.kind() == CloudException.Kind.LOCAL);
        }
    }

    static void testRestoreAbort() throws Exception {
        var dir = java.nio.file.Files.createTempDirectory("restore-abort").toFile();
        var other = File.createTempFile("mibak_part", ".tmp", dir);
        var fetching = new java.util.concurrent.CountDownLatch(2);
        var stopped = new AtomicInteger();
        try {
            com.suileyan.upload.PartRestore.merge(dir, java.io.OutputStream.nullOutputStream(), 3, 3, 1,
                    Collections.nCopies(3, "0".repeat(64)), (idx, file) -> {
                        if (idx == 0) {
                            if (!fetching.await(3, java.util.concurrent.TimeUnit.SECONDS)) throw new AssertionError();
                            java.nio.file.Files.writeString(file.toPath(), "x");
                            return;
                        }
                        fetching.countDown();
                        try {
                            new java.util.concurrent.CountDownLatch(1).await(10, java.util.concurrent.TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            // 模拟中断后网络库仍在收尾、写入最后一批字节。
                            java.nio.file.Files.writeString(file.toPath(), "y");
                            stopped.incrementAndGet();
                        }
                    });
            throw new AssertionError();
        } catch (java.io.IOException e) {
            check("restore drains prefetch before returning checksum error",
                    e.getMessage().contains("SHA-256 mismatch") && stopped.get() == 2);
            check("restore leaves only unrelated files", dir.list().length == 1 && other.isFile());
        }
        try {
            Thread.currentThread().interrupt();
            com.suileyan.upload.PartRestore.merge(dir, java.io.OutputStream.nullOutputStream(), 1, 1, 1,
                    (idx, file) -> new java.util.concurrent.CountDownLatch(1).await(10, java.util.concurrent.TimeUnit.SECONDS));
            throw new AssertionError();
        } catch (InterruptedException e) {
            check("interrupted restore preserves interrupt and drains files",
                    Thread.interrupted() && dir.list().length == 1 && other.isFile());
        } finally {
            other.delete();
            dir.delete();
        }
    }

    static void testRestore() throws Exception {
        var dir = java.nio.file.Files.createTempDirectory("restore").toFile();
        var out = new java.io.ByteArrayOutputStream();
        var second = new java.util.concurrent.CountDownLatch(1);
        var peak = new AtomicInteger();
        com.suileyan.upload.PartRestore.merge(dir, out, 10, 19, 2, (idx, file) -> {
            peak.accumulateAndGet(dir.list().length, Math::max);
            if (idx == 0 && !second.await(3, java.util.concurrent.TimeUnit.SECONDS)) throw new java.io.IOException();
            java.nio.file.Files.writeString(file.toPath(), String.valueOf(idx).repeat(idx == 9 ? 1 : 2));
            if (idx == 1) second.countDown();
        });
        check("ordered merge", out.toString().equals("0011223344556677889"));
        check("bounded temp files", peak.get() <= 3 && dir.list().length == 0);
        try {
            com.suileyan.upload.PartRestore.merge(dir, out, 1, 2, 2, (idx, file) -> {});
            check("short part must fail", false);
        } catch (java.io.IOException expected) {
            check("reject short part", expected.getMessage().contains("invalid part length"));
        }
        dir.delete();
    }
}
