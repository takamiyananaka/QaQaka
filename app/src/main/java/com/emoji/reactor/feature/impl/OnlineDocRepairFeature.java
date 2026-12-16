package com.emoji.reactor.feature.impl;

import android.app.Instrumentation;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.Signature;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import com.emoji.reactor.R;
import com.emoji.reactor.feature.BaseFeature;
import com.emoji.reactor.hook.MainHook;
import com.emoji.reactor.hook.RemoteConfigHelper;
import com.emoji.reactor.util.AppLogger;
import com.emoji.reactor.util.DocRepairRouter;
import com.emoji.reactor.util.QQConstants;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 改包版 QQ 跨应用与全域签名综合自愈引擎 (Universal Cross-App & Signature Healing Engine)
 *
 * 工业级立体自愈防御矩阵：
 * 1. 全域签名底层穿透 (Universal Signature Spoofing + FPA DER 证书保留):
 *    Hook ApplicationPackageManager getPackageInfo / getPackageArchiveInfo，
 *    若 FPA 已注入真实 X.509 DER 证书 (MD5 == a6b745bf24a2c277527716f6f36eb68d) 则缓存并原样保留；
 *    仅在签名缺失或被篡改时注入官方签名。
 * 2. 微信 OpenSDK 与 MMessageActV2 全指令通用接管网关:
 *    Hook BaseWXApiImplV10 / WXApiImplV10.sendReq 与 MMessageActV2.send / sendUsingPendingIntent，
 *    彻底阻断向微信发包，消灭“签名不对”弹窗并智能分发腾讯文档、第三方外链或微信扫一扫。
 * 3. QQ WXA / WXMini 微信小程序引擎全链路嗅探与 QQToast 抑制:
 *    Hook QueryAppLaunchHandler / SendAuthHandler / WxaAuthLogic / WxMiniManagerImpl，
 *    主动接管窗口内拦截 QQToast.makeText 抑制“暂不支持打开小程序”弹窗。
 * 4. 扫码入口 (QRJumpApiImpl / qrscan.q) 与传入签名校验 (SignSpoof) 修复:
 *    平滑接管微信独占小程序码扫码跳转，修复 OpenSdkVirtualUtil.g 与 forward 签名校验。
 * 5. TBS 系统现代内核与腾讯文档配置自愈 + Instrumentation.execStartActivity 双保险兜底。
 */
public class OnlineDocRepairFeature extends BaseFeature {

    public static final String KEY = "feature_online_doc_repair";
    private static final String TAG = "OnlineDocRepair";

    /** 腾讯官方 MobileQQ 正版发布签名公钥摘要常量 (MD5) */
    public static final String OFFICIAL_SIGNATURE_MD5 = DocRepairRouter.OFFICIAL_SIGNATURE_MD5;

    /** 微信 OpenSDK 官方指令常量 */
    public static final int COMMAND_UNKNOWN = DocRepairRouter.COMMAND_UNKNOWN;
    public static final int COMMAND_SENDAUTH = DocRepairRouter.COMMAND_SENDAUTH;
    public static final int COMMAND_SENDMESSAGE_TO_WX = DocRepairRouter.COMMAND_SENDMESSAGE_TO_WX;
    public static final int COMMAND_LAUNCH_MINIPROGRAM = DocRepairRouter.COMMAND_LAUNCH_MINIPROGRAM;

    /** 微信官方扫一扫公开 DeepLink */
    public static final String WECHAT_SCAN_DEEPLINK = DocRepairRouter.WECHAT_SCAN_DEEPLINK;

    private static final long HANDOVER_WINDOW_MS = 5000L;
    private static final long DISPATCH_DEDUP_MS = 1500L;
    private static final String EXTRA_INTERNAL_BYPASS_INTERCEPT = "qaqaka_bypass_wechat_intercept";
    private static final Pattern HEX_32_PATTERN = Pattern.compile("^[a-fA-F0-9]{32}$");

    private static final AtomicBoolean sPmHooked = new AtomicBoolean(false);
    private static final AtomicBoolean sForceSysWebViewWithContextApplied = new AtomicBoolean(false);
    private static volatile Class<?> sCachedQbSdkClass = null;
    private static final AtomicBoolean sDocConfigHooked = new AtomicBoolean(false);
    private static final AtomicBoolean sWeChatActivityHooked = new AtomicBoolean(false);
    private static volatile boolean sBaseWxApiHooked = false;
    private static volatile boolean sMMessageActV2Hooked = false;
    private static volatile boolean sWxaChainHooked = false;
    private static volatile boolean sQQToastHooked = false;
    private static volatile boolean sQrJumpHooked = false;
    private static volatile boolean sSignSpoofHooked = false;
    private static volatile Boolean sFeatureEnabledCache = null;
    private static final AtomicBoolean sConfigWarmupTriggered = new AtomicBoolean(false);
    private static final ThreadPoolExecutor sConfigWarmupExecutor = new ThreadPoolExecutor(
            0, 1, 30L, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(1),
            r -> {
                Thread t = new Thread(r, "OnlineDocRepair-ConfigWarmup");
                t.setDaemon(true);
                return t;
            },
            new ThreadPoolExecutor.DiscardPolicy()
    );

    // 按具体 Class<?> 去重挂载，确保动态 BaseDexClassLoader 加载的插件分包类也能完整挂载
    private static final Set<Class<?>> sHookedBaseWxApiClasses =
            Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));
    private static final Set<Class<?>> sHookedMMessageActV2Classes =
            Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));
    private static final Set<Class<?>> sHookedWxaClasses =
            Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));
    private static final Set<Class<?>> sHookedQQToastClasses =
            Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));
    private static final Set<Class<?>> sHookedQrClasses =
            Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));
    private static final Set<Class<?>> sHookedSignSpoofClasses =
            Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));
    private static final Set<Class<?>> sHookedQbSdkClasses =
            Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));
    private static final Set<Class<?>> sHookedDocConfigClasses =
            Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));

    // 缓存官方签名对象（若捕获到 FPA 注入的真实 DER 证书则优先保留）
    private static volatile Signature sOfficialSignature = null;
    private static volatile boolean sOfficialSigIsRealDer = false;

    // 缓存最近捕获到的小程序或文档落地页 URL 与主动接管时间戳
    private static volatile String sLastCapturedUrl = null;
    private static volatile long sLastHandoverTimestampMs = 0L;
    private static volatile long sLastDispatchedTimestampMs = 0L;

    private static final Set<Object> sSuppressedToasts =
            Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));

    public static boolean isFeatureEnabledFast() {
        if (sFeatureEnabledCache != null) {
            return sFeatureEnabledCache;
        }
        Boolean memCached = RemoteConfigHelper.getCachedFeatureEnabled(KEY);
        if (memCached != null) {
            sFeatureEnabledCache = memCached;
            return memCached;
        }
        final Context ctx = MainHook.getAppContextDirect();
        if (ctx != null && sConfigWarmupTriggered.compareAndSet(false, true)) {
            sConfigWarmupExecutor.execute(() -> {
                try {
                    boolean enabled = RemoteConfigHelper.isFeatureEnabled(ctx, KEY, true);
                    sFeatureEnabledCache = enabled;
                } catch (Exception e) {
                    AppLogger.d(TAG, "异步预热配置异常安全兜底: " + e.getMessage());
                }
            });
        }
        return true;
    }

    public static void invalidateConfigCache() {
        sFeatureEnabledCache = null;
        sConfigWarmupTriggered.set(false);
    }

    private static void markHandoverWindow() {
        sLastHandoverTimestampMs = System.currentTimeMillis();
    }

    private static boolean isInHandoverWindow() {
        return System.currentTimeMillis() - sLastHandoverTimestampMs <= HANDOVER_WINDOW_MS;
    }

    private static boolean tryAcquireDispatchSlot() {
        long now = System.currentTimeMillis();
        if (now - sLastDispatchedTimestampMs <= DISPATCH_DEDUP_MS) {
            return false;
        }
        sLastDispatchedTimestampMs = now;
        return true;
    }

    @Override
    public String getKey() {
        return KEY;
    }

    @Override
    public int getTitleRes() {
        return R.string.feature_online_doc_repair_title;
    }

    @Override
    public int getDescRes() {
        return R.string.feature_online_doc_repair_desc;
    }

    @Override
    public boolean isDefaultEnabled() {
        return true;
    }

    @Override
    public void onInit(ClassLoader cl) throws Throwable {
        if (cl == null) {
            return;
        }

        hookPackageManagerSignatures();
        hookQbSdk(cl);
        hookTencentDocConfig(cl);
        hookBaseWxApi(cl);
        hookMMessageActV2(cl);
        hookWxaLaunchChain(cl);
        hookQQToast(cl);
        hookQrJump(cl);
        hookSignSpoof(cl);
        hookWeChatDocumentInterception();
    }

    /**
     * 获取或生成官方正版 Signature 实例（优先返回已缓存的 FPA 真实 X.509 DER 证书）
     */
    public static Signature getOfficialSignature() {
        if (sOfficialSignature != null) {
            return sOfficialSignature;
        }
        synchronized (OnlineDocRepairFeature.class) {
            if (sOfficialSignature != null) {
                return sOfficialSignature;
            }
            try {
                byte[] sigBytes = OFFICIAL_SIGNATURE_MD5.getBytes(StandardCharsets.UTF_8);
                sOfficialSignature = new Signature(sigBytes);
            } catch (Exception e) {
                AppLogger.e(TAG, "创建官方签名实例失败: " + e.getMessage(), e);
            }
            return sOfficialSignature;
        }
    }

    // =========================================================================
    // 1. 全域 ApplicationPackageManager 签名底层穿透与 FPA DER 证书保留
    // =========================================================================

    private static void hookPackageManagerSignatures() {
        if (sPmHooked.get()) {
            return;
        }
        synchronized (OnlineDocRepairFeature.class) {
            if (sPmHooked.get()) {
                return;
            }
            int hookedCount = 0;
            try {
                Class<?> appPmClass = Class.forName("android.app.ApplicationPackageManager");

                XC_MethodHook getPackageInfoHook = new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                        if (!isFeatureEnabledFast() || param.args == null || param.args.length == 0) {
                            return;
                        }
                        if (!isTargetFirstArg(param.args[0])) {
                            return;
                        }
                        Object result = param.getResult();
                        if (result instanceof PackageInfo) {
                            spoofPackageSignatures((PackageInfo) result);
                        }
                    }
                };

                XC_MethodHook getArchiveInfoHook = new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                        if (!isFeatureEnabledFast() || param.args == null || param.args.length == 0) {
                            return;
                        }
                        Object pathObj = param.args[0];
                        if (!(pathObj instanceof String)) {
                            return;
                        }
                        if (isTargetArchiveFilePath((String) pathObj)) {
                            Object result = param.getResult();
                            if (result instanceof PackageInfo) {
                                spoofPackageSignatures((PackageInfo) result);
                            }
                        }
                    }
                };

                for (Method m : appPmClass.getDeclaredMethods()) {
                    String name = m.getName();
                    if ("getPackageInfo".equals(name)) {
                        XposedBridge.hookMethod(m, getPackageInfoHook);
                        hookedCount++;
                    } else if ("getPackageArchiveInfo".equals(name)) {
                        XposedBridge.hookMethod(m, getArchiveInfoHook);
                        hookedCount++;
                    }
                }

                if (hookedCount > 0) {
                    sPmHooked.set(true);
                    AppLogger.i(TAG, "成功挂载 ApplicationPackageManager 全域签名底层穿透切面 (" + hookedCount + ")");
                }
            } catch (Exception e) {
                AppLogger.e(TAG, "挂载 ApplicationPackageManager 签名伪装失败: " + e.getMessage(), e);
            }
        }
    }

    private static boolean isTargetFirstArg(Object firstArg) {
        if (firstArg instanceof String) {
            return isTargetPackage((String) firstArg);
        }
        if (firstArg != null) {
            try {
                Method getPkgMethod = firstArg.getClass().getMethod("getPackageName");
                Object res = getPkgMethod.invoke(firstArg);
                return res instanceof String && isTargetPackage((String) res);
            } catch (Exception e) {
                AppLogger.d(TAG, "读取 VersionedPackage.getPackageName 跳过: " + e.getMessage());
            }
        }
        return false;
    }

    private static boolean isTargetPackage(String pkgName) {
        if (pkgName == null) {
            return false;
        }
        if (QQConstants.PROCESS_MAIN.equals(pkgName)) {
            return true;
        }
        Context ctx = MainHook.getAppContextDirect();
        return ctx != null && pkgName.equals(ctx.getPackageName());
    }

    private static boolean isTargetArchiveFilePath(String path) {
        if (path == null) {
            return false;
        }
        if (path.contains(QQConstants.PROCESS_MAIN) || path.endsWith("base.apk")) {
            return true;
        }
        Context ctx = MainHook.getAppContextDirect();
        if (ctx != null) {
            String codePath = ctx.getPackageCodePath();
            return codePath != null && path.equals(codePath);
        }
        return false;
    }

    /**
     * 将 PackageInfo 的签名数据注入官方正版签名。
     * 若现有签名 MD5 已等于 a6b745bf24a2c277527716f6f36eb68d（FPA 注入的真实 X.509 DER 证书），
     * 则缓存该真实签名并原样保留，严禁覆盖。
     */
    public static void spoofPackageSignatures(PackageInfo pi) {
        spoofPackageSignatures(pi, OFFICIAL_SIGNATURE_MD5);
    }

    /**
     * 可指定期望官方 MD5 的签名注入核心实现（便于脱机单测验证 FPA DER 证书保留逻辑）
     */
    public static void spoofPackageSignatures(PackageInfo pi, String expectedOfficialMd5) {
        if (pi == null) {
            return;
        }
        boolean hasLegacySig = pi.signatures != null;
        boolean hasSigningInfo = android.os.Build.VERSION.SDK_INT >= 28 && pi.signingInfo != null;
        if (!hasLegacySig && !hasSigningInfo) {
            return;
        }
        try {
            if (expectedOfficialMd5 != null && !expectedOfficialMd5.isEmpty()) {
                Signature matched = findMatchingOfficialSignature(pi.signatures, expectedOfficialMd5);
                if (matched == null && hasSigningInfo) {
                    Signature[] signingInfoSigners = extractSigningInfoSigners(pi.signingInfo);
                    matched = findMatchingOfficialSignature(signingInfoSigners, expectedOfficialMd5);
                }
                if (matched != null) {
                    if (!sOfficialSigIsRealDer) {
                        synchronized (OnlineDocRepairFeature.class) {
                            sOfficialSignature = matched;
                            sOfficialSigIsRealDer = true;
                        }
                    }
                    return;
                }
            }

            // 仅当已捕获到真实 X.509 DER 证书时才执行替换，禁止用 32 字节 ASCII 假签名覆盖引发 CertificateException
            if (!sOfficialSigIsRealDer) {
                return;
            }
            Signature officialSig = sOfficialSignature;
            if (officialSig == null) {
                return;
            }
            if (hasLegacySig) {
                pi.signatures = new Signature[]{officialSig};
            }
            if (hasSigningInfo) {
                replaceSigningInfoSignatures(pi.signingInfo, officialSig);
            }
        } catch (Exception e) {
            AppLogger.d(TAG, "动态注入签名兜底跳过: " + e.getMessage());
        }
    }

    private static Signature findMatchingOfficialSignature(Signature[] signatures, String expectedOfficialMd5) {
        if (signatures == null || signatures.length == 0 || expectedOfficialMd5 == null) {
            return null;
        }
        for (Signature existing : signatures) {
            if (existing == null) {
                continue;
            }
            String existingMd5 = DocRepairRouter.md5Hex(existing.toByteArray());
            if (expectedOfficialMd5.equalsIgnoreCase(existingMd5)) {
                return existing;
            }
        }
        return null;
    }

    static Signature[] extractSigningInfoSigners(Object signingInfo) {
        if (signingInfo == null) {
            return null;
        }
        try {
            Method getApkSigners = signingInfo.getClass().getMethod("getApkContentsSigners");
            Object res = getApkSigners.invoke(signingInfo);
            if (res instanceof Signature[] && ((Signature[]) res).length > 0) {
                return (Signature[]) res;
            }
        } catch (Exception e) {
            AppLogger.d(TAG, "读取 SigningInfo.getApkContentsSigners 跳过: " + e.getMessage());
        }
        try {
            Field detailsField = signingInfo.getClass().getDeclaredField("mSigningDetails");
            detailsField.setAccessible(true);
            Object details = detailsField.get(signingInfo);
            if (details != null) {
                Field sigField = details.getClass().getDeclaredField("signatures");
                sigField.setAccessible(true);
                Object sigVal = sigField.get(details);
                if (sigVal instanceof Signature[]) {
                    return (Signature[]) sigVal;
                }
            }
        } catch (Exception e) {
            AppLogger.d(TAG, "反射读取 mSigningDetails.signatures 跳过: " + e.getMessage());
        }
        return null;
    }

    static void resetOfficialSignatureCacheForTest() {
        synchronized (OnlineDocRepairFeature.class) {
            sOfficialSignature = null;
            sOfficialSigIsRealDer = false;
        }
    }

    private static void replaceSigningInfoSignatures(Object signingInfo, Signature officialSig) {
        if (signingInfo == null || officialSig == null) {
            return;
        }
        try {
            Field detailsField = null;
            for (Field f : signingInfo.getClass().getDeclaredFields()) {
                if ("mSigningDetails".equals(f.getName())) {
                    detailsField = f;
                    break;
                }
            }
            if (detailsField == null) {
                return;
            }
            detailsField.setAccessible(true);
            Object details = detailsField.get(signingInfo);
            if (details == null) {
                return;
            }

            for (Field f : details.getClass().getDeclaredFields()) {
                String fn = f.getName();
                if ("signatures".equals(fn) || "pastSigningCertificates".equals(fn)) {
                    f.setAccessible(true);
                    f.set(details, new Signature[]{officialSig});
                }
            }
        } catch (Exception e) {
            AppLogger.d(TAG, "反射替换 signingInfo 签名安全跳过: " + e.getMessage());
        }
    }

    // =========================================================================
    // 2. 微信 OpenSDK (BaseWXApiImplV10 + MMessageActV2) 全指令通用接管网关
    // =========================================================================

    /**
     * Hook BaseWXApiImplV10 / WXApiImplV10.sendReq，彻底接管跨应用调用并阻断发包
     */
    private static void hookBaseWxApi(ClassLoader cl) {
        if (cl == null) {
            return;
        }
        int hookedCount = 0;
        try {
            String[] targetClasses = {
                    "com.tencent.mm.opensdk.openapi.BaseWXApiImplV10",
                    "com.tencent.mm.opensdk.openapi.WXApiImplV10",
                    "com.tencent.mm.opensdk.openapi.WXApiImpl"
            };

            for (String className : targetClasses) {
                Class<?> clazz = XposedHelpers.findClassIfExists(className, cl);
                if (clazz == null || !sHookedBaseWxApiClasses.add(clazz)) {
                    continue;
                }

                for (Method m : clazz.getDeclaredMethods()) {
                    if (!"sendReq".equals(m.getName()) || Modifier.isAbstract(m.getModifiers())) {
                        continue;
                    }
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                            if (!isFeatureEnabledFast()) {
                                return;
                            }
                            Object req = param.args != null && param.args.length > 0 ? param.args[0] : null;
                            if (req == null) {
                                return;
                            }
                            Context ctx = extractContextFromObject(param.thisObject);
                            if (ctx == null) {
                                ctx = MainHook.getAppContext();
                            }
                            if (dispatchOpenSdkReq(ctx, req)) {
                                param.setResult(true);
                                markHandoverWindow();
                            }
                        }
                    });
                    hookedCount++;
                    AppLogger.i(TAG, "成功挂载微信 OpenSDK 接管切面: " + className + ".sendReq");
                }
            }

            if (hookedCount > 0) {
                sBaseWxApiHooked = true;
            }
        } catch (Exception e) {
            AppLogger.e(TAG, "挂载微信 BaseWXApiImplV10 接管失败: " + e.getMessage(), e);
        }
    }

    /**
     * Hook MMessageActV2.send(Context, Args) 与 sendUsingPendingIntent(Context, Intent)
     * 作为微信 OpenSDK 发包通道的底层拦截闸门
     */
    private static void hookMMessageActV2(ClassLoader cl) {
        if (cl == null) {
            return;
        }
        int hookedCount = 0;
        try {
            Class<?> actV2Class = XposedHelpers.findClassIfExists("com.tencent.mm.opensdk.channel.MMessageActV2", cl);
            if (actV2Class == null || !sHookedMMessageActV2Classes.add(actV2Class)) {
                return;
            }

            for (Method m : actV2Class.getDeclaredMethods()) {
                if (Modifier.isAbstract(m.getModifiers())) {
                    continue;
                }
                String name = m.getName();
                if ("send".equals(name)) {
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                            if (!isFeatureEnabledFast() || param.args == null || param.args.length < 2) {
                                return;
                            }
                            Context ctx = param.args[0] instanceof Context ? (Context) param.args[0] : MainHook.getAppContext();
                            Object argsObj = param.args[1];
                            if (argsObj == null) {
                                return;
                            }
                            Object targetPkgObj = readFieldSilently(argsObj, "targetPkgName");
                            String targetPkg = targetPkgObj instanceof String ? (String) targetPkgObj : null;
                            if (targetPkg != null && !targetPkg.isEmpty() && !QQConstants.PACKAGE_WECHAT.equals(targetPkg)) {
                                return;
                            }

                            Object bundleObj = readFieldSilently(argsObj, "bundle");
                            Bundle bundle = bundleObj instanceof Bundle ? (Bundle) bundleObj : null;
                            String extractedUrl = extractUrlFromBundle(bundle);
                            if (extractedUrl == null || !isTencentDocUrl(extractedUrl)) {
                                return;
                            }

                            param.setResult(true);
                            markHandoverWindow();

                            if (tryAcquireDispatchSlot()) {
                                dispatchCapturedTarget(ctx, extractedUrl, false);
                            }
                        }
                    });
                    hookedCount++;
                } else if ("sendUsingPendingIntent".equals(name)) {
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                            if (!isFeatureEnabledFast() || param.args == null || param.args.length < 2) {
                                return;
                            }
                            Context ctx = param.args[0] instanceof Context ? (Context) param.args[0] : MainHook.getAppContext();
                            Object intentObj = param.args[1];
                            if (!(intentObj instanceof Intent)) {
                                return;
                            }
                            Intent intent = (Intent) intentObj;
                            if (!isWeChatTargetIntent(intent)) {
                                return;
                            }

                            String extractedUrl = extractTencentDocUrlFromIntent(intent);
                            if (extractedUrl == null) {
                                extractedUrl = extractUrlFromBundle(intent.getExtras());
                            }
                            if (extractedUrl == null || !isTencentDocUrl(extractedUrl)) {
                                return;
                            }

                            param.setResult(null);
                            markHandoverWindow();

                            if (tryAcquireDispatchSlot()) {
                                dispatchCapturedTarget(ctx, extractedUrl, false);
                            }
                        }
                    });
                    hookedCount++;
                }
            }

            if (hookedCount > 0) {
                sMMessageActV2Hooked = true;
                AppLogger.i(TAG, "成功挂载 MMessageActV2 发包拦截网关 (" + hookedCount + ")");
            }
        } catch (Exception e) {
            AppLogger.e(TAG, "挂载 MMessageActV2 失败: " + e.getMessage(), e);
        }
    }

    private static Context extractContextFromObject(Object obj) {
        if (obj == null) {
            return null;
        }
        Class<?> cls = obj.getClass();
        while (cls != null && cls != Object.class) {
            try {
                for (Field f : cls.getDeclaredFields()) {
                    if (Context.class.isAssignableFrom(f.getType())) {
                        f.setAccessible(true);
                        Object val = f.get(obj);
                        if (val instanceof Context) {
                            return (Context) val;
                        }
                    }
                }
            } catch (Exception e) {
                AppLogger.d(TAG, "提取 Context 字段跳过: " + e.getMessage());
            }
            cls = cls.getSuperclass();
        }
        return null;
    }

    private static boolean dispatchOpenSdkReq(Context ctx, Object req) {
        if (req == null) {
            return false;
        }
        try {
            int reqType = extractReqType(req);
            AppLogger.i(TAG, "捕获到微信 OpenSDK 请求, 指令类型=" + reqType + ", class=" + req.getClass().getName());

            switch (reqType) {
                case COMMAND_LAUNCH_MINIPROGRAM:
                    return handleLaunchMiniProgramReq(ctx, req);
                case COMMAND_SENDAUTH:
                    return handleSendAuthReq(ctx);
                case COMMAND_SENDMESSAGE_TO_WX:
                    handleSendMessageReq(ctx, req);
                    return true;
                default:
                    // 非目标指令（如其他 SDK 内部流程）原样放行，避免吞掉回调导致加载转圈卡死
                    return false;
            }
        } catch (Exception e) {
            AppLogger.e(TAG, "分发微信 OpenSDK 请求异常: " + e.getMessage(), e);
            return false;
        }
    }

    private static int extractReqType(Object req) {
        try {
            Method m = req.getClass().getMethod("getType");
            Object res = m.invoke(req);
            if (res instanceof Integer) {
                return (Integer) res;
            }
        } catch (Exception e) {
            AppLogger.d(TAG, "读取 OpenSDK Req.getType() 跳过: " + e.getMessage());
        }
        return COMMAND_UNKNOWN;
    }

    private static boolean handleLaunchMiniProgramReq(Context ctx, Object req) {
        Object pathObj = readFieldSilently(req, "path");
        Object extDataObj = readFieldSilently(req, "extData");
        Object userNameObj = readFieldSilently(req, "userName");
        String path = pathObj instanceof String ? (String) pathObj : null;
        String extData = extDataObj instanceof String ? (String) extDataObj : null;
        String userName = userNameObj instanceof String ? (String) userNameObj : null;

        AppLogger.i(TAG, "微信小程序请求: userName=" + userName + ", path=" + path + ", extData=" + extData);

        String targetUrl = DocRepairRouter.restoreTencentDocMiniProgramUrl(userName, path, extData);
        if (targetUrl == null || targetUrl.isEmpty()) {
            targetUrl = extractPreferredDocUrl(path, extData);
        }
        boolean isTencentDocApp = DocRepairRouter.TENCENT_DOC_APP_ID.equals(userName)
                || DocRepairRouter.TENCENT_DOC_GH_ID.equals(userName)
                || (targetUrl != null && isTencentDocUrl(targetUrl));
        if (!isTencentDocApp) {
            // 非腾讯文档小程序原样放行，防止吞掉容器启动回调导致一直转圈卡死
            return false;
        }
        tryAcquireDispatchSlot();
        dispatchCapturedTarget(ctx, targetUrl, true);
        return true;
    }

    private static void dispatchCapturedTarget(Context ctx, String targetUrl, boolean allowScanFallback) {
        if (targetUrl != null && !targetUrl.isEmpty()) {
            sLastCapturedUrl = targetUrl;
            if (DocRepairRouter.isWeChatMiniCodeUrl(targetUrl)) {
                launchWeChatScan(ctx);
                return;
            }
            boolean isDoc = isTencentDocUrl(targetUrl);
            postToMainThread(() -> {
                if (ctx != null) {
                    if (isDoc) {
                        openDocInQQBrowser(ctx, targetUrl);
                        Toast.makeText(ctx, "菜々華：已接管腾讯文档，在 QQ 内部极速秒开", Toast.LENGTH_SHORT).show();
                    } else {
                        openUrlInBrowser(ctx, targetUrl);
                        Toast.makeText(ctx, "菜々華：已接管小程序链接，已在浏览器中打开", Toast.LENGTH_SHORT).show();
                    }
                }
            });
            return;
        }

        if (allowScanFallback) {
            launchWeChatScan(ctx);
        }
    }

    private static void launchWeChatScan(Context ctx) {
        postToMainThread(() -> {
            if (ctx != null) {
                try {
                    Intent scanIntent = new Intent(Intent.ACTION_VIEW, Uri.parse(WECHAT_SCAN_DEEPLINK));
                    scanIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    ctx.startActivity(scanIntent);
                    Toast.makeText(ctx, "菜々華：已为您直达微信扫一扫，可直接扫码或选图打卡", Toast.LENGTH_LONG).show();
                } catch (Exception e) {
                    AppLogger.d(TAG, "直达微信扫一扫异常: " + e.getMessage());
                    Toast.makeText(ctx, "菜々華：已拦截小程序跨应用调用（无外链落地页）", Toast.LENGTH_SHORT).show();
                }
            }
        });
    }

    private static boolean handleSendAuthReq(Context ctx) {
        final String lastUrl = sLastCapturedUrl;
        if (!isInHandoverWindow() || lastUrl == null || lastUrl.isEmpty()) {
            // 非腾讯文档接管窗口的 SendAuth（如 WXA/小程序容器授权）必须原样放行，否则加载弹窗会永久阻塞 QQ
            return false;
        }
        postToMainThread(() -> {
            if (ctx != null) {
                openDocInQQBrowser(ctx, lastUrl);
                Toast.makeText(ctx, "菜々華：已接管文档授权，在 QQ 内部极速秒开", Toast.LENGTH_SHORT).show();
            }
        });
        return true;
    }

    private static void handleSendMessageReq(Context ctx, Object req) {
        String title = null;
        String desc = null;
        String webpageUrl = null;

        try {
            Object msgObj = readFieldSilently(req, "message");
            if (msgObj != null) {
                Object titleObj = readFieldSilently(msgObj, "title");
                Object descObj = readFieldSilently(msgObj, "description");
                title = titleObj instanceof String ? (String) titleObj : null;
                desc = descObj instanceof String ? (String) descObj : null;
                Object mediaObj = readFieldSilently(msgObj, "mediaObject");
                if (mediaObj != null) {
                    Object urlObj = readFieldSilently(mediaObj, "webpageUrl");
                    webpageUrl = urlObj instanceof String ? (String) urlObj : null;
                }
            }
        } catch (Exception e) {
            AppLogger.d(TAG, "解析 SendMessageToWX 字段跳过: " + e.getMessage());
        }

        final String shareText = buildShareText(title, desc, webpageUrl);
        postToMainThread(() -> {
            if (ctx != null) {
                try {
                    Intent shareIntent = new Intent(Intent.ACTION_SEND);
                    shareIntent.setPackage(QQConstants.PACKAGE_WECHAT);
                    shareIntent.setType("text/plain");
                    shareIntent.putExtra(Intent.EXTRA_TEXT, shareText);
                    shareIntent.putExtra(EXTRA_INTERNAL_BYPASS_INTERCEPT, true);
                    shareIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    ctx.startActivity(shareIntent);
                    Toast.makeText(ctx, "菜々華：已自动降级为原生微信分享通道，免签名顺畅分享", Toast.LENGTH_SHORT).show();
                } catch (Exception e) {
                    AppLogger.d(TAG, "原生微信分享唤起失败: " + e.getMessage());
                    Toast.makeText(ctx, "菜々華：已拦截微信分享，原生分享通道唤起失败", Toast.LENGTH_SHORT).show();
                }
            }
        });
    }

    public static String buildShareText(String title, String desc, String webpageUrl) {
        return DocRepairRouter.buildShareText(title, desc, webpageUrl);
    }

    private static void handleOtherOpenSdkReq(Context ctx, int reqType) {
        postToMainThread(() -> {
            if (ctx != null) {
                Toast.makeText(ctx, "菜々華：已安全拦截微信跨应用调用 (指令 " + reqType + ")，避免签名报错", Toast.LENGTH_SHORT).show();
            }
        });
    }

    private static Object readFieldSilently(Object target, String fieldName) {
        if (target == null || fieldName == null) {
            return null;
        }
        Class<?> c = target.getClass();
        while (c != null && c != Object.class) {
            try {
                Field f = c.getDeclaredField(fieldName);
                f.setAccessible(true);
                return f.get(target);
            } catch (Exception e) {
                AppLogger.d(TAG, "读取字段 " + fieldName + " 跳过: " + e.getMessage());
            }
            c = c.getSuperclass();
        }
        return null;
    }

    // =========================================================================
    // 3. QQ WXA / WXMini 微信小程序引擎全链路嗅探
    // =========================================================================

    private static void hookWxaLaunchChain(ClassLoader cl) {
        if (cl == null) {
            return;
        }
        int hookedCount = 0;
        try {
            String[] wxaClasses = {
                    "com.tencent.mobileqq.wxmini.impl.launcher.QueryAppLaunchHandler",
                    "com.tencent.mobileqq.wxmini.handler.QueryAppLaunchHandler",
                    "com.tencent.mobileqq.wxmini.QueryAppLaunchHandler",
                    "com.tencent.mobileqq.wxmini.impl.auth.SendAuthHandler",
                    "com.tencent.mobileqq.wxmini.SendAuthHandler",
                    "com.tencent.mobileqq.wxmini.impl.auth.WxaAuthLogic",
                    "com.tencent.mobileqq.wxmini.WxaAuthLogic",
                    "com.tencent.mobileqq.wxmini.api.impl.WxMiniManagerImpl",
                    "com.tencent.mobileqq.wxmini.WxMiniManagerImpl",
                    "com.tencent.mobileqq.wxa.FormatWxaInfoHandler",
                    "com.tencent.mobileqq.wxa.SendAuthHandler",
                    "com.tencent.mobileqq.wxa.AuthCheckHandler",
                    "com.tencent.mobileqq.wxa.WxMiniManagerImpl",
                    "com.tencent.mobileqq.wxa.api.impl.WxaApiImpl"
            };

            XC_MethodHook wxaSniffHook = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                    sniffWxaArguments(param.args, 0);
                }

                @Override
                protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                    sniffWxaArguments(new Object[]{param.getResult()}, 0);
                }
            };

            for (String className : wxaClasses) {
                Class<?> clazz = XposedHelpers.findClassIfExists(className, cl);
                if (clazz == null || !sHookedWxaClasses.add(clazz)) {
                    continue;
                }

                for (Method m : clazz.getDeclaredMethods()) {
                    if (Modifier.isAbstract(m.getModifiers())) {
                        continue;
                    }
                    String name = m.getName();
                    if (isWxaTargetMethod(name)) {
                        XposedBridge.hookMethod(m, wxaSniffHook);
                        hookedCount++;
                    }
                }
                AppLogger.d(TAG, "探测并挂载 QQ WXA/WXMini 链路嗅探: " + className);
            }

            if (hookedCount > 0) {
                sWxaChainHooked = true;
            }
        } catch (Exception e) {
            AppLogger.d(TAG, "挂载 WXA 启动链嗅探安全跳过: " + e.getMessage());
        }
    }

    private static boolean isWxaTargetMethod(String name) {
        return "j".equals(name) || "c".equals(name)
                || "s".equals(name) || "r".equals(name) || "t".equals(name) || "onReq".equals(name)
                || name.contains("format") || name.contains("handle") || name.contains("launch")
                || name.contains("open") || name.contains("start") || name.contains("onReceive");
    }

    private static void sniffWxaArguments(Object[] objects, int depth) {
        if (objects == null || objects.length == 0 || depth > 2 || !isFeatureEnabledFast()) {
            return;
        }
        try {
            for (Object obj : objects) {
                if (obj == null) {
                    continue;
                }
                if (obj instanceof String) {
                    checkAndCacheDocUrl((String) obj);
                    continue;
                }
                String pbVal = tryReadPbStringField(obj);
                if (pbVal != null) {
                    checkAndCacheDocUrl(pbVal);
                    continue;
                }
                for (Field f : obj.getClass().getDeclaredFields()) {
                    Class<?> fType = f.getType();
                    if (fType == String.class) {
                        f.setAccessible(true);
                        Object val = f.get(obj);
                        if (val instanceof String) {
                            checkAndCacheDocUrl((String) val);
                        }
                    } else if (fType.getName().endsWith("PBStringField")
                            || fType.getName().contains("AppInfo")
                            || fType.getName().contains("WxLaunchConfig")
                            || fType.getName().contains("WxaInfo")) {
                        f.setAccessible(true);
                        Object nested = f.get(obj);
                        if (nested != null) {
                            sniffWxaArguments(new Object[]{nested}, depth + 1);
                        }
                    }
                }
            }
        } catch (Exception e) {
            AppLogger.d(TAG, "WXA 参数嗅探安全跳过: " + e.getMessage());
        }
    }

    private static String tryReadPbStringField(Object obj) {
        if (obj == null || !obj.getClass().getName().endsWith("PBStringField")) {
            return null;
        }
        try {
            Method getMethod = obj.getClass().getMethod("get");
            Object val = getMethod.invoke(obj);
            return val instanceof String ? (String) val : null;
        } catch (Exception e) {
            AppLogger.d(TAG, "读取 PBStringField.get() 跳过: " + e.getMessage());
            return null;
        }
    }

    private static void checkAndCacheDocUrl(String text) {
        if (text == null || text.isEmpty()) {
            return;
        }
        String docUrl = DocRepairRouter.restoreTencentDocMiniProgramUrl(text);
        if (docUrl == null || docUrl.isEmpty()) {
            docUrl = extractPreferredDocUrl(text);
        }
        if (docUrl != null && !docUrl.isEmpty()) {
            sLastCapturedUrl = docUrl;
            markHandoverWindow();
            AppLogger.i(TAG, "WXA/WXMini 链路嗅探捕获到腾讯文档落地页: " + docUrl);
        }
    }

    // =========================================================================
    // 4. QQToast“暂不支持打开小程序”弹窗抑制
    // =========================================================================

    private static void hookQQToast(ClassLoader cl) {
        if (cl == null) {
            return;
        }
        int hookedCount = 0;
        try {
            Class<?> qqToastClass = XposedHelpers.findClassIfExists("com.tencent.mobileqq.widget.QQToast", cl);
            if (qqToastClass == null || !sHookedQQToastClasses.add(qqToastClass)) {
                return;
            }

            for (Method m : qqToastClass.getDeclaredMethods()) {
                String name = m.getName();
                if ("makeText".equals(name)) {
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                            if (!isFeatureEnabledFast() || !isInHandoverWindow() || param.args == null) {
                                return;
                            }
                            for (Object arg : param.args) {
                                if (arg instanceof CharSequence && arg.toString().contains("暂不支持打开小程序")) {
                                    Object toastObj = param.getResult();
                                    if (toastObj != null) {
                                        sSuppressedToasts.add(toastObj);
                                    }
                                    break;
                                }
                            }
                        }
                    });
                    hookedCount++;
                } else if ("show".equals(name) || name.startsWith("show")) {
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                            if (param.thisObject != null && sSuppressedToasts.contains(param.thisObject)) {
                                Class<?> ret = m.getReturnType();
                                if (ret == void.class || Toast.class.isAssignableFrom(ret)) {
                                    param.setResult(null);
                                } else if (ret == boolean.class) {
                                    param.setResult(false);
                                }
                                AppLogger.i(TAG, "已在主动接管窗口内抑制 QQToast: 暂不支持打开小程序");
                            }
                        }
                    });
                    hookedCount++;
                }
            }

            if (hookedCount > 0) {
                sQQToastHooked = true;
                AppLogger.i(TAG, "成功挂载 QQToast 弹窗抑制切面 (" + hookedCount + ")");
            }
        } catch (Exception e) {
            AppLogger.d(TAG, "挂载 QQToast 拦截跳过: " + e.getMessage());
        }
    }

    // =========================================================================
    // 5. 扫码入口 (QRJumpApiImpl / qrscan.q) 拦截与平滑分流
    // =========================================================================

    private static void hookQrJump(ClassLoader cl) {
        if (cl == null) {
            return;
        }
        int hookedCount = 0;
        try {
            XC_MethodHook qrHook = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                    if (!isFeatureEnabledFast() || param.args == null) {
                        return;
                    }
                    String scannedUrl = extractFirstStringOrIntentUrl(param.args);
                    if (scannedUrl == null || scannedUrl.isEmpty()) {
                        return;
                    }

                    Context ctx = extractContextFromArgs(param.args);
                    if (ctx == null) {
                        ctx = MainHook.getAppContext();
                    }

                    if (DocRepairRouter.isWeChatMiniCodeUrl(scannedUrl)) {
                        blockMethodByReturnType(param);
                        markHandoverWindow();
                        launchWeChatScan(ctx);
                        return;
                    }

                    String docUrl = DocRepairRouter.restoreTencentDocMiniProgramUrl(scannedUrl);
                    if (docUrl != null && !docUrl.isEmpty()) {
                        blockMethodByReturnType(param);
                        markHandoverWindow();
                        sLastCapturedUrl = docUrl;
                        final Context fCtx = ctx;
                        final String fDocUrl = docUrl;
                        postToMainThread(() -> {
                            if (fCtx != null) {
                                openDocInQQBrowser(fCtx, fDocUrl);
                                Toast.makeText(fCtx, "菜々華：已接管扫码文档，在 QQ 内部极速秒开", Toast.LENGTH_SHORT).show();
                            }
                        });
                    }
                }
            };

            Class<?> qrJumpApiClass = XposedHelpers.findClassIfExists("com.tencent.mobileqq.qrscan.api.impl.QRJumpApiImpl", cl);
            if (qrJumpApiClass != null && sHookedQrClasses.add(qrJumpApiClass)) {
                for (Method m : qrJumpApiClass.getDeclaredMethods()) {
                    String name = m.getName();
                    if ("handleResult".equals(name) || "startQRJumpActivity".equals(name)) {
                        XposedBridge.hookMethod(m, qrHook);
                        hookedCount++;
                    }
                }
            }

            Class<?> qrScanQClass = XposedHelpers.findClassIfExists("com.tencent.mobileqq.qrscan.q", cl);
            if (qrScanQClass != null && sHookedQrClasses.add(qrScanQClass)) {
                for (Method m : qrScanQClass.getDeclaredMethods()) {
                    if ("b".equals(m.getName())) {
                        XposedBridge.hookMethod(m, qrHook);
                        hookedCount++;
                    }
                }
            }

            if (hookedCount > 0) {
                sQrJumpHooked = true;
                AppLogger.i(TAG, "成功挂载扫码入口平滑接管切面 (" + hookedCount + ")");
            }
        } catch (Exception e) {
            AppLogger.d(TAG, "挂载扫码入口拦截跳过: " + e.getMessage());
        }
    }

    private static void blockMethodByReturnType(XC_MethodHook.MethodHookParam param) {
        if (param.method instanceof Method) {
            Class<?> ret = ((Method) param.method).getReturnType();
            if (ret == boolean.class) {
                param.setResult(true);
                return;
            }
            if (ret == int.class) {
                param.setResult(1);
                return;
            }
        }
        param.setResult(null);
    }

    private static Context extractContextFromArgs(Object[] args) {
        if (args == null) {
            return null;
        }
        for (Object arg : args) {
            if (arg instanceof Context) {
                return (Context) arg;
            }
        }
        return null;
    }

    private static String extractFirstStringOrIntentUrl(Object[] args) {
        if (args == null) {
            return null;
        }
        for (Object arg : args) {
            if (arg instanceof String) {
                String s = ((String) arg).trim();
                if (!s.isEmpty() && (s.contains("http") || s.startsWith("weixin://") || s.contains("docId="))) {
                    return s;
                }
            } else if (arg instanceof Intent) {
                Intent intent = (Intent) arg;
                if (intent.getDataString() != null) {
                    return intent.getDataString();
                }
                String fromBundle = extractUrlFromBundle(intent.getExtras());
                if (fromBundle != null) {
                    return fromBundle;
                }
            } else if (arg instanceof Bundle) {
                String fromBundle = extractUrlFromBundle((Bundle) arg);
                if (fromBundle != null) {
                    return fromBundle;
                }
            }
        }
        return null;
    }

    // =========================================================================
    // 6. 传入签名校验 (SignSpoof): OpenSdkVirtualUtil.g & forward
    // =========================================================================

    private static void hookSignSpoof(ClassLoader cl) {
        if (cl == null) {
            return;
        }
        int hookedCount = 0;
        try {
            Class<?> virtualUtilClass = XposedHelpers.findClassIfExists("com.tencent.open.virtual.OpenSdkVirtualUtil", cl);
            if (virtualUtilClass != null && sHookedSignSpoofClasses.add(virtualUtilClass)) {
                for (Method m : virtualUtilClass.getDeclaredMethods()) {
                    if ("g".equals(m.getName())
                            && m.getParameterCount() == 1
                            && m.getParameterTypes()[0] == String.class
                            && m.getReturnType() == String[].class) {
                        XposedBridge.hookMethod(m, new XC_MethodHook() {
                            @Override
                            protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                                if (!isFeatureEnabledFast() || param.args == null || param.args.length == 0) {
                                    return;
                                }
                                if (!(param.args[0] instanceof String)) {
                                    return;
                                }
                                String pkg = (String) param.args[0];
                                if (!isTargetPackage(pkg)) {
                                    return;
                                }
                                String ts = null;
                                Object res = param.getResult();
                                if (res instanceof String[]) {
                                    String[] arr = (String[]) res;
                                    if (arr.length >= 3 && arr[2] != null && !arr[2].isEmpty()) {
                                        ts = arr[2];
                                    }
                                }
                                param.setResult(DocRepairRouter.buildAuthSignResult(pkg, OFFICIAL_SIGNATURE_MD5, ts));
                            }
                        });
                        hookedCount++;
                    }
                }
            }

            String[] forwardCandidates = {
                    "com.tencent.mobileqq.forward.ForwardUtils",
                    "com.tencent.mobileqq.forward.ForwardSdkBaseOption",
                    "com.tencent.mobileqq.forward.ForwardSdkShareOption",
                    "com.tencent.mobileqq.forward.ForwardShareCardOption",
                    "com.tencent.mobileqq.forward.ForwardPluginShareStructMsgOption"
            };
            XC_MethodHook forwardSignHook = new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                    if (!isFeatureEnabledFast() || param.args == null || param.args.length != 2) {
                        return;
                    }
                    if (!(param.args[1] instanceof String) || !isTargetPackage((String) param.args[1])) {
                        return;
                    }
                    Object res = param.getResult();
                    if (res instanceof String) {
                        String signStr = (String) res;
                        if (isHex32(signStr) && !OFFICIAL_SIGNATURE_MD5.equalsIgnoreCase(signStr)) {
                            param.setResult(OFFICIAL_SIGNATURE_MD5);
                        }
                    }
                }
            };
            for (String clsName : forwardCandidates) {
                Class<?> fwdCls = XposedHelpers.findClassIfExists(clsName, cl);
                if (fwdCls == null || !sHookedSignSpoofClasses.add(fwdCls)) {
                    continue;
                }
                for (Method m : fwdCls.getDeclaredMethods()) {
                    if (!isForwardSignMethod(m.getName())) {
                        continue;
                    }
                    Class<?>[] pts = m.getParameterTypes();
                    if (pts.length == 2 && pts[0] == Context.class && pts[1] == String.class
                            && m.getReturnType() == String.class) {
                        XposedBridge.hookMethod(m, forwardSignHook);
                        hookedCount++;
                    }
                }
            }

            if (hookedCount > 0) {
                sSignSpoofHooked = true;
                AppLogger.i(TAG, "成功挂载传入签名校验 SignSpoof 切面 (" + hookedCount + ")");
            }
        } catch (Exception e) {
            AppLogger.d(TAG, "挂载 SignSpoof 跳过: " + e.getMessage());
        }
    }

    private static boolean isForwardSignMethod(String methodName) {
        return "e".equals(methodName)
                || "getSign".equals(methodName)
                || "getAppSign".equals(methodName)
                || "checkSign".equals(methodName)
                || "getPackageSignMd5".equals(methodName)
                || "getPkgSign".equals(methodName)
                || "getSignature".equals(methodName)
                || "getSignMd5".equals(methodName);
    }

    public static boolean isHex32(String value) {
        return value != null && HEX_32_PATTERN.matcher(value).matches();
    }

    // =========================================================================
    // 7. TBS X5 现代系统内核智能接管
    // =========================================================================

    private static void hookQbSdk(ClassLoader cl) {
        if (!MainHook.isToolProcess() || cl == null) {
            return;
        }
        Class<?> qbSdkClass = XposedHelpers.findClassIfExists("com.tencent.smtt.sdk.QbSdk", cl);
        if (qbSdkClass == null) {
            AppLogger.d(TAG, "当前 ClassLoader 未发现 QbSdk，等待后续类加载");
            return;
        }
        sCachedQbSdkClass = qbSdkClass;
        if (!sHookedQbSdkClasses.add(qbSdkClass)) {
            ensureSysWebViewForced();
            return;
        }
        synchronized (OnlineDocRepairFeature.class) {
            int hookedCount = 0;
            try {
                if (isFeatureEnabledFast()) {
                    invokeForceSysWebView(qbSdkClass);
                }

                for (Method m : qbSdkClass.getDeclaredMethods()) {
                    String name = m.getName();
                    if (!Modifier.isStatic(m.getModifiers())) {
                        continue;
                    }
                    if ("isX5Disabled".equals(name)) {
                        XposedBridge.hookMethod(m, new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                                if (isFeatureEnabledFast()) {
                                    param.setResult(true);
                                }
                            }
                        });
                        hookedCount++;
                    } else if ("canLoadX5".equals(name) || "canLoadX5FirstTimeAPIs".equals(name)) {
                        XposedBridge.hookMethod(m, new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                                if (isFeatureEnabledFast()) {
                                    param.setResult(false);
                                }
                            }
                        });
                        hookedCount++;
                    } else if ("initX5Environment".equals(name) || "preInit".equals(name)) {
                        XposedBridge.hookMethod(m, new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                                if (isFeatureEnabledFast()) {
                                    invokeForceSysWebView(qbSdkClass);
                                }
                            }
                        });
                        hookedCount++;
                    }
                }

                if (hookedCount > 0) {
                    AppLogger.i(TAG, "已成功挂载 TBS 浏览器内核自愈切面 (" + hookedCount + ")");
                }
            } catch (Exception e) {
                AppLogger.e(TAG, "挂载 QbSdk 异常: " + e.getMessage(), e);
            }
        }
    }

    /**
     * 在宿主 Context 就绪后补调 QbSdk.forceSysWebView()，消除极早注入时 Context 为空导致跳过的问题
     */
    public static void ensureSysWebViewForced() {
        if (!MainHook.isToolProcess() || sForceSysWebViewWithContextApplied.get()) {
            return;
        }
        Class<?> qbSdkClass = sCachedQbSdkClass;
        if (qbSdkClass == null || !isFeatureEnabledFast()) {
            return;
        }
        invokeForceSysWebView(qbSdkClass);
    }

    private static void invokeForceSysWebView(Class<?> qbSdkClass) {
        if (qbSdkClass == null) {
            return;
        }
        boolean hasContext = MainHook.getAppContextDirect() != null;
        if (hasContext && sForceSysWebViewWithContextApplied.get()) {
            return;
        }
        try {
            Method forceSys = qbSdkClass.getDeclaredMethod("forceSysWebView");
            forceSys.setAccessible(true);
            forceSys.invoke(null);
            if (hasContext) {
                sForceSysWebViewWithContextApplied.set(true);
            }
            AppLogger.i(TAG, "成功触发 QbSdk.forceSysWebView() 强制使用系统现代 Blink 内核 (hasContext=" + hasContext + ")");
        } catch (Exception e) {
            AppLogger.d(TAG, "主动触发 forceSysWebView 跳过: " + e.getMessage());
        }
    }

    // =========================================================================
    // 8. QQ NT 腾讯文档业务配置自愈
    // =========================================================================

    private static void hookTencentDocConfig(ClassLoader cl) {
        if (sDocConfigHooked.get() || cl == null) {
            return;
        }
        Class<?> miniProcClass = XposedHelpers.findClassIfExists(
                "com.tencent.mobileqq.config.business.tendoc.TDocOpenDocsDisableMiniProgramConfigProcessor", cl);
        if (miniProcClass == null) {
            return;
        }
        synchronized (OnlineDocRepairFeature.class) {
            if (sDocConfigHooked.get()) {
                return;
            }
            int hookedCount = 0;
            try {
                for (Method m : miniProcClass.getDeclaredMethods()) {
                    if ("isDisableMiniProgram".equals(m.getName())) {
                        XposedBridge.hookMethod(m, new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                                if (isFeatureEnabledFast()) {
                                    param.setResult(true);
                                }
                            }
                        });
                        hookedCount++;
                        break;
                    }
                }

                Class<?> previewProcClass = XposedHelpers.findClassIfExists(
                        "com.tencent.mobileqq.config.business.tendoc.TencentDocPreviewConfigProcessor", cl);
                if (previewProcClass != null) {
                    AppLogger.i(TAG, "精准命中 QQ NT 腾讯文档预览处理器: " + previewProcClass.getName());
                }

                if (hookedCount > 0) {
                    sDocConfigHooked.set(true);
                }
            } catch (Exception e) {
                AppLogger.d(TAG, "挂载 TencentDoc 业务配置自愈安全跳过: " + e.getMessage());
            }
        }
    }

    // =========================================================================
    // 9. 底层 Instrumentation.execStartActivity 双保险兜底拦截
    // =========================================================================

    private static void hookWeChatDocumentInterception() {
        if (sWeChatActivityHooked.get()) {
            return;
        }
        synchronized (OnlineDocRepairFeature.class) {
            if (sWeChatActivityHooked.get()) {
                return;
            }
            try {
                Set<?> unhooks = XposedBridge.hookAllMethods(Instrumentation.class, "execStartActivity", new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                        if (!isFeatureEnabledFast() || param.args == null) {
                            return;
                        }
                        Intent targetIntent = null;
                        Context callingContext = null;
                        for (Object arg : param.args) {
                            if (arg instanceof Intent) {
                                targetIntent = (Intent) arg;
                            } else if (arg instanceof Context && callingContext == null) {
                                callingContext = (Context) arg;
                            }
                        }

                        if (targetIntent == null || !isWeChatTargetIntent(targetIntent)) {
                            return;
                        }

                        if (shouldBypassWeChatActivityInterception(targetIntent)) {
                            if (targetIntent.hasExtra(EXTRA_INTERNAL_BYPASS_INTERCEPT)) {
                                targetIntent.removeExtra(EXTRA_INTERNAL_BYPASS_INTERCEPT);
                            }
                            return;
                        }

                        String docUrl = extractTencentDocUrlFromIntent(targetIntent);
                        boolean isDocIntent = (docUrl != null && !docUrl.isEmpty()) || isTencentDocMiniProgram(targetIntent);

                        if (isDocIntent) {
                            param.setResult(null);
                            markHandoverWindow();
                            AppLogger.i(TAG, "已成功拦截向微信拉起腾讯文档的 Intent！docUrl=" + docUrl);

                            Context safeCtx = callingContext != null ? callingContext : MainHook.getAppContext();
                            if (safeCtx != null) {
                                final Context fCtx = safeCtx;
                                final String fUrl = docUrl;
                                postToMainThread(() -> {
                                    if (fUrl != null && !fUrl.trim().isEmpty()) {
                                        openDocInQQBrowser(fCtx, fUrl);
                                        Toast.makeText(fCtx, "菜々華：已拦截跳转微信，腾讯文档已在 QQ 内部极速打开", Toast.LENGTH_SHORT).show();
                                    } else {
                                        Toast.makeText(fCtx, "菜々華：已拦截跳往微信（避免签名报错），请在 QQ 内部直接查看文档", Toast.LENGTH_SHORT).show();
                                    }
                                });
                            }
                        }
                    }
                });

                if (unhooks != null && !unhooks.isEmpty()) {
                    sWeChatActivityHooked.set(true);
                    AppLogger.i(TAG, "已成功挂载腾讯文档跳转微信智能拦截与内部秒开切面！");
                }
            } catch (Exception e) {
                AppLogger.e(TAG, "挂载微信跳转拦截异常: " + e.getMessage(), e);
            }
        }
    }

    public static boolean shouldBypassWeChatActivityInterception(Intent intent) {
        if (intent == null) {
            return true;
        }
        return shouldBypassWeChatAction(intent.getAction(),
                intent.getBooleanExtra(EXTRA_INTERNAL_BYPASS_INTERCEPT, false));
    }

    public static boolean shouldBypassWeChatAction(String action, boolean hasBypassExtra) {
        if (hasBypassExtra) {
            return true;
        }
        return Intent.ACTION_SEND.equals(action) || Intent.ACTION_SEND_MULTIPLE.equals(action);
    }

    private static boolean isWeChatTargetIntent(Intent intent) {
        if (intent == null) {
            return false;
        }
        String pkg = intent.getPackage();
        ComponentName comp = intent.getComponent();
        String compPkg = comp != null ? comp.getPackageName() : "";
        return QQConstants.PACKAGE_WECHAT.equals(pkg) || QQConstants.PACKAGE_WECHAT.equals(compPkg);
    }

    private static String extractUrlFromBundle(Bundle extras) {
        if (extras == null) {
            return null;
        }
        for (String key : extras.keySet()) {
            Object val = extras.get(key);
            if (val instanceof String) {
                String candidate = DocRepairRouter.restoreTencentDocMiniProgramUrl((String) val);
                if (candidate != null) {
                    return candidate;
                }
                candidate = extractPreferredUrl((String) val);
                if (candidate != null) {
                    return candidate;
                }
            } else if (val instanceof byte[]) {
                try {
                    String raw = new String((byte[]) val, StandardCharsets.UTF_8);
                    String candidate = DocRepairRouter.restoreTencentDocMiniProgramUrl(raw);
                    if (candidate != null) {
                        return candidate;
                    }
                    candidate = extractPreferredUrl(raw);
                    if (candidate != null) {
                        return candidate;
                    }
                } catch (Exception e) {
                    AppLogger.d(TAG, "解析 Bundle byte[] 跳过: " + e.getMessage());
                }
            }
        }
        return null;
    }

    private static String extractTencentDocUrlFromIntent(Intent intent) {
        if (intent == null) {
            return null;
        }
        String dataStr = intent.getDataString();
        if (dataStr != null) {
            String candidate = DocRepairRouter.restoreTencentDocMiniProgramUrl(dataStr);
            if (candidate != null) {
                return candidate;
            }
            candidate = extractPreferredDocUrl(dataStr);
            if (candidate != null) {
                return candidate;
            }
        }

        Bundle extras = intent.getExtras();
        if (extras != null) {
            for (String key : extras.keySet()) {
                Object val = extras.get(key);
                if (val instanceof String) {
                    String candidate = DocRepairRouter.restoreTencentDocMiniProgramUrl((String) val);
                    if (candidate != null) {
                        return candidate;
                    }
                    candidate = extractPreferredDocUrl((String) val);
                    if (candidate != null) {
                        return candidate;
                    }
                } else if (val instanceof byte[]) {
                    try {
                        String raw = new String((byte[]) val, StandardCharsets.UTF_8);
                        String candidate = DocRepairRouter.restoreTencentDocMiniProgramUrl(raw);
                        if (candidate != null) {
                            return candidate;
                        }
                        candidate = extractPreferredDocUrl(raw);
                        if (candidate != null) {
                            return candidate;
                        }
                    } catch (Exception e) {
                        AppLogger.d(TAG, "解析 Intent byte[] 跳过: " + e.getMessage());
                    }
                }
            }
        }
        return null;
    }

    private static boolean isTencentDocMiniProgram(Intent intent) {
        if (intent == null) {
            return false;
        }
        Bundle extras = intent.getExtras();
        if (extras == null) {
            return false;
        }
        for (String key : extras.keySet()) {
            Object val = extras.get(key);
            if (val instanceof String) {
                String str = (String) val;
                if (str.contains(DocRepairRouter.TENCENT_DOC_GH_ID)
                        || str.contains(DocRepairRouter.TENCENT_DOC_APP_ID)
                        || str.contains("tdoc")
                        || str.contains("tendoc")
                        || str.contains("tencentdoc")) {
                    return true;
                }
            }
        }
        return false;
    }

    // =========================================================================
    // 门面工具方法 (委托 DocRepairRouter，保持向后兼容以便现有单测平滑演进)
    // =========================================================================

    public static boolean isTencentDocUrl(String url) {
        return DocRepairRouter.isTencentDocUrl(url);
    }

    public static boolean isWeChatMiniCodeUrl(String url) {
        return DocRepairRouter.isWeChatMiniCodeUrl(url);
    }

    public static String restoreTencentDocMiniProgramUrl(String pathOrInput) {
        return DocRepairRouter.restoreTencentDocMiniProgramUrl(pathOrInput);
    }

    public static String extractPreferredUrl(String... inputs) {
        return DocRepairRouter.extractPreferredUrl(inputs);
    }

    public static String extractPreferredDocUrl(String... inputs) {
        return DocRepairRouter.extractPreferredDocUrl(inputs);
    }

    public static List<String> extractAllUrls(String input) {
        return DocRepairRouter.extractAllUrls(input);
    }

    public static String resolveThirdPartySign(String pkgName, String actualSignMd5) {
        return DocRepairRouter.resolveThirdPartySign(pkgName, actualSignMd5);
    }

    public static String[] buildAuthSignResult(String pkgName, String actualSignMd5, String ts) {
        return DocRepairRouter.buildAuthSignResult(pkgName, actualSignMd5, ts);
    }

    /**
     * 微信 OpenSDK 处理动作类型枚举（供单元测试与业务判定）
     */
    public enum OpenSdkAction {
        OPEN_DOC_IN_QQ,
        OPEN_URL_IN_BROWSER,
        LAUNCH_WECHAT_SCAN,
        SWITCH_QQ_SAFE_CHANNEL,
        DOWNGRADE_NATIVE_SHARE,
        INTERCEPT_OTHER
    }

    /**
     * 纯函数分发裁决（供单元测试脱机验证）
     */
    public static OpenSdkAction resolveOpenSdkAction(int reqType, String path, String extData, String lastCapturedUrl) {
        DocRepairRouter.OpenSdkAction action =
                DocRepairRouter.resolveOpenSdkAction(reqType, path, extData, lastCapturedUrl);
        return OpenSdkAction.valueOf(action.name());
    }

    // =========================================================================
    // 浏览器唤起与主线程调度辅助方法
    // =========================================================================

    public static void openDocInQQBrowser(Context ctx, String url) {
        if (ctx == null || url == null) {
            return;
        }
        try {
            Intent intent = new Intent();
            intent.setClassName(QQConstants.PROCESS_MAIN, "com.tencent.mobileqq.activity.QQBrowserActivity");
            intent.putExtra("url", url);
            intent.putExtra("big_brother_source_key", "biz_src_jc_file");
            if (!(ctx instanceof android.app.Activity)) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            }
            ctx.startActivity(intent);
            AppLogger.i(TAG, "已成功调起 QQ 内置极速浏览器渲染腾讯文档: " + url);
        } catch (Exception e) {
            AppLogger.e(TAG, "唤起 QQBrowserActivity 失败，尝试标准 VIEW 打开: " + e.getMessage(), e);
            openUrlInBrowser(ctx, url);
        }
    }

    public static void openUrlInBrowser(Context ctx, String url) {
        if (ctx == null || url == null) {
            return;
        }
        try {
            Intent viewIntent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            viewIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(viewIntent);
            AppLogger.i(TAG, "已调用系统外部浏览器打开 URL: " + url);
        } catch (Exception e) {
            AppLogger.d(TAG, "唤起外部浏览器异常安全兜底: " + e.getMessage());
        }
    }

    private static void postToMainThread(Runnable r) {
        if (r == null) {
            return;
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            try {
                r.run();
            } catch (Exception e) {
                AppLogger.d(TAG, "主线程执行 Runnable 异常: " + e.getMessage());
            }
        } else {
            new Handler(Looper.getMainLooper()).post(() -> {
                try {
                    r.run();
                } catch (Exception e) {
                    AppLogger.d(TAG, "异步主线程执行 Runnable 异常: " + e.getMessage());
                }
            });
        }
    }

    public static void onDynamicClassLoaderLoaded(ClassLoader cl) {
        if (cl == null) {
            return;
        }
        try {
            new OnlineDocRepairFeature().onInit(cl);
        } catch (Throwable t) {
            AppLogger.d(TAG, "动态加载探测异常: " + t.getMessage());
        }
    }
}
