import com.suileyan.comm.BackupCompletion;
import com.suileyan.cloud.CloudException;
import com.suileyan.cloud.RetryPolicy;
import com.suileyan.upload.UploadErrorMapper;
import com.suileyan.upload.UploadException;
import java.io.File;
import java.nio.file.Files;
import java.util.concurrent.atomic.AtomicBoolean;

public class BackupCompletionT {
    static void checkEnd(File end, File descriptor, boolean present, boolean same,
                         boolean uploadOK, boolean readbackOK, String expected) throws Exception {
        var events = new StringBuilder();
        var uploaded = new AtomicBoolean();
        try {
            BackupCompletion.beforeEnd(end, descriptor, present, () -> {
                events.append("read ");
                return uploaded.get() ? readbackOK : same;
            }, () -> {
                events.append("upload ");
                uploaded.set(true);
                return uploadOK;
            });
            events.append("end ");
        } catch (IllegalStateException e) {
            events.append("blocked ");
        }
        assert events.toString().trim().equals(expected) : events;
    }

    public static void main(String[] args) throws Exception {
        if (!BackupCompletionT.class.desiredAssertionStatus()) throw new IllegalStateException("use -ea");
        var dir = Files.createTempDirectory("completion");
        var end = Files.createFile(dir.resolve("end")).toFile();
        var descriptor = dir.resolve("descript.xml").toFile();
        try {
            checkEnd(end, descriptor, false, false, true, true, "blocked");
            checkEnd(end, descriptor, true, false, false, false, "end");
            Files.createFile(descriptor.toPath());
            checkEnd(end, descriptor, true, true, true, true, "blocked");
            Files.writeString(descriptor.toPath(), "<backup/>");
            checkEnd(end, descriptor, false, false, true, true, "upload read end");
            checkEnd(end, descriptor, false, false, true, false, "upload read blocked");
            checkEnd(end, descriptor, false, false, false, true, "upload blocked");
            checkEnd(end, descriptor, true, true, false, false, "read end");
            checkEnd(end, descriptor, true, false, true, true, "read upload read end");
            checkEnd(end, descriptor, true, false, true, false, "read upload read blocked");
            Files.writeString(end.toPath(), "invalid");
            checkEnd(end, descriptor, true, true, true, true, "blocked");
        } finally {
            Files.deleteIfExists(end.toPath());
            Files.deleteIfExists(descriptor.toPath());
            Files.delete(dir);
        }
        var events = new java.util.ArrayList<Integer>();
        var cancelled = new AtomicBoolean();
        BackupCompletion.Finish cb = (code, msg) -> events.add(code);
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        try {
            RetryPolicy.webdavPut(cancelled::get, () -> { calls.incrementAndGet(); return 507; });
            throw new AssertionError("507 must fail");
        } catch (CloudException e) {
            assert calls.get() == 1;
            assert BackupCompletion.hostFailureCode(e) == 204;
            var part = new UploadException(UploadErrorMapper.classify(e, "task", "app.bak", 2), e);
            assert !part.error().retryable();
            assert !BackupCompletion.notifyHost(false, part.getMessage(), part, cancelled::get, cb);
            assert events.equals(java.util.List.of(204)) : events;
            assert !BackupCompletion.notifyHost(false, part.getMessage(), part, () -> true, cb);
            assert events.equals(java.util.List.of(204)) : events;
            events.clear();
        }
        assert BackupCompletion.hostFailureCode(new Exception("file HTTP 507")) == -1;
        for (int status : new int[]{403, 404, 409, 500}) {
            calls.set(0);
            try {
                RetryPolicy.webdavPut(cancelled::get, () -> { calls.incrementAndGet(); return status; });
                throw new AssertionError(status);
            } catch (CloudException e) {
                assert calls.get() == (status == 500 ? 4 : 1);
                var part = new UploadException(UploadErrorMapper.classify(e, "task", "app.bak", 3), e);
                assert !BackupCompletion.notifyHost(false, part.getMessage(), part, cancelled::get, cb);
                assert events.equals(java.util.List.of(-10003)) : events;
                events.clear();
            }
        }
        assert BackupCompletion.notifyHost(true, null, null, cancelled::get, cb);
        assert !BackupCompletion.notifyHost(false, "failed", null, cancelled::get, cb);
        assert !BackupCompletion.notifyHost(true, null, null, cancelled::get, null);
        assert !BackupCompletion.notifyHost(true, null, null, cancelled::get, (code, msg) -> false);
        assert !BackupCompletion.notifyHost(true, null, null, cancelled::get, (code, msg) -> {
            cancelled.set(true);
            return events.add(code);
        });
        assert !BackupCompletion.notifyHost(true, null, null, cancelled::get, cb);
        assert !BackupCompletion.notifyHost(false, "failed", null, cancelled::get, cb);
        assert events.equals(java.util.List.of(0, -1, 0)) : events;
        System.out.println("BackupCompletionT PASS");
    }
}
