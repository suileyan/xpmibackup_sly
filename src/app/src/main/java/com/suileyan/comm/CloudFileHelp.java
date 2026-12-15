package com.suileyan.comm;

import org.json.JSONObject;

import com.suileyan.cloud.CloudException;
import com.suileyan.cloud.CloudProvider;
import com.suileyan.cloud.ListenerProgressCallback;
import com.suileyan.cloud.ProgressCallback;
import com.suileyan.cloud.ProviderRegistry;
import com.suileyan.cloud.RemoteEntry;
import com.suileyan.upload.PartTask;
import com.suileyan.upload.PartHashes;
import com.suileyan.upload.PartUploadEngine;
import com.suileyan.upload.UploadConfig;
import com.suileyan.upload.UploadError;
import com.suileyan.upload.UploadErrorMapper;
import com.suileyan.upload.UploadException;
import com.suileyan.upload.UploadLeaseManager;
import com.suileyan.upload.UploadPaths;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.List;

/**
 * 云端文件访问门面
 * 按当前活跃账号从 ProviderRegistry 取 Provider 实例，把文件操作分发到对应实现
 * 切片/manifest 逻辑统一在此层处理，Provider 只负责整文件传输
 */
public class CloudFileHelp {

    private static final String TAG = "XpMiBackup";
    private static final int BUFFER_SIZE = 1048576;
    private static final int DEFAULT_CHUNK_SIZE_MB = 64;
    private static final int MIN_CHUNK_SIZE_MB = 1;
    private static final int MAX_CHUNK_SIZE_MB = 1024;
    /**
     * 全局切片下限：低于这个值不切（0 仍表示用户主动关闭切片）。
     * 上限由 {@link CloudProvider#maxChunkSizeBytes()} 决定——每个通道的耐受度不同，
     * 用户配置超过通道上限时自动回落，并在日志里写明回落原因。
     */
    private static final long MIN_SANE_CHUNK_BYTES = 16L * 1024 * 1024;
    private static final String MANIFEST_SUFFIX = ".mibak.json";
    /** 远端 manifest 可信上限：分片数不超过 100000，单文件不超过 1TB（HIGH-09） */
    private static final long MAX_CHUNK_PARTS = 100000L;
    private static final long MAX_CHUNK_FILE_SIZE = 1024L * 1024L * 1024L * 1024L;

    /**
     * 测试当前活跃账号的远端存储是否可连接
     */
    public static boolean testConnection() {
        try {
            return currentProvider().testConnection();
        } catch (Exception e) {
            logError("testConnection failed [type=" + currentType() + "]", e);
            return false;
        }
    }

    /**
     * 列出backup_path下面的备份目录
     */
    public static List<String> listDirs() {
        try {
            return currentProvider().listDirs();
        } catch (Exception e) {
            logError("listDirs failed [type=" + currentType() + "]", e);
            return List.of();
        }
    }

    /**
     * 列出指定远端目录下的文件和文件夹
     */
    public static List<RemoteEntry> listEntries(String remoteDir) {
        try {
            var entries = currentProvider().listEntries(remoteDir);
            return normalizeChunkEntries(entries);
        } catch (Exception e) {
            logError("listEntries failed [type=" + currentType() + ", dir=" + remoteDir + "]", e);
            return List.of();
        }
    }

    /**
     * 上传本地文件，不回调小米DFS进度
     */
    public static String upload(String localPath, String remoteDir) {
        try {
            return uploadOrThrow(localPath, remoteDir);
        } catch (Exception e) {
            logError("upload failed [type=" + currentType() + "]", e);
            return "ERROR: " + e.getMessage();
        }
    }

    /** end 前补传描述文件时保留原始错误类型，供宿主选择正确的失败流程。 */
    public static String uploadOrThrow(String localPath, String remoteDir) throws Exception {
        var localFile = new File(localPath);
        if (shouldChunk(localFile.length())) {
            return uploadChunked(localFile, remoteDir, null, "");
        }
        return uploadSingle(localPath, remoteDir);
    }

    /**
     * 上传备份文件，并回调小米DFS传输进度（{@link #uploadWithProgress(String, Object, String, String, long)} 的便捷入口）
     */
    public static boolean uploadWithProgress(String localPath, Object progressListener, String remoteDir, String taskId) {
        return uploadWithProgress(localPath, progressListener, remoteDir, taskId,
                android.os.SystemClock.elapsedRealtime());
    }

    /**
     * 上传备份文件并回调进度，返回是否上传成功。
     *
     * 调用方必须按返回值决定能否删除本地源文件：原实现返回 void 且内部吞掉异常，
     * 上传失败（或取消）后调用方仍当成功处理 —— 实测取消备份后本地微信备份被 "--auto_delete_local" 删掉。
     *
     * @param requestAt 宿主发起本次上传请求的时刻。取消备份（{@link com.suileyan.comm.BackupCancel}）后，
     *                  早于取消时刻的请求不再产生新的上传动作并在分片间隙尽快中止
     */
    public static boolean uploadWithProgress(String localPath, Object progressListener, String remoteDir,
                                             String taskId, long requestAt) {
        if (com.suileyan.comm.BackupCancel.isCancelledFor(requestAt)) {
            LogHelp.i(TAG, "upload skipped (backup cancelled): " + localPath);
            return false;
        }
        var cb = progressListener != null ? new ListenerProgressCallback(progressListener) : null;
        // 上传租约：上传期间禁止删除本地源文件，消除「上传任务生命周期与本地文件删除生命周期未绑定」的竞态。
        // key 必须走 UploadPaths.canonical，保证与删除侧 DeleteGuard 的查询 key 一致（/sdcard 与 /storage/emulated/0 归一）。
        var leaseKey = UploadPaths.canonical(localPath);
        UploadLeaseManager.shared().acquire(leaseKey, taskId, UploadConfig.defaults().leaseTtlMillis());
        var committed = false;
        boolean allowCleanup;
        var uploadError = (UploadError) null;
        Exception failure = null;
        try {
            var localFile = new File(localPath);
            if (!localFile.exists()) {
                throw new UploadException(UploadError.sourceMissing(taskId, leaseKey,
                        "file not found: " + localPath));
            }
            if (shouldChunk(localFile.length())) {
                var result = uploadChunked(localFile, remoteDir, cb, taskId, requestAt);
                if (result != null && result.startsWith(CANCELLED_RESULT)) {
                    return false; // 中途被取消：不报完成，也不当成功
                }
            } else if (!uploadSingleWithProgress(localPath, cb == null ? null : new ProgressCallback() {
                @Override public void onStart(String id) { cb.onStart(id); }
                @Override public void onProgress(String id, long current, long total) {
                    cb.onProgress(id, current, total);
                }
                // 整项结果由租约提交/释放后统一通知，忽略协议层的完成通知。
            }, remoteDir, taskId, requestAt)) {
                return false;
            }
            if (BackupCancel.isCancelledFor(requestAt)) return false;
            committed = true;
        } catch (UploadException ue) {
            failure = ue;
            uploadError = ue.error();
            if (com.suileyan.comm.BackupCancel.isCancelledFor(requestAt)) {
                LogHelp.i(TAG, "upload aborted by cancel: " + ue.error().message());
                return false;
            }
            logError("uploadWithProgress failed [type=" + currentType() + "]", ue);
            return false;
        } catch (Exception e) {
            failure = e;
            uploadError = UploadErrorMapper.classify(e, taskId, leaseKey, -1);
            if (com.suileyan.comm.BackupCancel.isCancelledFor(requestAt)) {
                LogHelp.i(TAG, "upload aborted by cancel: " + safeMsg(e));
                return false;
            }
            logError("uploadWithProgress failed [type=" + currentType() + "]", e);
            return false;
        } finally {
            // 成功 → COMMITTED（此后允许删除本地源文件）；失败/取消 → FAILED（本地源文件一律保留）
            if (committed) UploadLeaseManager.shared().commit(leaseKey);
            else UploadLeaseManager.shared().release(leaseKey, uploadError);
            allowCleanup = BackupCompletion.notifyHost(committed, uploadError == null ? null : uploadError.message(), failure,
                    () -> BackupCancel.isCancelledFor(requestAt), cb == null ? null : (code, message) -> {
                        cb.onFinish(taskId, code, message);
                        return cb.finishDelivered();
                    });
        }
        return allowCleanup;
    }

    public static boolean hasDescriptor(String dir) {
        try {
            var provider = currentProvider();
            if (provider instanceof com.suileyan.cloud.provider.WebdavProvider dav) {
                return dav.hasDescriptor(dir);
            }
            return BackupRetention.hasDescriptor(normalizeChunkEntries(provider.listEntries(dir)));
        } catch (Exception e) {
            logError("hasDescriptor failed", e);
            return false;
        }
    }

    /** 只比较当前目标的描述文件，避免复用上轮或另一个账号的目录缓存。 */
    public static boolean sameDescriptor(String dir, File local) throws Exception {
        var copy = File.createTempFile("mibak_descriptor", ".tmp");
        try {
            var result = downloadSingle(remotePath(dir, "descript.xml"), copy.getAbsolutePath());
            if (result == null || result.startsWith("ERROR:") || copy.length() != local.length()) return false;
            return BackupRetention.sameContents(local, copy);
        } finally {
            deleteTempFile(copy);
        }
    }

    /**
     * 下载单个远端文件到本地路径
     */
    public static String downloadFile(String remotePath, String localPath) {
        try {
            var result = downloadChunked(remotePath, localPath);
            if (result != null) {
                return result;
            }
            return downloadSingle(remotePath, localPath);
        } catch (Exception e) {
            logError("downloadFile failed [type=" + currentType() + "]", e);
            return "ERROR: " + e.getMessage();
        }
    }

    /**
     * 按恢复侧本地路径推导远端路径并下载文件
     */
    public static void downloadFromCloud(String localPath) {
        try {
            var remotePath = remotePathFromRestoreLocal(localPath);
            if (remotePath != null && !remotePath.isEmpty()) {
                downloadFile(remotePath, localPath);
            }
        } catch (Exception e) {
            logError("downloadFromCloud failed [type=" + currentType() + "]", e);
        }
    }

    /**
     * 枚举备份目录（backup_path 下的直接子目录；backup_path 为空时用云端根目录子目录）。
     * 只保留备份目录格式（\d{8}_\d{6}），跳过云盘根下其他用户文件夹——
     * 备份实际存放在 backup_path 之下，listDirs() 返回的是云端根目录子目录，两者不能混用
     * （否则 backup_path 嵌套时枚举 0 个备份目录，descript.xml 零预下载，恢复列表为空）。
     */
    private static List<String> listBackupDirs() {
        var backupPath = ConfigHelp.getString("backup_path", "");
        List<String> dirs;
        if (backupPath == null || backupPath.isEmpty()) {
            dirs = listDirs();
        } else {
            dirs = new java.util.ArrayList<String>();
            for (var e : listEntries(backupPath)) {
                if (e.directory) dirs.add(e.name);
            }
        }
        var result = new java.util.ArrayList<String>(dirs.size());
        for (var dirName : dirs) {
            if (dirName != null && dirName.matches("\\d{8}_\\d{6}")) {
                result.add(dirName);
            }
        }
        return result;
    }

    /** 全量 descript 遍历节流间隔：App/UI 可能每秒多次触发 readBackupXmls/listAndDownloadXml
     * （恢复页 getDeviceList/设备状态回调 + 账号列表刷新），每次都全量遍历 19 个备份目录并 findEntry，
     * 并发叠加会引发 list 请求风暴（实测 60-140 list/s）挤占上传连接。10s 内只执行一次。 */
    private static final long LIST_XML_THROTTLE_MS = 10_000L;
    private static volatile long sLastListXmlAt = 0L;

    /** 节流闸门：10s 内已跑过返回 false（同一进程内生效；跨进程由各调用方独立节流） */
    private static boolean allowListXmlRun() {
        var now = System.currentTimeMillis();
        synchronized (CloudFileHelp.class) {
            if (now - sLastListXmlAt < LIST_XML_THROTTLE_MS) {
                return false;
            }
            sLastListXmlAt = now;
            return true;
        }
    }

    /**
     * 读取所有备份目录里的descript.xml内容
     */
    public static List<String> readBackupXmls() {
        if (!allowListXmlRun()) {
            return List.of();
        }
        try {
            var xmlList = new java.util.ArrayList<String>();
            var backupPath = ConfigHelp.getString("backup_path", "");
            for (var dirName : listBackupDirs()) {
                var local = File.createTempFile("descript", ".xml");
                try {
                    var result = downloadFile(remotePath(backupDirPath(backupPath, dirName), "descript.xml"), local.getAbsolutePath());
                    if (result != null && !result.startsWith("ERROR:")) {
                        var xml = new String(java.nio.file.Files.readAllBytes(local.toPath()), java.nio.charset.StandardCharsets.UTF_8);
                        xmlList.add(dirName + "|" + xml);
                    }
                } catch (Exception e) {
                    logError("readBackupXmls descript failed [dir=" + dirName + "]", e);
                } finally {
                    deleteTempFile(local);
                }
            }
            return xmlList;
        } catch (Exception e) {
            logError("readBackupXmls failed [type=" + currentType() + "]", e);
            return List.of();
        }
    }

    /**
     * 列出备份目录，并把每个descript.xml下载到本地临时目录。
     * 只处理备份目录（\d{8}_\d{6}），跳过云盘根下其他用户文件夹——否则每连接一次就遍历全部文件夹
     * （139 等网盘根目录含照片/文档等大量文件夹，逐个 findEntry 触发 list 请求风暴、卡住连接）
     * 并行下载（固定 3 线程）：备份目录多时串行遍历会累积成秒级延迟（实测 25 目录 4-5 秒），
     * 并行后 1-2 秒；139 同 host 并发上限 5，3 线程留余量避免与上传争抢
     */
    public static String listAndDownloadXml(String localTempPath) {
        if (!allowListXmlRun()) {
            return "";
        }
        var backupPath = ConfigHelp.getString("backup_path", "");
        var dirs = listBackupDirs();
        var result = new java.util.concurrent.ConcurrentLinkedQueue<String>();
        var executor = java.util.concurrent.Executors.newFixedThreadPool(3, r -> {
            var t = new Thread(r, "list-xml-dl");
            t.setDaemon(true);
            return t;
        });
        try {
            var futures = new java.util.ArrayList<java.util.concurrent.Future<?>>(dirs.size());
            for (var dirName : dirs) {
                futures.add(executor.submit(() -> {
                    try {
                        var localDir = new File(localTempPath, dirName);
                        localDir.mkdirs();
                        var localFile = new File(localDir, "descript.xml");
                        var downloaded = downloadFile(remotePath(backupDirPath(backupPath, dirName), "descript.xml"), localFile.getAbsolutePath());
                        if (downloaded != null && !downloaded.startsWith("ERROR:")) {
                            var rstFile = new File(localDir, "restoring");
                            if (!rstFile.exists()) rstFile.createNewFile();
                            result.add(dirName);
                        } else {
                            logError("listAndDownloadXml descript failed [dir=" + dirName + ", result=" + downloaded + "]", new IllegalStateException("download descript.xml failed"));
                        }
                    } catch (Exception e) {
                        logError("listAndDownloadXml descript failed [dir=" + dirName + "]", e);
                    }
                }));
            }
            for (var f : futures) {
                f.get(30, java.util.concurrent.TimeUnit.SECONDS);
            }
        } catch (Exception e) {
            logError("listAndDownloadXml failed [type=" + currentType() + "]", e);
            return "ERROR: " + e.getMessage();
        } finally {
            executor.shutdownNow();
        }
        return String.join(",", result);
    }

    /**
     * 删除远端目录及其所有内容
     */
    public static void deleteRemoteDir(String remoteDir) {
        try {
            currentProvider().deleteDir(remoteDir);
        } catch (Exception e) {
            logError("deleteRemoteDir failed [type=" + currentType() + "]", e);
        }
    }

    /** 只清理同一目标下早于本次备份且具备描述文件和结束标记的历史目录。 */
    public static void cleanupOldBackups(String currentDir) {
        try {
            var max = ConfigHelp.getInt("backup_max", 5);
            if (max <= 0) return;
            var provider = currentProvider();
            var root = ConfigHelp.getString("backup_path", "");
            BackupRetention.Directory directory = provider instanceof com.suileyan.cloud.provider.WebdavProvider dav
                    ? dav::retentionEntries : provider::listEntries;
            var targets = BackupRetention.expired(root, currentDir, max, directory);
            for (var dir : targets) {
                if (!provider.id().equals(currentProvider().id())) return;
                provider.deleteDir(dir);
            }
        } catch (Exception e) {
            logError("cleanupOldBackups failed", e);
        }
    }

    /**
     * 批量删除远端目录
     * SMB 复用单个 Session 批量删除，避免每个目录重新握手（HIGH-10）；
     * 其余协议逐个删除
     */
    public static void deleteRemoteDirs(java.util.List<String> remoteDirs) {
        if (remoteDirs == null || remoteDirs.isEmpty()) return;
        try {
            var provider = currentProvider();
            if (provider instanceof com.suileyan.cloud.provider.SmbProvider) {
                com.suileyan.comm.SmbFileHelp.deleteDirs(remoteDirs);
                return;
            }
            for (var dir : remoteDirs) {
                try {
                    provider.deleteDir(dir);
                } catch (Exception e) {
                    logError("deleteRemoteDir failed [dir=" + dir + "]", e);
                    // 百度 errno=132 安全验证是账号级风控（实测 12:53 日志连续 132）：
                    // 后续目录删除必然同样被拦，停止循环避免反复触发风控
                    var msg = String.valueOf(e.getMessage());
                    if (msg.contains("安全验证")) {
                        com.suileyan.comm.LogHelp.w("CloudFileHelp",
                                "删除触发账号级安全验证，停止清理旧备份（可在网页端手动处理）");
                        break;
                    }
                }
            }
        } catch (Exception e) {
            logError("deleteRemoteDirs failed [type=" + currentType() + "]", e);
        }
    }

    /**
     * 兼容旧调用：返回当前激活方案的协议类型
     */
    public static String getProtocol() {
        return currentType();
    }

    // ========== Provider 获取 ==========

    /** 获取当前激活方案对应的 Provider */
    private static CloudProvider currentProvider() {
        return ProviderRegistry.active();
    }

    /** 当前备份目标类型（云盘账号 or 激活方案） */
    private static String currentType() {
        return ProviderRegistry.activeType();
    }

    // ========== 通用切片 ==========

    /** 分片上传被取消时的结果标记（调用方据此判定"没传成功"，绝不能当成功删本地源文件） */
    public static final String CANCELLED_RESULT = "CANCELLED: ";

    /**
     * 通用切片上传：Cloud层生成part和manifest，底层协议只负责上传普通文件
     * 上传失败保留已传分片，只有全片成功才提交清单。
     */
    private static String uploadChunked(File localFile, String remoteDir, ProgressCallback cb, String taskId) throws Exception {
        return uploadChunked(localFile, remoteDir, cb, taskId, android.os.SystemClock.elapsedRealtime());
    }

    /**
     * 带取消检查的分片上传。
     *
     * 宿主的取消只会收掉它自己的任务，这里必须自己看取消标记，否则取消后仍会把剩余分片
     * 全部传完（实测微信 8.75GB 取消后继续传了二十多片，直到云端目录被删、PUT 报 500）。
     * 检查点：造分片前、每个分片任务真正开始上传前、等分片时、写 manifest 前。
     *
     * @param requestAt 宿主发起本次上传请求的时刻
     * @return 正常完成返回结果串；被取消返回以 {@link #CANCELLED_RESULT} 开头
     */
    private static String uploadChunked(File localFile, String remoteDir, ProgressCallback cb, String taskId,
                                        long requestAt) throws Exception {
        if (com.suileyan.comm.BackupCancel.isCancelledFor(requestAt)) {
            return CANCELLED_RESULT + "before chunking";
        }
        if (!localFile.exists()) {
            throw new java.io.FileNotFoundException("file not found: " + localFile.getAbsolutePath());
        }
        sweepOrphanPartsOnce();
        var fileSize = localFile.length();
        var chunkSize = chunkSizeBytes(currentProvider());
        var totalParts = Math.max(1L, (fileSize + chunkSize - 1L) / chunkSize);
        if (totalParts > MAX_CHUNK_PARTS || fileSize > MAX_CHUNK_FILE_SIZE) {
            throw new java.io.IOException("超出恢复上限，请增大切片或关闭切片: parts=" + totalParts + " size=" + fileSize);
        }
        var tempDir = LocalBackupFileHelp.createUploadDir();
        try {
            return uploadParts(localFile, remoteDir, cb, taskId, requestAt, tempDir, fileSize, chunkSize, totalParts);
        } finally {
            tempDir.delete(); // 非空时保留，避免触碰超时仍在读取的分片
        }
    }

    private static String uploadParts(File localFile, String remoteDir, ProgressCallback cb, String taskId,
                                      long requestAt, File tempDir, long fileSize, long chunkSize, long totalParts) throws Exception {
        var remotePath = remotePath(remoteDir, localFile.getName());
        var buffer = new byte[BUFFER_SIZE];
        var totalWritten = 0L;

        // 片级并发上限由 UploadConfig 决定（默认 1 = 顺序上传，优先数据安全：规避云端 502 与本地 IO 竞争）。
        // 这是单文件内的片级并发，与「备份项并发」（item_threads，项级，见 AIDLHook）相互独立。
        // 并发执行代码（线程池 + 背压信号量）保留在 PartUploadEngine 内，后续把并发调到 2/4 即可安全恢复。
        // 背压仍在：在途分片（已切好、尚未传完）最多 poolSize + 2 片，磁盘分片稳定在 (poolSize+2)×chunkSize 以内。
        // 传入 chunkSize 让引擎用 1GB 预算反推并发：配置成「并发 32 × 切片 500MB」时会被折到 2，避免 17GB 临时分片。
        var uploadConfig = UploadConfig.of(ConfigHelp.uploadMaxConcurrentParts(), chunkSize);
        var engine = new PartUploadEngine(uploadConfig, taskId, localFile.getAbsolutePath());
        var finished = false;
        var uploaded = new java.util.concurrent.atomic.AtomicLong(0L);
        // 生产线程按原文件顺序切片，校验值顺序与网络任务完成顺序无关。
        var checksums = new org.json.JSONArray();
        try (var fis = new FileInputStream(localFile)) {
            for (var i = 0L; i < totalParts; i++) {
                engine.throwIfFailed();
                // 取消后的请求：不再造分片、不再提交（已提交的在分片任务里自行放弃）
                if (com.suileyan.comm.BackupCancel.isCancelledFor(requestAt)) {
                    LogHelp.i(TAG, "chunked upload cancelled at part " + i + "/" + totalParts
                            + ": " + localFile.getName());
                    return CANCELLED_RESULT + "part " + i + "/" + totalParts;
                }
                // 背压等待期间同样响应取消，否则取消后要等一整批分片传完才能退出
                var partFileName = localFile.getName() + ".part" + partName(i);
                var partFile = new File(tempDir, partFileName);
                var submitted = false;
                try {
                    var digest = java.security.MessageDigest.getInstance("SHA-256");
                    var remaining = Math.min(chunkSize, fileSize - totalWritten);
                    try (var fos = new FileOutputStream(partFile)) {
                        while (remaining > 0) {
                            engine.throwIfFailed();
                            if (BackupCancel.isCancelledFor(requestAt)) return CANCELLED_RESULT + "cut " + i;
                            var read = fis.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                            if (read == -1) {
                                throw new java.io.EOFException("source truncated at " + totalWritten + " of " + fileSize);
                            }
                            digest.update(buffer, 0, read);
                            fos.write(buffer, 0, read);
                            remaining -= read;
                            totalWritten += read;
                        }
                    }
                    final var hash = PartHashes.hex(digest);
                    checksums.put(hash);
                    final var partSize = partFile.length();
                    final var partIndex = (int) i;
                    // 背压等待 + 提交由引擎负责（等待期间响应取消）；取不到额度返回 false → 已取消
                    submitted = engine.submit(
                            new PartTask(partIndex, partFile, partSize),
                            task -> {
                                try {
                                    // 排队期间备份被取消：直接放弃这一片（此时上传只会白跑）
                                    if (com.suileyan.comm.BackupCancel.isCancelledFor(requestAt)) {
                                        return;
                                    }
                                    // 分片内也要按字节上报：原来只在「一片传完」时累加，一片 512MB 传 5 分钟，
                                    // 期间进度与速率角标全程不动（显示 "--"），几片同时完成又会瞬间冲到几百 MB/s。
                                    // 这里把片内进度折算成整文件进度，速率角标才有连续的输入。
                                    // 单调水位：只累加"超过历史最大值"的部分。
                                    // 协议内部重试时会把 current 从 0 重新报，用差值累加会重复计数。
                                    var partWatermark = new java.util.concurrent.atomic.AtomicLong(0L);
                                    var partCb = (cb == null) ? null : new com.suileyan.cloud.ProgressCallback() {
                                        @Override
                                        public void onStart(String id) {
                                            // 片级开始不外抛：宿主的 Y0 只认整项任务
                                        }

                                        @Override
                                        public void onProgress(String id, long current, long total) {
                                            var prev = partWatermark.getAndAccumulate(current, Math::max);
                                            if (current > prev) {
                                                cb.onProgress(taskId, uploaded.addAndGet(current - prev), fileSize);
                                            }
                                        }

                                        @Override
                                        public void onFinish(String id, int code, String msg) {
                                            // 片级完成也不外抛：整项的 l0 由 uploadWithProgress 统一发
                                        }
                                    };
                                    PartHashes.bind(task.partFile(), hash);
                                    var ok = uploadSingleWithProgress(task.partFile().getAbsolutePath(), partCb,
                                            remoteDir, taskId + ":p" + task.index(), requestAt);
                                    if (!ok) {
                                        throw new IllegalStateException("part upload cancelled");
                                    }
                                    // 兜底：provider 若整片都没回调过进度（或回调粒度粗），按剩余字节补齐，
                                    // 保证「已传字节」最终等于已完成的片大小之和
                                    var missing = task.size() - partWatermark.get();
                                    if (missing > 0L) {
                                        var shown = uploaded.addAndGet(missing);
                                        if (cb != null) cb.onProgress(taskId, shown, fileSize);
                                    }
                                } finally {
                                    // 分片传完（或放弃）立刻删除：磁盘占用只跟"在途分片数"有关，不跟文件大小有关
                                    PartHashes.clear();
                                    deleteTempFile(task.partFile());
                                }
                            },
                            () -> com.suileyan.comm.BackupCancel.isCancelledFor(requestAt),
                            task -> { /* 进度已在 uploader 内上报 */ });
                    if (!submitted) {
                        engine.throwIfFailed();
                        if (BackupCancel.isCancelledFor(requestAt)) return CANCELLED_RESULT + "part " + i;
                        throw new java.io.InterruptedIOException("part submission interrupted: " + i);
                    }
                } finally {
                    // 切分或提交失败/取消：这一片没进线程池，自己删掉（背压额度由引擎在未提交时归还）
                    if (!submitted) {
                        deleteTempFile(partFile);
                    }
                }
            }
            if (!engine.awaitAll(() -> BackupCancel.isCancelledFor(requestAt))) return CANCELLED_RESULT + "await";
            finished = true;
        } finally {
            if (finished) {
                engine.close();
            } else if (engine.stopAndAwait()) {
                // 当前任务独占目录，只回收排队取消或删除失败的分片。远端保留供排查，避免串行 DELETE 阻塞回调。
                var leftovers = tempDir.listFiles();
                if (leftovers != null) for (var file : leftovers) deleteTempFile(file);
            } else {
                LogHelp.w(TAG, "分片线程未退出，延后清理: " + tempDir);
            }
        }
        // 全部分片已上传，进入 manifest 校验/提交阶段（租约状态 UPLOADING → VERIFYING）
        UploadLeaseManager.shared().markVerifying(localFile.getAbsolutePath());

        // 取消后不再补 manifest（不再发布未完成备份）
        if (com.suileyan.comm.BackupCancel.isCancelledFor(requestAt)) {
            return CANCELLED_RESULT + "before manifest";
        }

        var manifest = new JSONObject();
        manifest.put("version", 2);
        manifest.put("checksumAlgorithm", "SHA-256");
        manifest.put("checksums", checksums);
        manifest.put("name", localFile.getName());
        manifest.put("size", fileSize);
        manifest.put("chunkSize", chunkSize);
        manifest.put("parts", totalParts);
        manifest.put("createdTime", System.currentTimeMillis());

        var manifestFile = new File(tempDir, localFile.getName() + MANIFEST_SUFFIX);
        try {
            try (var fos = new FileOutputStream(manifestFile)) {
                fos.write(manifest.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            var uploadResult = uploadSingle(manifestFile.getAbsolutePath(), remoteDir);
            if (uploadResult == null || uploadResult.startsWith("ERROR:")) {
                throw new IllegalStateException(uploadResult);
            }
            LogHelp.i(TAG, "分片清单已提交: " + remotePath + " parts=" + totalParts + " size=" + fileSize);
        } finally {
            deleteTempFile(manifestFile);
        }
        return "OK: " + remotePath + " (" + fileSize + " bytes, chunked)";
    }
    /**
     * 若远端存在manifest，则按分片顺序下载并合并；不存在时返回null
     * 校验 manifest 的 parts/size/chunkSize 交叉一致性并设上限（HIGH-09），
     * 下载失败时删除半成品 localFile（HIGH-11）
     */
    private static String downloadChunked(String remotePath, String localPath) throws Exception {
        var localFile = new File(localPath);
        var parent = localFile.getAbsoluteFile().getParentFile();
        if (parent != null) parent.mkdirs();

        File staged = null;
        var manifestFile = File.createTempFile("mibak_manifest", ".json", parent);
        try {
            var manifestResult = "";
            try {
                manifestResult = downloadSingle(remotePath + MANIFEST_SUFFIX, manifestFile.getAbsolutePath());
            } catch (Exception e) {
                LogHelp.d(TAG, "chunk manifest not found, fallback to single file: " + remotePath + MANIFEST_SUFFIX);
                return null;
            }
            if (manifestResult == null || manifestResult.startsWith("ERROR:")) {
                return null;
            }
            if (manifestFile.length() > (16L << 20)) throw new java.io.IOException("chunk manifest too large");
            var manifest = new JSONObject(new String(java.nio.file.Files.readAllBytes(manifestFile.toPath()), java.nio.charset.StandardCharsets.UTF_8));
            var version = manifest.has("version") ? manifest.getInt("version") : 1;
            var parts = manifest.optLong("parts", 0L);
            var declaredSize = manifest.optLong("size", 0L);
            var chunkSize = manifest.optLong("chunkSize", 0L);
            // 交叉校验：parts 必须等于 ceil(size/chunkSize)，且均在合理上限内
            if (parts <= 0 || parts > MAX_CHUNK_PARTS || declaredSize <= 0 || declaredSize > MAX_CHUNK_FILE_SIZE
                    || chunkSize <= 0 || (declaredSize - 1) / chunkSize + 1 != parts) {
                throw new java.io.IOException("invalid chunk manifest: parts=" + parts + " size=" + declaredSize);
            }
            if (version == 2 && !new File(remotePath).getName().equals(manifest.getString("name"))) {
                throw new java.io.IOException("chunk manifest filename mismatch");
            }
            var hashes = new java.util.ArrayList<String>();
            if (manifest.has("checksums")) {
                var values = manifest.getJSONArray("checksums");
                if (values.length() != parts) throw new java.io.IOException("invalid checksum count");
                for (int i = 0; i < values.length(); i++) hashes.add(values.getString(i));
            }
            PartHashes.validate(version, parts, manifest.optString("checksumAlgorithm", version == 2 ? "" : "SHA-256"), hashes);
            // 固定三个下载槽，按序消费后立即释放，避免同时保留整套分片和完整文件。
            staged = File.createTempFile("mibak_restore", ".tmp", parent);
            try (var out = new FileOutputStream(staged)) {
                com.suileyan.upload.PartRestore.merge(parent, out, parts, declaredSize, chunkSize, hashes, (idx, file) -> {
                    var result = downloadSingle(remotePath + ".part" + partName(idx), file.getAbsolutePath());
                    if (result == null || result.startsWith("ERROR:")) throw new java.io.IOException(result);
                });
            }
            if (staged.length() != declaredSize) throw new java.io.IOException("chunk download size mismatch");
            java.nio.file.Files.move(staged.toPath(), localFile.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            return "OK: " + remotePath + " -> " + localPath + " (chunked)";
        } finally {
            if (staged != null) deleteTempFile(staged);
            deleteTempFile(manifestFile);
        }
    }

    /** 隐藏part文件的正则（预编译，避免每次列表都重新编译） */
    private static final java.util.regex.Pattern PART_FILE_PATTERN = java.util.regex.Pattern.compile(".*\\.part\\d{5,}$");

    /**
     * 隐藏part文件，并将manifest展示成原文件名，避免恢复列表看到内部文件
     */
    private static List<RemoteEntry> normalizeChunkEntries(List<RemoteEntry> entries) {
        var normalized = new java.util.ArrayList<RemoteEntry>();
        var visibleNames = new java.util.HashSet<String>();
        var partPattern = PART_FILE_PATTERN;
        for (var entry : entries) {
            if (entry.name == null || entry.name.isEmpty()) continue;
            if (partPattern.matcher(entry.name).matches()) continue;
            if (!entry.directory && entry.name.endsWith(MANIFEST_SUFFIX)) {
                var name = entry.name.substring(0, entry.name.length() - MANIFEST_SUFFIX.length());
                if (visibleNames.add(name)) {
                    normalized.add(new RemoteEntry(name, entry.size, false, entry.modifiedTime));
                }
                continue;
            }
            if (visibleNames.add(entry.name)) {
                normalized.add(entry);
            }
        }
        return normalized;
    }

    /** 上传单个普通文件，不在Cloud层做切片；登录态过期时 refresh 后重试一次 */
    private static String uploadSingle(String localPath, String remoteDir) throws Exception {
        var provider = currentProvider();
        try {
            return provider.upload(localPath, remoteDir);
        } catch (CloudException e) {
            if (e.isAuthExpired() && provider.refresh()) {
                return provider.upload(localPath, remoteDir);
            }
            throw e;
        }
    }

    /**
     * 上传单个普通文件，并交给底层协议回调细粒度进度；登录态过期时 refresh 后重试一次。
     * 返回是否上传成功（取消后返回 false，调用方不得据此删除本地源文件）。
     */
    private static boolean uploadSingleWithProgress(String localPath, ProgressCallback cb, String remoteDir,
                                                    String taskId, long requestAt) throws Exception {
        if (com.suileyan.comm.BackupCancel.isCancelledFor(requestAt)) {
            LogHelp.i(TAG, "single upload skipped (backup cancelled): " + localPath);
            return false;
        }
        var provider = currentProvider();
        try {
            provider.uploadWithProgress(localPath, cb, remoteDir, taskId);
            return true;
        } catch (CloudException e) {
            if (e.isAuthExpired() && provider.refresh()) {
                provider.uploadWithProgress(localPath, cb, remoteDir, taskId);
                return true;
            }
            throw e;
        }
    }

    /** 下载单个普通远端文件，不在Cloud层处理manifest；登录态过期时 refresh 后重试一次 */
    private static String downloadSingle(String remotePath, String localPath) throws Exception {
        var provider = currentProvider();
        try {
            return provider.downloadFile(remotePath, localPath);
        } catch (CloudException e) {
            if (e.isAuthExpired() && provider.refresh()) {
                return provider.downloadFile(remotePath, localPath);
            }
            throw e;
        }
    }

    /** 根据恢复侧本地文件推导云端路径 */
    private static String remotePathFromRestoreLocal(String localPath) throws Exception {
        var localFile = new File(localPath);
        var parent = localFile.getParentFile();
        if (parent == null) {
            return null;
        }
        var dirName = parent.getName();
        var fileName = localFile.getName();
        var backupPath = ConfigHelp.getString("backup_path", "");
        var remoteDir = backupDirPath(backupPath, dirName);
        if (!fileName.equals("restoring")) {
            return remotePath(remoteDir, fileName);
        }

        var descriptFile = new File(parent, "descript.xml");
        if (!descriptFile.exists()) {
            return null;
        }
        var content = new String(java.nio.file.Files.readAllBytes(descriptFile.toPath()), java.nio.charset.StandardCharsets.UTF_8);
        var idx = content.indexOf("<bakFile>");
        if (idx < 0) {
            return null;
        }
        var endIdx = content.indexOf("</bakFile>", idx);
        if (endIdx <= 0) {
            return null;
        }
        var bakFileName = content.substring(idx + 9, endIdx);
        return remotePath(remoteDir, bakFileName);
    }

    /** 合成备份目录路径（MED-05：剔除目录名中的路径分隔与 .. 段，防路径遍历） */
    private static String backupDirPath(String backupPath, String dirName) {
        var safeDir = sanitizeDirName(dirName);
        return backupPath == null || backupPath.isEmpty() ? safeDir : backupPath + "/" + safeDir;
    }

    /** 剔除目录名中的路径分隔符与 .. /. 段 */
    private static String sanitizeDirName(String dirName) {
        if (dirName == null) return "";
        var cleaned = new StringBuilder();
        for (var segment : dirName.replace('\\', '/').split("/")) {
            if (segment == null || segment.isEmpty() || ".".equals(segment) || "..".equals(segment)) {
                continue;
            }
            if (cleaned.length() > 0) cleaned.append("/");
            cleaned.append(segment);
        }
        return cleaned.toString();
    }

    /** 判断文件是否需要切片；0表示关闭切片 */
    private static boolean shouldChunk(long fileSize) {
        var chunkSize = chunkSizeBytes(currentProvider());
        return chunkSize > 0 && fileSize > chunkSize;
    }

    /** 读取并限制切片大小；0表示不切片，负数按默认值处理 */
    private static long chunkSizeBytes(CloudProvider provider) {
        var mb = ConfigHelp.getInt("chunk_size_mb", DEFAULT_CHUNK_SIZE_MB);
        if (mb == 0) return 0L;   // 用户主动关闭切片
        if (mb < MIN_CHUNK_SIZE_MB) {
            mb = DEFAULT_CHUNK_SIZE_MB;
        } else if (mb > MAX_CHUNK_SIZE_MB) {
            mb = MAX_CHUNK_SIZE_MB;
        }
        var bytes = mb * 1024L * 1024L;
        if (bytes < MIN_SANE_CHUNK_BYTES) {
            bytes = MIN_SANE_CHUNK_BYTES;
        }
        // 通道自身上限（目前只有 139 有实测值 64MB）：超了自动回落，并写明是哪个通道、回落到多少
        var cap = provider != null ? provider.maxChunkSizeBytes() : 0L;
        if (cap > 0 && bytes > cap) {
            LogHelp.i(TAG, "切片大小超过通道上限，自动回落: " + mb + "MB -> "
                    + (cap / (1024L * 1024L)) + "MB (type=" + provider.type() + ")");
            bytes = cap;
        }
        return bytes;
    }

    /** 合成远端文件路径 */
    private static String remotePath(String remoteDir, String fileName) {
        return (remoteDir != null && !remoteDir.isEmpty() ? remoteDir + "/" : "") + fileName;
    }

    /** 分片编号至少5位，确保字典序和上传顺序一致 */
    private static String partName(long index) {
        return String.format(java.util.Locale.ROOT, "%05d", index);
    }

    /** 遗留分片判定阈值：6 小时没被动过才算孤儿 */
    private static final long ORPHAN_PART_IDLE_MS = 6L * 60 * 60 * 1000L;
    private static volatile boolean orphanSwept = false;

    /**
     * 清理上次异常中断（进程被杀 / 上传失败）遗留的分片与临时清单。
     *
     * 分片是"边切边传、传完即删"的，正常路径不残留；但进程被杀时磁盘上会留下一整批分片
     * （实测取消一次微信备份残留 97 片 ≈ 6.36GB，直接把手机端可用空间吃掉一大块）。
     * 仅扫描模块临时区，回收超过 6 小时的遗留文件。
     * 每个进程生命周期最多全量扫一次。
     */
    private static synchronized void sweepOrphanPartsOnce() {
        if (orphanSwept) {
            return;
        }
        orphanSwept = true;
        try {
            var cutoff = System.currentTimeMillis() - ORPHAN_PART_IDLE_MS;
            var root = new File(com.suileyan.comm.LocalBackupFileHelp.TEMP_BACKUP_ROOT);
            var count = sweepOrphanParts(new File(root, "miback"), cutoff);
            if (count > 0) {
                LogHelp.i(TAG, "清理遗留分片/临时文件 " + count + " 个（上次异常中断残留）");
            }
        } catch (Exception e) {
            LogHelp.w(TAG, "sweep orphan parts failed", e);
        }
    }
    /** 只扫描模块自己的临时区。宿主目录中的文件即便同名也不属于本模块。 */
    private static int sweepOrphanParts(File dir, long cutoff) {
        var children = dir.listFiles();
        if (children == null) return 0;
        var removed = 0;
        for (var child : children) {
            if (child.isDirectory()) {
                removed += sweepOrphanParts(child, cutoff);
                if (child.lastModified() < cutoff) child.delete();
            } else if (child.lastModified() < cutoff && child.delete()) {
                removed++;
            }
        }
        return removed;
    }

    /** 删除临时切片文件，失败时只记录日志 */
    private static void deleteTempFile(File file) {
        if (file != null && file.exists() && !file.delete()) {
            logError("delete temp chunk file failed", new IllegalStateException(file.getAbsolutePath()));
        }
    }

    private static String safeMsg(Exception e) {
        return e == null || e.getMessage() == null ? "" : e.getMessage();
    }

    /**
     * 统一记录云端文件操作异常
     */
    private static void logError(String message, Exception e) {
        LogHelp.e(TAG, message + ": " + e.getClass().getSimpleName() + ": " + e.getMessage(), e);
    }
}
