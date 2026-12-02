package com.suileyan.cloud.provider;

import org.json.JSONArray;
import org.json.JSONObject;

import com.suileyan.cloud.CloudAccount;
import com.suileyan.cloud.CloudException;
import com.suileyan.cloud.CloudProvider;
import com.suileyan.cloud.EncryptedCredStore;
import com.suileyan.cloud.ProgressCallback;
import com.suileyan.cloud.RemoteEntry;
import com.suileyan.comm.LogHelp;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import okhttp3.FormBody;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okio.BufferedSink;

/**
 * 123云盘（123pan.com）Provider
 *
 * 接口基线：2026-12 抓取 yun.123pan.cn 线上生产包（app.be772307*.js / vendors-initial*.js），
 * 并用真实账号对每个接口逐个复测（只读接口直测，写接口用不存在 id 验路由）：
 * - 认证：`Authorization: Bearer <authorToken>`（JWT，WebView 登录捕获；无 OAuth/refresh，约 90 天过期需重登）
 * - 无 URL 签名：旧版 `h=o-a-g` 查询签名已废弃（带上不报错，服务端不再校验），2026-12 起全部接口裸调
 * - 列目录：GET /b/api/file/list/new（code=0 成功；业务 code=403 为 IP 限流）
 * - 上传：upload_request（etag=文件 MD5，命中即秒传）→ s3_repare_upload_parts_batch 取预签名 URL
 *   → 逐片 PUT → upload_complete/v2（旧 v1 前端已不用）→ data 无 file_info 时轮询 upload_complete/result
 * - 下载：v2/file/download_info（v1 仍可用，前端已切 v2）→ DownloadUrl 的 params base64 → 换 redirect_url
 * - 删除：/b/api/file/trash，fileTrashInfoList 传 `[{"FileId":N}]`（不是列表原始条目对象）
 *
 * 账号级限制（代码无法绕过）：`5086` 无可用上传流量额度、`5113` 无自用下载流量——免费账号即使有 2TB
 * 空间，也会分别卡在上传请求与下载换链这一步，必须网页端开通会员/购买流量。
 *
 * 坑点：业务成功 code=0；分片预申请 body 用 `StorageNode`（大写），complete/poll 同样大写；
 * 同名文件 code=5060（本项目按 duplicate=1 覆盖重试）。
 */
public class Pan123Provider implements CloudProvider {

    private static final String TAG = "XpMiBackup";
    public static final String TYPE = "123";
    /**
     * API 主机：2026 新版前端（user.123pan.cn 登录 / yun.123pan.cn 主站）实际调用 api.123278.com，
     * 参考仓库的 www.123pan.com 已不再承载 /b/api 接口（返回 SPA 页面 404），必须用新主机。
     */
    private static final String API_BASE = "https://api.123278.com";
    private static final String ROOT_ID = "0";
    private static final String REFERER = "https://www.123pan.com/";
    /** 客户端固定设备指纹（与线上包一致；实测服务端当前不校验，仅作为 web 端特征） */
    private static final String LOGIN_UUID = "z-uk_yT8HwR4raGX1gqGk";
    private static final String UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/119.0.0.0 Safari/537.36";
    private static final MediaType JSON = MediaType.parse("application/json;charset=UTF-8");
    private static final int BUFFER_SIZE = 64 * 1024;
    /** 分片大小兜底：upload_request 未下发 SliceSize 时用它（线上默认切片即 5MiB） */
    private static final int FALLBACK_PART_SIZE = 5 * 1024 * 1024;
    private static final int PAGE_SIZE = 100;
    private static final int MAX_PAGES = 200;
    /** 合并结果轮询上限：服务端 data.duration 给出建议间隔，整体超时即放弃（大文件合并实测秒级） */
    private static final long COMPLETE_POLL_TIMEOUT_MS = 90_000L;

    private final CloudAccount account;

    public Pan123Provider(CloudAccount account) {
        this.account = account;
    }

    @Override
    public String id() {
        return account != null ? account.id : "";
    }

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public String displayName() {
        return account != null && account.name != null && !account.name.isEmpty() ? account.name : "123云盘";
    }

    @Override
    public boolean isLoggedIn() {
        return !auth().isEmpty();
    }

    /** 认证头值（EncryptedCredStore 已存 "Bearer <token>" 完整值） */
    private String auth() {
        return EncryptedCredStore.get(account.id, "authorization");
    }

    // ========== 目录与列表 ==========

    @Override
    public boolean testConnection() throws CloudException {
        callGetList("/b/api/file/list/new", listParams(ROOT_ID, 1));
        return true;
    }

    @Override
    public List<String> listDirs() throws CloudException {
        var out = new ArrayList<String>();
        for (var e : listParent(ROOT_ID)) {
            if (e.directory) out.add(e.name);
        }
        return out;
    }

    @Override
    public List<RemoteEntry> listEntries(String remoteDir) throws CloudException {
        var parentId = resolvePath(remoteDir, false);
        if (parentId == null) return new ArrayList<>();
        return listParent(parentId);
    }

    @Override
    public void mkdirs(String remoteDir) throws CloudException {
        resolvePath(remoteDir, true);
    }

    // ========== 上传 ==========

    @Override
    public String upload(String localPath, String remoteDir) throws CloudException {
        uploadWithProgress(localPath, null, remoteDir, "");
        return "OK: " + localPath;
    }

    @Override
    public void uploadWithProgress(String localPath, ProgressCallback cb, String remoteDir, String taskId) throws CloudException {
        var localFile = new File(localPath);
        if (!localFile.exists()) {
            throw new CloudException(CloudException.Kind.LOCAL, "file not found: " + localPath);
        }
        try {
            var parentId = resolvePath(remoteDir, true);
            if (cb != null) cb.onStart(taskId);
            var size = localFile.length();
            // MED-12：0 字节文件（备份完成标记 end）没有可上传分片——旧实现 while(offset<size)
            // 一次不执行，直接拿 0 个分片去 s3_list/s3_complete，路径脆弱且依赖服务端容忍。
            // 与百度/沃盘/光鸭/阿里一致：直接视为成功（云端无需真实存在，恢复列表只依赖 descript.xml）
            if (size == 0) {
                LogHelp.i(TAG, "123云盘跳过 0 字节文件（无分片可传）: " + localFile.getName());
                if (cb != null) cb.onFinish(taskId, 0, "success");
                return;
            }
            var etag = md5Hex(localFile);
            var parent = parentId == null || parentId.isEmpty() ? ROOT_ID : parentId;

            // 1. upload_request（JSON；etag=文件 MD5，命中即秒传，data.Reuse=true）
            var req = new JSONObject();
            req.put("driveId", 0);
            req.put("etag", etag);
            req.put("fileName", localFile.getName());
            req.put("parentFileId", longOrString(parent));
            req.put("size", size);
            req.put("type", 0);
            req.put("duplicate", 0);
            var json = parse(postApi("/b/api/file/upload_request", req, null), "upload_request");
            if (json.optInt("code", -1) == 5060) {
                // 同名文件：按用户策略 duplicate=1 覆盖重试（服务端替换旧条目）
                LogHelp.i(TAG, "123云盘同名文件 code=5060，覆盖重试: " + localFile.getName());
                req.put("duplicate", 1);
                json = parse(postApi("/b/api/file/upload_request", req, null), "upload_request");
            }
            requireOk(json, "upload_request");
            var data = json.optJSONObject("data");
            if (data == null) {
                throw new CloudException(CloudException.Kind.REMOTE, "123云盘 upload_request 缺 data: " + truncate(json.toString(), 300));
            }
            // 秒传：MD5 命中，服务端直接复用
            if (data.optBoolean("Reuse", false)) {
                LogHelp.i(TAG, "123云盘秒传命中: " + localFile.getName());
                if (cb != null) cb.onProgress(taskId, size, size);
                if (cb != null) cb.onFinish(taskId, 0, "success");
                return;
            }
            var bucket = data.optString("Bucket", "");
            var storageNode = data.optString("StorageNode", "");
            var key = data.optString("Key", "");
            var uploadId = data.optString("UploadId", "");
            var upFileId = data.optString("FileId", "");
            // 服务端字段可能是数字也可能是字符串（SliceSize/UploadFileStatus 两种都出现过），统一按字符串解析
            var fileStatus = (int) safeLong(data.optString("UploadFileStatus", "0"), 0L);
            var slice = safeLong(data.optString("SliceSize", "0"), 0L);
            if (bucket.isEmpty() || storageNode.isEmpty() || key.isEmpty() || uploadId.isEmpty() || upFileId.isEmpty()) {
                throw new CloudException(CloudException.Kind.REMOTE, "123云盘上传参数不完整: " + truncate(json.toString(), 300));
            }

            // 2. 切片大小以服务端下发为准（SliceSize），缺失时回退 5MiB；一次拿全部分片预签名。
            //    单分片与线上包一致走 s3_upload_object/auth（isMultipart=false），多分片走 batch；
            //    auth 路由若没回 presignedUrls（旧账号/灰度差异）则退回 batch，避免小文件直接卡死。
            var partSize = slice > 0 ? (int) Math.min(slice, 64L * 1024 * 1024) : FALLBACK_PART_SIZE;
            var partCount = (int) ((size + partSize - 1) / partSize);
            var single = partCount == 1;
            var presign = prepareParts(bucket, key, uploadId, storageNode, 1, partCount + 1, single);
            var urls = presign.optJSONObject("presignedUrls");
            if (urls == null || (single && urls.optString("1", "").isEmpty())) {
                if (single) {
                    LogHelp.w(TAG, "123云盘单分片 auth 未返回 presignedUrls，退回 batch: " + localFile.getName());
                    single = false;
                    presign = prepareParts(bucket, key, uploadId, storageNode, 1, partCount + 1, false);
                    urls = presign.optJSONObject("presignedUrls");
                }
            }
            if (urls == null) {
                throw new CloudException(CloudException.Kind.REMOTE, "123云盘预签名响应缺 presignedUrls: " + truncate(presign.toString(), 300));
            }
            var putHeaders = new LinkedHashMap<String, String>();
            var hdr = presign.optJSONObject("headers");
            if (hdr != null) {
                var it = hdr.keys();
                while (it.hasNext()) {
                    var k = it.next();
                    putHeaders.put(k, hdr.optString(k, ""));
                }
            }

            // 3. 逐片 PUT。UploadFileStatus=255 表示服务端已有全部对象（上次中断在合并阶段），跳过重传
            if (fileStatus == 255) {
                LogHelp.i(TAG, "123云盘 UploadFileStatus=255（对象已就绪），跳过 PUT: " + localFile.getName());
                if (cb != null) cb.onProgress(taskId, size, size);
            } else {
                var offset = 0L;
                for (var partNumber = 1; partNumber <= partCount; partNumber++) {
                    var len = (int) Math.min(partSize, size - offset);
                    var link = urls.optString(String.valueOf(partNumber), "");
                    if (link.isEmpty()) {
                        throw new CloudException(CloudException.Kind.REMOTE, "123云盘分片链接为空 part=" + partNumber);
                    }
                    putPart(link, putHeaders, localFile, offset, len);
                    offset += len;
                    if (cb != null) cb.onProgress(taskId, offset, size);
                }
            }

            // 4. 合并。v2/v3 需要 upload_request 下发的 ticket（实测不带 ticket 直接
            //    `非法请求(no_ticket)`），而 v1 upload_complete 服务端仍在提供且只认 fileId。
            //    策略：有 ticket 用 v2（线上包同款，body 对齐），没有就退回 v1，两条路都会轮询 result
            //    等 file_info——v1 是同步合并，多数情况第一次轮询就拿到。
            var ticket = data.optString("ticket", "");
            // 单分片走 auth 路由时服务端按“整对象 PUT”处理（isMultipart=false）；退回 batch 后即使只有
            // 1 片，实质仍是 multipart 会话，必须按 multipart 收尾，否则服务端会去找不存在的单对象。
            var usedMultipart = !single || partCount > 1;
            var body = new JSONObject();
            body.put("fileId", longOrString(upFileId));
            body.put("bucket", bucket);
            body.put("fileSize", size);
            body.put("key", key);
            body.put("isMultipart", usedMultipart);
            body.put("uploadId", uploadId);
            body.put("StorageNode", storageNode);
            if (!ticket.isEmpty()) {
                body.put("ticket", ticket);
                requireOk(parse(postApi("/b/api/file/upload_complete/v2", body, null), "upload_complete/v2"), "upload_complete/v2");
            } else {
                var legacy = new JSONObject();
                legacy.put("fileId", longOrString(upFileId));
                requireOk(parse(postApiRaw("/b/api/file/upload_complete", legacy), "upload_complete"), "upload_complete");
            }
            awaitComplete(bucket, key, upFileId, size, usedMultipart, uploadId, storageNode, ticket.isEmpty());
            LogHelp.i(TAG, "123云盘上传完成: " + localFile.getName() + " size=" + size + " parts=" + partCount
                    + " multipart=" + usedMultipart + " complete=" + (ticket.isEmpty() ? "v1" : "v2"));
            if (cb != null) cb.onFinish(taskId, 0, "success");
        } catch (CloudException e) {
            if (cb != null) cb.onFinish(taskId, -1, e.getMessage());
            throw e;
        } catch (Exception e) {
            LogHelp.e(TAG, "123云盘上传失败", e);
            if (cb != null) cb.onFinish(taskId, -1, e.getMessage());
            throw new CloudException(CloudException.Kind.REMOTE, e);
        }
    }

    /**
     * 申请分片预签名（StorageNode 大写）：
     * - single=true  → file/s3_upload_object/auth（单分片，线上包 isOnePart 分支）
     * - single=false → file/s3_repare_upload_parts_batch（多分片）
     * 返回 data，含 presignedUrls（partNumber → URL，1 起）与 headers（PUT 时必须原样带上）。
     * partNumberEnd 是开区间：1..N 分片对应 start=1/end=N+1（与线上包一致）。
     */
    private JSONObject prepareParts(String bucket, String key, String uploadId, String storageNode,
                                    int partNumberStart, int partNumberEnd, boolean single) throws CloudException {
        var body = new JSONObject();
        try {
            body.put("bucket", bucket);
            body.put("key", key);
            body.put("partNumberStart", partNumberStart);
            body.put("partNumberEnd", partNumberEnd);
            body.put("uploadId", uploadId);
            body.put("StorageNode", storageNode);
        } catch (Exception ignored) {
        }
        var path = single ? "/b/api/file/s3_upload_object/auth" : "/b/api/file/s3_repare_upload_parts_batch";
        var json = requireOk(parse(postApiRaw(path, body), "s3_repare"), "s3_repare");
        var data = json.optJSONObject("data");
        if (data == null) {
            throw new CloudException(CloudException.Kind.REMOTE, "123云盘预签名响应缺 data: " + truncate(json.toString(), 300));
        }
        return data;
    }

    /**
     * 合并结果轮询：file_info 由 upload_complete/result 异步给出。
     * tolerant=true（走 v1 同步合并时）遇到业务错就当作已终态返回，避免老接口没有 result 语义时误判失败。
     */
    private void awaitComplete(String bucket, String key, String fileId, long size,
                               boolean multipart, String uploadId, String storageNode,
                               boolean tolerant) throws CloudException {
        var deadline = System.currentTimeMillis() + COMPLETE_POLL_TIMEOUT_MS;
        while (System.currentTimeMillis() < deadline) {
            var q = new LinkedHashMap<String, String>();
            q.put("bucket", bucket);
            q.put("key", key);
            q.put("fileId", fileId);
            q.put("fileSize", String.valueOf(size));
            q.put("isMultipart", String.valueOf(multipart));
            q.put("uploadId", uploadId);
            q.put("StorageNode", storageNode);
            var json = parse(getApi("/b/api/file/upload_complete/result", q), "complete_result");
            if (json.optInt("code", -1) != 0) {
                if (tolerant) {
                    LogHelp.i(TAG, "123云盘合并结果查询不可用(v1 链路)，按完成处理: "
                            + truncate(json.toString(), 160));
                    return;
                }
                requireOk(json, "complete_result");
            }
            var d = json.optJSONObject("data");
            if (d != null && d.optJSONObject("file_info") != null) {
                return;
            }
            var wait = d != null ? d.optInt("duration", 2) : 2;
            sleep(Math.max(1, Math.min(wait, 5)) * 1000L);
        }
        if (tolerant) {
            LogHelp.w(TAG, "123云盘合并轮询超时(v1 链路)，按完成处理: " + fileId);
            return;
        }
        throw new CloudException(CloudException.Kind.REMOTE,
                "123云盘合并超时（" + (COMPLETE_POLL_TIMEOUT_MS / 1000) + "s 未返回 file_info）: " + fileId);
    }

    /** 预签名 URL PUT 分片：按 presignedUrls 下发的 headers 发；403 时去掉附加头裸 PUT 重试一次 */
    private void putPart(String url, Map<String, String> headers, File file, long offset, int len) throws Exception {
        if (!putOnce(url, headers, file, offset, len, true)) {
            LogHelp.w(TAG, "123云盘分片 PUT 403（带预签名 headers），裸 PUT 重试");
            if (!putOnce(url, headers, file, offset, len, false)) {
                throw new CloudException(CloudException.Kind.REMOTE, "123云盘分片 PUT 失败: " + truncate(url, 120));
            }
        }
    }

    private boolean putOnce(String url, Map<String, String> headers, File file, long offset, int len,
                            boolean withHeaders) throws Exception {
        var body = new RequestBody() {
            @Override
            public MediaType contentType() {
                return withHeaders ? MediaType.parse(headers.getOrDefault("Content-Type", "application/octet-stream")) : null;
            }

            @Override
            public long contentLength() {
                return len;
            }

            @Override
            public void writeTo(BufferedSink sink) throws IOException {
                var buffer = new byte[BUFFER_SIZE];
                var remaining = (long) len;
                try (var in = new FileInputStream(file)) {
                    var skipped = 0L;
                    while (skipped < offset) {
                        var s = in.skip(offset - skipped);
                        if (s <= 0) break;
                        skipped += s;
                    }
                    while (remaining > 0) {
                        var read = in.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                        if (read == -1) break;
                        sink.write(buffer, 0, read);
                        remaining -= read;
                    }
                }
            }
        };
        var builder = new Request.Builder().url(url).put(body);
        if (withHeaders && headers != null) {
            for (var e : headers.entrySet()) {
                if (e.getValue() == null || e.getValue().isEmpty()) continue;
                if ("Content-Length".equalsIgnoreCase(e.getKey())) continue;
                // Content-Type 由 RequestBody 携带，避免同一头出现两次
                if ("Content-Type".equalsIgnoreCase(e.getKey())) continue;
                builder.header(e.getKey(), e.getValue());
            }
        }
        try (var resp = client().newCall(builder.build()).execute()) {
            if (resp.code() >= 200 && resp.code() < 300) return true;
            LogHelp.w(TAG, "123云盘分片 PUT HTTP " + resp.code()
                    + (withHeaders ? " (带预签名 headers)" : " (裸 PUT)") + " len=" + len);
            return false;
        } catch (Exception e) {
            LogHelp.w(TAG, "123云盘分片 PUT 异常", e);
            return false;
        }
    }

    // ========== 下载 ==========

    /** 从 DownloadUrl 提取 params base64 的正则（参考 re.findall("params=(.*)&")，用非贪婪 [^&]* 更稳） */
    private static final java.util.regex.Pattern PARAMS_PATTERN = java.util.regex.Pattern.compile("params=([^&]*)");

    @Override
    public String downloadFile(String remotePath, String localPath) throws CloudException {
        try {
            var remote = trimSlashes(remotePath);
            var name = pathName(remote);
            var parent = pathParent(remote);
            var entry = findEntry(parent, name);
            if (entry == null) {
                throw new CloudException(CloudException.Kind.REMOTE, "123文件不存在: " + remotePath);
            }
            // download_info（2026-12 基线：前端已切 v2/file/download_info；v1 仍可用但不再跟）
            var reqBody = new JSONObject();
            reqBody.put("driveId", 0);
            reqBody.put("etag", entry.etag);
            reqBody.put("fileId", safeLong(entry.fileId, 0L));
            reqBody.put("s3keyFlag", entry.s3keyFlag);
            reqBody.put("type", entry.isDir ? 1 : 0);
            reqBody.put("fileName", entry.name);
            reqBody.put("size", entry.size);
            var resp = postApi("/b/api/v2/file/download_info", reqBody, null);
            // 诊断：download_info 业务错误（code=-1 msg=fail）定位——打印参数与完整响应
            // （fileName 可能含中文；响应无 token 类敏感字段，截断 400 防刷屏）
            LogHelp.i(TAG, "123 download_info req fileId=" + entry.fileId
                    + " etagLen=" + (entry.etag == null ? 0 : entry.etag.length())
                    + " s3keyFlag=" + entry.s3keyFlag
                    + " size=" + entry.size
                    + " resp=" + truncate(resp.body, 400));
            var json = requireOk(parse(resp, "download_info"), "download_info");
            var data = json.optJSONObject("data");
            var downloadUrl = data != null ? data.optString("DownloadUrl", "") : "";
            if (downloadUrl.isEmpty()) {
                throw new CloudException(CloudException.Kind.REMOTE, "123云盘缺少下载地址: " + remotePath);
            }
            var m = PARAMS_PATTERN.matcher(downloadUrl);
            var b64 = m.find() ? m.group(1) : "";
            if (b64.isEmpty()) {
                throw new CloudException(CloudException.Kind.REMOTE, "123云盘下载链接缺 params: " + truncate(downloadUrl, 200));
            }
            var decodedUrl = decodeParams(b64);
            if (decodedUrl.isEmpty()) {
                throw new CloudException(CloudException.Kind.REMOTE, "123云盘下载链接 params 解码失败");
            }
            // 中间 URL 返回 JSON，取 redirect_url 为最终直链
            var midJson = getJsonText(decodedUrl);
            var midData = midJson != null ? midJson.optJSONObject("data") : null;
            var redirectUrl = midData != null ? midData.optString("redirect_url", "") : "";
            if (redirectUrl.isEmpty()) {
                throw new CloudException(CloudException.Kind.REMOTE,
                        "123云盘缺少重定向地址: " + truncate(midJson != null ? midJson.toString() : "", 200));
            }
            // 最终直链流式写盘（带 UA/Referer）
            var builder = new Request.Builder().url(redirectUrl)
                    .header("User-Agent", UA)
                    .header("Referer", REFERER)
                    .header("Accept", "*/*");
            try (var r = client().newCall(builder.build()).execute()) {
                var code = r.code();
                if (code < 200 || code >= 300) {
                    throw new CloudException(CloudException.Kind.REMOTE, "123云盘下载 HTTP " + code);
                }
                var body = r.body();
                if (body == null) {
                    throw new CloudException(CloudException.Kind.REMOTE, "123云盘下载空响应");
                }
                var parentFile = new File(localPath).getParentFile();
                if (parentFile != null) parentFile.mkdirs();
                try (var out = new FileOutputStream(localPath); var in = body.byteStream()) {
                    var buffer = new byte[BUFFER_SIZE];
                    var read = 0;
                    var written = 0L;
                    var total = body.contentLength();
                    while ((read = in.read(buffer)) != -1) {
                        out.write(buffer, 0, read);
                        written += read;
                    }
                    if (total > 0 && written != total) {
                        throw new CloudException(CloudException.Kind.REMOTE, "123云盘下载不完整: " + written + "/" + total);
                    }
                }
            }
            LogHelp.i(TAG, "123云盘下载完成: " + remotePath);
            return "OK: " + remotePath + " -> " + localPath;
        } catch (CloudException e) {
            throw e;
        } catch (Exception e) {
            throw new CloudException(CloudException.Kind.REMOTE, e);
        }
    }

    /** GET 中间 URL 并解析 JSON（下载换链第二步） */
    private JSONObject getJsonText(String url) throws Exception {
        var builder = new Request.Builder().url(url)
                .header("User-Agent", UA)
                .header("Referer", REFERER)
                .header("Accept", "application/json, text/plain, */*");
        try (var r = client().newCall(builder.build()).execute()) {
            if (r.code() < 200 || r.code() >= 300) return null;
            var body = r.body() != null ? r.body().string() : "";
            try {
                return new JSONObject(body);
            } catch (Exception e) {
                return null;
            }
        }
    }

    /** 解码 DownloadUrl 的 params base64：参考直接 b64decode；若含 %xx 先 URLDecoder 再解码 */
    private static String decodeParams(String b64) {
        try {
            return new String(Base64.getDecoder().decode(b64), StandardCharsets.UTF_8);
        } catch (Exception e) {
            try {
                var decoded = java.net.URLDecoder.decode(b64, "UTF-8");
                return new String(Base64.getDecoder().decode(decoded), StandardCharsets.UTF_8);
            } catch (Exception e2) {
                return "";
            }
        }
    }

    // ========== 删除 ==========

    @Override
    public void deleteDir(String remoteDir) throws CloudException {
        deletePath(remoteDir);
    }

    @Override
    public void deleteFile(String remotePath) throws CloudException {
        deletePath(remotePath);
    }

    /** 删除（移入回收站）：fileTrashInfoList 必须提交列表原始条目对象（对齐参考） */
    private void deletePath(String remotePath) throws CloudException {
        try {
            var remote = trimSlashes(remotePath);
            if (remote.isEmpty()) return;
            var entry = findEntry(pathParent(remote), pathName(remote));
            if (entry == null || entry.fileId.isEmpty()) {
                // 目标不存在按成功处理，便于清理旧备份重试（幂等）
                return;
            }
            var body = new JSONObject();
            body.put("driveId", 0);
            body.put("event", "homeFileTrash");
            body.put("operatePlace", 1);
            body.put("operation", true);
            // 2026-12 基线：fileTrashInfoList 是 `[{FileId}]`（旧实现塞列表原始条目对象，服务端已不认）
            var list = new JSONArray();
            list.put(new JSONObject().put("FileId", safeLong(entry.fileId, 0L)));
            body.put("fileTrashInfoList", list);
            var resp = postApiRaw("/b/api/file/trash", body);
            requireOk(parse(resp, "trash"), "trash");
            LogHelp.i(TAG, "123云盘已移入回收站: " + remotePath + " (fileId=" + entry.fileId + ")");
        } catch (CloudException e) {
            throw e;
        } catch (Exception e) {
            throw new CloudException(CloudException.Kind.REMOTE, e);
        }
    }

    // ========== 路径解析 ==========

    /** 构造列目录参数（对齐 2026 新版前端 api.123278.com 实际请求：orderBy=update_time + event 等） */
    private static Map<String, String> listParams(String parentId, int page) {
        var params = new LinkedHashMap<String, String>();
        params.put("driveId", "0");
        params.put("limit", String.valueOf(PAGE_SIZE));
        params.put("next", "0");
        params.put("orderBy", "update_time");
        params.put("orderDirection", "desc");
        params.put("parentFileId", parentId == null || parentId.isEmpty() ? ROOT_ID : parentId);
        params.put("trashed", "false");
        params.put("SearchData", "");
        params.put("Page", String.valueOf(page));
        params.put("OnlyLookAbnormalFile", "0");
        params.put("event", "homeListFile");
        params.put("operateType", "1");
        params.put("inDirectSpace", "false");
        params.put("fileCategory", "0");
        params.put("isSearchOrder", "false");
        return params;
    }

    /** 分页收集目录下所有条目（list/new 分页，guard 上限防死循环） */
    private List<Item> collectEntries(String parentId) throws CloudException {
        var items = new ArrayList<Item>();
        var seen = new java.util.HashSet<String>();
        var page = 1;
        for (var guard = 0; guard < MAX_PAGES; guard++) {
            var json = callGetList("/b/api/file/list/new", listParams(parentId, page));
            var data = json.optJSONObject("data");
            if (data == null) break;
            var arr = data.optJSONArray("InfoList");
            if (arr == null || arr.length() == 0) break;
            var added = 0;
            for (var i = 0; i < arr.length(); i++) {
                var obj = arr.optJSONObject(i);
                if (obj == null) continue;
                var item = Item.fromJson(obj);
                // MED-11：按 fileId 去重——若 123 侧实际以 next 游标分页，恒发 next=0 会反复返回首页，
                // 仅靠 items/total 判定会把同一批条目重复收集（恢复列表出现重复项）
                if (!item.fileId.isEmpty() && !seen.add(item.fileId)) continue;
                items.add(item);
                added++;
            }
            var total = data.optLong("Total", 0L);
            // 本页无新增条目 = 分页已停滞（游标未生效或已到末页），必须停止，否则空转 MAX_PAGES 轮
            if (added == 0) break;
            if (arr.length() < PAGE_SIZE || (total > 0 && items.size() >= total)) break;
            page++;
        }
        return items;
    }

    private List<RemoteEntry> listParent(String parentId) throws CloudException {
        var items = collectEntries(parentId);
        var out = new ArrayList<RemoteEntry>(items.size());
        for (var it : items) {
            out.add(new RemoteEntry(it.name, it.size, it.isDir, it.modifiedTime));
        }
        return out;
    }

    private Item findChild(String parentId, String name) throws CloudException {
        for (var it : collectEntries(parentId)) {
            if (it.name.equals(name)) return it;
        }
        return null;
    }

    /** 建目录：POST /b/api/file/upload_request（type=1、size=0），返回新目录 FileId */
    private String createFolder(String parentId, String name) throws CloudException {
        try {
            // 2026-12 基线：线上包用 JSON body，实测秒回；旧实现因为 JSON 让后端挂起才改 form，
            // 那是新主机早期版本的问题，现已随接口一起更新（form 反而不被解析）
            var body = new JSONObject();
            body.put("driveId", 0);
            body.put("etag", "");
            body.put("fileName", name);
            body.put("parentFileId", longOrString(parentId == null || parentId.isEmpty() ? ROOT_ID : parentId));
            body.put("size", 0);
            body.put("type", 1);
            body.put("duplicate", 1);
            body.put("NotReuse", true);
            body.put("event", "NewCreateFolder");
            body.put("operateType", 1);
            var resp = postApiRaw("/b/api/file/upload_request", body);
            var json = requireOk(parse(resp, "createFolder"), "createFolder");
            var data = json.optJSONObject("data");
            var info = data != null ? data.optJSONObject("Info") : null;
            var id = info != null ? info.optString("FileId", "") : "";
            if (id.isEmpty() && data != null) {
                id = data.optString("FileId", data.optString("id", ""));
            }
            if (id.isEmpty()) {
                throw new CloudException(CloudException.Kind.REMOTE, "123云盘建目录缺少 FileId: " + truncate(json.toString(), 200));
            }
            return id;
        } catch (CloudException e) {
            throw e;
        } catch (Exception e) {
            throw new CloudException(CloudException.Kind.REMOTE, e);
        }
    }

    /** 解析路径为目录 id；createMissing=true 自动建目录；失败返回 null */
    private String resolvePath(String path, boolean createMissing) throws CloudException {
        var v = trimSlashes(path);
        if (v.isEmpty()) return ROOT_ID;
        var parts = v.split("/");
        var parentId = ROOT_ID;
        for (var part : parts) {
            var name = cleanName(part);
            if (name.isEmpty()) continue;
            var child = findChild(parentId, name);
            if (child == null) {
                if (!createMissing) return null;
                parentId = createFolder(parentId, name);
                continue;
            }
            if (!child.isDir && !createMissing) return null;
            if (!child.isDir) {
                throw new CloudException(CloudException.Kind.REMOTE, "123云盘路径非目录: " + name);
            }
            parentId = child.fileId;
            if (parentId.isEmpty()) {
                throw new CloudException(CloudException.Kind.REMOTE, "123云盘缺少目录 id: " + name);
            }
        }
        return parentId;
    }

    private Item findEntry(String parentPath, String targetName) throws CloudException {
        var parentId = resolvePath(parentPath, false);
        if (parentId == null) return null;
        for (var it : collectEntries(parentId)) {
            if (it.name.equals(targetName)) return it;
        }
        return null;
    }

    // ========== HTTP 层 ==========

    private static class HttpResponse {
        int code;
        String body = "";
    }

    private static OkHttpClient sClient;

    private static OkHttpClient client() {
        if (sClient != null) return sClient;
        synchronized (Pan123Provider.class) {
            if (sClient != null) return sClient;
            sClient = new OkHttpClient.Builder()
                    .connectTimeout(15, TimeUnit.SECONDS)
                    .readTimeout(60, TimeUnit.SECONDS)
                    .writeTimeout(300, TimeUnit.SECONDS)
                    .build();
            return sClient;
        }
    }

    /** 登录后的业务请求头（App-Version/LoginUuid 为 123pan 前端必带） */
    private Map<String, String> apiHeaders() {
        var h = new LinkedHashMap<String, String>();
        h.put("Accept", "*/*");
        h.put("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8");
        h.put("App-Version", "3");
        h.put("Authorization", auth());
        h.put("Cache-Control", "no-cache");
        h.put("Connection", "keep-alive");
        h.put("LoginUuid", LOGIN_UUID);
        h.put("Pragma", "no-cache");
        h.put("Referer", REFERER);
        h.put("User-Agent", UA);
        h.put("platform", "web");
        return h;
    }

    /** 执行请求；HTTP 403（限流/CDN 风控）最多重试 2 次（1s/2s 退避），仍失败原样返回 */
    private HttpResponse execute(Request request) throws CloudException {
        for (var attempt = 0; ; attempt++) {
            try (var r = client().newCall(request).execute()) {
                var resp = new HttpResponse();
                resp.code = r.code();
                resp.body = r.body() != null ? r.body().string() : "";
                if (resp.code == 403 && attempt < 2) {
                    LogHelp.w(TAG, "123云盘 HTTP 403，重试 " + (attempt + 1));
                    sleep(attempt == 0 ? 1000 : 2000);
                    continue;
                }
                return resp;
            } catch (Exception e) {
                throw new CloudException(CloudException.Kind.NETWORK, e);
            }
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }

    /** HTTP 错误映射 + JSON 解析（不判业务 code；业务 code 由 requireOk/caller 处理） */
    private JSONObject parse(HttpResponse resp, String path) throws CloudException {
        if (resp.code == 401) {
            throw new CloudException(CloudException.Kind.AUTH_EXPIRED, "123云盘认证失败 HTTP 401");
        }
        if (resp.code == 403) {
            throw new CloudException(CloudException.Kind.REMOTE, "123云盘 IP 限流或风控 HTTP 403: " + truncate(resp.body, 200));
        }
        if (resp.code < 200 || resp.code >= 300) {
            throw new CloudException(CloudException.Kind.REMOTE,
                    "123云盘 API HTTP " + resp.code + " path=" + path + ": " + truncate(resp.body, 200));
        }
        try {
            return new JSONObject(resp.body);
        } catch (Exception e) {
            throw new CloudException(CloudException.Kind.REMOTE,
                    "123云盘响应非 JSON path=" + path + ": " + truncate(resp.body, 200));
        }
    }

    /**
     * 业务码校验：code==0 通过；401/认证类 message → AUTH_EXPIRED；
     * 403（业务码）→ REMOTE（列表路径在 callGetList 已做限流重试）；其余 → REMOTE。
     * 注意：123 云盘登录响应 code=200、业务成功 code=0，本项目只调业务接口，统一按 code==0 判成功。
     */
    private JSONObject requireOk(JSONObject json, String context) throws CloudException {
        if (json == null) {
            throw new CloudException(CloudException.Kind.REMOTE, "123云盘空响应: " + context);
        }
        var code = json.optInt("code", -1);
        if (code == 0) return json;
        var msg = json.optString("message", "unknown");
        if (code == 401) {
            throw new CloudException(CloudException.Kind.AUTH_EXPIRED, "123云盘认证失败: " + msg);
        }
        if (code == 403) {
            throw new CloudException(CloudException.Kind.REMOTE, "123云盘 IP 限流(code=403): " + msg);
        }
        // 账号权益类：不是登录过期，重试也不会好，必须给出可操作的提示
        if (code == 5086) {
            throw new CloudException(CloudException.Kind.REMOTE,
                    "123云盘当前账号无可用上传流量额度，请先在网页端开通会员/购买上传流量后重试（原始报文: " + msg + "）");
        }
        if (code == 5113) {
            throw new CloudException(CloudException.Kind.REMOTE,
                    "123云盘当前账号无自用下载流量，无法恢复备份：请先在网页端购买下载流量（原始报文: " + msg + "）");
        }
        var lower = msg.toLowerCase(Locale.ROOT);
        if (lower.contains("login") || lower.contains("auth") || lower.contains("token")
                || msg.contains("登录") || msg.contains("过期") || msg.contains("凭证")) {
            throw new CloudException(CloudException.Kind.AUTH_EXPIRED, "123云盘登录态失效: " + msg);
        }
        throw new CloudException(CloudException.Kind.REMOTE,
                "123云盘业务错误 code=" + code + " context=" + context + " msg=" + msg);
    }

    /** 列表 GET：业务 code==403（限流）最多重试 2 次（短退避；IP 级限流实测分钟级，重试只为吸收瞬时抖动） */
    private JSONObject callGetList(String path, Map<String, String> params) throws CloudException {
        for (var attempt = 0; ; attempt++) {
            var resp = getApi(path, params);
            var json = parse(resp, path);
            if (json.optInt("code", -1) == 403 && attempt < 2) {
                LogHelp.w(TAG, "123云盘列表限流 code=403，重试 " + (attempt + 1));
                sleep(attempt == 0 ? 1000 : 2000);
                continue;
            }
            return requireOk(json, path);
        }
    }

    /** GET（query 参数直传；2026-12 起无 h=o-a-g 签名） */
    private HttpResponse getApi(String path, Map<String, String> params) throws CloudException {
        var ub = okhttp3.HttpUrl.parse(API_BASE + path).newBuilder();
        if (params != null) {
            for (var e : params.entrySet()) ub.addQueryParameter(e.getKey(), e.getValue());
        }
        var builder = new Request.Builder().url(ub.build());
        for (var e : apiHeaders().entrySet()) builder.header(e.getKey(), e.getValue());
        return execute(builder.build());
    }

    /** POST JSON（业务接口全部走 JSON；form 只有旧的 upload_request 用，已移除） */
    private HttpResponse postApi(String path, JSONObject json, Map<String, String> form) throws CloudException {
        var builder = new Request.Builder().url(API_BASE + path);
        for (var e : apiHeaders().entrySet()) builder.header(e.getKey(), e.getValue());
        if (json != null) {
            builder.post(RequestBody.create(JSON, asciiJson(json)));
        } else if (form != null) {
            var fb = new FormBody.Builder();
            for (var e : form.entrySet()) fb.add(e.getKey(), e.getValue());
            builder.post(fb.build());
        }
        return execute(builder.build());
    }

    /** POST JSON（语义化别名：s3_* / trash / upload_complete 这类不改 query 的接口） */
    private HttpResponse postApiRaw(String path, JSONObject body) throws CloudException {
        return postApi(path, body, null);
    }

    // ========== 工具 ==========

    /** 全文件 MD5（秒传 etag） */
    private static String md5Hex(File file) throws IOException {
        try (var in = new FileInputStream(file)) {
            var md = MessageDigest.getInstance("MD5");
            var buffer = new byte[BUFFER_SIZE];
            var read = 0;
            while ((read = in.read(buffer)) != -1) {
                md.update(buffer, 0, read);
            }
            var out = new StringBuilder();
            for (var b : md.digest()) {
                out.append(String.format(Locale.ROOT, "%02x", b & 0xff));
            }
            return out.toString();
        } catch (Exception e) {
            throw new IOException("md5 failed", e);
        }
    }

    /** JSON 数字化：可解析的长整型转数字，否则保留字符串（对齐参考 int/long 语义） */
    private static Object longOrString(String value) {
        if (value == null || value.isEmpty()) return 0L;
        try {
            return Long.parseLong(value);
        } catch (Exception e) {
            return value;
        }
    }

    /** 非 ASCII 字符转 \\uXXXX（对齐 Python json.dumps ensure_ascii，服务端可能参与一致性校验） */
    private static String asciiJson(JSONObject obj) {
        if (obj == null) return "";
        var source = obj.toString();
        var out = new StringBuilder(source.length());
        for (var i = 0; i < source.length(); i++) {
            var c = source.charAt(i);
            if (c > 127) {
                out.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    private static String trimSlashes(String path) {
        var v = path == null ? "" : path.replace('\\', '/');
        while (v.startsWith("/")) v = v.substring(1);
        while (v.endsWith("/")) v = v.substring(0, v.length() - 1);
        return v;
    }

    private static String pathParent(String path) {
        var v = trimSlashes(path);
        var i = v.lastIndexOf('/');
        return i < 0 ? ROOT_ID : v.substring(0, i);
    }

    private static String pathName(String path) {
        var v = trimSlashes(path);
        var i = v.lastIndexOf('/');
        return i < 0 ? v : v.substring(i + 1);
    }

    /** 清理文件名中的控制字符/零宽字符并 trim（对齐其他 Provider） */
    private static String cleanName(String name) {
        if (name == null) return "";
        var out = new StringBuilder();
        for (var i = 0; i < name.length(); i++) {
            var c = name.charAt(i);
            var code = (int) c;
            if ((code >= 0x0000 && code <= 0x001F) || (code >= 0x007F && code <= 0x009F)
                    || (code >= 0x200B && code <= 0x200F) || code == 0xFEFF) {
                continue;
            }
            out.append(c);
        }
        return out.toString().trim();
    }

    private static String truncate(String text, int max) {
        if (text == null) return "";
        return text.length() <= max ? text : text.substring(0, max) + "...";
    }

    /** 字符串转 long（异常回退 0）；fileId 数字化供 download_info JSON body */
    private static long safeLong(String s, long def) {
        if (s == null || s.isEmpty()) return def;
        try {
            return Long.parseLong(s.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    /** 123 云盘目录条目（保留 raw 供 trash 原样提交） */
    private static class Item {
        final String fileId;
        final String name;
        final long size;
        final boolean isDir;
        final long modifiedTime;
        final String etag;
        final String s3keyFlag;
        final JSONObject raw;

        Item(String fileId, String name, long size, boolean isDir, long modifiedTime,
             String etag, String s3keyFlag, JSONObject raw) {
            this.fileId = fileId;
            this.name = name;
            this.size = size;
            this.isDir = isDir;
            this.modifiedTime = modifiedTime;
            this.etag = etag;
            this.s3keyFlag = s3keyFlag;
            this.raw = raw;
        }

        /** 字段大小写敏感（FileId/FileName/Size/Type/Etag/S3KeyFlag），Type==1 为文件夹 */
        static Item fromJson(JSONObject obj) {
            var fileId = obj.optString("FileId", obj.optString("id", ""));
            var name = obj.optString("FileName", obj.optString("name", ""));
            var isDir = obj.optInt("Type", 0) == 1 || obj.optInt("type", 0) == 1;
            return new Item(fileId, name, obj.optLong("Size", 0L), isDir, System.currentTimeMillis(),
                    obj.optString("Etag", ""), obj.optString("S3KeyFlag", ""), obj);
        }
    }
}
