package com.emoji.reactor.hook;

import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import com.emoji.reactor.util.AppLogger;
import com.emoji.reactor.util.QQConstants;

import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicBoolean;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Xposed 核心加载入口（高鲁棒性重构版）
 * 严格过滤仅在 QQ 聊天界面主进程运行，并支持多通道自适应生命周期注入与配置热重载
 */
public class MainHook implements IXposedHookLoadPackage {

    public static final String TAG = "QQEmojiReactor";
    public static final String TARGET_PACKAGE = QQConstants.PROCESS_MAIN;
    public static final String QZONE_PROCESS = QQConstants.PROCESS_QZONE;
    private static final AtomicBoolean hasInitialized = new AtomicBoolean(false);
    private static final AtomicBoolean receiverRegistered = new AtomicBoolean(false);
    private static volatile Context sAppContext = null;
    private static volatile ClassLoader sClassLoader = null;
    private static volatile String sCurrentProcessName = "";
    private static volatile boolean sIsQzoneProc = false;
    private static volatile boolean sIsToolProc = false;
    private static volatile boolean sIsRepairOnlyProc = false;
    private static final AtomicBoolean sEmojiSyncScheduled = new AtomicBoolean(false);

    private static boolean isRepairOnlyProcess(String processName) {
        if (processName == null) {
            return false;
        }
        return QQConstants.PROCESS_TOOL.equals(processName)
                || QQConstants.PROCESS_PEAK.equals(processName)
                || QQConstants.PROCESS_OPENSDK.equals(processName);
    }

    public static boolean isToolProcess() {
        return sIsToolProc;
    }

    private static void scheduleSelfDrivenEmojiSync() {
        if (!sEmojiSyncScheduled.compareAndSet(false, true)) {
            return;
        }
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            try {
                AppLogger.i(TAG, "📢 QQ 宿主 Application 初始化就绪，进程内自驱闭环同步官方表情...");
                QQDynamicEmojiDumper.syncOfficialEmojisFromHost(sClassLoader);
            } catch (Throwable t) {
                AppLogger.d(TAG, "QQ 进程内自驱同步官方表情安全兜底: " + t.getMessage());
            }
        }, 5000L);
    }

    public static boolean isQzoneProcess() {
        return sIsQzoneProc;
    }

    public static void setAppContext(Context ctx) {
        if (ctx == null) return;
        sAppContext = ctx;
        registerConfigReceiver(ctx);
        if (sIsToolProc) {
            com.emoji.reactor.feature.impl.OnlineDocRepairFeature.ensureSysWebViewForced();
        }
        if (!sIsRepairOnlyProc) {
            UidUinHelper.warmUpConfiguredUins();
            QQDynamicEmojiDumper.registerSyncBinderToProvider(ctx);
        }
    }

    public static ClassLoader getClassLoader() {
        return sClassLoader;
    }

    public static Context getAppContextDirect() {
        return sAppContext;
    }

    public static Context getAppContext() {
        if (sAppContext != null) return sAppContext;

        ClassLoader cl = sClassLoader;
        if (cl != null) {
            // 兜底方案 1: 从 MobileQQ.getContext() 或 MobileQQ.sMobileQQ 反射获取
            try {
                Class<?> mqq = XposedHelpers.findClassIfExists("mqq.app.MobileQQ", cl);
                if (mqq != null) {
                    try {
                        Method m = mqq.getMethod("getContext");
                        Object ctx = m.invoke(null);
                        if (ctx instanceof Context) {
                            setAppContext((Context) ctx);
                            return sAppContext;
                        }
                    } catch (Throwable ignored) { com.emoji.reactor.util.AppLogger.logOnce(TAG, "ctx-lookup", ignored); }
                    try {
                        Object sMobileQQ = XposedHelpers.getStaticObjectField(mqq, "sMobileQQ");
                        if (sMobileQQ instanceof Context) {
                            setAppContext((Context) sMobileQQ);
                            return sAppContext;
                        }
                    } catch (Throwable ignored) { com.emoji.reactor.util.AppLogger.logOnce(TAG, "ctx-lookup", ignored); }
                }
            } catch (Exception e) {
                AppLogger.d(TAG, "从MobileQQ获取Context安全跳过: " + e.getMessage());
            }

            // 兜底方案 2: 从 BaseApplication.getContext() 反射获取
            try {
                Class<?> baseApp = XposedHelpers.findClassIfExists("com.tencent.qphone.base.util.BaseApplication", cl);
                if (baseApp != null) {
                    Method m = baseApp.getMethod("getContext");
                    Object ctx = m.invoke(null);
                    if (ctx instanceof Context) {
                        setAppContext((Context) ctx);
                        return sAppContext;
                    }
                }
            } catch (Exception e) {
                AppLogger.d(TAG, "从BaseApplication获取Context安全跳过: " + e.getMessage());
            }
        }

        return null;
    }

    private static void registerConfigReceiver(Context ctx) {
        if (ctx == null) return;
        if (!receiverRegistered.compareAndSet(false, true)) return;

        try {
            BroadcastReceiver receiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    if (intent == null) return;
                    String action = intent.getAction();
                    if (com.emoji.reactor.data.ConfigManager.ACTION_CONFIG_CHANGED.equals(action)) {
                        com.emoji.reactor.util.AppLogger.i("CustomAvatarFeature", "📢 收到配置变更广播(纯信号)，经鉴权 Provider 通道热重载 QQ 进程配置...");
                        // [P0-1 安全修复] 广播为纯变更信号，绝不读取/信任任何 Intent Extra 数据载荷。
                        com.emoji.reactor.feature.impl.OnlineDocRepairFeature.invalidateConfigCache();
                        RemoteConfigHelper.invalidateCache();
                        RemoteConfigHelper.isModuleEnabled(context);
                        RemoteConfigHelper.reloadFullConfig(context);
                        if (sIsRepairOnlyProc) {
                            return;
                        }
                        com.emoji.reactor.feature.impl.CustomAvatarFeature.clearCircleCache();
                        UidUinHelper.warmUpConfiguredUins();
                        com.emoji.reactor.feature.helper.BubbleBadgeHelper.refreshAllVisibleBadges();
                        com.emoji.reactor.feature.impl.CustomAvatarFeature.refreshVisibleAvatarsOnForeground();
                    } else if (com.emoji.reactor.data.ConfigManager.ACTION_TRIGGER_EMOJI_SYNC.equals(action)) {
                        if (sIsRepairOnlyProc) {
                            return;
                        }
                        com.emoji.reactor.util.AppLogger.i("QQDynamicEmojiDumper", "📢 收到主动触发表情同步广播，后台异步执行官方表情同步...");
                        try {
                            setResultCode(android.app.Activity.RESULT_OK);
                        } catch (Exception e) {
                            AppLogger.d(TAG, "设置广播结果码跳过: " + e.getMessage());
                        }
                        // [同步通道自愈修复] 模块 App 进程可能被系统回收后重启，其静态 Binder 句柄已丢失；
                        // 每次收到同步广播时自愈重注册，让模块 UI 的 Binder 直连通道 (通道1) 随之恢复。
                        try {
                            QQDynamicEmojiDumper.registerSyncBinderToProvider(context);
                        } catch (Throwable t) {
                            com.emoji.reactor.util.AppLogger.d("QQDynamicEmojiDumper", "广播触发时重注册 Binder 安全跳过: " + t.getMessage());
                        }
                        new Thread(() -> {
                            try {
                                QQDynamicEmojiDumper.syncOfficialEmojisFromHost(sClassLoader);
                            } catch (Throwable t) {
                                com.emoji.reactor.util.AppLogger.d("QQDynamicEmojiDumper", "触发同步官方表情异常: " + t.getMessage());
                            }
                        }, "EmojiSync-Trigger").start();
                    }
                }
            };
            IntentFilter filter = new IntentFilter();
            filter.addAction(com.emoji.reactor.data.ConfigManager.ACTION_CONFIG_CHANGED);
            filter.addAction(com.emoji.reactor.data.ConfigManager.ACTION_TRIGGER_EMOJI_SYNC);
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                // Context.RECEIVER_EXPORTED == 2
                ctx.registerReceiver(receiver, filter, 2);
            } else {
                ctx.registerReceiver(receiver, filter);
            }
            com.emoji.reactor.util.AppLogger.i("CustomAvatarFeature", "已成功在 QQ 进程注册配置变更动态广播监听！");
        } catch (Throwable t) {
            receiverRegistered.set(false);
            Log.e(TAG, "注册配置变更广播异常", t);
        }
    }

    private static final java.util.Set<ClassLoader> sHookedClassLoaders =
            java.util.Collections.synchronizedSet(java.util.Collections.newSetFromMap(new java.util.WeakHashMap<ClassLoader, Boolean>()));
    private static final ThreadLocal<Boolean> sIsLoadingClass = new ThreadLocal<>();

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) throws Throwable {
        if (lpparam == null || !TARGET_PACKAGE.equals(lpparam.packageName)) {
            return;
        }

        String processName = lpparam.processName;
        boolean isMainProc = TARGET_PACKAGE.equals(processName);
        boolean isQzoneProc = QQConstants.PROCESS_QZONE.equals(processName);
        boolean isToolProc = QQConstants.PROCESS_TOOL.equals(processName);
        boolean isRepairOnlyProc = isRepairOnlyProcess(processName);

        // 仅在 QQ 主进程、:qzone 进程与轻量修复子进程中放行，其余子进程立即拦截退出
        if (!isMainProc && !isQzoneProc && !isRepairOnlyProc) {
            return;
        }

        sCurrentProcessName = processName;
        sIsQzoneProc = isQzoneProc;
        sIsToolProc = isToolProc;
        sIsRepairOnlyProc = isRepairOnlyProc;
        sClassLoader = lpparam.classLoader;
        if (lpparam.classLoader != null) {
            sHookedClassLoaders.add(lpparam.classLoader);
        }

        XposedBridge.log("[" + TAG + "] 成功载入目标进程: " + processName);
        Log.i(TAG, "Loaded in process: " + processName);

        // 极早注入官方正版签名伪装与 TBS 内核自愈（覆盖主进程与 :tool 独立浏览器进程）
        try {
            new com.emoji.reactor.feature.impl.OnlineDocRepairFeature().onInit(lpparam.classLoader);
        } catch (Throwable t) {
            AppLogger.d(TAG, "极早挂载签名伪装与自愈切面跳过: " + t.getMessage());
        }

        // 通道 0：主动拦截 mqq.app.MobileQQ 的 attachBaseContext 与 onCreate（极早获取 Context 并注册 Receiver）
        try {
            Class<?> mobileQQCls = XposedHelpers.findClassIfExists("mqq.app.MobileQQ", lpparam.classLoader);
            if (mobileQQCls != null) {
                XposedBridge.hookAllMethods(mobileQQCls, "attachBaseContext", new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (param.args.length > 0 && param.args[0] instanceof Context) {
                            setAppContext((Context) param.args[0]);
                        }
                    }
                });
                XposedBridge.hookAllMethods(mobileQQCls, "onCreate", new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (param.thisObject instanceof Context) {
                            setAppContext((Context) param.thisObject);
                            if (isMainProc) {
                                scheduleSelfDrivenEmojiSync();
                            }
                        }
                    }
                });
            }
        } catch (Throwable t) {
            AppLogger.d(TAG, "hook MobileQQ 安全跳过: " + t.getMessage());
        }

        // 尝试立即获取 Context 并尽早注册广播监听
        if (sAppContext == null) {
            getAppContext();
        }

        // 通道 1：如果此时已经可以加载类，直接尝试预加载
        tryInit(lpparam.classLoader);

        // 通道 2：标准 attachBaseContext 监听（标准 Android 生命周期，稳妥可靠）
        try {
            XposedHelpers.findAndHookMethod(
                    ContextWrapper.class,
                    "attachBaseContext",
                    Context.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                            if (param.thisObject instanceof Application) {
                                Context ctx = (Context) param.args[0];
                                setAppContext(ctx);
                                tryInit(ctx.getClassLoader());
                            }
                        }
                    }
            );
        } catch (Throwable t) {
            Log.e(TAG, "Hook attachBaseContext 异常", t);
        }

        // 通道 3：Application#onCreate 兜底
        try {
            XposedHelpers.findAndHookMethod(
                    Application.class,
                    "onCreate",
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                            if (!(param.thisObject instanceof Application)) {
                                return;
                            }
                            Application app = (Application) param.thisObject;
                            setAppContext(app);
                            tryInit(app.getClassLoader());
                            if (!hasInitialized.get() && hasInitialized.compareAndSet(false, true)) {
                                Log.i(TAG, "Application.onCreate 兜底触发插件初始化 (" + sCurrentProcessName + ")");
                                if (sIsQzoneProc) {
                                    new com.emoji.reactor.feature.impl.CustomAvatarFeature().onInit(app.getClassLoader());
                                } else if (sIsRepairOnlyProc) {
                                    new com.emoji.reactor.feature.impl.OnlineDocRepairFeature().onInit(app.getClassLoader());
                                } else {
                                    com.emoji.reactor.feature.FeatureManager.initAllFeatures(app, app.getClassLoader());
                                }
                            }
                            if (isMainProc) {
                                scheduleSelfDrivenEmojiSync();
                            }
                        }
                    }
            );
        } catch (Throwable t) {
            Log.e(TAG, "Hook Application.onCreate 异常", t);
        }

        // 通道 4：QBaseActivity.onCreate 动态捕获并注入 Context（QAuxiliary 业界成熟方案）
        try {
            Class<?> qActivityClass = XposedHelpers.findClassIfExists("com.tencent.mobileqq.app.QBaseActivity", lpparam.classLoader);
            if (qActivityClass != null) {
                XposedBridge.hookAllMethods(qActivityClass, "onCreate", new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                        if (param.thisObject instanceof Context) {
                            setAppContext(((Context) param.thisObject).getApplicationContext());
                        }
                    }
                });
            }
        } catch (Exception e) {
            AppLogger.d(TAG, "hook QBaseActivity.onCreate 安全跳过: " + e.getMessage());
        }

        // 通道 5：监听 QQ 插件系统 PluginStatic 动态加载 (精准捕获 qzone_plugin.apk ClassLoader)
        try {
            Class<?> pluginStaticClass = XposedHelpers.findClassIfExists("com.tencent.mobileqq.pluginsdk.PluginStatic", lpparam.classLoader);
            if (pluginStaticClass != null) {
                XC_MethodHook pluginLoaderHook = new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                        Object result = param.getResult();
                        if (result instanceof ClassLoader) {
                            onDynamicClassLoaderLoaded((ClassLoader) result);
                        }
                    }
                };
                for (Method m : pluginStaticClass.getDeclaredMethods()) {
                    if (m.getName().startsWith("getOrCreateClassLoader")) {
                        XposedBridge.hookMethod(m, pluginLoaderHook);
                    }
                }
            }
        } catch (Throwable t) {
            AppLogger.d(TAG, "hook PluginStatic 安全跳过: " + t.getMessage());
        }

        // 通道 6：通用动态 BaseDexClassLoader 实例化监听 (动态捕获所有插件与分包 DEX)
        try {
            XposedBridge.hookAllConstructors(dalvik.system.BaseDexClassLoader.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                    if (param.thisObject instanceof ClassLoader) {
                        ClassLoader cl = (ClassLoader) param.thisObject;
                        String clStr = cl.toString();
                        // 精准限制在宿主命名空间，排除系统级沙箱与无差别类加载器
                        if (clStr.contains("mobileqq") || clStr.contains("tencent") || clStr.contains("qzone")) {
                            onDynamicClassLoaderLoaded(cl);
                        }
                    }
                }
            });
        } catch (Exception e) {
            AppLogger.d(TAG, "hook BaseDexClassLoader 安全跳过: " + e.getMessage());
        }
    }

    public static void onDynamicClassLoaderLoaded(ClassLoader cl) {
        if (cl == null || Boolean.TRUE.equals(sIsLoadingClass.get()) || !sHookedClassLoaders.add(cl)) return;
        sIsLoadingClass.set(Boolean.TRUE);
        try {
            if (sIsRepairOnlyProc) {
                com.emoji.reactor.feature.impl.OnlineDocRepairFeature.onDynamicClassLoaderLoaded(cl);
                return;
            }
            com.emoji.reactor.feature.impl.CustomAvatarFeature.onDynamicClassLoaderLoaded(cl);
            com.emoji.reactor.feature.impl.OnlineDocRepairFeature.onDynamicClassLoaderLoaded(cl);
        } catch (Throwable t) {
            AppLogger.d(TAG, "onDynamicClassLoaderLoaded 安全跳过: " + t.getMessage());
        } finally {
            sIsLoadingClass.remove();
        }
    }

    private synchronized static void tryInit(ClassLoader cl) {
        if (cl == null) return;

        // 极早确保 Receiver 注册：无论是否达成初始化就绪条件，只要能获取到 Context 即刻注册 Receiver
        if (sAppContext == null) {
            getAppContext();
        } else {
            registerConfigReceiver(sAppContext);
        }

        if (hasInitialized.get()) return;

        try {
            // 探针检查当前进程的核心业务类是否已在此 ClassLoader 中可见
            boolean ready = false;
            if (sIsQzoneProc) {
                ready = XposedHelpers.findClassIfExists("com.tencent.image.URLDrawable", cl) != null
                        || XposedHelpers.findClassIfExists("cooperation.qzone.util.QZoneFaceUtils", cl) != null
                        || XposedHelpers.findClassIfExists("com.tencent.qzone.image.ImageLoader", cl) != null
                        || XposedHelpers.findClassIfExists("com.tencent.libra.request.Option", cl) != null;
            } else if (sIsRepairOnlyProc) {
                ready = XposedHelpers.findClassIfExists("com.tencent.mobileqq.activity.QQTranslucentBrowserActivity", cl) != null
                        || XposedHelpers.findClassIfExists("com.tencent.mobileqq.activity.QQBrowserActivity", cl) != null
                        || XposedHelpers.findClassIfExists("com.tencent.mm.opensdk.openapi.BaseWXApiImplV10", cl) != null
                        || XposedHelpers.findClassIfExists("com.tencent.mobileqq.wxmini.api.impl.WxMiniManagerImpl", cl) != null
                        || XposedHelpers.findClassIfExists("com.tencent.open.virtual.OpenSdkVirtualUtil", cl) != null
                        || XposedHelpers.findClassIfExists("com.tencent.smtt.sdk.QbSdk", cl) != null;
            } else {
                ready = XposedHelpers.findClassIfExists("com.tencent.mobileqq.aio.msg.AIOMsgItem", cl) != null
                        || XposedHelpers.findClassIfExists("com.tencent.mobileqq.proavatar.QQProAvatarView", cl) != null;
            }

            if (ready && hasInitialized.compareAndSet(false, true)) {
                Log.i(TAG, "QQ 核心类已可见，开始分发初始化功能特征插件 (" + sCurrentProcessName + ")");
                XposedBridge.log("[" + TAG + "] 功能引擎正式装载就绪 (" + sCurrentProcessName + ")");

                Context ctx = getAppContext();
                if (ctx != null) {
                    registerConfigReceiver(ctx);
                }

                if (sIsQzoneProc) {
                    new com.emoji.reactor.feature.impl.CustomAvatarFeature().onInit(cl);
                } else if (sIsRepairOnlyProc) {
                    new com.emoji.reactor.feature.impl.OnlineDocRepairFeature().onInit(cl);
                } else {
                    com.emoji.reactor.feature.FeatureManager.initAllFeatures(ctx, cl);
                    if (!sIsQzoneProc && !sIsRepairOnlyProc) {
                        scheduleSelfDrivenEmojiSync();
                    }
                }
            }
        } catch (Throwable t) {
            Log.e(TAG, "tryInit 失败", t);
        }
    }
}
