package com.suileyan.upload;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 按目录跟踪上传。仅观察，不根据空闲时间推断成功或强制结束。 */
public final class BackupActivity {
    public static final class Alert {
        public final String reason, details;
        public final int minutes;

        Alert(String reason, String details, int minutes) {
            this.reason = reason;
            this.details = details;
            this.minutes = minutes;
        }
    }

    private static class Timer {
        long since;
        int reported;

        void reset(long now) {
            since = now;
            reported = 0;
        }

        int due(long now) {
            long idle = now - since;
            int level = idle >= 300_000 ? 5 : idle >= 180_000 ? 3 : idle >= 60_000 ? 1 : 0;
            if (level <= reported) return 0;
            return reported = level;
        }
    }

    private static final class Task extends Timer {
        final String file;
        long current, total;
        String phase = "等待上传线程";

        Task(String file, long now) {
            this.file = file;
            reset(now);
        }
    }

    private final Map<String, Task> active = new HashMap<>();
    private final Timer waiting = new Timer();
    private boolean descriptor, end;
    private int uploaded, failed;
    private final java.util.Set<String> unresolved = new java.util.HashSet<>();

    public void queued(String id, String file, long now) {
        active.put(id, new Task(file, now));
    }

    public void phase(String id, String phase, long now) {
        var task = active.get(id);
        if (task == null) return;
        task.phase = phase;
        task.reset(now);
    }

    public void progress(String id, long current, long total, long now) {
        var task = active.get(id);
        if (task == null || current <= task.current) return;
        task.current = current;
        task.total = total;
        phase(id, total > 0 && current >= total ? "等待文件提交或完成回调" : "上传中", now);
    }

    public String finish(String id, boolean success, long now) {
        var task = active.remove(id);
        if (task == null) return "忽略过期任务";
        if (success) {
            unresolved.remove(task.file);
            uploaded++;
            descriptor |= "descript.xml".equals(task.file);
            end |= "end".equals(task.file);
        } else {
            unresolved.add(task.file);
            failed++;
        }
        waiting.reset(now);
        return (success ? "已上传 " : "上传失败 ") + task.file + summary();
    }

    private String summary() {
        return " active=" + active.size() + " uploaded=" + uploaded + " failedAttempts=" + failed
                + " descript.xml=" + descriptor + " end=" + end;
    }

    public List<Alert> poll(long now) {
        var result = new ArrayList<Alert>();
        for (var entry : active.entrySet()) {
            var t = entry.getValue();
            var level = t.due(now);
            if (level > 0) result.add(new Alert(t.phase, "task=" + entry.getKey() + " file=" + t.file
                    + " bytes=" + t.current + "/" + t.total + " idleMs=" + (now - t.since) + summary(), level));
        }
        if (active.isEmpty() && !end && unresolved.isEmpty()) {
            var level = waiting.due(now);
            if (level > 0) result.add(new Alert(descriptor ? "等待宿主发送 end" : "等待下一项或 descript.xml",
                    "idleMs=" + (now - waiting.since) + summary(), level));
        }
        return result;
    }

    public boolean done() {
        return active.isEmpty() && (end || !unresolved.isEmpty() || waiting.reported == 5);
    }
}
