package com.suileyan.cloud;

import java.util.List;

/**
 * 云端存储统一接口
 * 约定：只处理整文件上传/下载；切片/manifest 由 CloudFileHelp 层统一处理
 */
public interface CloudProvider {

    /**
     * 该通道允许的**单分片上限**（字节）；0 = 不限制（跟全局配置走）。
     *
     * <p>目的：分片大小由用户在「备份配置」里填（最大 1024MB），但不同通道的可承受值差别很大——
     * 139 云盘实测 512MB/1024MB 分片在混合并发下会长时间传不完、最终被服务端断开，
     * 而 64MB 分片稳定。由 Provider 自己声明上限，CloudFileHelp 取
     * {@code min(用户配置, 上限)}，用户不必知道每个盘的具体脾气。
     */
    default long maxChunkSizeBytes() {
        return 0L;
    }

    /** 账号唯一标识 */
    String id();

    /** 类型：smb|webdav|script|baidu|aliyun|quark|yun139|tianyi|onedrive */
    String type();

    /** 展示名称 */
    String displayName();

    boolean testConnection() throws CloudException;

    List<String> listDirs() throws CloudException;

    List<RemoteEntry> listEntries(String remoteDir) throws CloudException;

    /** 递归创建远端目录 */
    void mkdirs(String remoteDir) throws CloudException;

    /** 上传单个普通文件（无进度） */
    String upload(String localPath, String remoteDir) throws CloudException;

    /** 上传单个普通文件并回调进度 */
    void uploadWithProgress(String localPath, ProgressCallback cb, String remoteDir, String taskId) throws CloudException;

    /** 下载单个远端文件到本地路径 */
    String downloadFile(String remotePath, String localPath) throws CloudException;

    /** 删除远端目录及其所有内容 */
    void deleteDir(String remoteDir) throws CloudException;

    /** 删除远端单个文件 */
    void deleteFile(String remotePath) throws CloudException;

    /** 登录；阶段一返回 NOT_SUPPORTED */
    default LoginState login(LoginContext ctx) {
        return LoginState.NOT_SUPPORTED;
    }

    /** 静默刷新登录态；不支持返回 false */
    default boolean refresh() {
        return false;
    }

    /** 当前是否已登录（凭据是否可用） */
    default boolean isLoggedIn() {
        return true;
    }

    /**
     * 查询账号容量（已用 / 总量），供「云盘账号」页在「凭证有效」后显示。
     *
     * <p>返回 null = 该通道还没有可靠的配额接口（不显示，而不是显示假数据）。
     * 实现方必须自己控制超时，调用方是在后台线程里并发拉取的。
     */
    default CloudQuota quota() {
        return null;
    }
}
