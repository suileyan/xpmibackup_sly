import com.suileyan.comm.BackupRetention;
import com.suileyan.cloud.RemoteEntry;
import java.util.List;
import java.util.Map;

public class BackupRetentionT {
    static RemoteEntry dir(String name) {
        return new RemoteEntry(name, 0, true, 0);
    }

    public static void main(String[] args) throws Exception {
        if (!BackupRetentionT.class.desiredAssertionStatus()) throw new IllegalStateException("use -ea");
        var descriptor = new RemoteEntry("descript.xml", 200, false, 0);
        var end = new RemoteEntry("end", 0, false, 0);
        var partial = new RemoteEntry("app.bak.mibackpart.1.2", 1, false, 0);
        var closed = List.of(descriptor, end);
        assert !BackupRetention.hasDescriptor(List.of(end, dir("descript.xml")));
        assert !BackupRetention.hasDescriptor(List.of(new RemoteEntry("descript.xml", 0, false, 0)));
        var current = "backups/20261215_120000";
        var old = "backups/20261211_120000";
        var entries = Map.of(
                "backups", List.of(dir("20261211_120000"), dir("20261212_120000"), dir("20261213_120000"),
                        dir("20261214_120000"), dir("20261215_120000"), dir("other"), dir("../not-backup")),
                current, closed,
                "backups/20261214_120000", List.of(end),
                "backups/20261213_120000", List.of(descriptor),
                "backups/20261212_120000", List.of(descriptor, end, partial),
                old, closed);
        assert BackupRetention.expired("backups", current, 1, entries::get).equals(List.of(old));
        assert BackupRetention.expired("backups", current, 2, entries::get).isEmpty();
        assert BackupRetention.expired("backups", old, 1, entries::get).isEmpty();
        assert BackupRetention.expired("backups", "backups/20261213_120000", 1, entries::get).isEmpty();
        assert BackupRetention.expired("backups", current, 0, path -> { throw new AssertionError(); }).isEmpty();
        var left = java.io.File.createTempFile("descriptor", ".xml");
        var right = java.io.File.createTempFile("remote", ".xml");
        try {
            assert !BackupRetention.sameContents(left, right);
            java.nio.file.Files.writeString(left.toPath(), "<a/>");
            java.nio.file.Files.writeString(right.toPath(), "<b/>");
            assert !BackupRetention.sameContents(left, right);
            java.nio.file.Files.writeString(right.toPath(), "<a/>");
            assert BackupRetention.sameContents(left, right);
        } finally { left.delete(); right.delete(); }
        System.out.println("BackupRetentionT PASS");
    }
}
