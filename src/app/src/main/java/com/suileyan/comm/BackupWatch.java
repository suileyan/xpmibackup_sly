package com.suileyan.comm;

import android.os.SystemClock;
import android.view.View;
import android.widget.Toast;

import com.suileyan.upload.BackupActivity;

import java.lang.ref.WeakReference;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** 仅在有上传或收尾等待时安排检查，不强引用宿主界面。 */
public final class BackupWatch {
    private static final String TAG = "XpMiBackup";
    private static final Map<String, BackupActivity> sessions = new HashMap<>();
    private static final Map<String, String> tasks = new HashMap<>();
    private static volatile WeakReference<View> page = new WeakReference<>(null);
    private static final ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1, r -> {
        var thread = new Thread(r, "xpmi-backup-watch");
        thread.setDaemon(true);
        return thread;
    });
    private static boolean scheduled;

    static {
        executor.setKeepAliveTime(60, TimeUnit.SECONDS);
        executor.allowCoreThreadTimeOut(true);
    }

    private BackupWatch() {}

    public static void attach(View view) {
        page = new WeakReference<>(view);
    }

    public static synchronized void queue(String task, String path) {
        if (task == null || path == null || tasks.containsKey(task)) return;
        int slash = path.lastIndexOf('/');
        String dir = slash < 0 ? "" : path.substring(0, slash);
        tasks.put(task, dir);
        sessions.computeIfAbsent(dir, key -> new BackupActivity())
                .queued(task, path.substring(slash + 1), SystemClock.elapsedRealtime());
        schedule();
    }

    private static void schedule() {
        if (scheduled || sessions.isEmpty()) return;
        scheduled = true;
        executor.schedule(BackupWatch::check, 15, TimeUnit.SECONDS);
    }

    public static synchronized void phase(String task, String phase) {
        var session = sessions.get(tasks.get(task));
        if (session != null) session.phase(task, phase, SystemClock.elapsedRealtime());
    }

    public static synchronized void progress(String task, long current, long total) {
        var session = sessions.get(tasks.get(task));
        if (session != null) session.progress(task, current, total, SystemClock.elapsedRealtime());
    }

    public static void finish(String task, boolean success) {
        String line;
        synchronized (BackupWatch.class) {
            var dir = tasks.remove(task);
            var session = sessions.get(dir);
            if (session == null) return;
            line = "备份状态 dir=" + dir + " task=" + task + " "
                    + session.finish(task, success, SystemClock.elapsedRealtime());
            if (session.done()) sessions.remove(dir);
        }
        if (success) LogHelp.i(TAG, line);
        else LogHelp.w(TAG, line);
    }

    public static synchronized void cancel() {
        sessions.clear();
        tasks.clear();
    }

    private static void check() {
        var lines = new java.util.ArrayList<String>();
        String reason = null;
        synchronized (BackupWatch.class) {
            scheduled = false;
            var entries = sessions.entrySet().iterator();
            while (entries.hasNext()) {
                var entry = entries.next();
                for (var alert : entry.getValue().poll(SystemClock.elapsedRealtime())) {
                    if (alert.minutes == 5) reason = alert.reason;
                    if (lines.size() < 8) lines.add("备份停滞 dir=" + entry.getKey() + " " + alert.reason + " " + alert.details);
                }
                if (entry.getValue().done()) entries.remove();
            }
            schedule();
        }
        if (lines.isEmpty()) return;
        var message = String.join("; ", lines);
        if (reason == null) {
            LogHelp.w(TAG, message);
            return;
        }
        LogHelp.e(TAG, message);
        var view = page.get();
        String text = "备份 5 分钟无进展，" + reason + "。详情见模块日志。";
        if (view != null) view.post(() -> {
            if (view.isShown()) Toast.makeText(view.getContext(), text, Toast.LENGTH_LONG).show();
        });
    }
}
