package com.suileyan.upload;

import java.io.File;

/**
 * 单个分片描述：索引 + 落盘文件 + 字节数。
 */
public final class PartTask {

    private final int index;
    private final File partFile;
    private final long size;

    public PartTask(int index, File partFile, long size) {
        this.index = index;
        this.partFile = partFile;
        this.size = size;
    }

    public int index() {
        return index;
    }

    public File partFile() {
        return partFile;
    }

    public long size() {
        return size;
    }

    @Override
    public String toString() {
        return "PartTask{index=" + index + ", size=" + size
                + ", file=" + (partFile == null ? "null" : partFile.getName()) + "}";
    }
}
