package com.suileyan.comm;

import com.suileyan.cloud.RemoteEntry;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.TreeSet;

/** 只对已观察到收尾标记的目录应用保留数。目录枚举失败时不执行删除。 */
public final class BackupRetention {
    private BackupRetention() {}

    public interface Directory {
        List<RemoteEntry> list(String path) throws Exception;
    }

    public static boolean hasDescriptor(List<RemoteEntry> entries) {
        for (var file : entries) {
            if (!file.directory && "descript.xml".equals(file.name) && file.size > 0) return true;
        }
        return false;
    }

    public static boolean sameContents(java.io.File left, java.io.File right) throws java.io.IOException {
        if (left.length() == 0 || left.length() != right.length()) return false;
        try (var a = new java.io.BufferedInputStream(new java.io.FileInputStream(left));
             var b = new java.io.BufferedInputStream(new java.io.FileInputStream(right))) {
            int value;
            while ((value = a.read()) != -1) if (value != b.read()) return false;
            return b.read() == -1;
        }
    }

    static boolean relevant(RemoteEntry e) {
        return e.directory || "descript.xml".equals(e.name) || "end".equals(e.name) || unfinished(e.name);
    }

    private static boolean unfinished(String name) {
        return name != null && (name.contains(".mibackpart.") || name.endsWith(".mibak.uploading.json"));
    }

    private static boolean closed(List<RemoteEntry> entries) {
        if (!hasDescriptor(entries)) return false;
        boolean found = false;
        for (var file : entries) {
            if (file.directory || file.name == null) continue;
            if (unfinished(file.name)) return false;
            if ("end".equals(file.name) && file.size == 0) found = true;
        }
        return found;
    }

    public static List<String> expired(String root, String current, int keep, Directory directory) throws Exception {
        var result = new ArrayList<String>();
        if (keep <= 0 || current == null || current.isEmpty()) return result;
        var prefix = root.isEmpty() || root.endsWith("/") ? root : root + "/";
        var paths = new TreeSet<String>(Collections.reverseOrder());
        for (var entry : directory.list(root)) {
            if (entry.directory && entry.name != null && entry.name.matches("[0-9]{8}_[0-9]{6}")) {
                paths.add(prefix + entry.name);
            }
        }
        if (paths.size() <= keep || !paths.contains(current)) return result;
        if (!closed(directory.list(current))) return result;
        int retained = 0;
        for (var path : paths) {
            if (!path.equals(current) && !closed(directory.list(path))) continue;
            if (++retained > keep && path.compareTo(current) < 0) result.add(path);
        }
        return result;
    }
}
