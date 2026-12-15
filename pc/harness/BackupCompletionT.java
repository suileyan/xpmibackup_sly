import com.suileyan.comm.BackupCompletion;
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
        assert BackupCompletion.notifyHost(true, null, cancelled::get, cb);
        assert !BackupCompletion.notifyHost(false, "failed", cancelled::get, cb);
        assert !BackupCompletion.notifyHost(true, null, cancelled::get, null);
        assert !BackupCompletion.notifyHost(true, null, cancelled::get, (code, msg) -> false);
        assert !BackupCompletion.notifyHost(true, null, cancelled::get, (code, msg) -> {
            cancelled.set(true);
            return events.add(code);
        });
        assert !BackupCompletion.notifyHost(true, null, cancelled::get, cb);
        assert !BackupCompletion.notifyHost(false, "failed", cancelled::get, cb);
        assert events.equals(java.util.List.of(0, -1, 0)) : events;
        System.out.println("BackupCompletionT PASS");
    }
}
