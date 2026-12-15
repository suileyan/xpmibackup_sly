package com.suileyan.xpmibackup.hook;

import android.content.ComponentName;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.ResolveInfo;
import android.content.pm.ServiceInfo;
import android.os.Bundle;
import android.os.IBinder;
import android.os.IInterface;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.Parcelable;
import android.os.ResultReceiver;
import com.suileyan.cloud.RemoteEntry;
import com.suileyan.comm.BackupWatch;
import com.suileyan.comm.CloudFileHelp;
import com.suileyan.comm.ConfigHelp;
import com.suileyan.comm.LocalBackupFileHelp;
import com.suileyan.comm.LogHelp;
import com.suileyan.comm.ProgressCallbackHelp;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;
import java.io.File;
import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 将小米DFS AIDL调用重定向到当前云端备份协议
 * Hook停留在公开DFS服务边界，备份和恢复仍走小米自己的SDK包装层，避免直接Hook备份应用里的混淆业务函数
 */
public class AIDLHook {
    private static final String DESCRIPTOR = "com.xiaomi.dist.file.client.common.IDistFileClientKit";
    private static final String DFS_PACKAGE = "com.milink.service";
    private static final String DFS_SERVICE = "com.xiaomi.dist.file.client.core.DistFileClientService";
    private static final String KEY_CODE = "code";
    private static final String KEY_DATA = "data";
    private static final String KEY_MESSAGE = "message";
    private static final String TAG = "XpMiBackup";
    private static final String DFS_ROOT_PATH = "";
    private static volatile IBinder mockBinder;
    private static volatile ExecutorService uploadExecutor;

    /** BinderProxy.transact 的 interfaceDescriptor 缓存：避免对同一 Binder 重复跨进程查询（CRIT-07）
     * 使用弱引用 key：BinderProxy 被回收后条目自动清除，防止内存泄漏（NEW-M-02） */
    private static final Map<IBinder, String> BINDER_DESCRIPTOR_CACHE =
            Collections.synchronizedMap(new java.util.WeakHashMap<IBinder, String>());

    /** 守护线程工厂：后台线程不阻止进程退出 */
    private static final ThreadFactory DAEMON_THREAD_FACTORY = new ThreadFactory() {
        private final AtomicInteger seq = new AtomicInteger(1);

        @Override
        public Thread newThread(Runnable r) {
            var t = new Thread(r, "XpMiBackup-worker-" + seq.getAndIncrement());
            t.setDaemon(true);
            return t;
        }
    };

    /**
     * 获取上传线程池，允许通过配置控制并发上传数量。
     * 双重检查锁定：避免 check-then-act 竞态导致线程池泄漏（CRIT-05）。
     * 线程数取「备份项并发」（{@code item_threads}，默认 3），即同时上传的备份项个数；
     * 设为 1 时宿主按「一项 100% 完成才下一项」推进（原「逐项备份」开关的功能）。
     *
     * 注意：LSPosed 注入后，备份运行中用户也可能改配置。若池已存在且目标线程数
     * 与现池不符（例如把 3 改成 1），重建池——旧池里已提交的任务自然跑完，新任务进新池。
     */
    private static ExecutorService getUploadExecutor() {
        var target = targetUploadThreads();
        var e = uploadExecutor;
        if (e != null && !e.isShutdown()) {
            // 配置被实时修改：目标线程数变化则重建（FixedThreadPool 池大小不变，只能重建）
            if (target == eTargetThreads.get()) {
                return e;
            }
            synchronized (AIDLHook.class) {
                var existing = uploadExecutor;
                var t = targetUploadThreads();
                if (existing != null && !existing.isShutdown() && t == eTargetThreads.get()) {
                    return existing;
                }
                var fresh = Executors.newFixedThreadPool(t, DAEMON_THREAD_FACTORY);
                eTargetThreads.set(t);
                // 旧池里的任务跑完自然结束，不强行中断；替换静态引用
                uploadExecutor = fresh;
                return fresh;
            }
        }
        synchronized (AIDLHook.class) {
            e = uploadExecutor;
            if (e == null || e.isShutdown()) {
                var t = targetUploadThreads();
                e = Executors.newFixedThreadPool(t, DAEMON_THREAD_FACTORY);
                eTargetThreads.set(t);
                uploadExecutor = e;
            }
            return e;
        }
    }

    /** 目标上传线程数：读「备份项并发」（item_threads，默认 3）；兼容旧键 serial_upload/upload_threads */
    private static int targetUploadThreads() {
        return com.suileyan.comm.ConfigHelp.itemThreads();
    }

    /** 当前池对应的目标线程数（重建时比较用；池本身不暴露大小） */
    private static final java.util.concurrent.atomic.AtomicInteger eTargetThreads = new java.util.concurrent.atomic.AtomicInteger(-1);

    /**
     * 在共享守护线程池执行普通DFS模拟回调，避免阻塞AIDL调用线程（NEW-H-01）
     */
    private static void runAsync(String name, Runnable runnable) {
        com.suileyan.comm.Async.run(name, runnable);
    }

    /**
     * 安装DFS服务发现、绑定和低层Binder Hook
     */
    public void hook(XC_LoadPackage.LoadPackageParam lpparam) {
        hookQueryIntentServices();
        hookBindService(lpparam);
        hookBinderProxyTransact();
    }

    /**
     * 伪造DFS服务查询结果，让SDK认为设备上存在米联DFS服务
     */
    private void hookQueryIntentServices() {
        try {
            XposedHelpers.findAndHookMethod(Class.forName("android.app.ApplicationPackageManager"), "queryIntentServices", new Object[]{Intent.class, Integer.TYPE, new XC_MethodHook() {
                /**
                 * 在DFS服务查询前直接返回伪造的服务信息
                 */
                protected void beforeHookedMethod(XC_MethodHook.MethodHookParam param) throws Throwable {
                    var intent = (Intent) param.args[0];
                    if (intent != null && "com.xiaomi.dist.file.client.action.MANAGER".equals(intent.getAction())) {
                        var ri = new ResolveInfo();
                        ri.serviceInfo = new ServiceInfo();
                        ri.serviceInfo.packageName = AIDLHook.DFS_PACKAGE;
                        ri.serviceInfo.name = AIDLHook.DFS_SERVICE;
                        var list = new ArrayList<>();
                        list.add(ri);
                        param.setResult(list);
                    }
                }
            }});
        } catch (Throwable e) {
            logError("AIDLHook: hook queryIntentServices failed", e);
        }
    }

    /**
     * 将真实DFS服务绑定替换为进程内模拟Binder
     */
    private void hookBindService(XC_LoadPackage.LoadPackageParam lpparam) {
        try {
            XposedHelpers.findAndHookMethod(ContextWrapper.class, "bindService", new Object[]{Intent.class, Integer.TYPE, Executor.class, ServiceConnection.class, new BindServiceHook(lpparam)});
        } catch (Throwable e) {
            logError("AIDLHook: hook bindService failed", e);
        }
    }

    /**
     * 处理ContextWrapper.bindService，把DFS服务连接回调切到模拟Binder
     */
    private class BindServiceHook extends XC_MethodHook {
        final XC_LoadPackage.LoadPackageParam val$lpparam;

        /**
         * 保存当前备份应用的类加载器参数
         */
        BindServiceHook(XC_LoadPackage.LoadPackageParam loadPackageParam) {
            this.val$lpparam = loadPackageParam;
        }

        /**
         * 拦截DFS服务绑定，并异步触发onServiceConnected
         */
        protected void beforeHookedMethod(XC_MethodHook.MethodHookParam param) throws Throwable {
            var intent = (Intent) param.args[0];
            var comp = intent.getComponent();
            if (comp != null && AIDLHook.DFS_PACKAGE.equals(comp.getPackageName()) && AIDLHook.DFS_SERVICE.equals(comp.getClassName())) {
                var connection = (ServiceConnection) param.args[3];
                var executor = (Executor) param.args[2];
                AIDLHook.mockBinder = AIDLHook.this.createMockBinder(this.val$lpparam);
                executor.execute(new Runnable() {
                    /**
                     * 在调用方指定线程里派发服务已连接回调
                     */
                    @Override
                    public final void run() {
                        AIDLHook.BindServiceHook.notifyServiceConnected(connection);
                    }
                });
                param.setResult(true);
            }
        }

        /**
         * 调用原ServiceConnection回调，让SDK继续走正常AIDL初始化
         */
        static void notifyServiceConnected(ServiceConnection connection) {
            try {
                connection.onServiceConnected(new ComponentName(AIDLHook.DFS_PACKAGE, AIDLHook.DFS_SERVICE), AIDLHook.mockBinder);
            } catch (Exception e) {
                AIDLHook.logError("AIDLHook: onServiceConnected failed", e);
            }
        }
    }

    /**
     * DFS AIDL one-way 事务码（NEW：原为裸魔数 1/6/7/9/16/22）。
     * 这些是 com.xiaomi.dist.file.client.common.IDistFileClientKit 的一向事务编号，
     * 只做「已知安全事务直接短路」的用途；名字按语义标注，具体方法名随小米版本混淆，
     * 因此以 code 为准、注释说明含义。
     */
    private static final int TRANSACT_START = 1;
    private static final int TRANSACT_CANCEL = 6;
    private static final int TRANSACT_REGISTER_LISTENER = 7;
    private static final int TRANSACT_UNREGISTER_LISTENER = 9;
    private static final int TRANSACT_SET_CALLBACK = 16;
    private static final int TRANSACT_HEARTBEAT = 22;

    /**
     * 兜底短路部分SDK直接发出的one-way Binder调用，避免真实DFS服务缺失导致异常
     */
    private void hookBinderProxyTransact() {
        try {
            XposedHelpers.findAndHookMethod(Class.forName("android.os.BinderProxy"), "transact", new Object[]{Integer.TYPE, Parcel.class, Parcel.class, Integer.TYPE, new XC_MethodHook() {
                /**
                 * 只处理one-way DFS事务，同步事务交回系统Binder正常处理
                 */
                protected void beforeHookedMethod(XC_MethodHook.MethodHookParam param) throws Throwable {
                    var code = ((Integer) param.args[0]).intValue();
                    var flags = ((Integer) param.args[3]).intValue();
                    if (flags != 1) {
                        return;
                    }
                    var binder = (IBinder) param.thisObject;
                    try {
                        // 缓存已检查过的 Binder 的 interfaceDescriptor，避免每个 one-way 事务
                        // 都额外做一次同步跨进程 Binder 往返（CRIT-07）
                        var descriptor = BINDER_DESCRIPTOR_CACHE.get(binder);
                        if (descriptor == null) {
                            descriptor = binder.getInterfaceDescriptor();
                            BINDER_DESCRIPTOR_CACHE.put(binder, descriptor == null ? "" : descriptor);
                        }
                        if (AIDLHook.DESCRIPTOR.equals(descriptor)) {
                            switch (code) {
                                case TRANSACT_START:
                                case TRANSACT_CANCEL:
                                case TRANSACT_REGISTER_LISTENER:
                                case TRANSACT_UNREGISTER_LISTENER:
                                case TRANSACT_SET_CALLBACK:
                                case TRANSACT_HEARTBEAT:
                                    param.setResult(true);
                                    break;
                                default:
                                    // Android 9~17 版本兼容（HIGH-25）：未知 transact code 不短路（交回系统），
                                    // 节流记录一次，供真机版本矩阵发现 DFS AIDL 接口漂移
                                    logUnknownDfsCode(binder, code);
                                    break;
                            }
                        }
                    } catch (Exception e) {
                        AIDLHook.logError("AIDLHook: BinderProxy.transact inspect failed", e);
                    }
                }
            }});
        } catch (Throwable e) {
            logError("AIDLHook: hook BinderProxy.transact failed", e);
        }
    }

    /**
     * 记录未知 DFS transact code（HIGH-25 版本兼容诊断）。
     * 同一 code 进程生命周期内只记一次，避免 one-way 高频事务刷爆日志。
     * 新版本小米备份 DFS AIDL 若新增接口方法，此处出现未知 code 即为漂移信号。
     */
    private static final java.util.Set<Integer> REPORTED_UNKNOWN_DFS_CODES =
            java.util.Collections.synchronizedSet(new java.util.HashSet<Integer>());

    private static void logUnknownDfsCode(IBinder binder, int code) {
        if (REPORTED_UNKNOWN_DFS_CODES.add(code)) {
            LogHelp.w(TAG, "DFS unknown transact code=" + code
                    + " binder=" + binder.getClass().getName()
                    + "（未短路，交回系统处理；如为 DFS 新接口请收集上报）");
        }
    }

    /**
     * 创建本地Binder，并用动态代理实现IDistFileClientKit
     * 使用标准 new Binder() 而非 sun.misc.Unsafe.allocateInstance（HIGH-12）：
     * Unsafe 绕过构造函数属于非 SDK 接口，高版本 Android 可能被限制，
     * 且绕过初始化可能引发 native 崩溃；new Binder() 内部状态完整。
     */
    private IBinder createMockBinder(final XC_LoadPackage.LoadPackageParam lpparam) throws Throwable {
        var binderInstance = new android.os.Binder();
        var ifaceClass = XposedHelpers.findClass(DESCRIPTOR, lpparam.classLoader);
        var ifaceProxy = Proxy.newProxyInstance(lpparam.classLoader, new Class[]{ifaceClass}, new InvocationHandler() {
            /**
             * 将AIDL接口调用统一派发到签名匹配逻辑
             */
            @Override
            public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                // 处理 Object 公共方法，避免 equals/hashCode/toString 进入 AIDL 分发返回 null（NEW-M-07）
                var name = method.getName();
                if (args == null) {
                    if ("hashCode".equals(name)) return System.identityHashCode(proxy);
                    if ("toString".equals(name)) return "IDistFileClientKit-proxy";
                } else if (args.length == 1 && "equals".equals(name)) {
                    return proxy == args[0];
                }
                var result = AIDLHook.this.handleAidlMethod(method, args, lpparam);
                // CRIT-04：动态代理返回 null 时，AIDL stub 对原语返回值会做拆箱（如 Boolean→boolean），
                // 直接抛 NPE 打穿宿主进程，且 catch(Exception) 拦不住反射链路外的拆箱。
                // 未识别的方法一律补类型零值，保证宿主不会因为我们的兜底路径崩溃。
                var returnType = method.getReturnType();
                if (result == null && returnType.isPrimitive() && returnType != Void.TYPE) {
                    LogHelp.w(TAG, "AIDLCall: " + name + " 未识别，按原语零值返回（" + returnType.getSimpleName() + "）");
                    return defaultValueOf(returnType);
                }
                return result;
            }
        });
        var attachMethod = android.os.Binder.class.getDeclaredMethod("attachInterface", IInterface.class, String.class);
        attachMethod.setAccessible(true);
        attachMethod.invoke(binderInstance, ifaceProxy, DESCRIPTOR);
        mockBinder = binderInstance;
        return binderInstance;
    }

    /**
     * 原语返回类型的零值（CRIT-04）。void 已在调用处排除。
     */
    private static Object defaultValueOf(Class<?> type) {
        if (type == Boolean.TYPE) return Boolean.FALSE;
        if (type == Byte.TYPE) return (byte) 0;
        if (type == Character.TYPE) return (char) 0;
        if (type == Short.TYPE) return (short) 0;
        if (type == Integer.TYPE) return 0;
        if (type == Long.TYPE) return 0L;
        if (type == Float.TYPE) return 0f;
        if (type == Double.TYPE) return 0d;
        return null;
    }

    /**
     * 按参数签名分发AIDL方法，同时兼容旧版可读方法名和新版混淆方法名
     */
    private Object handleAidlMethod(Method method, Object[] args, XC_LoadPackage.LoadPackageParam lpparam) {
        var name = method.getName();
        if ("asBinder".equals(name)) {
            return mockBinder;
        }
        if (matches(method, String.class, byName("IConnectionListener"))) {
            mockConnect(args, lpparam);
            return null;
        }
        if (matches(method, String.class)) {
            return null;
        }
        if (matches(method, String.class, String.class)) {
            return null;
        }
        if (matches(method, byName("DeviceFilter"), byName("IDeviceStateListener"))) {
            mockDeviceStateListener(args, lpparam);
            return null;
        }
        if (matches(method, byName("IDeviceStateListener"))) {
            mockDeviceStateListener(args, lpparam);
            return null;
        }
        if (matches(method, byName("DeviceFilter"), ResultReceiver.class)) {
            mockGetDeviceList(args, lpparam);
            return null;
        }
        if (matches(method, String.class, ResultReceiver.class)) {
            mockGetSharePathInfo(args, lpparam);
            return null;
        }
        if (matches(method, String.class, String.class, ResultReceiver.class)) {
            handleResultReceiverMethod(name, args, lpparam);
            return null;
        }
        if (matches(method, String.class, String.class, ParcelFileDescriptor.class, String.class, Long.TYPE, byName("IFileOperationProgressListener"), Integer.TYPE)) {
            if ("w1".equals(name) || "upload".equals(name)) {
                mockUpload(args, lpparam);
                return null;
            }
            if ("G0".equals(name) || "download".equals(name)) {
                mockDownload(args, lpparam);
                return null;
            }
            mockUpload(args, lpparam);
            return null;
        }
        if (matches(method, String.class, String.class, String.class, String.class, byName("IFileOperationProgressListener"))) {
            mockRemoteToRemoteOk(args);
            return null;
        }
        LogHelp.e(TAG, "AIDLCall: unhandled " + name + signatureOf(method));
        return null;
    }

    /**
     * 远端到远端的复制/移动调用先返回成功，避免旧文件迁移路径误报失败
     */
    private void mockRemoteToRemoteOk(Object[] args) {
        var taskId = (String) args[1];
        var listener = args[4];
        notifyProgressStart(listener, taskId);
        notifyProgressFinish(listener, taskId, 0, "success");
    }

    /**
     * 模拟DFS连接调用，并把耗时连接测试放到后台线程
     */
    private void mockConnect(Object[] args, final XC_LoadPackage.LoadPackageParam lpparam) {
        var deviceId = (String) args[0];
        var listener = args[1];
        runAsync("connect", new Runnable() {
            @Override
            public final void run() {
                AIDLHook.this.sendMockConnectResult(listener, deviceId, lpparam);
            }
        });
    }

    /**
     * 模拟DFS连接结果，并在连接成功后初始化备份应用内部DFS状态
     */
    private void sendMockConnectResult(Object listener, String deviceId, XC_LoadPackage.LoadPackageParam lpparam) {
        try {
            var connected = CloudFileHelp.testConnection();
            if (listener != null) {
                if (connected) {
                    invokeConnection(listener, deviceId, 0, true);
                } else {
                    invokeConnection(listener, deviceId, 1200, false);
                }
            }
            if (connected) {
                ensureDfsServiceReady(deviceId, lpparam);
                keepDfsConnected(lpparam);
            }
        } catch (Exception e) {
            logError("mock connect failed", e);
        }
    }

    /**
     * 模拟获取设备列表调用
     */
    private void mockGetDeviceList(Object[] args, final XC_LoadPackage.LoadPackageParam lpparam) {
        var receiver = args[1];
        runAsync("device-list", new Runnable() {
            @Override
            public final void run() {
                AIDLHook.this.sendMockDeviceList(receiver, lpparam);
            }
        });
    }

    /**
     * 构造设备列表回调，供小米备份页面展示远端设备
     */
    private void sendMockDeviceList(Object receiver, XC_LoadPackage.LoadPackageParam lpparam) {
        if (receiver != null) {
            try {
                var bundle = successBundle();
                var list = new ArrayList<Parcelable>();
                list.add(createDeviceInfo(lpparam));
                bundle.putParcelableArrayList(KEY_DATA, list);
                invokeReceiverSend(receiver, 0, bundle);
                ensureDfsServiceReady(getMockDeviceId(), lpparam);
            } catch (Exception e) {
                logError("mock getDeviceList failed", e);
            }
        }
    }

    /**
     * 模拟注册设备状态监听调用
     */
    private void mockDeviceStateListener(Object[] args, final XC_LoadPackage.LoadPackageParam lpparam) {
        var listener = args.length == 1 ? args[0] : args[1];
        runAsync("device-state", new Runnable() {
            @Override
            public final void run() {
                AIDLHook.this.sendMockDeviceState(listener, lpparam);
            }
        });
    }

    /**
     * 发送模拟设备在线回调，并补齐内部DFS初始化
     */
    private void sendMockDeviceState(Object listener, XC_LoadPackage.LoadPackageParam lpparam) {
        if (listener != null) {
            try {
                invokeDeviceState(listener, "K", createDeviceInfo(lpparam));
                ensureDfsServiceReady(getMockDeviceId(), lpparam);
            } catch (Exception e) {
                logError("mock device state failed", e);
            }
        }
    }

    /**
     * 模拟远端目录列表调用
     */
    private void mockList(Object[] args, final XC_LoadPackage.LoadPackageParam lpparam) {
        var remotePath = (String) args[1];
        var receiver = args[2];
        runAsync("list", new Runnable() {
            @Override
            public final void run() {
                AIDLHook.this.sendMockList(remotePath, receiver, lpparam);
            }
        });
    }

    /**
     * 从当前云端备份协议读取目录，并转换成小米NAS恢复列表需要的结果
     */
    private void sendMockList(String remotePath, Object receiver, XC_LoadPackage.LoadPackageParam lpparam) {
        try {
            var remoteDir = normalizeRemotePath(remotePath);
            var entries = CloudFileHelp.listEntries(remoteDir);
            // 诊断：完整文件名清单（定位"备份文件损坏"= 云端缺文件/分片结构异常，mock list 只打 first 不够）
            var names = new StringBuilder();
            for (var e : entries) {
                if (names.length() > 0) names.append(',');
                names.append(e.name);
            }
            LogHelp.d(TAG, "mock list: aidl=" + remotePath + " -> remote=" + remoteDir
                    + " entries=" + entries.size()
                    + (names.length() == 0 ? "" : " names=" + names.substring(0, Math.min(names.length(), 400))));
            var aidlDir = normalizeAidlListPath(remotePath);
            entries = normalizeListEntries(entries, aidlDir);
            if (receiver != null) {
                var bundle = successBundle();
                bundle.putParcelable(KEY_DATA, createSmbFileBatchResult(entries, aidlDir, lpparam));
                invokeReceiverSend(receiver, 0, bundle);
            }
        } catch (Exception e) {
            logError("mock list failed: aidl=" + remotePath + " -> remote=" + normalizeRemotePathQuiet(remotePath), e);
            sendEmptyList(receiver, lpparam);
        }
    }

    /** 失败日志用：normalizeRemotePath 抛异常时不阻塞异常打印 */
    private static String normalizeRemotePathQuiet(String aidlPath) {
        try {
            return normalizeRemotePath(aidlPath);
        } catch (Exception e) {
            return "<unresolved: " + aidlPath + ">";
        }
    }

    /**
     * 列表读取失败时返回空列表，避免恢复页面一直空等
     */
    private void sendEmptyList(Object receiver, XC_LoadPackage.LoadPackageParam lpparam) {
        if (receiver == null) {
            return;
        }
        try {
            var bundle = successBundle();
            bundle.putParcelable(KEY_DATA, createSmbFileBatchResult(new ArrayList<>(), ".AllBackup", lpparam));
            invokeReceiverSend(receiver, 0, bundle);
        } catch (Exception e) {
            logError("send empty list failed", e);
        }
    }

    /**
     * 模拟上传文件调用，新版w1和旧版upload同签名方法都会走这里
     */
    private void mockUpload(Object[] args, XC_LoadPackage.LoadPackageParam lpparam) {
        var taskId = (String) args[1];
        var pfd = (ParcelFileDescriptor) args[2];
        var aidlPath = (String) args[3];
        var listener = args[5];
        if (pfd == null) {
            notifyProgressFinish(listener, taskId, -1, "missing upload file descriptor");
            return;
        }
        // 记录"宿主发起本次上传"的时刻：取消判定必须以请求时刻为准，
        // 用线程池真正开跑的时刻会让排队中的上传在取消后照样执行
        final var requestAt = android.os.SystemClock.elapsedRealtime();
        BackupWatch.queue(taskId, aidlPath);
        try {
            getUploadExecutor().execute(new Runnable() {
                /**
                 * 在线程池中执行上传，避免多个大文件串行阻塞
                 */
                @Override
                public final void run() {
                    AIDLHook.this.runMockUpload(pfd, aidlPath, listener, taskId, lpparam, requestAt);
                }
            });
        } catch (RejectedExecutionException e) {
            // 线程池拒绝执行时立即关闭文件描述符，避免泄漏（CRIT-06）
            logError("mock upload rejected by executor", e);
            BackupWatch.finish(taskId, false);
            closeQuietly(pfd);
            notifyProgressFinish(listener, taskId, -1, "upload executor rejected");
        }
    }

    /**
     * 执行上传并保证文件描述符最终关闭
     */
    private void runMockUpload(ParcelFileDescriptor pfd, String aidlPath, Object listener, String taskId,
                               XC_LoadPackage.LoadPackageParam lpparam, long requestAt) {
        // 排队期间备份已被取消：整个请求直接丢弃（否则会白复制几 GB 临时文件再白传）
        if (com.suileyan.comm.BackupCancel.isCancelledFor(requestAt)) {
            LogHelp.i(TAG, "upload request dropped (backup cancelled): " + aidlPath);
            BackupWatch.finish(taskId, false);
            closeQuietly(pfd);
            return;
        }
        try {
            BackupWatch.phase(taskId, "准备本地备份文件");
            keepDfsConnected(lpparam);
            uploadViaFd(pfd, aidlPath, listener, taskId, requestAt);
            keepDfsConnected(lpparam);
        } catch (Exception e) {
            logError("mock upload failed", e);
            notifyProgressFinish(listener, taskId, -1, e.getMessage());
        } finally {
            closeQuietly(pfd);
            BackupWatch.finish(taskId, false);
        }
    }

    /**
     * 模拟下载文件调用，新版G0和旧版download同签名方法都会走这里
     */
    private void mockDownload(Object[] args, XC_LoadPackage.LoadPackageParam lpparam) {
        var taskId = (String) args[1];
        var pfd = (ParcelFileDescriptor) args[2];
        var aidlPath = (String) args[3];
        final long startPos = ((Long) args[4]).longValue();
        var listener = args[5];
        final int flags = ((Integer) args[6]).intValue();
        if (pfd == null) {
            return;
        }
        try {
            runAsync("download", new Runnable() {
                @Override
                public final void run() {
                    AIDLHook.this.runMockDownload(taskId, aidlPath, startPos, flags, pfd, listener, lpparam);
                }
            });
        } catch (RejectedExecutionException e) {
            // 线程池拒绝执行时立即关闭文件描述符，避免泄漏（CRIT-06）
            logError("mock download rejected by executor", e);
            closeQuietly(pfd);
            notifyProgressFinish(listener, taskId, -1, "download executor rejected");
        }
    }

    /**
     * 执行下载并把完成或失败状态回调给小米备份
     */
    private void runMockDownload(String taskId, String aidlPath, long startPos, int flags, ParcelFileDescriptor pfd, Object listener, XC_LoadPackage.LoadPackageParam lpparam) {
        try {
            keepDfsConnected(lpparam);
            notifyProgressStart(listener, taskId);
            downloadViaFd(aidlPath, pfd, taskId, startPos, listener);
            keepDfsConnected(lpparam);
            notifyProgressFinish(listener, taskId, 0, "success");
            LogHelp.d(TAG, "mock download OK: path=" + aidlPath + " start=" + startPos + " flags=" + flags);
        } catch (Exception e) {
            logError("mock download failed: path=" + aidlPath + ", start=" + startPos + ", flags=" + flags, e);
            notifyProgressFinish(listener, taskId, -1, e.getMessage());
        } finally {
            closeQuietly(pfd);
        }
    }

    /**
     * 模拟文件存在性检查调用
     */
    private void mockExists(Object[] args) {
        var receiver = args[2];
        runAsync("exists", new Runnable() {
            @Override
            public final void run() {
                AIDLHook.this.sendMockExists(receiver);
            }
        });
    }

    /**
     * 返回存在结果；这里保持成功，交给后续读写流程验证真实文件
     */
    private void sendMockExists(Object receiver) {
        if (receiver != null) {
            try {
                var bundle = successBundle();
                bundle.putInt(KEY_DATA, 1);
                invokeReceiverSend(receiver, 0, bundle);
            } catch (Exception e) {
                logError("mock exists failed", e);
            }
        }
    }

    /**
     * 模拟获取共享路径信息调用
     */
    private void mockGetSharePathInfo(Object[] args, final XC_LoadPackage.LoadPackageParam lpparam) {
        var receiver = args[1];
        runAsync("share-path", new Runnable() {
            @Override
            public final void run() {
                AIDLHook.this.sendMockSharePathInfo(receiver, lpparam);
            }
        });
    }

    /**
     * 构造共享目录信息，供小米备份显示远端容量
     */
    private void sendMockSharePathInfo(Object receiver, XC_LoadPackage.LoadPackageParam lpparam) {
        if (receiver != null) {
            try {
                var bundle = successBundle();
                var list = new ArrayList<Parcelable>();
                list.add(createPathInfo(lpparam));
                bundle.putParcelableArrayList(KEY_DATA, list);
                invokeReceiverSend(receiver, 0, bundle);
            } catch (Exception e) {
                logError("mock getSharePathInfo failed", e);
            }
        }
    }

    /**
     * 处理exists、list以及其他带ResultReceiver的两路径调用
     */
    private void handleResultReceiverMethod(String name, Object[] args, XC_LoadPackage.LoadPackageParam lpparam) {
        if ("i0".equals(name) || "list".equals(name)) {
            mockList(args, lpparam);
        } else if ("f0".equals(name) || "exists".equals(name)) {
            mockExists(args);
        } else {
            mockSimpleOk(args, name);
        }
    }

    /**
     * 模拟不需要额外业务数据的成功回调调用
     */
    private void mockSimpleOk(Object[] args, final String operation) {
        var receiver = args[2];
        runAsync("simple-ok", new Runnable() {
            @Override
            public final void run() {
                AIDLHook.this.sendSimpleOk(receiver, operation);
            }
        });
    }

    /**
     * 为mkdir、delete、cancel等不需要真实数据的调用返回成功
     */
    private void sendSimpleOk(Object receiver, String operation) {
        if (receiver != null) {
            try {
                var bundle = successBundle();
                bundle.putInt(KEY_DATA, 0);
                invokeReceiverSend(receiver, 0, bundle);
            } catch (Exception e) {
                logError("mock " + operation + " failed", e);
            }
        }
    }

    /**
     * 创建DFS ResultReceiver成功回调数据
     */
    private static Bundle successBundle() {
        var bundle = new Bundle();
        bundle.putInt(KEY_CODE, 0);
        bundle.putString(KEY_MESSAGE, "success");
        return bundle;
    }

    /**
     * 把DFS虚拟路径转换为当前云端备份协议使用的远端路径
     */
    private static String normalizeRemotePath(String aidlPath) {
        if (aidlPath == null || aidlPath.isEmpty()) {
            return "";
        }
        var backupPath = ConfigHelp.getString("backup_path", "MIUI/backup");
        var path = aidlPath;
        if (path.startsWith(backupPath + "/")) {
            path = path.substring(backupPath.length() + 1);
        }
        while (path.startsWith("/")) {
            path = path.substring(1);
        }
        var firstSlash = path.indexOf('/');
        if (firstSlash > 0 && !path.startsWith(".AllBackup") && !path.startsWith(".AppBackup")) {
            path = path.substring(firstSlash + 1);
        }
        while (path.startsWith("/")) {
            path = path.substring(1);
        }
        if (".AllBackup".equals(path)) {
            return backupPath;
        }
        if (path.startsWith(".AllBackup/")) {
            path = path.substring(".AllBackup/".length());
        }
        if (path.startsWith("AllBackup/")) {
            path = path.substring("AllBackup/".length());
        }
        if ("AllBackup".equals(path)) {
            return backupPath;
        }
        if (path.startsWith(".AppBackup/")) {
            path = path.substring(".AppBackup/".length());
        }
        var path2 = cleanRemotePathSegments(path);
        return path2.isEmpty() ? backupPath : backupPath + "/" + path2;
    }

    /**
     * 把调用方传入路径转换回DFS列表展示路径
     */
    private static String normalizeAidlListPath(String aidlPath) {
        if (aidlPath == null || aidlPath.isEmpty()) {
            return ".AllBackup";
        }
        var path = aidlPath.replace('\\', '/');
        while (path.startsWith("/")) {
            path = path.substring(1);
        }
        var firstSlash = path.indexOf('/');
        if (firstSlash > 0 && !path.startsWith(".AllBackup") && !path.startsWith(".AppBackup")) {
            path = path.substring(firstSlash + 1);
        }
        if (path.startsWith(".AppBackup")) {
            path = ".AllBackup" + path.substring(".AppBackup".length());
        }
        if (path.startsWith("AllBackup")) {
            path = ".AllBackup" + path.substring("AllBackup".length());
        }
        if (!path.startsWith(".AllBackup")) {
            path = ".AllBackup";
        }
        return path;
    }

    /**
     * 移除DFS虚拟目录，保留备份数据里的真实隐藏文件
     */
    private static String cleanRemotePathSegments(String path) {
        if (path == null || path.isEmpty()) {
            return "";
        }
        var cleaned = new StringBuilder();
        for (var segment : path.split("/")) {
            if (segment == null || segment.isEmpty() || ".".equals(segment) || "..".equals(segment)
                || ".AllBackup".equals(segment) || ".AppBackup".equals(segment)) {
                continue;
            }
            if (cleaned.length() > 0) {
                cleaned.append("/");
            }
            cleaned.append(segment);
        }
        return cleaned.toString();
    }

    /**
     * 从远端文件路径中取父目录
     */
    private static String extractRemoteDir(String remotePath) {
        var lastSlash = remotePath.lastIndexOf('/');
        return lastSlash > 0 ? remotePath.substring(0, lastSlash) : remotePath;
    }

    /**
     * 从远端文件路径中取文件名
     */
    private static String extractFileName(String remotePath) {
        var lastSlash = remotePath.lastIndexOf('/');
        return lastSlash >= 0 ? remotePath.substring(lastSlash + 1) : remotePath;
    }

    /**
     * 把远端目录条目整理成小米NAS恢复加载器期望的形态
     */
    private static List<RemoteEntry> normalizeListEntries(List<RemoteEntry> entries, String aidlDir) {
        var normalized = new ArrayList<RemoteEntry>();
        addDfsListPadding(normalized);
        for (var entry : entries) {
            var looksLikeBackupDir = ".AllBackup".equals(aidlDir)
                && entry.name != null
                && entry.name.matches("\\d{8}_\\d{6}");
            var displayName = decodeDfsListName(entry.name);
            normalized.add(new RemoteEntry(displayName, entry.size, entry.directory || looksLikeBackupDir, entry.modifiedTime));
        }
        return normalized;
    }

    /**
     * 解码WebDAV返回的百分号编码名称
     */
    private static String decodeDfsListName(String name) {
        // WebDAV的href可能带百分号编码，DFS调用方比较的是解码后的显示名称
        if (name == null || name.indexOf('%') < 0) {
            return name;
        }
        var decoded = new StringBuilder();
        var bytes = new ByteArrayOutputStream();
        for (var i = 0; i < name.length(); i++) {
            var ch = name.charAt(i);
            if (ch == '%' && i + 2 < name.length()) {
                var hi = Character.digit(name.charAt(i + 1), 16);
                var lo = Character.digit(name.charAt(i + 2), 16);
                if (hi >= 0 && lo >= 0) {
                    bytes.write((hi << 4) + lo);
                    i += 2;
                    continue;
                }
            }
            appendDecodedBytes(decoded, bytes);
            decoded.append(ch);
        }
        appendDecodedBytes(decoded, bytes);
        return decoded.toString();
    }

    /**
     * 将暂存的UTF-8字节追加到解码结果
     */
    private static void appendDecodedBytes(StringBuilder decoded, ByteArrayOutputStream bytes) {
        if (bytes.size() == 0) {
            return;
        }
        decoded.append(new String(bytes.toByteArray(), java.nio.charset.StandardCharsets.UTF_8));
        bytes.reset();
    }

    /**
     * 添加DFS列表占位项，兼容小米NAS加载器跳过前两条记录的行为
     */
    private static void addDfsListPadding(List<RemoteEntry> entries) {
        var now = System.currentTimeMillis();
        entries.add(new RemoteEntry("__dfs_skip_0", 0, true, now));
        entries.add(new RemoteEntry("__dfs_skip_1", 0, true, now));
    }

    /**
     * DFS SDK 模型类查找（Android 9~17 版本兼容，HIGH-25）：
     * 包名/类名随小米备份 App 版本可能漂移，findClassAny 优雅降级——找不到时抛异常
     * 由上层 catch 记录诊断日志（模型类缺失属于致命结构变化，无降级路径）
     */
    private static Class<?> dfsModelClass(XC_LoadPackage.LoadPackageParam lpparam, String simpleName) throws Exception {
        var clazz = HookCompat.findClassAny(lpparam.classLoader, "AIDLHook", "DFS 模型类 " + simpleName,
                "com.xiaomi.dist.file.client.common.model." + simpleName);
        if (clazz == null) {
            throw new IllegalStateException("DFS model class not found: " + simpleName);
        }
        return clazz;
    }

    /**
     * 使用目标应用类加载器构造SmbFileBatchResult
     */
    private Parcelable createSmbFileBatchResult(List<RemoteEntry> entries, String aidlDir, XC_LoadPackage.LoadPackageParam lpparam) throws Exception {
        var smbFiles = new ArrayList<Parcelable>();
        for (var entry : entries) {
            smbFiles.add(createSmbFile(entry, aidlDir, lpparam));
        }
        var clazz = dfsModelClass(lpparam, "SmbFileBatchResult");
        var parcel = Parcel.obtain();
        try {
            parcel.writeInt(1);
            parcel.writeInt(1);
            parcel.writeTypedList(smbFiles);
            parcel.setDataPosition(0);
            return createFromParcel(clazz, parcel);
        } finally {
            parcel.recycle();
        }
    }

    /**
     * 使用Parcel构造小米SDK里的SmbFile对象
     *
     * 字段序必须与 com.xiaomi.dist.file.client.common.model.SmbFile#writeToParcel 完全一致
     * （见 decompiled_xpbackup/.../common/model/SmbFile.java）：
     *   writeString(path) / writeLong(fileSize) / writeLong(createTime) / writeLong(lastWriteTime)
     *   / writeString(mimeType) / writeString(title) / writeString(displayName)
     *   / writeInt(width) / writeInt(height) / writeInt(attributes) / writeLong(lastAccessTime)
     *   / writeParcelable(FileExtraAttributes)
     * 其中 path 与 displayName 在读取侧有 Objects.requireNonNull，传 null 会直接崩宿主。
     * 漂移检测见 {@link #verifyParcelConsumed}（CRIT-05）。
     */
    private Parcelable createSmbFile(RemoteEntry entry, String aidlDir, XC_LoadPackage.LoadPackageParam lpparam) throws Exception {
        var clazz = dfsModelClass(lpparam, "SmbFile");
        var parcel = Parcel.obtain();
        try {
            var now = System.currentTimeMillis();
            var modified = entry.modifiedTime > 0 ? entry.modifiedTime : now;
            var directory = entry.directory || ".AllBackup".equals(aidlDir);
            parcel.writeString(entry.name);
            parcel.writeLong(entry.size);
            parcel.writeLong(modified);
            parcel.writeLong(modified);
            parcel.writeString(directory ? "inode/directory" : "application/octet-stream");
            parcel.writeString(entry.name);
            parcel.writeString(entry.name);
            parcel.writeInt(0);
            parcel.writeInt(0);
            parcel.writeInt(directory ? 16 : 128);
            parcel.writeLong(modified);
            parcel.writeParcelable(null, 0);
            var written = parcel.dataSize();
            parcel.setDataPosition(0);
            var obj = createFromParcel(clazz, parcel);
            verifyParcelConsumed(parcel, written, "SmbFile");
            return obj;
        } finally {
            parcel.recycle();
        }
    }

    /**
     * Parcel 字段序漂移检测（CRIT-05）：
     * createXxx 系列按小米 SDK 模型字段序手工 write，字段数/类型随版本漂移时
     * - 类型不匹配 → createFromParcel 抛异常（调用方 catch 后记录）；
     * - 类型兼容但错位 → 静默产生错误数据（恢复列表内容错乱），此前没有任何校验兜底。
     * 这里核对「CREATOR 是否恰好读完我们写入的全部字节」，不一致即告警，供版本矩阵定位漂移。
     * 只告警不改变行为——避免误判导致功能直接不可用。
     */
    private static void verifyParcelConsumed(Parcel parcel, int written, String model) {
        try {
            var pos = parcel.dataPosition();
            if (pos != written) {
                LogHelp.e(TAG, "AIDL model drift: " + model + " parcel consumed=" + pos + " written=" + written
                        + "（小米 SDK 字段序可能已变化，请收集上报）");
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * 构造模拟设备信息，保持设备ID和页面入口传参一致
     * 字段序对齐 DeviceInfo#writeToParcel：writeString(id) / writeString(name)
     * / writeInt / writeInt / writeInt
     */
    private Parcelable createDeviceInfo(XC_LoadPackage.LoadPackageParam lpparam) throws Exception {
        var clazz = dfsModelClass(lpparam, "DeviceInfo");
        var parcel = Parcel.obtain();
        try {
            parcel.writeString(ConfigHelp.getString("device_id", "miback"));
            parcel.writeString(ConfigHelp.getString("device_name", "Remote Backup"));
            parcel.writeInt(1);
            parcel.writeInt(128);
            parcel.writeInt(1);
            var written = parcel.dataSize();
            parcel.setDataPosition(0);
            var obj = createFromParcel(clazz, parcel);
            verifyParcelConsumed(parcel, written, "DeviceInfo");
            return obj;
        } finally {
            parcel.recycle();
        }
    }

    /**
     * 构造共享路径信息，供备份页面展示远端空间
     * 字段序对齐 PathInfo#writeToParcel：writeInt / writeString(name) / writeString(path)
     * / writeLong / writeLong / writeByte / writeTypedList / writeBundle
     */
    private static Parcelable createPathInfo(XC_LoadPackage.LoadPackageParam lpparam) throws Exception {
        var clazz = dfsModelClass(lpparam, "PathInfo");
        var parcel = Parcel.obtain();
        try {
            parcel.writeInt(1);
            parcel.writeString(ConfigHelp.getString("device_name", "Remote Backup"));
            parcel.writeString(DFS_ROOT_PATH);
            parcel.writeLong(1099511627776L);
            parcel.writeLong(1099511627776L);
            parcel.writeByte((byte) 1);
            parcel.writeTypedList(new ArrayList<Parcelable>());
            parcel.writeBundle(new Bundle());
            var written = parcel.dataSize();
            parcel.setDataPosition(0);
            var obj = createFromParcel(clazz, parcel);
            verifyParcelConsumed(parcel, written, "PathInfo");
            return obj;
        } finally {
            parcel.recycle();
        }
    }

    /**
     * 通过目标应用的CREATOR从Parcel还原Parcelable，反射泛型转换集中在这里处理
     */
    @SuppressWarnings("unchecked")
    private static Parcelable createFromParcel(Class<?> clazz, Parcel parcel) throws Exception {
        var creator = (Parcelable.Creator<? extends Parcelable>) clazz.getField("CREATOR").get(null);
        return creator.createFromParcel(parcel);
    }

    /**
     * 从ParcelFileDescriptor读取备份文件并上传到当前云端备份协议
     *
     * @param requestAt 宿主发起本次上传请求的时刻（取消判定基准，见 {@link com.suileyan.comm.BackupCancel}）
     */
    private void uploadViaFd(ParcelFileDescriptor pfd, String aidlPath, Object listener, String taskId,
                             long requestAt) throws Exception {
        if (com.suileyan.comm.BackupCancel.isCancelledFor(requestAt)) {
            LogHelp.i(TAG, "uploadViaFd skipped (backup cancelled): " + aidlPath);
            return;
        }
        var remotePath = normalizeRemotePath(aidlPath);
        var remoteDir = extractRemoteDir(remotePath);
        var fileName = extractFileName(remotePath);
        // 上传源**不做整份复制**：分片上传本身就是"边切边传、每片传完即删"，
        // 再复制一份完整副本会让手机端峰值占用凭空多出一整个文件（8.75GB 的微信项实测就是这个量级）。
        // 源文件在上传期间被宿主删除的风险由「fd 打开后 unlink 仍可读」兜底：
        // CloudFileHelp 持有 FileInputStream 直到切分结束，分片也写在模块自己的目录里。
        var localFile = LocalBackupFileHelp.resolveUploadFile(pfd, aidlPath);
        var sourceFile = localFile; // 宿主写好的原始备份文件；auto_delete_local 成功后删除此文件
        // 极少数情况（aidlPath 与 fd 反查都拿不到 AllBackupTemp 下的真实文件）才需要落盘兜底
        var copiedTempFile = localFile == null
                ? LocalBackupFileHelp.createUploadTempFile(fileName)
                : null;
        try {
            notifyProgressStart(listener, taskId);
            if (localFile == null) {
                copiedTempFile.getParentFile().mkdirs();
                try (var is = new FileInputStream(pfd.getFileDescriptor()); var os = new FileOutputStream(copiedTempFile)) {
                    copyStream(is, os);
                }
                localFile = copiedTempFile;
            }
            // 进度口径：宿主用「该项 totalSize」当分母算百分比（30 + 70×已传/分母），
            // 而该分母常与本次实际要传的字节数差几个数量级 → 先把真实分母登记给进度回调，
            // 由它按分母折算上报，界面才能一项一项从 30% 走到 100%。
            var hostClassLoader = listener != null ? listener.getClass().getClassLoader() : null;
            var scale = BackupHook.nasProgressScale(hostClassLoader, taskId);
            if (scale != null) {
                com.suileyan.cloud.ListenerProgressCallback.registerProgressScale(taskId, scale[0], scale[1] != 0);
            }
            LogHelp.i(TAG, "upload call: taskId=" + taskId + " path=" + remotePath
                    + " size=" + localFile.length()
                    + " hostDenom=" + (scale != null ? scale[0] + (scale[1] != 0 ? "(special)" : "") : "n/a")
                    + " listener=" + (listener == null ? "null" : listener.getClass().getName())
                    + " item=" + BackupHook.describeNasTaskItem(hostClassLoader, taskId));
            if ("descript.xml".equals(fileName) && localFile.length() == 0) {
                throw new IllegalStateException("descript.xml 为空，保留未完成备份");
            }
            // 补传失败必须先报告错误，避免远端出现已经结束的假象。
            if (isBackupEndFile(fileName) && !com.suileyan.comm.BackupCancel.isCancelledFor(requestAt)) {
                BackupWatch.phase(taskId, "检查或补传 descript.xml");
                uploadLocalDescriptorIfPresent(localFile.getParentFile(), remoteDir);
            }
            // 返回 false = 失败或被取消：绝不能继续走"成功"分支（原实现在这里静默失败，
            // 导致取消/失败后仍把本地源文件删掉）
            BackupWatch.phase(taskId, "等待上传进度");
            var uploaded = CloudFileHelp.uploadWithProgress(
                    localFile.getAbsolutePath(), listener, remoteDir, taskId, requestAt,
                    "descript.xml".equals(fileName) ? () -> DESCRIPTOR_UPLOADED_DIRS.add(remoteDir) : null);
            if (!uploaded) {
                // 上传失败/取消：打印结构化错误（taskId/filePath/partIndex/cause/retryable），本地源文件一律保留
                var uploadErr = com.suileyan.upload.UploadLeaseManager.shared()
                        .lastErrorFor(com.suileyan.upload.UploadPaths.canonical(localFile));
                LogHelp.i(TAG, "upload not completed, keep local source: " + remotePath
                        + (uploadErr != null ? " [" + uploadErr.message() + "]" : ""));
                return;
            }
            // 此处宿主已经收到成功回调，不允许后续清理异常再发送一次失败。
            try {
                if (isBackupEndFile(fileName)) {
                    DESCRIPTOR_UPLOADED_DIRS.remove(remoteDir);
                    CloudFileHelp.cleanupOldBackups(remoteDir);
                } else if (!"descript.xml".equals(fileName)) {
                    deleteLocalSourceAfterUpload(sourceFile);
                }
                logLocalBackupDirState(localFile.getParentFile());
            } catch (Exception cleanupError) {
                logError("上传已提交，后续清理失败", cleanupError);
            }
        } finally {
            if (copiedTempFile != null) {
                deleteTempFile(copiedTempFile);
                copiedTempFile.getParentFile().delete(); // 仅回收本次 FD 副本的独立空目录
            }
        }
    }

    /**
     * 判断当前上传文件是否为一次备份完成标记
     */
    private static boolean isBackupEndFile(String fileName) {
        return "end".equals(fileName);
    }

    /**
     * 诊断：记录本地备份目录当前内容。
     * 每个备份项上传完成后调用一次，用于定位「宿主传完所有项却不发 end 标记」的停滞
     * （用户表现为进度卡 99%、云端没有 descript.xml）——停滞时最后一条本日志即为现场快照。
     */
    private static void logLocalBackupDirState(File dir) {
        if (dir == null) {
            return;
        }
        if (!dir.exists()) {
            LogHelp.w(TAG, "本地备份目录已不存在: " + dir.getAbsolutePath());
            return;
        }
        var names = dir.list();
        if (names == null) {
            LogHelp.w(TAG, "本地备份目录无法列出: " + dir.getAbsolutePath());
            return;
        }
        var sb = new StringBuilder();
        for (var name : names) {
            if (sb.length() > 0) {
                sb.append(", ");
            }
            sb.append(name);
        }
        LogHelp.d(TAG, "本地备份目录剩余 " + names.length + " 项 [" + dir.getName() + "]: " + sb);
    }

    /**
     * 宿主已自行上传过 descript.xml 的远端目录（本会话内）。
     * end 标记到达时据此跳过补传——正常备份流程宿主会自己传 descript.xml，
     * 模块再补一次是重复上传（139 会回 exist=true 且不下发上传会话，旧实现据此抛假错误）。
     * 取用即移除，避免长期驻留。
     */
    private static final java.util.Set<String> DESCRIPTOR_UPLOADED_DIRS =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * 自动备份完成时补传本地备份描述文件
     */
    private static void uploadLocalDescriptorIfPresent(File backupDir, String remoteDir) {
        if (backupDir == null || remoteDir == null || remoteDir.isEmpty()) {
            throw new IllegalStateException("无法定位 descript.xml，暂不上传 end");
        }
        if (DESCRIPTOR_UPLOADED_DIRS.contains(remoteDir)) {
            LogHelp.i(TAG, "宿主已上传 descript.xml，跳过补传: " + remoteDir);
            return;
        }
        var descriptFile = new File(backupDir, "descript.xml");
        if (!descriptFile.isFile() || descriptFile.length() == 0) {
            // 进程重启后内存记录已清空，可以通过远端列表确认已提交的描述文件。
            if (com.suileyan.comm.BackupRetention.hasDescriptor(CloudFileHelp.listEntries(remoteDir))) return;
            throw new IllegalStateException("未确认非空 descript.xml，暂不上传 end: " + remoteDir);
        }
        var result = CloudFileHelp.upload(descriptFile.getAbsolutePath(), remoteDir);
        if (result == null || result.startsWith("ERROR:") || result.startsWith(CloudFileHelp.CANCELLED_RESULT)) {
            throw new IllegalStateException("upload local descript.xml failed: " + result);
        }
        DESCRIPTOR_UPLOADED_DIRS.add(remoteDir);
    }

    /**
     * 提前通知小米备份当前任务已开始，避免本地临时文件阶段列表没有焦点
     */
    private static void notifyProgressStart(Object listener, String taskId) {
        invokeProgress(listener, "Y0", new Class[]{String.class}, ProgressCallbackHelp.safeString(taskId));
        BackupHook.notifyNasItemTaskStart(listener, taskId);
    }

    /**
     * 从当前云端备份协议下载文件并写入ParcelFileDescriptor。
     * startPos 断点续传：App 端 ReDownloadSplitTask 以本地已有长度作偏移，pfd 以 READ_WRITE（不 TRUNCATE）打开
     * 且本地保留 [0,startPos)——本方法下载整文件后跳过前 startPos 字节、从 fd 偏移 startPos 处写尾部，
     * 避免整文件从头覆盖损坏恢复数据（startPos > fileSize 拒绝）
     */
    private void downloadViaFd(String aidlPath, ParcelFileDescriptor pfd, String taskId, long startPos, Object listener) throws Exception {
        var remotePath = normalizeRemotePath(aidlPath);
        var tmpFile = new File(LocalBackupFileHelp.TEMP_BACKUP_ROOT + taskId + "_download_tmp");
        tmpFile.getParentFile().mkdirs();
        try {
            var result = CloudFileHelp.downloadFile(remotePath, tmpFile.getAbsolutePath());
            if (result != null && result.startsWith("ERROR:")) {
                throw new IllegalStateException(result);
            }
            var fileSize = tmpFile.length();
            if (startPos > fileSize) {
                throw new IllegalStateException("download startPos " + startPos + " > fileSize " + fileSize
                        + " path=" + remotePath + "（拒绝覆盖恢复数据）");
            }
            if (startPos > 0) {
                android.system.Os.lseek(pfd.getFileDescriptor(), startPos, android.system.OsConstants.SEEK_SET);
            }
            try (var is = new FileInputStream(tmpFile); var os = new FileOutputStream(pfd.getFileDescriptor())) {
                skipFully(is, startPos);
                copyStreamWithProgress(is, os, listener, taskId, fileSize - startPos);
            }
        } finally {
            deleteTempFile(tmpFile);
        }
    }

    /** 可靠跳过 N 字节（InputStream.skip 可能部分跳过，读空抛 EOF） */
    private static void skipFully(java.io.InputStream is, long n) throws Exception {
        var remaining = n;
        while (remaining > 0) {
            var skipped = is.skip(remaining);
            if (skipped <= 0) {
                if (is.read() == -1) {
                    throw new java.io.EOFException("EOF while skipping " + n + " bytes");
                }
                remaining -= 1;
            } else {
                remaining -= skipped;
            }
        }
    }

    /** 拷贝流并回调 D0(taskId, done, total) 进度 */
    private static void copyStreamWithProgress(java.io.InputStream is, java.io.OutputStream os, Object listener, String taskId, long total) throws Exception {
        var buf = new byte[1048576];
        long written = 0;
        while (true) {
            var len = is.read(buf);
            if (len == -1) {
                return;
            }
            os.write(buf, 0, len);
            written += len;
            invokeProgress(listener, "D0", new Class[]{String.class, long.class, long.class},
                    ProgressCallbackHelp.safeString(taskId), written, total);
        }
    }

    /**
     * 拷贝流内容，调用方负责关闭输入输出流
     */
    private static void copyStream(java.io.InputStream is, java.io.OutputStream os) throws Exception {
        var buf = new byte[1048576];
        while (true) {
            var len = is.read(buf);
            if (len == -1) {
                return;
            }
            os.write(buf, 0, len);
        }
    }

    /**
     * 删除临时文件，删除失败时只记录异常
     */
    private static void deleteTempFile(File file) {
        if (file != null && file.exists() && !file.delete()) {
            logError("delete temp file failed", new IllegalStateException(file.getAbsolutePath()));
        }
    }

    /**
     * 上传成功后自动删除本地源文件（auto_delete_local=on 时）。
     * 仅删除宿主 w1 传进来的原始备份文件（resolveUploadFile 命中的 /sdcard/MIUI/backup/AllBackupTemp/… 下文件），
     * 保留宿主目录供后续生成描述文件和 end。
     * 0 字节 "end" 标记与 descript.xml 走独立路径，不经此处。
     *
     * <p>删除前先过 {@link com.suileyan.upload.DeleteGuard}：若该文件仍有在途上传租约（或上传失败未提交），
     * 一律不删、返回 DELETE_BLOCKED_BY_UPLOAD / DELETE_DEFERRED，消除「上传中源文件被提前删除」竞态。
     */
    private com.suileyan.upload.DeleteDecision deleteLocalSourceAfterUpload(File sourceFile) {
        if (!"on".equals(com.suileyan.comm.ConfigHelp.getString("auto_delete_local", "off"))) {
            return com.suileyan.upload.DeleteDecision.ALLOW;
        }
        if (sourceFile == null || !sourceFile.exists()) {
            return com.suileyan.upload.DeleteDecision.ALLOW;
        }
        var decision = com.suileyan.upload.DeleteGuard.shared().check(sourceFile);
        if (decision != com.suileyan.upload.DeleteDecision.ALLOW) {
            var blocked = com.suileyan.upload.UploadError.deleteBlockedByUpload(
                    com.suileyan.upload.UploadPaths.canonical(sourceFile), "");
            LogHelp.w(TAG, "auto_delete_local 跳过（上传未提交）: " + decision + " " + blocked.message());
            return decision;
        }
        com.suileyan.comm.LocalBackupFileHelp.deleteFile(sourceFile);
        if (sourceFile.exists()) return decision;
        // 删除成功：回收该路径的租约条目，避免内存无界增长
        com.suileyan.upload.UploadLeaseManager.shared().clear(
                com.suileyan.upload.UploadPaths.canonical(sourceFile));
        LogHelp.i(TAG, "auto_delete_local: 已删本地源文件 " + sourceFile.getAbsolutePath());
        return com.suileyan.upload.DeleteDecision.ALLOW;
    }

    /**
     * 触发备份应用自己的DFS服务初始化，补齐deviceId和PathInfo
     */
    private void ensureDfsServiceReady(String deviceId, XC_LoadPackage.LoadPackageParam lpparam) {
        try {
            // Android 9~17 版本兼容（HIGH-25）：DFS 服务类名随 MIUI 版本可能混淆，findClassAny 优雅降级
            var serviceClass = HookCompat.findClassAny(lpparam.classLoader, "AIDLHook", "DFS 服务类",
                    "com.miui.backup.dfs.DistFileClientService");
            if (serviceClass == null) {
                return;
            }
            var instance = getDfsServiceInstance(serviceClass);
            if (instance == null) {
                LogHelp.e(TAG, "ensureDfsServiceReady failed: DistFileClientService instance is null");
                return;
            }
            setDfsDeviceId(serviceClass, instance, deviceId);
            keepDfsConnected(serviceClass, instance);
            ensureDistFileClient(serviceClass, instance, deviceId, lpparam);
            ensureDfsTempPath(serviceClass, instance, deviceId);
            ensureDfsDeviceInfo(serviceClass, instance, lpparam);
            ensureRestoreDescriptors(serviceClass, instance);
            startDfsInit(serviceClass, instance);
        } catch (Exception e) {
            logError("ensureDfsServiceReady failed", e);
        }
    }

    /**
     * 让备份应用内部DFS服务保持已连接状态，避免误入断开暂停分支
     */
    private void keepDfsConnected(XC_LoadPackage.LoadPackageParam lpparam) {
        try {
            // Android 9~17 版本兼容（HIGH-25）：DFS 服务类名随 MIUI 版本可能混淆，findClassAny 优雅降级
            var serviceClass = HookCompat.findClassAny(lpparam.classLoader, "AIDLHook", "DFS 服务类",
                    "com.miui.backup.dfs.DistFileClientService");
            if (serviceClass == null) {
                return;
            }
            var instance = getDfsServiceInstance(serviceClass);
            if (instance != null) {
                keepDfsConnected(serviceClass, instance);
            }
        } catch (Exception e) {
            logError("keepDfsConnected failed", e);
        }
    }

    /**
     * 通过字段类型兼容新版混淆名和旧版明文字段名
     * 只把「连接/状态相关」的 boolean 字段置 true（HIGH-13）：
     * 排除 isDestroyed/isPaused/isCancelled 等表达否定状态的字段，
     * 避免把无关布尔字段改坏导致备份应用进入不一致状态
     */
    private static void keepDfsConnected(Class<?> serviceClass, Object instance) throws Exception {
        // 遍历类层级，父类声明的连接状态字段同样需要处理（NEW-L-23）
        var current = serviceClass;
        while (current != null && current != Object.class) {
            for (var field : current.getDeclaredFields()) {
                field.setAccessible(true);
                var name = field.getName();
                if (field.getType() == Boolean.TYPE && !isNegativeStateField(name)) {
                    field.setBoolean(instance, true);
                } else if (field.getType() == Integer.TYPE && ("f1750e".equals(name) || "mConnectType".equals(name))) {
                    field.setInt(instance, 0);
                }
            }
            current = current.getSuperclass();
        }
    }

    /** 判断字段名是否表达销毁/暂停/取消等否定状态，这些字段不应被强制置 true */
    private static boolean isNegativeStateField(String name) {
        if (name == null || name.isEmpty()) return false;
        var lower = name.toLowerCase(Locale.ROOT);
        return lower.contains("destroy")
                || lower.contains("paus")
                || lower.contains("cancel")
                || lower.contains("abort")
                || lower.contains("stop")           // 涵盖 stop/stopp（NEW-M-03）
                || lower.contains("disconnect")      // 断开连接状态（NEW-M-04）
                || lower.contains("finish")
                || lower.contains("exit")
                || lower.contains("error")
                || lower.contains("fail")
                || lower.contains("close")
                || lower.contains("suspend")
                || lower.contains("quited")
                || lower.contains("interrupt");
    }

    /**
     * 旧版备份会直接读取DistFileClientService.mDistFileClient，这里补齐SDK自己的客户端实例
     */
    private static void ensureDistFileClient(Class<?> serviceClass, Object instance, String deviceId, XC_LoadPackage.LoadPackageParam lpparam) throws Exception {
        var field = findFieldByTypeName(serviceClass, "com.xiaomi.dist.file.client.kit.manager.IDistFileClient");
        if (field == null) {
            return;
        }
        field.setAccessible(true);
        if (field.get(instance) != null) {
            return;
        }
        var implClass = HookCompat.findClassAny(lpparam.classLoader, "AIDLHook", "DFS 客户端实现",
                "com.xiaomi.dist.file.client.kit.manager.DistFileClientImpl");
        if (implClass == null) {
            return;
        }
        var constructor = implClass.getConstructor(String.class);
        field.set(instance, constructor.newInstance(deviceId));
    }

    /**
     * 旧版恢复列表会同步检查mTempPath，这里直接补齐它要解析的本地临时目录。
     * 注意：字段名随 MIUI 版本可能混淆（实证为 "f"），按候选名回退查找，全找不到必须告警（否则恢复列表为空且无日志）
     */
    private static void ensureDfsTempPath(Class<?> serviceClass, Object instance, String deviceId) throws Exception {
        var field = findFieldByNames(serviceClass, "mTempPath", "f");
        if (field == null) {
            logError("ensureDfsTempPath: mTempPath 字段未找到（版本混淆变更？）", new IllegalStateException(
                    "DistFileClientService fields=" + java.util.Arrays.toString(serviceClass.getDeclaredFields())));
            return;
        }
        field.setAccessible(true);
        var tempPath = LocalBackupFileHelp.TEMP_BACKUP_ROOT + deviceId;
        field.set(instance, tempPath);
        var tempDir = new File(tempPath);
        // File.mkdirs() 对已存在目录返回 false（恢复页每次打开都会走到这里）：
        // 目录已存在时直接跳过，仅"不存在且创建失败"才记错误（避免每次进恢复页刷一条 ERROR）
        if (!tempDir.exists() && !tempDir.mkdirs()) {
            logError("create restore temp dir failed", new IllegalStateException(tempPath));
        }
    }

    /**
     * 旧版恢复列表会同步检查mDeviceInfo，这里补齐共享路径信息避免页面直接返回空列表
     */
    private static void ensureDfsDeviceInfo(Class<?> serviceClass, Object instance, XC_LoadPackage.LoadPackageParam lpparam) throws Exception {
        var field = findFieldByTypeName(serviceClass, "com.xiaomi.dist.file.client.common.model.PathInfo");
        if (field == null) {
            return;
        }
        field.setAccessible(true);
        if (field.get(instance) == null) {
            field.set(instance, createPathInfo(lpparam));
        }
    }

    /** ensureRestoreDescriptors 节流间隔：小米 App 打开恢复页会反复触发 getDeviceList/设备状态，
     * 每次都全量 listAndDownloadXml（19 个备份目录 × findEntry 全量 list）会引发 list 请求风暴
     * 并挤占上传连接（实测 60-140 list/s，上传分片被拖 14-34s 甚至卡死）。10s 内只执行一次。 */
    private static final long RESTORE_DESCRIPT_THROTTLE_MS = 10_000L;
    private static volatile long sLastRestoreDescriptorsAt = 0L;
    private static final Object RESTORE_DESCRIPT_LOCK = new Object();

    /**
     * 把云端descript.xml预下载到备份应用自己的临时目录，恢复列表仍走原生BackupDescriptor解析。
     * 字段名兼容混淆（"f"）；mTempPath 未设置时用模块默认临时目录兜底
     */
    private static void ensureRestoreDescriptors(Class<?> serviceClass, Object instance) throws Exception {
        // 节流 + 串行：App 可能在 1 秒内多次触发（getDeviceList/state/connect 各一次），
        // 全量下载耗时长，并发跑会互相放大 list 风暴
        synchronized (RESTORE_DESCRIPT_LOCK) {
            var now = System.currentTimeMillis();
            if (now - sLastRestoreDescriptorsAt < RESTORE_DESCRIPT_THROTTLE_MS) {
                return;
            }
            sLastRestoreDescriptorsAt = now;
        }
        var field = findFieldByNames(serviceClass, "mTempPath", "f");
        String tempPath = null;
        if (field != null) {
            field.setAccessible(true);
            var v = field.get(instance);
            if (v instanceof String && !((String) v).isEmpty()) {
                tempPath = (String) v;
            }
        }
        if (tempPath == null || tempPath.isEmpty()) {
            tempPath = LocalBackupFileHelp.TEMP_BACKUP_ROOT + getMockDeviceId();
            var dir = new File(tempPath);
            if (!dir.exists() && !dir.mkdirs()) {
                logError("create restore temp dir failed", new IllegalStateException(tempPath));
            }
        }
        var result = CloudFileHelp.listAndDownloadXml(tempPath);
        if (result != null && result.startsWith("ERROR:")) {
            throw new IllegalStateException(result);
        }
    }

    /**
     * 按字段类型名查找字段，兼容旧版明文字段名和新版混淆字段名
     */
    private static java.lang.reflect.Field findFieldByTypeName(Class<?> clazz, String typeName) {
        var current = clazz;
        while (current != null) {
            for (var field : current.getDeclaredFields()) {
                if (typeName.equals(field.getType().getName())) {
                    return field;
                }
            }
            current = current.getSuperclass();
        }
        return null;
    }

    /**
     * 按字段名查找字段，只用于旧版公开明文字段
     */
    private static java.lang.reflect.Field findFieldByName(Class<?> clazz, String name) {
        var current = clazz;
        while (current != null) {
            try {
                return current.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
                current = current.getSuperclass();
            }
        }
        return null;
    }

    /** 按候选名逐个查找字段（兼容明文名与混淆名，如 mTempPath / f） */
    private static java.lang.reflect.Field findFieldByNames(Class<?> clazz, String... names) {
        for (var name : names) {
            var f = findFieldByName(clazz, name);
            if (f != null) return f;
        }
        return null;
    }

    /**
     * 同时兼容新版混淆单例n()和旧版可读getInstance()
     */
    private static Object getDfsServiceInstance(Class<?> serviceClass) throws Exception {
        for (var methodName : new String[]{"n", "getInstance"}) {
            try {
                var method = serviceClass.getDeclaredMethod(methodName, new Class[0]);
                method.setAccessible(true);
                return method.invoke(null, new Object[0]);
            } catch (NoSuchMethodException ignored) {
            }
        }
        return null;
    }

    /**
     * 设置备份应用内部DFS服务持有的设备ID
     */
    private static void setDfsDeviceId(Class<?> serviceClass, Object instance, String deviceId) throws Exception {
        if (deviceId == null || deviceId.isEmpty()) {
            throw new IllegalArgumentException("deviceId is empty");
        }
        for (var methodName : new String[]{"I", "setDeviceId"}) {
            try {
                var method = serviceClass.getDeclaredMethod(methodName, String.class);
                method.setAccessible(true);
                method.invoke(instance, deviceId);
                return;
            } catch (NoSuchMethodException ignored) {
            }
        }
        for (var field : serviceClass.getDeclaredFields()) {
            if (field.getType() == String.class) {
                field.setAccessible(true);
                if (field.get(instance) == null) {
                    field.set(instance, deviceId);
                    return;
                }
            }
        }
        throw new NoSuchMethodException("No DistFileClientService deviceId setter found");
    }

    /**
     * 启动小米自己的DFS初始化流程，让它正常创建IDistFileClient和PathInfo
     */
    private static void startDfsInit(Class<?> serviceClass, Object instance) throws Exception {
        for (var methodName : new String[]{"r", "initDistFileClientService"}) {
            try {
                var method = serviceClass.getDeclaredMethod(methodName, new Class[0]);
                method.setAccessible(true);
                method.invoke(instance, new Object[0]);
                return;
            } catch (NoSuchMethodException ignored) {
            }
        }
        throw new NoSuchMethodException("No DistFileClientService init method found");
    }

    /**
     * 读取当前配置里的模拟设备ID
     */
    private static String getMockDeviceId() {
        return ConfigHelp.getString("device_id", "miback");
    }

    /**
     * 标记按类简单名匹配参数类型
     */
    private static String byName(String simpleName) {
        return simpleName;
    }

    /**
     * 比较方法参数签名，支持Class精确匹配和简单类名后缀匹配
     */
    private static boolean matches(Method method, Object... types) {
        var params = method.getParameterTypes();
        if (params.length != types.length) {
            return false;
        }
        for (var i = 0; i < params.length; i++) {
            var expected = types[i];
            if (expected instanceof String) {
                if (!params[i].getName().endsWith("." + expected)) {
                    return false;
                }
            } else if ((expected instanceof Class) && params[i] != expected) {
                return false;
            }
        }
        return true;
    }

    /**
     * 生成方法参数签名文本，用于异常日志定位未覆盖的AIDL方法
     */
    private static String signatureOf(Method method) {
        var sb = new StringBuilder("(");
        var params = method.getParameterTypes();
        for (var i = 0; i < params.length; i++) {
            if (i > 0) {
                sb.append(",");
            }
            sb.append(params[i].getSimpleName());
        }
        return sb.append(")").toString();
    }

    /**
     * 调用DFS连接监听器，兼容新旧方法名和不同参数数量
     */
    private void invokeConnection(Object listener, String deviceId, int code, boolean success) {
        var methodNames = success ? new String[]{"D1", "onSuccess"} : new String[]{"o1", "X", "onFailed"};
        for (var methodName : methodNames) {
            try {
                var method = listener.getClass().getMethod(methodName, String.class, Integer.TYPE);
                method.invoke(listener, deviceId, Integer.valueOf(code));
                return;
            } catch (Exception e) {
                try {
                    var method2 = listener.getClass().getMethod(methodName, String.class);
                    method2.invoke(listener, deviceId);
                    return;
                } catch (Exception e2) {
                    try {
                        var method3 = listener.getClass().getMethod(methodName, new Class[0]);
                        method3.invoke(listener, new Object[0]);
                        return;
                    } catch (Exception e3) {
                    }
                }
            }
        }
        LogHelp.e(TAG, "invokeConnection failed: no callback method matched, success=" + success);
    }

    /**
     * 调用IDeviceStateListener在线回调，兼容旧版可读名和新版混淆名
     */
    private void invokeDeviceState(Object listener, String methodName, Parcelable deviceInfo) {
        try {
            for (var method : listener.getClass().getMethods()) {
                if (method.getName().equals(methodName) && method.getParameterCount() == 1) {
                    method.invoke(listener, deviceInfo);
                    return;
                }
            }
            for (var method2 : listener.getClass().getMethods()) {
                if (method2.getParameterCount() == 1 && method2.getParameterTypes()[0].getName().endsWith(".DeviceInfo") && method2.getReturnType() == Void.TYPE) {
                    method2.invoke(listener, deviceInfo);
                    return;
                }
            }
            LogHelp.e(TAG, "invokeDeviceState failed: no callback method matched");
        } catch (Exception e) {
            logError("invokeDeviceState failed", e);
        }
    }

    /**
     * 调用ResultReceiver.send返回AIDL异步结果
     */
    private void invokeReceiverSend(Object receiver, int resultCode, Bundle bundle) {
        if (receiver == null) {
            return;
        }
        try {
            var sendMethod = receiver.getClass().getMethod("send", Integer.TYPE, Bundle.class);
            sendMethod.invoke(receiver, Integer.valueOf(resultCode), bundle);
        } catch (Exception e) {
            logError("invokeReceiverSend failed", e);
        }
    }

    /**
     * 进度回调方法解析缓存（NEW：反射在热路径）。
     * invokeProgress 每次进度回调都要 getMethod（失败还会遍历全部方法），
     * 而进度回调是热路径（每个分片、每个文件多次）。按「类 + 方法名 + 参数类型」缓存解析结果，
     * 未找到也缓存（Optional.empty），避免每次回调都做一遍全方法扫描并刷日志。
     */
    private static final java.util.concurrent.ConcurrentHashMap<String, java.util.Optional<Method>> PROGRESS_METHOD_CACHE =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final int PROGRESS_METHOD_CACHE_MAX = 64;

    /** 解析进度回调方法：优先可读名，失败后按「参数类型完全一致 + void 返回」兜底匹配混淆名 */
    private static Method resolveProgressMethod(Object obj, String method, Class<?>[] types) {
        var key = obj.getClass().getName() + "#" + method + java.util.Arrays.toString(types);
        var cached = PROGRESS_METHOD_CACHE.get(key);
        if (cached != null) {
            return cached.orElse(null);
        }
        Method found = null;
        try {
            found = obj.getClass().getMethod(method, types);
        } catch (Exception e) {
            for (var m : obj.getClass().getMethods()) {
                if (m.getParameterCount() != types.length) continue;
                if (!m.getReturnType().equals(Void.TYPE)) continue;
                if (java.util.Arrays.equals(m.getParameterTypes(), types)) {
                    found = m;
                    break;
                }
            }
        }
        if (PROGRESS_METHOD_CACHE.size() >= PROGRESS_METHOD_CACHE_MAX) {
            PROGRESS_METHOD_CACHE.clear();
        }
        PROGRESS_METHOD_CACHE.put(key, java.util.Optional.ofNullable(found));
        return found;
    }

    /**
     * 先按可读名调用进度回调，再按签名匹配混淆版本
     */
    private static void invokeProgress(Object obj, String method, Class<?>[] types, Object... args) {
        if (obj == null) {
            return;
        }
        args = ProgressCallbackHelp.sanitizeStringArgs(types, args);
        var target = resolveProgressMethod(obj, method, types);
        if (target == null) {
            // 只在该组合首次出现时告警（结果已缓存），便于发现 AIDL 回调名漂移
            LogHelp.w(TAG, "invokeProgress: no matching method " + method
                    + " on " + obj.getClass().getName() + " " + java.util.Arrays.toString(types));
            return;
        }
        try {
            target.invoke(obj, args);
        } catch (Exception e) {
            logError("invokeProgress failed: " + method, e);
        }
    }

    /**
     * 通知单个文件传输完成或失败
     */
    private static void notifyProgressFinish(Object listener, String taskId, int code, String msg) {
        invokeProgress(listener, "l0", new Class[]{String.class, Integer.TYPE, String.class},
            ProgressCallbackHelp.safeString(taskId), Integer.valueOf(code), ProgressCallbackHelp.safeString(msg));
    }

    /**
     * 安静关闭ParcelFileDescriptor，失败时只记录异常
     */
    private static void closeQuietly(ParcelFileDescriptor pfd) {
        try {
            if (pfd != null) {
                pfd.close();
            }
        } catch (Exception e) {
            logError("close ParcelFileDescriptor failed", e);
        }
    }

    /**
     * 统一记录异常日志；正常路径不输出日志，避免刷屏
     */
    private static void logError(String message, Throwable e) {
        LogHelp.e(TAG, message + ": " + e.getClass().getSimpleName() + ": " + e.getMessage(), e);
    }
}
