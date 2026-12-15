package com.suileyan.comm;

import com.suileyan.cloud.ProgressCallback;
import com.suileyan.cloud.RemoteEntry;
import com.suileyan.upload.PartPresence;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;

/**
 * WebDAV文件操作工具类
 * 基于OkHttp实现WebDAV协议（PROPFIND/MKCOL/PUT/GET）
 * OkHttp原生支持自定义HTTP方法，无Android兼容性问题
 */
public class WebdavFileHelp {

    private static final String TAG = "XpMiBackup";
    private static final int BUFFER_SIZE = 131072;
    private static final MediaType XML = MediaType.parse("application/xml; charset=utf-8");
    private static final String XML_BODY = "<?xml version=\"1.0\" encoding=\"utf-8\"?><D:propfind xmlns:D=\"DAV:\"><D:allprop/></D:propfind>";

    // PROPFIND成功响应的HTTP状态码（Multi-Status），用于准确判断连接是否真正可达
    private static final int HTTP_MULTISTATUS = 207;

    // PROPFIND 解析正则（预编译，避免每次列表都重新编译，NEW-L-15）
    private static final Pattern HREF_PATTERN =
            Pattern.compile("<\\w*:?href>([^<]+)</\\w*:?href>", Pattern.CASE_INSENSITIVE);
    private static final Pattern RESPONSE_PATTERN =
            Pattern.compile("<\\w*:?response[\\s\\S]*?</\\w*:?response>", Pattern.CASE_INSENSITIVE);
    private static final Pattern LENGTH_PATTERN =
            Pattern.compile("<\\w*:?getcontentlength>(\\d+)</\\w*:?getcontentlength>", Pattern.CASE_INSENSITIVE);
    private static final Pattern DIR_PATTERN =
            Pattern.compile("<\\w*:?collection\\s*/?>", Pattern.CASE_INSENSITIVE);

    // 单例OkHttpClient：内部含连接池/线程池，必须全局复用，否则每次new都会重新握手且造成资源泄漏
    private static volatile OkHttpClient sClient;

    // ========== 连接管理 ==========

    /** 显式开启 webdav_insecure_tls=true 时的信任所有证书客户端 */
    private static volatile OkHttpClient sInsecureClient;

    /**
     * 获取OkHttpClient
     * 默认走系统证书校验（防 MITM 窃取 Basic 凭据）；
     * 仅当配置显式开启 webdav_insecure_tls=true 时（内网自签名 NAS 场景）才信任所有证书，
     * 并单独缓存，两种模式互不串扰。
     */
    private static OkHttpClient getClient() {
        var insecure = "true".equalsIgnoreCase(ConfigHelp.getString("webdav_insecure_tls", "false"));
        if (!insecure) {
            var c = sClient;
            if (c != null) return c;
            synchronized (WebdavFileHelp.class) {
                if (sClient == null) {
                    sClient = new OkHttpClient.Builder()
                            .connectTimeout(10, TimeUnit.SECONDS)
                            .readTimeout(10, TimeUnit.MINUTES)
                            .writeTimeout(10, TimeUnit.MINUTES)
                            .retryOnConnectionFailure(true)
                            .protocols(java.util.List.of(okhttp3.Protocol.HTTP_1_1))
                            .build();
                }
                return sClient;
            }
        }
        var c = sInsecureClient;
        if (c != null) return c;
        synchronized (WebdavFileHelp.class) {
            if (sInsecureClient != null) return sInsecureClient;
            var trustAllCerts = new javax.net.ssl.TrustManager[]{
                new javax.net.ssl.X509TrustManager() {
                    public void checkClientTrusted(java.security.cert.X509Certificate[] c2, String a2) {}
                    public void checkServerTrusted(java.security.cert.X509Certificate[] c2, String a2) {}
                    public java.security.cert.X509Certificate[] getAcceptedIssuers() { return new java.security.cert.X509Certificate[0]; }
                }
            };
            var builder = new OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.MINUTES)
                .writeTimeout(10, TimeUnit.MINUTES)
                .retryOnConnectionFailure(true)
                .protocols(java.util.List.of(okhttp3.Protocol.HTTP_1_1));
            try {
                var sslContext = javax.net.ssl.SSLContext.getInstance("TLS");
                sslContext.init(null, trustAllCerts, new java.security.SecureRandom());
                builder.sslSocketFactory(sslContext.getSocketFactory(), (javax.net.ssl.X509TrustManager) trustAllCerts[0])
                    .hostnameVerifier((h, s) -> true);
            } catch (Exception e) {
                // 不静默：失败会退回默认证书校验，即 webdav_insecure_tls=true 实际不生效
                // （自签名证书的 NAS 会报 SSL 错误），必须能在日志里看出来
                LogHelp.w(TAG, "构建不安全 TLS 客户端失败，将退回默认证书校验："
                        + e.getClass().getSimpleName() + ": " + e.getMessage(), e);
            }
            sInsecureClient = builder.build();
            return sInsecureClient;
        }
    }

    /** 获取WebDAV基础URL */
    private static String baseUrl() {
        var url = ConfigHelp.getString("webdav_url", "");
        if (!url.endsWith("/")) url += "/";
        return url;
    }

    /** 构建带Basic Auth的Request.Builder */
    private static Request.Builder newRequest(String url) {
        var builder = new Request.Builder().url(url);
        var user = ConfigHelp.getString("webdav_user", "");
        var pass = ConfigHelp.getString("webdav_pass", "");
        if (!user.isEmpty()) {
            builder.header("Authorization", okhttp3.Credentials.basic(user, pass));
        }
        return builder;
    }

    /** 按URL路径段编码，避免中文备份文件名在WebDAV GET/PUT时被服务器拒绝。
     *  用 String 形式 encode（API 1）：Charset 重载需 API 33，Android 11/12 会 NoSuchMethodError。
     *  UTF-8 恒被支持，UnsupportedEncodingException 实际不会发生，包装为 RuntimeException */
    private static String urlEncodeSegment(String segment) {
        try {
            return URLEncoder.encode(segment, "UTF-8").replace("+", "%20");
        } catch (java.io.UnsupportedEncodingException e) {
            throw new IllegalStateException("UTF-8 encoder missing", e);
        }
    }

    private static String remoteUrl(String remotePath) {
        var base = baseUrl();
        if (remotePath == null || remotePath.isEmpty()) {
            return base;
        }
        var encoded = new StringBuilder();
        for (var part : remotePath.split("/")) {
            if (part.isEmpty()) {
                continue;
            }
            if (encoded.length() > 0) {
                encoded.append("/");
            }
            encoded.append(urlEncodeSegment(part));
        }
        return base + encoded;
    }

    /** 执行PROPFIND请求，返回[状态码, 响应XML] */
    private static String[] propfind(String url, int depth) throws Exception {
        var body = RequestBody.create(XML, XML_BODY);
        var request = newRequest(url).method("PROPFIND", body)
            .header("Depth", String.valueOf(depth)).build();
        try (var resp = getClient().newCall(request).execute()) {
            var xml = resp.body() != null ? resp.body().string() : "";
            return new String[]{ String.valueOf(resp.code()), xml };
        }
    }

    // ========== 公共方法 ==========

    /**
     * 测试WebDAV连接是否可达（必须返回207 Multi-Status才算真正成功）
     *
     * MED-05：非 207 时按状态码抛出带语义的 CloudException，而不是笼统 return false——
     * 上层 CredentialChecker 把 false 一律判为「凭证失效」，网络抖动/服务端 5xx
     * 会被误报成需要重新登录（与 RetryPolicy 的 NETWORK 可重试语义矛盾）。
     */
    public static boolean testConnection() throws Exception {
        var url = baseUrl();
        var res = propfind(url, 0);
        var code = Integer.parseInt(res[0]);
        var ok = code == HTTP_MULTISTATUS;
        LogHelp.i(TAG, "WebDAV test " + (ok ? "OK" : "FAILED") + " http=" + res[0] + " host=" + hostOf(url));
        if (ok) {
            return true;
        }
        if (code == 401 || code == 403) {
            throw new com.suileyan.cloud.CloudException(com.suileyan.cloud.CloudException.Kind.AUTH_EXPIRED,
                    "WebDAV 认证失败 HTTP " + code);
        }
        throw new com.suileyan.cloud.CloudException(com.suileyan.cloud.CloudException.Kind.REMOTE,
                "WebDAV 不可用 HTTP " + code);
    }

    /** 列出backup_path目录中的备份子目录名 */
    public static List<String> listDirs() throws Exception {
        var dirs = new ArrayList<String>();
        var backupPath = ConfigHelp.getString("backup_path", "");
        var entries = listDirectory(backupPath);
        for (var name : entries) {
            if (!name.isEmpty()) dirs.add(name);
        }
        LogHelp.i(TAG, "WebDAV listDirs OK path=" + backupPath + " count=" + dirs.size());
        return dirs;
    }

    /** 列出指定路径下的子项名称 */
    private static List<String> listDirectory(String path) throws Exception {
        var names = new ArrayList<String>();
        var url = remoteUrl(path);
        if (!url.endsWith("/")) url += "/";
        // propfind返回[状态码, xml]，取响应体
        var xml = propfind(url, 1)[1];
        // 兼容不同服务器的命名空间前缀（D:/d:/oc:/lp1:/无前缀），大小写不敏感
        // PROPFIND首个href是当前目录本身，跳过它
        var matcher = HREF_PATTERN.matcher(xml);
        var first = true;
        while (matcher.find()) {
            var href = matcher.group(1);
            var clean = href.replaceAll("/$", "");
            var lastSlash = clean.lastIndexOf('/');
            var name = lastSlash >= 0 ? clean.substring(lastSlash + 1) : clean;
            // 第一个 href 是目录自身，无条件跳过（即使为空名也不影响后续推进，NEW-L-16）
            if (first) {
                first = false;
                continue;
            }
            if (name.isEmpty()) continue;
            var safe = safeEntryName(decodeName(name));
            if (!safe.isEmpty()) names.add(safe);
        }
        return names;
    }

    /** 列出指定WebDAV目录下的文件条目，路径相对于WebDAV根URL */
    public static List<RemoteEntry> listEntries(String path) throws Exception {
        var entries = new ArrayList<RemoteEntry>();
        var url = remoteUrl(path);
        if (!url.endsWith("/")) url += "/";
        var xml = propfind(url, 1)[1];
        var matcher = RESPONSE_PATTERN.matcher(xml);
        var first = true;
        while (matcher.find()) {
            var block = matcher.group();
            var hrefMatcher = HREF_PATTERN.matcher(block);
            if (!hrefMatcher.find()) continue;
            var href = hrefMatcher.group(1).replaceAll("/$", "");
            var lastSlash = href.lastIndexOf('/');
            var name = lastSlash >= 0 ? href.substring(lastSlash + 1) : href;
            // 第一个 response 是目录自身，无条件跳过（即使 name 为空也不影响后续推进，VRF-M-01）
            if (first) {
                first = false;
                continue;
            }
            if (name.isEmpty()) continue;
            var lengthMatcher = LENGTH_PATTERN.matcher(block);
            var isDir = DIR_PATTERN.matcher(block).find();
            var size = (!isDir && lengthMatcher.find()) ? Long.parseLong(lengthMatcher.group(1)) : 0L;
            // 服务端 href 是 URL 编码的，解码后返回避免二次编码（NEW-M-08）；
            // 解码后仍须净化——被攻陷的服务端可用 %2F/.. 构造路径穿越（HIGH-09）
            var safe = safeEntryName(decodeName(name));
            if (safe.isEmpty()) continue;
            entries.add(new RemoteEntry(safe, size, isDir, System.currentTimeMillis()));
        }
        LogHelp.i(TAG, "WebDAV listEntries OK dir=" + path + " count=" + entries.size());
        return entries;
    }

    /** 远端条目名净化（HIGH-09）：href 末段可能含 .. / 路径分隔符 / NUL，
     *  一旦被 deleteDir 回退逻辑拼进远端路径即构成服务端路径穿越。非法名直接丢弃。 */
    private static String safeEntryName(String name) {
        if (name == null) return "";
        var n = name.trim();
        if (n.isEmpty() || ".".equals(n) || "..".equals(n)) return "";
        if (n.indexOf('/') >= 0 || n.indexOf('\\') >= 0 || n.indexOf('\u0000') >= 0) return "";
        return n;
    }

    /** URL 解码 WebDAV 返回的名称（NEW-M-08）；解码失败时原样返回 */
    private static String decodeName(String name) {
        try {
            return java.net.URLDecoder.decode(name, "UTF-8");
        } catch (Exception e) {
            return name;
        }
    }

    /** 创建远程目录（MKCOL） */
    public static void mkdir(String path) throws Exception {
        var url = remoteUrl(path);
        if (!url.endsWith("/")) url += "/";
        var request = newRequest(url).method("MKCOL", null).build();
        try (var resp = getClient().newCall(request).execute()) {
            // 必须消费响应体，否则 OkHttp 关闭连接时可能抛 EIO，且影响连接复用
            if (resp.body() != null) resp.body().close();
        }
    }

    /** 递归创建目录链 */
    public static void mkdirs(String remoteDir) throws Exception {
        var parts = remoteDir.split("/");
        var current = "";
        for (var part : parts) {
            if (part.isEmpty()) continue;
            current = current.isEmpty() ? part : current + "/" + part;
            try { mkdir(current); } catch (Exception ignored) {}
        }
    }

    /** 删除远端目录及其所有内容
     * 按RFC 4918，WebDAV的DELETE天然递归删除非空集合，无需客户端先列再删
     * 少数不支持递归删除的服务器再走回退方案
     */
    public static void deleteDir(String remoteDir) throws Exception {
        LogHelp.i(TAG, "WebDAV delete dir start: " + remoteDir);
        var url = remoteUrl(remoteDir);
        if (!url.endsWith("/")) url += "/";
        var request = newRequest(url).method("DELETE", null).build();
        var code = 0;
        try (var resp = getClient().newCall(request).execute()) {
            code = resp.code();
            if (resp.body() != null) resp.body().close();
        }
        // 2xx/3xx视为成功；若服务器不支持递归删除（409/501等），回退到逐项删除
        if (code < 200 || code >= 400) {
            try {
                var entries = listDirectory(remoteDir);
                for (var name : entries) {
                    if (name.isEmpty()) continue;
                    try { deleteDir(remoteDir + "/" + name); } catch (Exception ignored) {}
                }
            } catch (Exception ignored) {}
            var retry = newRequest(url).method("DELETE", null).build();
            try (var resp = getClient().newCall(retry).execute()) {
                if (resp.body() != null) resp.body().close();
            }
        }
    }

    /** 删除远端单个文件（WebDAV DELETE） */
    public static void deleteFile(String remotePath) throws Exception {
        var url = remoteUrl(remotePath);
        var request = newRequest(url).method("DELETE", null).build();
        try (var resp = getClient().newCall(request).execute()) {
            if (resp.body() != null) resp.body().close();
            LogHelp.i(TAG, "WebDAV delete file " + (resp.code() >= 200 && resp.code() < 300 ? "done" : "failed http=" + resp.code())
                    + ": " + remotePath);
        }
    }

    // ========== 上传 ==========

    /** 上传本地文件到WebDAV（无进度回调） */
    public static String upload(String localPath, String remoteDir) throws Exception {
        var localFile = new File(localPath);
        if (!localFile.exists()) throw new FileNotFoundException("file not found: " + localPath);
        mkdirs(remoteDir);
        var remotePath = (remoteDir != null && !remoteDir.isEmpty() ? remoteDir + "/" : "") + localFile.getName();
        LogHelp.i(TAG, "WebDAV upload start: " + remotePath + " size=" + localFile.length());
        var requestBody = RequestBody.create(MediaType.parse("application/octet-stream"), localFile);
        var request = newRequest(remoteUrl(remotePath)).put(requestBody).build();
        try (var resp = getClient().newCall(request).execute()) {
            var code = resp.code();
            // 必须消费响应体，否则 OkHttp 关闭连接时可能抛 EIO 且无法复用连接（NEW-L-03）
            if (resp.body() != null) resp.body().close();
            if (code >= 200 && code < 300) {
                LogHelp.i(TAG, "WebDAV upload done: " + remotePath + " size=" + localFile.length());
                return "OK: " + remotePath + " (" + localFile.length() + " bytes)";
            }
            LogHelp.w(TAG, "WebDAV upload failed http=" + code + " path=" + remotePath);
            return "ERROR: HTTP " + code;
        }
    }

    private static final String PART_DIGEST = "X-Miback-SHA256";
    private static final PartPresence PRESENCE = new PartPresence();
    private static final Pattern PART_SUFFIX = Pattern.compile("[.]part([0-9]{5})$");

    private static boolean needsDigest(String path, File part) throws java.io.IOException {
        var matcher = PART_SUFFIX.matcher(path);
        if (!matcher.find()) return true;
        var index = Integer.parseInt(matcher.group(1));
        var offset = index % PartPresence.WIDTH;
        var window = "v1:" + (index - offset);
        var url = remoteUrl(path.substring(0, matcher.start()));
        // 每次切片都用独立临时目录，重试时重新探测之前传好的分片。
        var key = part.getParent() + "|" + url + "|" + window;
        return PRESENCE.needsDigest(key, offset, () -> {
            var request = newRequest(url).method("OPTIONS", null).header("X-Miback-Window", window).build();
            var call = getClient().newCall(request);
            call.timeout().timeout(10, TimeUnit.SECONDS);
            try (var response = call.execute()) {
                if (response.code() != 200 || !window.equals(response.header("X-Miback-Window"))) return null;
                return response.header("X-Miback-Presence");
            }
        });
    }

    /** 旧版电脑端的普通 HEAD 只返回长度。缺少摘要时保持原来的 PUT 流程。 */
    private static boolean samePart(String path, long size, String digest) {
        var length = Long.toString(size);
        var request = newRequest(remoteUrl(path)).head()
                .header("X-Miback-Part-Length", length)
                .header("Cache-Control", "no-cache").build();
        try (var response = getClient().newCall(request).execute()) {
            return response.code() == 200 && length.equals(response.header("Content-Length"))
                    && digest.equalsIgnoreCase(response.header(PART_DIGEST));
        } catch (java.io.IOException e) {
            LogHelp.w(TAG, "分片检查失败，将正常上传: " + path + " " + e.getMessage());
            return false;
        }
    }

    /** 上传文件并回调进度（备份用）。
     *  非 2xx 必须抛异常：本方法返回 void，调用链（Provider.uploadWithProgress →
     *  CloudFileHelp.uploadWithProgress）以「是否抛异常」判定成败——
     *  早期实现只 cb.onFinish(taskId, -1, ...) 而不抛，导致磁盘满/403/507 时
     *  整次备份被误判为成功（CRIT-02）。 */
    public static void uploadToWebdav(String localPath, ProgressCallback cb, String remoteDir, String taskId) throws Exception {
        var localFile = new File(localPath);
        if (!localFile.exists()) throw new FileNotFoundException("file not found: " + localPath);

        var fileSize = localFile.length();

        var remotePath = (remoteDir != null && !remoteDir.isEmpty() ? remoteDir + "/" : "") + localFile.getName();
        var paired = ConfigHelp.getString("pc_paired_addr", "");
        var pc = !paired.isEmpty() && baseUrl().equalsIgnoreCase("http://" + paired + "/dav/");
        var digest = pc ? com.suileyan.upload.PartHashes.get(localFile) : null;
        if (digest != null && needsDigest(remotePath, localFile) && samePart(remotePath, fileSize, digest)) {
            LogHelp.i(TAG, "电脑分片 SHA-256 一致，跳过上传: " + remotePath);
            if (cb != null) {
                cb.onProgress(taskId, fileSize, fileSize);
                cb.onFinish(taskId, 0, "success");
            }
            return;
        }
        // 配对电脑在 PUT 时自动创建父目录，避免每片都请求多次 MKCOL。
        if (!pc) mkdirs(remoteDir);
        LogHelp.i(TAG, "WebDAV backup upload start: " + remotePath + " size=" + fileSize);

        // 第一次尝试：网络层异常（断网 / Wi-Fi 抖动 / 切到蜂窝后连不上内网）折算成 -1，留一次补救机会
        var code = -1;
        String netHint = null;
        try {
            code = putOnce(localPath, fileSize, cb, taskId, remotePath, digest);
        } catch (Exception e) {
            netHint = networkHint(e);
            LogHelp.w(TAG, "WebDAV upload 异常: " + e.getMessage()
                    + (netHint == null ? "" : " | " + netHint) + " path=" + remotePath);
        }

        if (code < 0) {
            // 纯网络失败：不删远端（够不着），直接再试一次
            LogHelp.w(TAG, "WebDAV upload 网络失败，重试一次: " + remotePath);
            try {
                code = putOnce(localPath, fileSize, cb, taskId, remotePath, digest);
            } catch (Exception e) {
                var again = networkHint(e);
                if (again != null) netHint = again;
                throw new java.io.IOException("WebDAV upload failed: " + e.getMessage()
                        + (netHint == null ? "" : "（" + netHint + "）"), e);
            }
        } else if (code != 507 && (code >= 500 || code == 409 || code == 405)) {
            // 配对电脑通过 rename 原子覆盖，删除旧文件会丢失上次成功的数据。
            LogHelp.w(TAG, "WebDAV PUT HTTP " + code + " retry pc=" + pc + " path=" + remotePath);
            if (!pc) {
                // 部分 NAS 需要删除同名残片才能重新 PUT。
                try {
                    deleteFile(remotePath);
                } catch (Exception ignored) {
                }
            }
            code = putOnce(localPath, fileSize, cb, taskId, remotePath, digest);
        }

        if (code < 200 || code >= 300) {
            if (cb != null) cb.onFinish(taskId, -1, "HTTP " + code);
            // 507 = 存储不足、403 = 无权限、401 = 凭据失效……一律上抛，禁止当成功
            throw new java.io.IOException("WebDAV upload failed: HTTP " + code + " path=" + remotePath);
        }
        if (cb != null) cb.onFinish(taskId, 0, "success");
    }

    /**
     * 从 OkHttp 的连接失败信息里判断「手机和目标不在同一网段」。
     *
     * <p>典型报文：{@code failed to connect to /192.168.31.12 (port 8321) from /10.90.66.195 (port 46886) after 10000ms}
     * ——目标在 192.168.31.x、手机却在 10.90.66.x（移动数据常见的 CGNAT 段），
     * 说明 Wi-Fi 断了或"Wi-Fi 已连接但无法上网"时系统把流量切到了蜂窝。
     * 把这句话直接写进异常，用户不用翻日志也知道该检查什么。
     */
    private static String networkHint(Exception e) {
        var msg = e.getMessage() == null ? "" : e.getMessage();
        var m = java.util.regex.Pattern
                .compile("failed to connect to /([0-9.]+).*?from /([0-9.]+)")
                .matcher(msg);
        if (!m.find()) {
            return null;
        }
        var dst = m.group(1);
        var src = m.group(2);
        if (!isPrivateIpv4(src) || !isPrivateIpv4(dst)) {
            return null;
        }
        if (subnet24(src).equals(subnet24(dst))) {
            return null;
        }
        return "手机当前地址 " + src + " 与目标 " + dst + " 不在同一网段，"
                + "请确认手机连的是目标所在的 Wi-Fi（当前可能已切到移动数据）";
    }

    private static boolean isPrivateIpv4(String ip) {
        return ip.startsWith("10.") || ip.startsWith("192.168.")
                || ip.matches("172\\.(1[6-9]|2[0-9]|3[01])\\..*");
    }

    private static String subnet24(String ip) {
        var parts = ip.split("\\.");
        return parts.length == 4 ? parts[0] + "." + parts[1] + "." + parts[2] : ip;
    }

    /** 单次 PUT（自带输入流），返回 HTTP 码；调用方负责重试策略 */
    private static int putOnce(String localPath, long fileSize, ProgressCallback cb,
                               String taskId, String remotePath, String digest) throws java.io.IOException {
        // try-with-resources 保证异常时 fis 被关闭，避免文件句柄泄漏
        try (var fis = new FileInputStream(localPath)) {
            var progressBody = new ProgressRequestBody(fis, fileSize, cb, taskId);
            var request = newRequest(remoteUrl(remotePath)).put(progressBody);
            if (digest != null) request.header(PART_DIGEST, digest);
            try (var resp = getClient().newCall(request.build()).execute()) {
                var code = resp.code();
                // 必须消费 response body，否则 OkHttp 关闭连接时会抛出 EIO 异常
                if (resp.body() != null) resp.body().string();
                LogHelp.i(TAG, "WebDAV backup upload " + (code >= 200 && code < 300 ? "done" : "failed http=" + code)
                        + ": " + remotePath + " size=" + fileSize);
                return code;
            }
        }
    }

    /** 带进度回调的RequestBody */
    private static class ProgressRequestBody extends RequestBody {
        private final java.io.InputStream inputStream;
        private final long totalSize;
        private final ProgressCallback cb;
        private final String taskId;

        ProgressRequestBody(java.io.InputStream is, long totalSize, ProgressCallback cb, String taskId) {
            this.inputStream = is;
            this.totalSize = totalSize;
            this.cb = cb;
            this.taskId = taskId;
        }

        @Override
        public MediaType contentType() { return MediaType.parse("application/octet-stream"); }

        @Override
        public long contentLength() { return totalSize; }

        @Override
        public void writeTo(okio.BufferedSink sink) throws java.io.IOException {
            // try-with-resources保证okio.Source关闭（它关闭会连带关闭底层inputStream）
            try (var source = okio.Okio.source(inputStream)) {
                var buffer = new okio.Buffer();
                var totalWritten = 0L;
                var lastReportTime = 0L;
                var read = 0L;
                while ((read = source.read(buffer, BUFFER_SIZE)) != -1) {
                    sink.write(buffer, read);
                    totalWritten += read;
                    var now = System.currentTimeMillis();
                    if (cb != null && (now - lastReportTime >= 200 || totalWritten == totalSize)) {
                        lastReportTime = now;
                        cb.onProgress(taskId, totalWritten, totalSize);
                    }
                }
            }
        }
    }

    // ========== 下载 ==========

    /** 下载单个文件从WebDAV到本地 */
    public static String downloadFile(String remotePath, String localPath) throws Exception {
        LogHelp.i(TAG, "WebDAV download start: " + remotePath + " -> " + localPath);
        var request = newRequest(remoteUrl(remotePath)).get().build();
        try (var resp = getClient().newCall(request).execute()) {
            var code = resp.code();
            if (code != 200) {
                LogHelp.w(TAG, "WebDAV download failed http=" + code + " path=" + remotePath);
                return "ERROR: HTTP " + code;
            }
            var localFile = new File(localPath);
            var parent = localFile.getParentFile();
            if (parent != null) parent.mkdirs();
            var body = resp.body();
            if (body == null) return "ERROR: empty response body";
            // try-with-resources保证输入输出流都被关闭
            try (var is = body.byteStream(); var fos = new FileOutputStream(localFile)) {
                var total = streamCopy(is, fos);
                LogHelp.i(TAG, "WebDAV download done: " + remotePath + " bytes=" + total);
                return "OK: " + remotePath + " -> " + localPath + " (" + total + " bytes)";
            }
        }
    }

    // ========== 工具方法 ==========

    /** 日志只打印主机名（webdav_url 不含凭据，但仍避免长 URL/query 噪音） */
    private static String hostOf(String url) {
        try {
            var u = java.net.URI.create(url);
            return u.getHost() != null ? u.getHost() : url;
        } catch (Exception e) {
            return url.length() > 80 ? url.substring(0, 80) + "..." : url;
        }
    }

    /** 流拷贝（不负责关闭流，由调用方用try-with-resources管理） */
    private static long streamCopy(java.io.InputStream in, java.io.OutputStream out) throws Exception {
        var buffer = new byte[BUFFER_SIZE];
        var total = 0L;
        var len = 0;
        while ((len = in.read(buffer)) != -1) {
            out.write(buffer, 0, len);
            total += len;
        }
        return total;
    }
}
