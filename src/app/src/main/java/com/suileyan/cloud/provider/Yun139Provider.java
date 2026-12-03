package com.suileyan.cloud.provider;

import org.json.JSONArray;
import org.json.JSONObject;

import com.suileyan.cloud.CloudAccount;
import com.suileyan.cloud.CloudException;
import com.suileyan.cloud.CloudProvider;
import com.suileyan.cloud.EncryptedCredStore;
import com.suileyan.cloud.LoginContext;
import com.suileyan.cloud.LoginState;
import com.suileyan.cloud.ProgressCallback;
import com.suileyan.cloud.RemoteEntry;
import com.suileyan.cloud.login.Yun139Login;
import com.suileyan.comm.LogHelp;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;

/**
 * 中国移动云盘（139）Provider
 *
 * 实现参考：plugins/yun139.js（路径/接口语义）+ alist/OpenList drivers/139（签名与请求头格式修正）。
 * 关键修正（相对脚本）：mcloud-sign 头必须是 "ts,rand,sign" 三段（alist 两套请求体系均如此），
 * 脚本只放 sign 是错误写法；API 用网页真实请求捕获到的 personal 节点（host），回退 yun.139.com。
 *
 * 约定：只处理整文件上传/下载；大文件切片由 CloudFileHelp 层完成，切片文件走单次 PUT。
 *
 * <p>切片上限由 {@link #maxChunkSizeBytes()} 声明为 64MB。历史注释称「单分片上限 100MB」，
 * 但实测 475MB 单文件 PUT 也能成功——真正的约束不是体积，而是「单片能否在服务端回收连接前传完」：
 * 512MB/1024MB 分片在 8 路并发下单连接被摊到 ~30KB/s，22 分钟后连接被一次性重置，整轮报废
 * （GitHub issue：12.94GiB 微信备份三轮零完成）。64MB 分片在同等链路下几十秒内可完成，
 * 单片失败也只损失 64MB。
 */
public class Yun139Provider implements CloudProvider {

    private static final String TAG = "XpMiBackup";
    public static final String TYPE = "yun139";
    private static final String DEFAULT_HOST = "https://yun.139.com";
    private static final MediaType JSON = MediaType.parse("application/json;charset=UTF-8");
    private static final MediaType OCTET_STREAM = MediaType.parse("application/octet-stream");
    private static final int BUFFER_SIZE = 64 * 1024;

    private final CloudAccount account;
    private final String authorization;
    /** 懒解析的 API 基础地址：登录时捕获的节点 host 优先，缺失时调 qryRoutePolicy 路由查询，最后回退主站 */
    private volatile String apiBase;

    public Yun139Provider(CloudAccount account) {
        this.account = account;
        this.authorization = EncryptedCredStore.get(account.id, "authorization");
        this.apiBase = null;
    }

    /** 解析 API 基础地址（线程安全懒加载） */
    private String apiBase() {
        if (apiBase != null) return apiBase;
        synchronized (this) {
            if (apiBase != null) return apiBase;
            var host = EncryptedCredStore.get(account.id, "host");
            // 仅接受 personal 节点：旧账号可能存了 share/user 等节点（文件 API 不支持，404），忽略走路由查询
            if (host != null && (host.startsWith("personal-") || host.contains("personal."))) {
                apiBase = "https://" + host;
            } else {
                if (host != null && !host.isEmpty()) {
                    LogHelp.w(TAG, "139 stored host is not personal node, ignore and query route: " + host);
                }
                // host 缺失或非 personal 节点：调路由查询接口解析 personal 节点（alist 同款）
                var resolved = queryPersonalHost();
                apiBase = (resolved != null && !resolved.isEmpty()) ? resolved : DEFAULT_HOST;
            }
            LogHelp.i(TAG, "139 apiBase resolved: " + apiBase);
            return apiBase;
        }
    }

    /**
     * 路由查询：获取 personal 模块的 httpsUrl 节点（alist drivers/139 requestRoute 同款）
     * 响应 data.routePolicyList[] 中 modName=="personal" 的 httpsUrl
     */
    private String queryPersonalHost() {
        var request = new Request.Builder()
                .url("https://user-njs.yun.139.com/user/route/qryRoutePolicy")
                .header("Accept", "application/json, text/plain, */*")
                .header("Authorization", "Basic " + authorization)
                .header("Caller", "web")
                .header("Origin", "https://yun.139.com")
                .header("Referer", "https://yun.139.com/w/")
                .build();
        try (var resp = Yun139Login.getClient().newCall(request).execute()) {
            var code = resp.code();
            var respBody = resp.body() != null ? resp.body().string() : "";
            if (code < 200 || code >= 300) {
                LogHelp.e(TAG, "139 route query HTTP " + code + " body=" + truncate(respBody, 200));
                return null;
            }
            var json = new JSONObject(respBody);
            var data = json.optJSONObject("data");
            if (data == null) return null;
            var list = data.optJSONArray("routePolicyList");
            if (list != null) {
                for (var i = 0; i < list.length(); i++) {
                    var item = list.optJSONObject(i);
                    if (item != null && "personal".equals(item.optString("modName"))) {
                        var url = item.optString("httpsUrl", "");
                        if (!url.isEmpty()) {
                            return url;
                        }
                    }
                }
            }
            LogHelp.e(TAG, "139 route query no personal host: " + truncate(respBody, 300));
            return null;
        } catch (Exception e) {
            LogHelp.e(TAG, "139 route query failed", e);
            return null;
        }
    }

    @Override
    public String id() {
        return account != null ? account.id : "";
    }

    @Override
    public String type() {
        return TYPE;
    }

    /** 用户域容量接口所在节点（与文件节点 personal-* 不同域，实测 personal 节点对该路径返回 404） */
    private static final String USER_HOST = "https://user-njs.yun.139.com";
    /** userDomainId 缓存：登录态不变时它也不变，省掉每次进页面多打一次 status/query */
    private volatile String cachedUserDomainId = "";

    /**
     * 容量：先取 userDomainId，再查个人云磁盘信息。
     *
     * <pre>
     * POST {USER_HOST}/user/status/query                 → data.userDomainId
     * POST {USER_HOST}/user/disk/getPersonalDiskInfo     → data.diskSize / data.freeDiskSize（单位 **MB**）
     * </pre>
     *
     * <p>两个字段都是字符串形式的 MB（实测 diskSize="20480" = 20 GiB、freeDiskSize="6110"），
     * 换回字节后再交给 CloudQuota。个人云不看家庭云——备份写的是个人云这块。
     */
    @Override
    public com.suileyan.cloud.CloudQuota quota() {
        try {
            var id = userDomainId();
            if (id.isEmpty()) {
                return null;
            }
            var json = callApiAt(USER_HOST, "/user/disk/getPersonalDiskInfo",
                    new JSONObject().put("userDomainId", id));
            var data = json.optJSONObject("data");
            if (data == null) {
                LogHelp.w(TAG, "139 容量响应缺少 data: " + truncate(json.toString(), 200));
                return null;
            }
            var diskMb = parseMb(data.optString("diskSize", ""));
            var freeMb = parseMb(data.optString("freeDiskSize", ""));
            if (diskMb <= 0L) {
                return null;
            }
            var mb = 1024L * 1024L;
            var usedMb = Math.max(0L, diskMb - freeMb);
            return new com.suileyan.cloud.CloudQuota(usedMb * mb, diskMb * mb);
        } catch (Exception e) {
            LogHelp.w(TAG, "139 容量查询失败: " + e.getMessage());
            return null;
        }
    }

    /** 取 userDomainId（status/query 返回），失败返回空串 */
    private String userDomainId() {
        var cached = cachedUserDomainId;
        if (cached != null && !cached.isEmpty()) {
            return cached;
        }
        try {
            var json = callApiAt(USER_HOST, "/user/status/query", new JSONObject());
            var data = json.optJSONObject("data");
            var id = data == null ? "" : data.optString("userDomainId", "");
            if (!id.isEmpty()) {
                cachedUserDomainId = id;
            }
            return id;
        } catch (Exception e) {
            LogHelp.w(TAG, "139 userDomainId 获取失败: " + e.getMessage());
            return "";
        }
    }

    private static long parseMb(String text) {
        try {
            return Long.parseLong(text.trim());
        } catch (Exception e) {
            return 0L;
        }
    }

    /** 单分片上限 64MB：见类头注释（大分片在该通道上会被服务端中途断开） */
    @Override
    public long maxChunkSizeBytes() {
        return 64L * 1024 * 1024;
    }

    @Override
    public String displayName() {
        return account != null && account.name != null && !account.name.isEmpty() ? account.name : "139云盘";
    }

    @Override
    public boolean isLoggedIn() {
        return authorization != null && !authorization.isEmpty();
    }

    @Override
    public LoginState login(LoginContext ctx) {
        // 139 凭据来自 WebView 网页登录捕获，无应用内登录流程
        return LoginState.NOT_SUPPORTED;
    }

    // ========== 目录与列表 ==========

    @Override
    public boolean testConnection() throws CloudException {
        var json = callApi("/hcy/file/list", buildListBody("/", ""));
        return json != null;
    }

    @Override
    public List<String> listDirs() throws CloudException {
        var entries = listParent("/");
        var dirs = new ArrayList<String>();
        for (var e : entries) {
            if (e.directory) dirs.add(e.name);
        }
        return dirs;
    }

    @Override
    public List<RemoteEntry> listEntries(String remoteDir) throws CloudException {
        var parentId = resolvePath(remoteDir, false);
        if (parentId == null) {
            return new ArrayList<>();
        }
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
        var parentId = resolvePath(remoteDir, true);
        if (cb != null) cb.onStart(taskId);

        var fileSize = localFile.length();
        try {
            var contentHash = sha256Hex(localFile);
            var createBody = new JSONObject();
            createBody.put("fileRenameMode", "auto_rename");
            createBody.put("contentType", "application/octet-stream");
            createBody.put("type", "file");
            createBody.put("name", localFile.getName());
            createBody.put("size", fileSize);
            createBody.put("contentHashAlgorithm", "SHA256");
            createBody.put("contentHash", contentHash);
            var partInfos = new JSONArray();
            var partInfo = new JSONObject();
            var parallelCtx = new JSONObject();
            parallelCtx.put("partOffset", 0);
            partInfo.put("parallelHashCtx", parallelCtx);
            partInfo.put("partNumber", 1);
            partInfo.put("partSize", fileSize);
            partInfos.put(partInfo);
            createBody.put("partInfos", partInfos);
            createBody.put("parentFileId", parentId);
            createBody.put("parallelUpload", true);
            // 对齐 alist 新版（MetaPersonalNew）：create body 不含 localCreatedAt，
            // 该字段格式校验严格（04000002 本地创建时间格式不符合标准），缺省更稳
            LogHelp.i(TAG, "139 file create body: " + truncate(createBody.toString(), 500));

            var createJson = callApi("/hcy/file/create", createBody);
            var data = createJson.optJSONObject("data");
            if (data == null) {
                LogHelp.e(TAG, "139 create missing data: " + truncate(createJson.toString(), 300));
                throw new CloudException(CloudException.Kind.REMOTE, "139 create missing data");
            }
            var fileId = data.optString("fileId", "");
            if (fileId.isEmpty()) {
                LogHelp.e(TAG, "139 create missing fileId: " + truncate(createJson.toString(), 300));
                throw new CloudException(CloudException.Kind.REMOTE, "139 create missing fileId");
            }
            var rapid = data.optBoolean("rapidUpload", false);
            // 同名同内容文件已存在：139 不下发 uploadId / partInfos（即没有上传会话），只回 exist=true。
            // 语义与秒传等价——服务端已有这份内容，按成功处理即可。
            // 不处理会抛「missing uploadUrl」：宿主先自行上传了 descript.xml、模块在 end 标记到达时
            // 又补传一次的场景必然命中（实测 2026-09-29），日志里是假错误，还会掩盖真正的上传失败。
            var exists = data.optBoolean("exist", false);
            var uploadId = data.optString("uploadId", "");
            var parts = data.optJSONArray("partInfos");
            var uploadUrl = "";
            if (parts != null && parts.length() > 0) {
                var p0 = parts.optJSONObject(0);
                if (p0 != null) {
                    uploadUrl = p0.optString("uploadUrl", p0.optString("cdnUploadUrl", ""));
                }
            }
            LogHelp.i(TAG, "139 create ok name=" + localFile.getName() + " size=" + fileSize
                    + " fileId=" + fileId + " rapidUpload=" + rapid + " exist=" + exists
                    + " uploadId=" + (uploadId.isEmpty() ? "-" : "yes")
                    + " uploadUrl=" + (uploadUrl.isEmpty() ? "-" : hostOf(uploadUrl)));
            // 秒传命中 / 已存在：无需 PUT 与 complete
            if (rapid || exists) {
                LogHelp.i(TAG, "139 " + (rapid ? "rapidUpload hit" : "file already exists")
                        + ", skip PUT/complete: " + localFile.getName());
                invalidateItemsCache(); // MED-10：秒传/已存在同样产生新条目
                if (cb != null) cb.onProgress(taskId, fileSize, fileSize);
                if (cb != null) cb.onFinish(taskId, 0, "success");
                return;
            }

            if (uploadUrl.isEmpty()) {
                throw new CloudException(CloudException.Kind.REMOTE, "139 missing uploadUrl: " + createJson.toString());
            }
            if (uploadId.isEmpty()) {
                throw new CloudException(CloudException.Kind.REMOTE, "139 missing uploadId");
            }

            // PUT 上传切片文件（CloudFileHelp 已切好，≤64MB，单分片）
            putFile(uploadUrl, localFile, cb, taskId);

            // complete 完成上传
            var completeBody = new JSONObject();
            completeBody.put("fileId", fileId);
            completeBody.put("uploadId", uploadId);
            completeBody.put("contentHash", contentHash);
            completeBody.put("contentHashAlgorithm", "SHA256");
            callApi("/hcy/file/complete", completeBody);

            // MED-10：上传成功后必须失效目录条目缓存（TTL 60s）——否则 60s 内的 findEntry
            // 仍命中旧缓存，刚上传的文件被判「不存在」（建目录/删除路径已失效，上传漏了）
            invalidateItemsCache();
            if (cb != null) cb.onFinish(taskId, 0, "success");
        } catch (CloudException e) {
            if (cb != null) cb.onFinish(taskId, -1, e.getMessage());
            throw e;
        } catch (Exception e) {
            LogHelp.e(TAG, "139 upload failed", e);
            if (cb != null) cb.onFinish(taskId, -1, e.getMessage());
            throw new CloudException(CloudException.Kind.REMOTE, e);
        }
    }

    // ========== 下载 ==========

    @Override
    public String downloadFile(String remotePath, String localPath) throws CloudException {
        try {
            var remote = trimSlashes(remotePath);
            var name = pathName(remote);
            var parentPath = pathParent(remote);
            var entry = findEntry(parentPath, name);
            if (entry == null) {
                throw new CloudException(CloudException.Kind.REMOTE, "139 file not found: " + remotePath);
            }
            var fileId = entry.fileId;
            // 不再信任 list 条目里的 downloadUrl：139 新版 list 响应该字段为字符串 "null" 占位
            // （实证：download start host=null + OkHttp url("null") 抛 "no scheme ... for null"），
            // cloud139 一律走 getDownloadUrl
            LogHelp.d(TAG, "139 download find entry name=" + name + " fileId=" + fileId);
            var downloadUrl = "";
            var urlBody = new JSONObject();
            urlBody.put("fileId", fileId);
            var urlJson = callApi("/hcy/file/getDownloadUrl", urlBody);
            var data = urlJson.optJSONObject("data");
            if (data != null) {
                // 139 响应 data.url 有效、data.cdnUrl 常为 JSON null——optString 链式 fallback 遇 JSON null
                // 会返回字符串 "null"（而非回退到下一键），必须逐个取值并用 isHttpUrl 校验（"null" 会被拒绝）
                var u = data.optString("url", "");
                var cdn = data.optString("cdnUrl", "");
                downloadUrl = isHttpUrl(u) ? u : (isHttpUrl(cdn) ? cdn : "");
            }
            // 完整 http(s) URL 校验：139 可能返回 "null"/相对路径等占位值，一律视为无效并打响应体
            if (!isHttpUrl(downloadUrl)) {
                LogHelp.w(TAG, "139 getDownloadUrl invalid url: fileId=" + fileId
                        + " resp=" + truncate(urlJson.toString(), 300));
                downloadUrl = "";
            }
            if (downloadUrl.isEmpty()) {
                LogHelp.e(TAG, "139 missing download url for " + remotePath + " (fileId=" + fileId + ")");
                throw new CloudException(CloudException.Kind.REMOTE, "139 missing download url: " + remotePath);
            }
            LogHelp.i(TAG, "139 download start name=" + name + " fileId=" + fileId + " host=" + hostOf(downloadUrl) + " -> " + localPath);
            var request = new Request.Builder().url(downloadUrl).build();
            try (var resp = transferClient().newCall(request).execute()) {
                var code = resp.code();
                if (code < 200 || code >= 300) {
                    LogHelp.e(TAG, "139 download HTTP " + code + " name=" + name);
                    throw new CloudException(CloudException.Kind.REMOTE, "139 download HTTP " + code);
                }
                var body = resp.body();
                if (body == null) {
                    throw new CloudException(CloudException.Kind.REMOTE, "139 download empty body");
                }
                try (var out = new FileOutputStream(localPath); var in = body.byteStream()) {
                    var buffer = new byte[BUFFER_SIZE];
                    var read = 0;
                    while ((read = in.read(buffer)) != -1) {
                        out.write(buffer, 0, read);
                    }
                }
            }
            LogHelp.i(TAG, "139 download done: " + remotePath);
            return "OK: " + remotePath + " -> " + localPath;
        } catch (CloudException e) {
            throw e;
        } catch (Exception e) {
            throw new CloudException(CloudException.Kind.REMOTE, e);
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

    private void deletePath(String remotePath) throws CloudException {
        try {
            var remote = trimSlashes(remotePath);
            if (remote.isEmpty()) return;
            var entry = findEntry(pathParent(remote), pathName(remote));
            if (entry == null || entry.fileId == null || entry.fileId.isEmpty()) {
                // 目标不存在按成功处理，便于清理旧备份重试
                return;
            }
            var body = new JSONObject();
            var ids = new JSONArray();
            ids.put(entry.fileId);
            body.put("fileIds", ids);
            callApi("/hcy/recyclebin/batchTrash", body);
            LogHelp.i(TAG, "139 trashed: " + remotePath + " (fileId=" + entry.fileId + ")");
            // 删除改变了目录结构，失效解析缓存与条目缓存避免复用已删除的 fileId
            clearDirCache();
            invalidateItemsCache();
        } catch (CloudException e) {
            throw e;
        } catch (Exception e) {
            throw new CloudException(CloudException.Kind.REMOTE, e);
        }
    }

    // ========== 139 API 封装 ==========

    /** 调用 139 JSON API（personal 新 API 体系：x-yun-* 头 + Mcloud-Sign=ts,rand,sign） */
    private JSONObject callApi(String path, JSONObject body) throws CloudException {
        return callApiAt(apiBase(), path, body);
    }

    /** 指定主机的调用：容量相关的接口在 user-njs 节点上，与个人云文件节点（personal-*）不是同一个域 */
    private JSONObject callApiAt(String base, String path, JSONObject body) throws CloudException {
        var bodyStr = body != null ? body.toString() : "";
        var ts = Yun139Login.currentTimestamp();
        var rand = Yun139Login.randomString(16);
        var sign = Yun139Login.calSign(bodyStr, ts, rand);
        var builder = new Request.Builder()
                .url(base + path)
                .header("Accept", "application/json, text/plain, */*")
                .header("Authorization", "Basic " + authorization)
                .header("Caller", "web")
                .header("CMS-DEVICE", "default")
                .header("Mcloud-Channel", "1000101")
                .header("Mcloud-Client", "10701")
                .header("Mcloud-Route", "001")
                .header("Mcloud-Sign", ts + "," + rand + "," + sign)
                .header("Mcloud-Version", "7.14.0")
                .header("Origin", "https://yun.139.com")
                .header("Referer", "https://yun.139.com/w/")
                .header("x-DeviceInfo", "||9|7.14.0|chrome|120.0.0.0|||windows 10||zh-CN|||")
                .header("x-huawei-channelSrc", "10000034")
                .header("x-inner-ntwk", "2")
                .header("x-m4c-caller", "PC")
                .header("x-m4c-src", "10002")
                .header("x-SvcType", "1")
                .header("Inner-Hcy-Router-Https", "1")
                .header("X-Yun-Api-Version", "v1")
                .header("X-Yun-App-Channel", "10000034")
                .header("X-Yun-Channel-Source", "10000034")
                .header("X-Yun-Client-Info", "||13|7.14.0|chrome|120.0.0.0|||windows 10||zh-CN|||dW5kZWZpbmVk||")
                .header("X-Yun-Module-Type", "100")
                .header("X-Yun-Svc-Type", "1")
                .header("Content-Type", "application/json;charset=UTF-8");
        if (bodyStr != null && !bodyStr.isEmpty()) {
            builder.post(RequestBody.create(JSON, bodyStr));
        }
        var url = base + path;
        LogHelp.d(TAG, "139 req POST " + path + " -> " + base + " (auth=" + (authorization != null && !authorization.isEmpty()) + ")");
        try (var resp = Yun139Login.getClient().newCall(builder.build()).execute()) {
            var code = resp.code();
            var respBody = resp.body() != null ? resp.body().string() : "";
            if (code == 401 || code == 403) {
                LogHelp.e(TAG, "139 auth expired: HTTP " + code + " path=" + path + " body=" + truncate(respBody, 300));
                // 登录态失效可能伴随账号切换/重新登录，目录结构不再可信，清空解析缓存与条目缓存
                clearDirCache();
                invalidateItemsCache();
                throw new CloudException(CloudException.Kind.AUTH_EXPIRED, "139 auth expired: HTTP " + code);
            }
            if (code < 200 || code >= 300) {
                LogHelp.e(TAG, "139 API HTTP " + code + " path=" + path + " body=" + truncate(respBody, 300));
                throw new CloudException(CloudException.Kind.REMOTE, "139 API HTTP " + code + ": " + truncate(respBody, 200));
            }
            // 2xx 但返回 HTML（非 JSON）说明打到了错误的主机（主站不提供 /hcy API，返回网页）
            if (respBody.startsWith("<!DOCTYPE") || respBody.startsWith("<html")) {
                LogHelp.e(TAG, "139 API returned HTML (wrong host?) base=" + base + " path=" + path + " head=" + truncate(respBody, 120));
                throw new CloudException(CloudException.Kind.REMOTE, "139 API returned HTML, check api node");
            }
            var json = new JSONObject(respBody);
            if (!json.isNull("success") && !json.optBoolean("success", true)) {
                LogHelp.e(TAG, "139 API success=false path=" + path + " body=" + truncate(respBody, 300));
                var bizCode = json.optString("code", "");
                var message = json.optString("message", "unknown");
                // 资源配额不足（业务码 04000012，报文里带 00010012）：云盘空间不够。
                // 原始报文「资源配额不足(00010012)」对用户没有指导意义，这里补上「该怎么办」。
                // 注意：该错误不含 429/5xx，RetryPolicy 判定为不可重试，不会白白重试。
                if ("04000012".equals(bizCode)) {
                    throw new CloudException(CloudException.Kind.REMOTE,
                            "139 云盘空间不足，无法继续上传：请清理云盘（删除旧备份目录等）后重试。原始报文: " + message);
                }
                throw new CloudException(CloudException.Kind.REMOTE, "139 API failed: " + message);
            }
            LogHelp.d(TAG, "139 resp " + code + " " + path);
            return json;
        } catch (CloudException e) {
            throw e;
        } catch (Exception e) {
            LogHelp.e(TAG, "139 API exception path=" + path + " url=" + url, e);
            throw new CloudException(CloudException.Kind.REMOTE, e);
        }
    }

    /** PUT 上传切片文件并回调进度 */
    /**
     * 单次 PUT 上传一个分片，失败自动重试一次。
     *
     * <p>为什么必须重试：整块上传是「一次 execute() 走完全部字节」，任何一次 TCP 抖动都会让这一片
     * 白传（实测 12.94GiB 在 8 路并发下 22 分钟零完成，最后 12 条连接被服务端同秒重置）。
     * 重传同一 uploadUrl 是幂等的（服务端按 uploadId/fileId 收片），代价只是一片的时间。
     *
     * <p>重试时不再回传进度（cb 传 null）：否则宿主进度会从 0 重来，用户看到的是进度倒退。
     */
    private void putFile(String uploadUrl, File localFile, ProgressCallback cb, String taskId) throws Exception {
        var fileSize = localFile.length();
        Exception last = null;
        for (var attempt = 0; attempt < 2; attempt++) {
            try {
                putFileOnce(uploadUrl, localFile, attempt == 0 ? cb : null, taskId, fileSize);
                return;
            } catch (CloudException ce) {
                throw ce; // 鉴权/HTTP 4xx 类错误重试无意义
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw ie;
            } catch (Exception e) {
                last = e;
                LogHelp.w(TAG, "139 PUT 失败(第 " + (attempt + 1) + "/2 次) size=" + fileSize
                        + " host=" + hostOf(uploadUrl) + " | " + e);
                if (attempt == 0) {
                    try {
                        Thread.sleep(1500L);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw ie;
                    }
                }
            }
        }
        if (last != null) throw last;
    }

    private void putFileOnce(String uploadUrl, File localFile, ProgressCallback cb, String taskId,
                             long fileSize) throws Exception {
        var body = new RequestBody() {
            @Override
            public MediaType contentType() {
                return OCTET_STREAM;
            }

            @Override
            public long contentLength() {
                return fileSize;
            }

            @Override
            public void writeTo(okio.BufferedSink sink) throws IOException {
                var buffer = new byte[BUFFER_SIZE];
                var written = 0L;
                var lastReport = 0L;
                try (var in = new FileInputStream(localFile)) {
                    var read = 0;
                    while ((read = in.read(buffer)) != -1) {
                        sink.write(buffer, 0, read);
                        written += read;
                        var now = System.currentTimeMillis();
                        if (cb != null && (now - lastReport >= 200 || written == fileSize)) {
                            lastReport = now;
                            cb.onProgress(taskId, written, fileSize);
                        }
                    }
                }
            }
        };
        var request = new Request.Builder()
                .url(uploadUrl)
                .header("Content-Type", "application/octet-stream")
                .header("Origin", "https://yun.139.com")
                .header("Referer", "https://yun.139.com/")
                .put(body)
                .build();
        LogHelp.d(TAG, "139 PUT upload size=" + fileSize + " host=" + hostOf(uploadUrl));
        // callTimeout：整块上传的总时限。按 200KB/s 的最差链路估算，再留 2 分钟余量，
        // 下限 3 分钟、上限 30 分钟——避免连接被中间设备挂死后无限等待（原来只有 write/read 10 分钟，
        // 数据还在缓慢流动时永远不会触发，用户看到的就是进度条停住不动）。
        var timeoutSec = Math.max(180L, Math.min(1800L, fileSize / (200L * 1024L) + 120L));
        var caller = transferClient().newBuilder()
                .callTimeout(timeoutSec, java.util.concurrent.TimeUnit.SECONDS)
                .build();
        try (var resp = caller.newCall(request).execute()) {
            var code = resp.code();
            // 必须消费 body 以复用连接
            var respBody = resp.body() != null ? resp.body().string() : "";
            if (code == 401 || code == 403) {
                LogHelp.e(TAG, "139 upload auth expired: HTTP " + code + " body=" + truncate(respBody, 300));
                throw new CloudException(CloudException.Kind.AUTH_EXPIRED, "139 upload auth expired: HTTP " + code);
            }
            if (code < 200 || code >= 300) {
                LogHelp.e(TAG, "139 upload HTTP " + code + " body=" + truncate(respBody, 300));
                throw new CloudException(CloudException.Kind.REMOTE, "139 upload HTTP " + code);
            }
            LogHelp.d(TAG, "139 PUT upload done code=" + code);
        }
    }

    private static volatile OkHttpClient sTransferClient;

    /**
     * 大数据量传输专用 HTTP 客户端（上传分片 PUT / 下载文件体）。
     *
     * **不能复用 `Yun139Login.getClient()`**：那是控制面客户端（connect 10s / read 30s / write 30s），
     * 而分片 PUT 单次要写 64MB（`chunk_size_mb` 默认值）。上行慢时 TCP 发送缓冲写满，
     * 单次 socket write 会阻塞远超 30 秒 → 被误判为超时 → 分片失败 → 整个备份项 code=-1
     * → 宿主从头重传整个文件。
     *
     * 实测（2026-09-29）：5.68GB 视频被完整传了两遍——第一次 09:22:58 起，多次
     * `SocketTimeoutException: timeout`（栈在 `putFile` 的 writeTo），09:40:07 该备份项
     * 以 code=-1 失败，宿主重传后 09:42:36 才成功。小文件（联系人/短信）不切片所以不受影响，
     * 表现为「视频明显比其他项慢」。取值对齐 GoogleDriveProvider 的上传客户端。
     */
    private static OkHttpClient transferClient() {
        var c = sTransferClient;
        if (c != null) return c;
        synchronized (Yun139Provider.class) {
            if (sTransferClient == null) {
                sTransferClient = new OkHttpClient.Builder()
                        .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
                        .readTimeout(10, java.util.concurrent.TimeUnit.MINUTES)
                        .writeTimeout(10, java.util.concurrent.TimeUnit.MINUTES)
                        .build();
            }
            return sTransferClient;
        }
    }

    // ========== 路径解析（移植 yun139.js） ==========
    /** list 分页上限（防御性：139 分页字段异常时避免死循环）。达到上限仍未取完即视为截断并告警 */
    private static final int MAX_LIST_PAGES = 100;
    /** 目录解析缓存 TTL：备份过程中目录结构基本不变，60s 内复用避免每个分片/文件重复全量 list */
    private static final long DIR_CACHE_TTL_MS = 60_000L;
    private static final int DIR_CACHE_MAX = 512;
    /**
     * 目录解析缓存（static 跨实例共享）：(accountId + "|" + parentFileId + "\0" + name) -> CachedId。
     * 云盘 Provider 每次调用都重新构造实例（读最新凭据），实例级缓存等于没有缓存——
     * 备份进程每个分片/恢复列表每次 findEntry 都会重复全量 list；static 后同一账号 60s 内只查一次。
     * accessOrder=true 实现 LRU，删除/过期时按账号清空。
     */
    private static final Map<String, CachedId> DIR_CACHE = Collections.synchronizedMap(new LinkedHashMap<>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, CachedId> eldest) {
            return size() > DIR_CACHE_MAX;
        }
    });

    private static final class CachedId {
        final String fileId;
        final long at;

        CachedId(String fileId, long at) {
            this.fileId = fileId;
            this.at = at;
        }
    }

    private static String dirCacheKey(String accountId, String parentId, String name) {
        return accountId + "|" + parentId + "\0" + name;
    }

    private String getDirCache(String parentId, String name) {
        var key = dirCacheKey(account.id, parentId, name);
        var e = DIR_CACHE.get(key);
        if (e == null) return null;
        if (System.currentTimeMillis() - e.at > DIR_CACHE_TTL_MS) {
            DIR_CACHE.remove(key);
            return null;
        }
        return e.fileId;
    }

    private void putDirCache(String parentId, String name, String fileId) {
        DIR_CACHE.put(dirCacheKey(account.id, parentId, name), new CachedId(fileId, System.currentTimeMillis()));
    }

    /** 目录结构变化（删除/重新登录）后失效本账号缓存 */
    private void clearDirCache() {
        var prefix = account.id + "|";
        synchronized (DIR_CACHE) {
            DIR_CACHE.keySet().removeIf(k -> k.startsWith(prefix));
        }
    }

    /** 分页收集目录下所有条目（list 返回条目结构） */
    /** 目录条目缓存 TTL：恢复列表每次打开都要遍历全部备份目录 findEntry（每目录 1 次全量 list），
     * 25 个目录 ≈ 100 次串行请求 = 15-20 秒延迟；60s 内复用目录条目，遍历降为 0-1 次 list */
    private static final long ITEMS_CACHE_TTL_MS = 60_000L;
    private static final int ITEMS_CACHE_MAX = 256;
    /** 目录条目缓存：(accountId + "|" + parentFileId) -> CachedItems；LRU，过期/结构变化时按账号清空 */
    private static final Map<String, CachedItems> ITEMS_CACHE = Collections.synchronizedMap(new LinkedHashMap<>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, CachedItems> eldest) {
            return size() > ITEMS_CACHE_MAX;
        }
    });

    private static final class CachedItems {
        final List<Item> items;
        final long at;

        CachedItems(List<Item> items, long at) {
            this.items = items;
            this.at = at;
        }
    }

    private List<Item> getItemsCache(String parentFileId) {
        var key = account.id + "|" + parentFileId;
        var e = ITEMS_CACHE.get(key);
        if (e == null) return null;
        if (System.currentTimeMillis() - e.at > ITEMS_CACHE_TTL_MS) {
            ITEMS_CACHE.remove(key);
            return null;
        }
        return e.items;
    }

    private void putItemsCache(String parentFileId, List<Item> items) {
        ITEMS_CACHE.put(account.id + "|" + parentFileId, new CachedItems(items, System.currentTimeMillis()));
    }

    /** 目录结构变化（创建/删除/重新登录）后失效本账号条目缓存 */
    private void invalidateItemsCache() {
        var prefix = account.id + "|";
        synchronized (ITEMS_CACHE) {
            ITEMS_CACHE.keySet().removeIf(k -> k.startsWith(prefix));
        }
    }

    private List<Item> collectItems(String parentFileId) throws CloudException {
        // 缓存命中直接复用（恢复列表遍历 25 个备份目录 findEntry，每次全量 list 会累积成秒级延迟）
        var cached = getItemsCache(parentFileId);
        if (cached != null) return cached;
        synchronized (ITEMS_CACHE) {
            cached = getItemsCache(parentFileId);
            if (cached != null) return cached;
            var items = doCollectItems(parentFileId);
            putItemsCache(parentFileId, items);
            return items;
        }
    }

    private List<Item> doCollectItems(String parentFileId) throws CloudException {
        var items = new ArrayList<Item>();
        var cursor = "";
        var guard = 0;
        for (; guard < MAX_LIST_PAGES; guard++) {
            var json = callApi("/hcy/file/list", buildListBody(parentFileId, cursor));
            var data = json.optJSONObject("data");
            if (data == null) break;
            var arr = data.optJSONArray("items");
            if (arr != null) {
                for (var i = 0; i < arr.length(); i++) {
                    var obj = arr.optJSONObject(i);
                    if (obj != null) items.add(Item.fromJson(obj));
                }
            }
            cursor = data.optString("nextPageCursor", "");
            // 139 分页字段值为字符串 "null"/"undefined" 占位（与 downloadUrl 同类，实证 cursor=null 打印）：
            // 必须视为"无下一页"，否则分页循环永不终止——每次 resolvePath/listEntries 触发 100 次 list
            // 死循环（22 list/s 风暴 + 备份卡死 + 恢复列表空的共同根因）
            if (cursor.isEmpty() || "null".equalsIgnoreCase(cursor) || "undefined".equalsIgnoreCase(cursor)) {
                break;
            }
            // 分页诊断：正常 1 页即结束；超过 2 页或 cursor 异常持续非空说明分页字段解析/服务端异常
            if (guard >= 2) {
                LogHelp.w(TAG, "139 collectItems paging parent=" + truncate(parentFileId, 40)
                        + " page=" + guard + " cursor=" + truncate(cursor, 60)
                        + " items=" + items.size() + " stack=" + stackTop(6));
            }
        }
        // 翻满上限仍未取完 = 列表被截断。**必须显式告警**：截断后 findEntry 会按"文件不存在"返回，
        // 表现为恢复列表缺项/为空、备份判重失效，排查时极易被带偏（原实现静默返回半截列表）。
        if (guard >= MAX_LIST_PAGES && !cursor.isEmpty()
                && !"null".equalsIgnoreCase(cursor) && !"undefined".equalsIgnoreCase(cursor)) {
            LogHelp.w(TAG, "139 collectItems 达到分页上限 " + MAX_LIST_PAGES + " 页仍未取完，"
                    + "列表已截断（共 " + items.size() + " 项）parent=" + truncate(parentFileId, 40)
                    + "：该目录过大，后续按名查找可能误判为「文件不存在」");
        }
        return items;
    }

    /** 调用栈顶部摘要（诊断用，定位 list 请求发起者） */
    private static String stackTop(int depth) {
        try {
            var st = Thread.currentThread().getStackTrace();
            var sb = new StringBuilder();
            var count = 0;
            for (var i = 2; i < st.length && count < depth; i++) {
                var el = st[i];
                var cls = el.getClassName();
                if (cls.startsWith("com.suileyan.")) {
                    if (sb.length() > 0) sb.append(" <- ");
                    sb.append(cls.substring(cls.lastIndexOf('.') + 1)).append(".").append(el.getMethodName());
                    count++;
                }
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    /** 列出父目录下条目并转换为 RemoteEntry */
    private List<RemoteEntry> listParent(String parentFileId) throws CloudException {
        var items = collectItems(parentFileId);
        var entries = new ArrayList<RemoteEntry>(items.size());
        for (var it : items) {
            entries.add(new RemoteEntry(it.name, it.size, it.isDir, it.modifiedTime));
        }
        return entries;
    }

    /** 在父目录下查找子项 */
    private Item findChild(String parentFileId, String name) throws CloudException {
        for (var it : collectItems(parentFileId)) {
            if (it.name.equals(name)) return it;
        }
        return null;
    }

    /** 按路径解析目录 fileId；createMissing=true 时自动创建缺失目录 */
    private String resolvePath(String path, boolean createMissing) throws CloudException {
        var value = trimSlashes(path);
        if (value.isEmpty()) return "/";
        var parts = value.split("/");
        var parentId = "/";
        for (var i = 0; i < parts.length; i++) {
            var name = parts[i];
            if (name.isEmpty()) continue;
            // 已缓存该层级映射直接复用（分片上传/备份目录遍历会反复解析同一路径）
            var cached = getDirCache(parentId, name);
            if (cached != null) {
                parentId = cached;
                continue;
            }
            var child = findChild(parentId, name);
            if (child == null) {
                if (!createMissing) return null;
                var newId = createFolder(parentId, name);
                putDirCache(parentId, name, newId);
                parentId = newId;
                continue;
            }
            if (!child.isDir) {
                if (!createMissing) return null;
                throw new CloudException(CloudException.Kind.REMOTE, "139 path is not folder: " + name);
            }
            parentId = child.fileId;
            putDirCache(parentId, name, child.fileId);
        }
        return parentId;
    }

    /** 创建目录并返回新目录 fileId
     * 并发去重：两个上传线程同时 resolvePath 到缺失目录时都会调 createFolder → 139 出现同名重复目录
     * （实测拼接重复目录 20260811_120245_20260811_120316 等，恢复列表 25 个目录里一半是重复）。
     * per-account 锁 + 锁内 double-check 目录缓存，避免重复创建。 */
    private String createFolder(String parentFileId, String name) throws CloudException {
        synchronized (createLock(account.id)) {
            // 锁内 double-check：并发线程可能已创建成功并写入 dirCache
            var cached = getDirCache(parentFileId, name);
            if (cached != null) {
                return cached;
            }
            try {
                var body = new JSONObject();
                body.put("type", "folder");
                body.put("name", name);
                body.put("parentFileId", parentFileId);
                // 对齐 alist：建目录不带 localCreatedAt（该字段格式校验严格，缺省最稳）
                LogHelp.i(TAG, "139 create folder body: " + truncate(body.toString(), 300));
                var json = callApi("/hcy/file/create", body);
                var data = json.optJSONObject("data");
                if (data == null) {
                    throw new CloudException(CloudException.Kind.REMOTE, "139 create folder missing data");
                }
                var id = data.optString("fileId", data.optString("id", ""));
                if (id.isEmpty()) {
                    LogHelp.e(TAG, "139 create folder missing fileId parent=" + parentFileId + " name=" + name + " resp=" + truncate(json.toString(), 300));
                    throw new CloudException(CloudException.Kind.REMOTE, "139 create folder missing fileId");
                }
                LogHelp.i(TAG, "139 create folder ok name=" + name + " parent=" + parentFileId + " -> " + id);
                putDirCache(parentFileId, name, id);
                invalidateItemsCache();
                return id;
            } catch (CloudException e) {
                throw e;
            } catch (Exception e) {
                throw new CloudException(CloudException.Kind.REMOTE, e);
            }
        }
    }

    /** per-account 创建锁（防止并发 mkdirs 重复建目录） */
    private static Object createLock(String accountId) {
        return CREATE_LOCKS.computeIfAbsent(accountId, k -> new Object());
    }

    private static final java.util.Map<String, Object> CREATE_LOCKS = new java.util.concurrent.ConcurrentHashMap<>();

    /** 按父路径与文件名查找条目 */
    private Item findEntry(String parentPath, String targetName) throws CloudException {
        var parentId = resolvePath(parentPath, false);
        if (parentId == null) return null;
        for (var it : collectItems(parentId)) {
            if (it.name.equals(targetName)) return it;
        }
        return null;
    }

    // ========== 工具 ==========

    private static JSONObject buildListBody(String parentFileId, String pageCursor) {
        try {
            var body = new JSONObject();
            var thumbs = new JSONArray();
            thumbs.put("Small");
            thumbs.put("Large");
            body.put("imageThumbnailStyleList", thumbs);
            body.put("orderBy", "updated_at");
            body.put("orderDirection", "DESC");
            var pageInfo = new JSONObject();
            pageInfo.put("pageCursor", pageCursor == null ? "" : pageCursor);
            pageInfo.put("pageSize", 1000);
            body.put("pageInfo", pageInfo);
            body.put("parentFileId", parentFileId == null || parentFileId.isEmpty() ? "/" : parentFileId);
            return body;
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    /** 流式计算文件 SHA256 */
    private static String sha256Hex(File file) throws IOException {
        try (var in = new FileInputStream(file)) {
            var digest = MessageDigest.getInstance("SHA-256");
            var buffer = new byte[BUFFER_SIZE];
            var read = 0;
            while ((read = in.read(buffer)) != -1) {
                digest.update(buffer, 0, read);
            }
            var out = new StringBuilder();
            for (var b : digest.digest()) {
                out.append(String.format(Locale.ROOT, "%02x", b & 0xff));
            }
            return out.toString();
        } catch (Exception e) {
            throw new IOException("sha256 failed", e);
        }
    }

    private static String trimSlashes(String path) {
        var value = path == null ? "" : path.replace('\\', '/');
        while (value.startsWith("/")) value = value.substring(1);
        while (value.endsWith("/")) value = value.substring(0, value.length() - 1);
        return value;
    }

    private static String pathParent(String path) {
        var value = trimSlashes(path);
        var idx = value.lastIndexOf('/');
        return idx < 0 ? "/" : value.substring(0, idx);
    }

    private static String pathName(String path) {
        var value = trimSlashes(path);
        var idx = value.lastIndexOf('/');
        return idx < 0 ? value : value.substring(idx + 1);
    }

    private static String truncate(String text, int max) {
        if (text == null) return "";
        return text.length() <= max ? text : text.substring(0, max) + "...";
    }

    /** 完整 http(s) URL 校验：过滤 "null"/"undefined"/相对路径等占位值 */
    private static boolean isHttpUrl(String url) {
        if (url == null) return false;
        var u = url.trim().toLowerCase(Locale.ROOT);
        return u.startsWith("http://") || u.startsWith("https://");
    }

    /** 提取 URL 主机用于日志（uploadUrl/downloadUrl 可能带签名参数，只记录 host） */
    private static String hostOf(String url) {
        if (url == null) return "";
        try {
            var u = new java.net.URI(url);
            return u.getHost() != null ? u.getHost() : url;
        } catch (Exception e) {
            return url.length() > 80 ? url.substring(0, 80) + "..." : url;
        }
    }

    /** list 接口返回条目（兼容 fileId/name/type/downloadUrl 字段） */
    private static class Item {
        final String fileId;
        final String name;
        final long size;
        final boolean isDir;
        final long modifiedTime;
        final String downloadUrl;

        Item(String fileId, String name, long size, boolean isDir, long modifiedTime, String downloadUrl) {
            this.fileId = fileId;
            this.name = name;
            this.size = size;
            this.isDir = isDir;
            this.modifiedTime = modifiedTime;
            this.downloadUrl = downloadUrl;
        }

        static Item fromJson(JSONObject obj) {
            var fileId = obj.optString("fileId", obj.optString("id", ""));
            var name = obj.optString("fileName", obj.optString("name", ""));
            var isDir = "folder".equals(obj.optString("type"))
                    || "folder".equals(obj.optString("fileType"))
                    || "folder".equals(obj.optString("category"));
            var downloadUrl = obj.optString("downloadUrl", "");
            if (downloadUrl.isEmpty()) downloadUrl = obj.optString("cdnUrl", "");
            if (downloadUrl.isEmpty()) downloadUrl = obj.optString("url", "");
            var modified = 0L;
            var updated = obj.optString("updatedAt", "");
            if (!updated.isEmpty()) {
                try {
                    modified = java.time.Instant.parse(updated).toEpochMilli();
                } catch (Exception ignored) {
                }
            }
            if (modified == 0L) modified = System.currentTimeMillis();
            return new Item(fileId, name, obj.optLong("size", 0L), isDir, modified, downloadUrl);
        }
    }
}
