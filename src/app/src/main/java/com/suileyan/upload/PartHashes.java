package com.suileyan.upload;

import java.io.File;
import java.security.MessageDigest;

/** 分片在当前工作线程同步交给 provider，避免保留已取消的排队任务。 */
public final class PartHashes {
    private static final ThreadLocal<PartHashes> current = new ThreadLocal<>();
    private final File file;
    private final String hash;

    private PartHashes(File file, String hash) {
        this.file = file;
        this.hash = hash;
    }

    public static void bind(File file, String hash) { current.set(new PartHashes(file, hash)); }
    public static void clear() { current.remove(); }
    public static String get(File file) {
        var part = current.get();
        return part != null && part.file.equals(file) ? part.hash : null;
    }

    public static String hex(MessageDigest digest) {
        var result = new StringBuilder(64);
        for (byte b : digest.digest()) {
            result.append(Character.forDigit((b >>> 4) & 15, 16));
            result.append(Character.forDigit(b & 15, 16));
        }
        return result.toString();
    }
}
