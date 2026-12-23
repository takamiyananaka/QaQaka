package com.emoji.reactor.feature.impl;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.Shader;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.os.AsyncTask;
import android.util.LruCache;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;

import com.emoji.reactor.R;
import com.emoji.reactor.feature.BaseFeature;
import com.emoji.reactor.hook.MainHook;
import com.emoji.reactor.hook.RemoteConfigHelper;
import com.emoji.reactor.hook.UidUinHelper;
import com.emoji.reactor.util.AppLogger;

import java.io.File;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import androidx.recyclerview.widget.RecyclerView;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 个人单向自定义头像核心功能特征 (CustomAvatarFeature)
 * 工业级立体全场景拦截体系（Oracle 深度 Code Review 终极重构版）：
 * 1. 聊天气泡层 (AIOAvatarContentComponent): 解构 Lazy 容器，挂载顶层绝对防篡改 Overlay，杜绝布局风暴
 * 2. 腾讯全生态底层网络图片重定向 (URLDrawable.getDrawable): 全局拦截 qlogo.cn 与 Qzone 网络请求，直通本地文件
 * 3. 官方原生 FaceDrawable 安全绘制 (FaceDrawable.draw): 零 ClassCastException，在原有实例上安全重画自定义位图
 * 4. QQ NT 通用头像控件层 (QQProAvatarView / VasAvatar): 泛型对象深度解包 (extractUinFromObject) + 容器 Overlay
 * 5. 个人资料卡层 (AvatarLayout / ProfileActivity): 精准限定受控 UIN，杜绝陌生人与相册串台
 * 6. NT 最近会话列表层 (RecentAvatarViewWrapper): 仅对真实头像容器生效，杜绝整行覆盖
 * 7. 解码器与数据服务层 (FaceDecoder / QQAvatarDataServiceImpl / IKernelAvatarService)
 */
public class CustomAvatarFeature extends BaseFeature {

    public static final String KEY = "feature_custom_avatar";
    private static final String TAG = "CustomAvatarFeature";
    public static final int ID_CUSTOM_AVATAR_TAG = 0x7E110041;
    public static final String TAG_OVERLAY_VIEW = "reactor_avatar_overlay";

    private static volatile CustomAvatarFeature sInstance = null;

    public CustomAvatarFeature() {
        sInstance = this;
    }

    public static CustomAvatarFeature getInstance() {
        if (sInstance == null) {
            sInstance = new CustomAvatarFeature();
        }
        return sInstance;
    }

    // 工业级 LRU 圆形位图内存池（固定上限 48 项）
    // 局部复用 Rect 实例，消除高频 120Hz 绘制路径中的 new Rect 内存抖动
    private static final ThreadLocal<Rect> sDrawRect = ThreadLocal.withInitial(Rect::new);

    private static final LruCache<String, Bitmap> circleBitmapCache = new LruCache<>(48);

    // 记录每个 UIN 已解码头像文件的物理修改时间戳，文件变动即刻自动失效重载
    private static final Map<String, Long> avatarLastModifiedMap = new java.util.concurrent.ConcurrentHashMap<>();

    // FaceDrawable 实例与目标 UIN 的弱引用安全绑定表（防内存泄漏，防 ClassCastException）
    private static final Map<Object, String> faceDrawableUinMap = Collections.synchronizedMap(new WeakHashMap<>());

    // Qzone 图片赋值防递归死循环守卫
    private static final ThreadLocal<Boolean> sIsSettingQzoneImage = new ThreadLocal<>();

    // [P1-03] ImageView 切面设图防递归死循环守卫 (彻底杜绝 StackOverflowError)
    private static final ThreadLocal<Boolean> sIsSettingCustomAvatar = ThreadLocal.withInitial(() -> Boolean.FALSE);

    // 全局防重入方法集合，杜绝多 ClassLoader 下核心 Hook 重复级联挂载
    private static final java.util.Set<Method> sHookedMethodSet = Collections.synchronizedSet(new java.util.HashSet<>());

    // QQ 进程核心 ClassLoader 句柄
    private static volatile ClassLoader sQQClassLoader = null;

    // 空间 OIDB 加密 Token 动态映射池 (k Token <=> UIN)
    private static final Map<String, String> sOidbTokenToUinMap = new java.util.concurrent.ConcurrentHashMap<>();

    public static void clearCircleCache() {
        circleBitmapCache.evictAll();
        faceDrawableUinMap.clear();
        avatarLastModifiedMap.clear();
        sOidbTokenToUinMap.clear();
        clearQqNativeCaches();
        clearQzoneNativeCaches();
        AppLogger.i(TAG, "已彻底清空 QQ 内部圆形头像内存缓存与映射");
    }

    private static void clearQzoneNativeCaches() {
        Context ctx = MainHook.getAppContext();
        if (ctx == null) return;
        AsyncTask.THREAD_POOL_EXECUTOR.execute(() -> {
            try {
                File cacheDir = ctx.getCacheDir();
                if (cacheDir != null) {
                    File[] qzoneDirs = {
                            new File(cacheDir, "qzone"),
                            new File(cacheDir, "image_manager_disk_cache"),
                            new File(cacheDir, "qzone_avatar"),
                            new File(ctx.getFilesDir(), "qzone")
                    };
                    for (File qDir : qzoneDirs) {
                        if (qDir.exists() && qDir.isDirectory()) {
                            File[] files = qDir.listFiles();
                            if (files != null) {
                                for (File f : files) {
                                    try {
                                        if (f.isFile() && f.length() < 1000000) {
                                            f.delete();
                                        }
                                    } catch (Exception ignored) { AppLogger.logOnce(TAG, "probe", ignored); }
                                }
                            }
                        }
                    }
                }
                AppLogger.d(TAG, "【异步清空 Qzone 本地头像磁盘与动态缓存完成】");
            } catch (Throwable t) {
                AppLogger.d(TAG, "clearQzoneNativeCaches 安全跳过: " + t.getMessage());
            }
        });
    }

    private static void clearQqNativeCaches() {
        ClassLoader cl = sQQClassLoader != null ? sQQClassLoader : MainHook.getClassLoader();
        if (cl == null) return;

        // 1. URLDrawable 全局内存池清空
        try {
            Class<?> ud = XposedHelpers.findClassIfExists("com.tencent.image.URLDrawable", cl);
            if (ud != null) {
                XposedHelpers.callStaticMethod(ud, "clearMemoryCache");
                AppLogger.i(TAG, "【成功清空 QQ 原生 URLDrawable 内存池】");
            }
        } catch (Exception e) {
            AppLogger.d(TAG, "clear URLDrawable 缓存跳过: " + e.getMessage());
        }

        // 2. FaceDecoder 全局缓存清空
        try {
            Class<?> fdClass = XposedHelpers.findClassIfExists("com.tencent.mobileqq.app.face.FaceDecoder", cl);
            if (fdClass != null) {
                for (Field f : fdClass.getDeclaredFields()) {
                    if (Modifier.isStatic(f.getModifiers())) {
                        f.setAccessible(true);
                        Object val = f.get(null);
                        if (val instanceof LruCache) {
                            ((LruCache<?, ?>) val).evictAll();
                            AppLogger.i(TAG, "【成功清空 FaceDecoder 静态 LruCache】" + f.getName());
                        } else if (val instanceof Map) {
                            ((Map<?, ?>) val).clear();
                        }
                    }
                }
            }
        } catch (Exception e) {
            AppLogger.d(TAG, "clear FaceDecoder 缓存跳过: " + e.getMessage());
        }

        // 3. QQAvatarDataServiceImpl 缓存清空
        try {
            Class<?> ads = XposedHelpers.findClassIfExists("com.tencent.mobileqq.avatar.api.impl.QQAvatarDataServiceImpl", cl);
            if (ads != null) {
                for (Field f : ads.getDeclaredFields()) {
                    if (Modifier.isStatic(f.getModifiers())) {
                        f.setAccessible(true);
                        Object val = f.get(null);
                        if (val instanceof LruCache) {
                            ((LruCache<?, ?>) val).evictAll();
                        } else if (val instanceof Map) {
                            ((Map<?, ?>) val).clear();
                        }
                    }
                }
            }
        } catch (Exception e) {
            AppLogger.d(TAG, "clear QQAvatarDataServiceImpl 缓存跳过: " + e.getMessage());
        }

        // 4. NT 原生 BitmapCache 及 AbsAvatarLoader / RecentContactInfo 静态缓存清空
        String[] ntCacheClasses = {
                "com.tencent.qqnt.avatar.impl.cache.BitmapCache",
                "com.tencent.qqnt.avatar.impl.core.AbsAvatarLoader",
                "com.tencent.mobileqq.activity.recent.RecentContactInfo"
        };
        for (String cName : ntCacheClasses) {
            try {
                Class<?> cls = XposedHelpers.findClassIfExists(cName, cl);
                if (cls != null) {
                    for (Field f : cls.getDeclaredFields()) {
                        if (Modifier.isStatic(f.getModifiers())) {
                            f.setAccessible(true);
                            Object val = f.get(null);
                            if (val instanceof LruCache) {
                                ((LruCache<?, ?>) val).evictAll();
                                AppLogger.i(TAG, "【成功清空 NT 静态 LruCache】" + cName + "#" + f.getName());
                            } else if (val instanceof Map) {
                                ((Map<?, ?>) val).clear();
                                AppLogger.i(TAG, "【成功清空 NT 静态 Map】" + cName + "#" + f.getName());
                            }
                        }
                    }
                }
            } catch (Exception e) {
                AppLogger.d(TAG, "clear " + cName + " 缓存跳过: " + e.getMessage());
            }
        }
    }

    private static void learnOidbToken(String url, String uin) {
        if (url == null || uin == null || !url.contains("b=oidb") || !url.contains("k=")) return;
        int kIdx = url.indexOf("k=");
        if (kIdx != -1) {
            String sub = url.substring(kIdx + 2);
            int end = sub.indexOf('&');
            String token = (end != -1) ? sub.substring(0, end) : sub;
            if (!token.isEmpty() && token.length() >= 6) {
                sOidbTokenToUinMap.put(token, uin);
                AppLogger.i(TAG, "【动态学习空间OIDB Token】Token=" + token + " <=> UIN=" + uin);
            }
        }
    }

    @Override
    public String getKey() {
        return KEY;
    }

    @Override
    public int getTitleRes() {
        return R.string.feature_custom_avatar_title;
    }

    @Override
    public int getDescRes() {
        return R.string.feature_custom_avatar_desc;
    }

    @Override
    public boolean isDefaultEnabled() {
        return true;
    }

    public static boolean isEnabledRuntime() {
        return RemoteConfigHelper.isModuleEnabled() && RemoteConfigHelper.isFeatureEnabled(KEY, true);
    }

    @Override
    public void onInit(ClassLoader cl) throws Throwable {
        sQQClassLoader = cl;
        warmUpNtCoreClassMappings(cl);
        UidUinHelper.init(cl);
        hookImageViewSafe(cl);
        hookBubbleMsgItemVB(cl);
        hookRecyclerView(cl);
        hookURLDrawable(cl);
        hookFaceDrawableSafe(cl);
        hookQQProAvatarView(cl);
        hookAioAvatarComponent(cl);
        hookNtAvatarFramework(cl);
        hookRecentChats(cl);
        hookProfileCardComponents(cl);
        hookProfileActivity(cl);
        hookKernelAvatarService(cl);
        hookAvatarDataService(cl);
        hookFaceDecoder(cl);
        hookRecentContactInfo(cl);
        hookMemberInfo(cl);
        hookListAdapters(cl);
        hookQzone(cl);
        hookLibra(cl);
        hookStUser(cl);
    }

    public static void onDynamicClassLoaderLoaded(ClassLoader cl) {
        if (cl == null) return;
        try {
            warmUpNtCoreClassMappings(cl);
            CustomAvatarFeature feature = getInstance();
            feature.hookImageViewSafe(cl);
            feature.hookBubbleMsgItemVB(cl);
            feature.hookRecyclerView(cl);
            feature.hookURLDrawable(cl);
            feature.hookNtAvatarFramework(cl);
            feature.hookLibra(cl);
            feature.hookQzone(cl);
            hookStUser(cl);
            feature.hookFaceDecoder(cl);
        } catch (Throwable t) {
            AppLogger.d(TAG, "onDynamicClassLoaderLoaded 安全跳过: " + t.getMessage());
        }
    }

    /**
     * 通用泛型对象解包工具：从各种复杂 NT 包装对象中安全萃取 UIN / UID
     */
    private static boolean isValidId(String s) {
        if (s == null) return false;
        s = s.trim();
        int len = s.length();
        if (len < 5 || len > 32) return false;
        return RemoteConfigHelper.isNumericUin(s) || RemoteConfigHelper.isNtUid(s);
    }

    private static final Field[] EMPTY_FIELDS = new Field[0];
    private static final Map<Class<?>, Field[]> sClassIdFieldsCache = new ConcurrentHashMap<>();
    private static final Map<Class<?>, Field[]> sClassNestedFieldsCache = new ConcurrentHashMap<>();
    private static final Map<Class<?>, Field[]> sClassUrlFieldsCache = new ConcurrentHashMap<>();

    private static final String[] DIRECT_ID_FIELD_NAMES = {
            "uin", "uid", "peerUin", "peerUid", "senderUin", "senderUid",
            "memberUin", "memberuin", "troopMemberUin", "userUin", "mUin", "curUin",
            "curFriendUin", "hostUin", "toUin", "to_uin", "targetUin", "cardUin", "key_uin", "qzone_uin"
    };

    private static final String[] NESTED_CONTAINER_FIELD_NAMES = {
            "contactInfo", "recentContactInfo", "info", "user", "userInfo", "cellUserInfo", "feedData",
            "item", "itemData", "data", "msgItem", "msgRecord"
    };

    private static final String[] URL_FIELD_NAMES = {
            "avatarUrl", "logo", "iconUrl", "url", "headUrl", "portrait"
    };

    /**
     * 针对 QQ NT 核心类建立静态反射映射缓存，消除运行期探测开销
     */
    private static void warmUpNtCoreClassMappings(ClassLoader cl) {
        if (cl == null) return;
        String[] coreClasses = {
                "com.tencent.qqnt.kernel.nativeinterface.RecentContactInfo",
                "com.tencent.qqnt.kernel.nativeinterface.MemberInfo",
                "com.tencent.qqnt.kernel.nativeinterface.StUser",
                "com.tencent.qqnt.kernel.nativeinterface.StFeedCellUserInfo",
                "com.tencent.qqnt.kernel.nativeinterface.MsgRecord",
                "com.tencent.qqnt.kernel.nativeinterface.Contact",
                "com.tencent.mobileqq.data.Friends",
                "com.tencent.mobileqq.data.TroopMemberInfo",
                "com.tencent.mobileqq.data.RecentUser",
                "com.tencent.mobileqq.data.Card",
                "com.tencent.mobileqq.activity.aio.SessionInfo"
        };
        for (String cName : coreClasses) {
            try {
                Class<?> clazz = XposedHelpers.findClassIfExists(cName, cl);
                if (clazz != null) {
                    Field[] fields = resolveClassIdFields(clazz);
                    sClassIdFieldsCache.put(clazz, fields);
                    Field[] nested = resolveNestedContainerFields(clazz);
                    sClassNestedFieldsCache.put(clazz, nested);
                }
            } catch (Throwable t) {
                AppLogger.d(TAG, "warmUpNtCoreClassMappings 预热跳过: " + cName + ", " + t.getMessage());
            }
        }
    }

    private static Field[] resolveClassIdFields(Class<?> clazz) {
        if (clazz == null || clazz == Object.class) return EMPTY_FIELDS;
        List<Field> matched = new ArrayList<>(2);
        Class<?> curr = clazz;
        while (curr != null && curr != Object.class) {
            for (String name : DIRECT_ID_FIELD_NAMES) {
                try {
                    Field f = curr.getDeclaredField(name);
                    f.setAccessible(true);
                    matched.add(f);
                } catch (NoSuchFieldException ignored) {
                }
            }
            if (!matched.isEmpty()) {
                break;
            }
            curr = curr.getSuperclass();
        }
        return matched.isEmpty() ? EMPTY_FIELDS : matched.toArray(new Field[0]);
    }

    private static Field[] resolveNestedContainerFields(Class<?> clazz) {
        if (clazz == null || clazz == Object.class) return EMPTY_FIELDS;
        List<Field> nested = new ArrayList<>(2);
        Class<?> curr = clazz;
        while (curr != null && curr != Object.class) {
            for (String name : NESTED_CONTAINER_FIELD_NAMES) {
                try {
                    Field f = curr.getDeclaredField(name);
                    f.setAccessible(true);
                    nested.add(f);
                } catch (NoSuchFieldException ignored) {
                }
            }
            if (!nested.isEmpty()) {
                break;
            }
            curr = curr.getSuperclass();
        }
        return nested.isEmpty() ? EMPTY_FIELDS : nested.toArray(new Field[0]);
    }

    /**
     * 极速 O(1) 提取 UIN / UID：
     * 彻底废弃 40+ 候选字段与 16 个 getter 的循环扫描及 depth+1 递归，建立 NT 核心类映射字典与 Class->Field 映射缓存
     */
    public static String extractRawIdFromObject(Object obj) {
        if (obj == null) return null;
        if (obj instanceof View || obj instanceof Context || obj instanceof Drawable || obj instanceof android.content.res.Resources) {
            return null;
        }

        if (obj instanceof String) {
            String str = ((String) obj).trim();
            if (isValidId(str)) return str;
            if (str.contains("_")) {
                String[] parts = str.split("_");
                for (String p : parts) {
                    p = p.trim();
                    if (isValidId(p)) return p;
                }
            }
            return null;
        }
        if (obj instanceof Number) {
            long val = ((Number) obj).longValue();
            if (val > 10000L && val < 4294967295L) {
                return String.valueOf(val);
            }
            return null;
        }

        String className = obj.getClass().getName();
        if (className.contains("RecentContactInfo")) {
            String id = extractIdFromRecentContactInfo(obj);
            if (id != null) {
                tryLearnAvatarUrl(obj, id);
                return id;
            }
        }
        if (className.contains("itemdata") || className.contains("RecentContactItem")) {
            Object recentInfo = extractRecentContactInfoFromItem(obj);
            if (recentInfo != null) {
                String id = extractIdFromRecentContactInfo(recentInfo);
                if (id != null) {
                    tryLearnAvatarUrl(obj, id);
                    return id;
                }
            }
        }

        Class<?> clazz = obj.getClass();
        Field[] idFields = sClassIdFieldsCache.get(clazz);
        if (idFields == null) {
            idFields = resolveClassIdFields(clazz);
            sClassIdFieldsCache.put(clazz, idFields);
        }

        for (Field f : idFields) {
            try {
                Object val = f.get(obj);
                if (val instanceof String) {
                    String str = ((String) val).trim();
                    if (isValidId(str)) {
                        tryLearnAvatarUrl(obj, str);
                        return str;
                    }
                } else if (val instanceof Number) {
                    long num = ((Number) val).longValue();
                    if (num > 10000L && num < 4294967295L) {
                        String str = String.valueOf(num);
                        tryLearnAvatarUrl(obj, str);
                        return str;
                    }
                }
            } catch (Exception e) {
                AppLogger.d(TAG, "extractRawIdFromObject 读取字段安全跳过: " + e.getMessage());
            }
        }

        // 仅当直接身份字段未命中时，单层检查已知容器字段（杜绝全对象图递归与多层下钻）
        Field[] nestedFields = sClassNestedFieldsCache.get(clazz);
        if (nestedFields == null) {
            nestedFields = resolveNestedContainerFields(clazz);
            sClassNestedFieldsCache.put(clazz, nestedFields);
        }

        for (Field nf : nestedFields) {
            try {
                Object sub = nf.get(obj);
                if (sub != null && sub != obj && !(sub instanceof View) && !(sub instanceof Context) && !(sub instanceof Drawable)) {
                    String extracted = extractRawIdFromObject(sub);
                    if (extracted != null) {
                        tryLearnAvatarUrl(obj, extracted);
                        return extracted;
                    }
                }
            } catch (Exception e) {
                AppLogger.d(TAG, "extractRawIdFromObject 读取嵌套容器安全跳过: " + e.getMessage());
            }
        }

        return null;
    }

    public static String extractRawIdFromObject(Object obj, int depth) {
        return extractRawIdFromObject(obj);
    }

    private static Object extractRecentContactInfoFromItem(Object obj) {
        if (obj == null) return null;
        Class<?> clazz = obj.getClass();
        // 1. 无参方法 s()
        try {
            Method mS = XposedHelpers.findMethodExactIfExists(clazz, "s");
            if (mS != null) {
                mS.setAccessible(true);
                Object res = mS.invoke(obj);
                if (res != null) return res;
            }
        } catch (Exception ignored) { AppLogger.logOnce(TAG, "probe", ignored); }
        try {
            for (Method m : clazz.getMethods()) {
                if ("s".equals(m.getName()) && m.getParameterTypes().length == 0) {
                    m.setAccessible(true);
                    Object res = m.invoke(obj);
                    if (res != null) return res;
                }
            }
        } catch (Exception ignored) { AppLogger.logOnce(TAG, "probe", ignored); }

        // 2. 字段 c
        try {
            Field fC = XposedHelpers.findFieldIfExists(clazz, "c");
            if (fC != null) {
                fC.setAccessible(true);
                Object val = fC.get(obj);
                if (val != null) {
                    if (val.getClass().getName().contains("RecentContactInfo")) {
                        return val;
                    }
                    try {
                        Field subC = XposedHelpers.findFieldIfExists(val.getClass(), "c");
                        if (subC != null) {
                            subC.setAccessible(true);
                            Object subVal = subC.get(val);
                            if (subVal != null && subVal.getClass().getName().contains("RecentContactInfo")) {
                                return subVal;
                            }
                        }
                    } catch (Exception ignored) { AppLogger.logOnce(TAG, "probe", ignored); }
                    return val;
                }
            }
        } catch (Exception ignored) { AppLogger.logOnce(TAG, "probe", ignored); }

        // 3. 查找类型为 RecentContactInfo 的字段
        Class<?> curr = clazz;
        while (curr != null && curr != Object.class) {
            for (Field f : curr.getDeclaredFields()) {
                if (f.getType().getName().contains("RecentContactInfo")) {
                    try {
                        f.setAccessible(true);
                        Object val = f.get(obj);
                        if (val != null) return val;
                    } catch (Exception ignored) { AppLogger.logOnce(TAG, "probe", ignored); }
                }
            }
            curr = curr.getSuperclass();
        }
        return null;
    }

    private static String extractIdFromRecentContactInfo(Object info) {
        if (info == null) return null;
        long peerUin = 0L;
        String peerUid = null;
        long senderUin = 0L;
        String senderUid = null;

        try {
            Field fPeerUin = XposedHelpers.findFieldIfExists(info.getClass(), "peerUin");
            if (fPeerUin != null) {
                fPeerUin.setAccessible(true);
                Object v = fPeerUin.get(info);
                if (v instanceof Number) peerUin = ((Number) v).longValue();
            }
        } catch (Exception ignored) { AppLogger.logOnce(TAG, "probe", ignored); }
        if (peerUin == 0L) {
            try {
                Method mPeerUin = XposedHelpers.findMethodExactIfExists(info.getClass(), "getPeerUin");
                if (mPeerUin != null) {
                    mPeerUin.setAccessible(true);
                    Object v = mPeerUin.invoke(info);
                    if (v instanceof Number) peerUin = ((Number) v).longValue();
                }
            } catch (Exception ignored) { AppLogger.logOnce(TAG, "probe", ignored); }
        }

        try {
            Field fPeerUid = XposedHelpers.findFieldIfExists(info.getClass(), "peerUid");
            if (fPeerUid != null) {
                fPeerUid.setAccessible(true);
                Object v = fPeerUid.get(info);
                if (v instanceof String) peerUid = (String) v;
            }
        } catch (Exception ignored) { AppLogger.logOnce(TAG, "probe", ignored); }
        if (peerUid == null) {
            try {
                Method mPeerUid = XposedHelpers.findMethodExactIfExists(info.getClass(), "getPeerUid");
                if (mPeerUid != null) {
                    mPeerUid.setAccessible(true);
                    Object v = mPeerUid.invoke(info);
                    if (v instanceof String) peerUid = (String) v;
                }
            } catch (Exception ignored) { AppLogger.logOnce(TAG, "probe", ignored); }
        }

        try {
            Field fSenderUin = XposedHelpers.findFieldIfExists(info.getClass(), "senderUin");
            if (fSenderUin != null) {
                fSenderUin.setAccessible(true);
                Object v = fSenderUin.get(info);
                if (v instanceof Number) senderUin = ((Number) v).longValue();
            }
        } catch (Exception ignored) { AppLogger.logOnce(TAG, "probe", ignored); }
        if (senderUin == 0L) {
            try {
                Method mSenderUin = XposedHelpers.findMethodExactIfExists(info.getClass(), "getSenderUin");
                if (mSenderUin != null) {
                    mSenderUin.setAccessible(true);
                    Object v = mSenderUin.invoke(info);
                    if (v instanceof Number) senderUin = ((Number) v).longValue();
                }
            } catch (Exception ignored) { AppLogger.logOnce(TAG, "probe", ignored); }
        }

        try {
            Field fSenderUid = XposedHelpers.findFieldIfExists(info.getClass(), "senderUid");
            if (fSenderUid != null) {
                fSenderUid.setAccessible(true);
                Object v = fSenderUid.get(info);
                if (v instanceof String) senderUid = (String) v;
            }
        } catch (Exception ignored) { AppLogger.logOnce(TAG, "probe", ignored); }
        if (senderUid == null) {
            try {
                Method mSenderUid = XposedHelpers.findMethodExactIfExists(info.getClass(), "getSenderUid");
                if (mSenderUid != null) {
                    mSenderUid.setAccessible(true);
                    Object v = mSenderUid.invoke(info);
                    if (v instanceof String) senderUid = (String) v;
                }
            } catch (Exception ignored) { AppLogger.logOnce(TAG, "probe", ignored); }
        }

        if (peerUin > 10000L && peerUid != null && !peerUid.isEmpty()) {
            UidUinHelper.bindUinAndUid(String.valueOf(peerUin), peerUid);
        }
        if (senderUin > 10000L && senderUid != null && !senderUid.isEmpty()) {
            UidUinHelper.bindUinAndUid(String.valueOf(senderUin), senderUid);
        }

        if (peerUin > 10000L) return String.valueOf(peerUin);
        if (peerUid != null && isValidId(peerUid)) return peerUid;
        return null;
    }

    private static void tryLearnAvatarUrl(Object obj, String uin) {
        if (obj == null || uin == null) return;
        Class<?> clazz = obj.getClass();
        Field[] urlFields = sClassUrlFieldsCache.get(clazz);
        if (urlFields == null) {
            List<Field> matched = new ArrayList<>(1);
            Class<?> curr = clazz;
            while (curr != null && curr != Object.class) {
                for (String name : URL_FIELD_NAMES) {
                    try {
                        Field f = curr.getDeclaredField(name);
                        f.setAccessible(true);
                        matched.add(f);
                    } catch (NoSuchFieldException ignored) {
                    }
                }
                if (!matched.isEmpty()) break;
                curr = curr.getSuperclass();
            }
            urlFields = matched.isEmpty() ? EMPTY_FIELDS : matched.toArray(new Field[0]);
            sClassUrlFieldsCache.put(clazz, urlFields);
        }

        for (Field f : urlFields) {
            try {
                Object u = f.get(obj);
                if (u instanceof String) {
                    learnOidbToken((String) u, uin);
                }
            } catch (Exception e) {
                AppLogger.d(TAG, "tryLearnAvatarUrl 读取URL安全跳过: " + e.getMessage());
            }
        }
    }

    private static String extractUinFromObject(Object obj) {
        String rawId = extractRawIdFromObject(obj);
        if (rawId != null && RemoteConfigHelper.getCustomAvatarPath(rawId) != null) {
            return rawId;
        }
        return null;
    }

    private static String getUinFromIntent(Intent it) {
        if (it == null) return null;
        String[] intentKeys = {
                "uin", "to_uin", "key_uin", "targetUin", "cardUin", "toUin",
                "qzone_uin", "hostUin", "host_uin", "user_uin", "target_uin", "current_uin"
        };
        for (String k : intentKeys) {
            try {
                String u = it.getStringExtra(k);
                if (u != null && isValidId(u)) {
                    return u.trim();
                }
            } catch (Exception e) {
                // 试探Intent键
            }
            try {
                long u = it.getLongExtra(k, 0L);
                if (u > 10000L) {
                    return String.valueOf(u);
                }
            } catch (Exception e) {
                // 试探Intent数值
            }
        }
        try {
            Object aio = it.getParcelableExtra("AllInOne");
            if (aio != null) {
                String u = extractRawIdFromObject(aio);
                if (u != null) return u;
            }
        } catch (Throwable t) {
            AppLogger.d(TAG, "AllInOne读取安全跳过: " + t.getMessage());
        }
        if (it.getExtras() != null) {
            for (String k : it.getExtras().keySet()) {
                Object val = it.getExtras().get(k);
                String extracted = extractRawIdFromObject(val);
                if (extracted != null) return extracted;
            }
        }
        return null;
    }

    public static Activity getActivityFromContext(Context context) {
        Context cur = context;
        while (cur instanceof android.content.ContextWrapper) {
            if (cur instanceof Activity) {
                return (Activity) cur;
            }
            cur = ((android.content.ContextWrapper) cur).getBaseContext();
        }
        return null;
    }

    /**
     * 递归清除整棵子树的受控 Tag ([P1-01])
     */
    public static void clearTagRecursively(View v, int tagKey) {
        if (v == null) return;
        v.setTag(tagKey, null);
        if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            int count = vg.getChildCount();
            for (int i = 0; i < count; i++) {
                clearTagRecursively(vg.getChildAt(i), tagKey);
            }
        }
    }

    /**
     * 头像控件物理特征判定 ([P0-01])：
     * 匹配物理特征：ImageView 实例，宽度/高度在 35dp~55dp 范围内（通过 getLayoutParams() 或 getWidth()），或类名包含 Avatar / ImageView / Round
     */
    private static boolean isAvatarPhysicalMatch(View v) {
        if (!(v instanceof ImageView)) return false;
        ImageView iv = (ImageView) v;
        String cls = iv.getClass().getName();
        if (cls.contains("Badge") || cls.contains("Vip") || cls.contains("Level")
                || cls.contains("Arrow") || cls.contains("Status") || cls.contains("Icon")) {
            return false;
        }
        if (cls.contains("Avatar") || cls.contains("Round") || cls.contains("Face") || cls.contains("Head")) {
            return true;
        }

        float density = 3.0f;
        try {
            Resources res = iv.getResources();
            if (res != null) {
                density = res.getDisplayMetrics().density;
            }
        } catch (Throwable ignored) { AppLogger.logOnce(TAG, "probe", ignored); }
        int minPx = (int) (32 * density);
        int maxPx = (int) (58 * density);

        int w = iv.getWidth();
        int h = iv.getHeight();
        if (w >= minPx && w <= maxPx && (h <= 0 || (h >= minPx && h <= maxPx))) {
            return true;
        }
        ViewGroup.LayoutParams lp = iv.getLayoutParams();
        if (lp != null) {
            int lpW = lp.width;
            int lpH = lp.height;
            if (lpW >= minPx && lpW <= maxPx && (lpH <= 0 || (lpH >= minPx && lpH <= maxPx))) {
                return true;
            }
        }
        return cls.contains("ImageView");
    }

    /**
     * 在指定视图树中根据物理特征递归查找头像 ImageView
     */
    private static ImageView findAvatarImageView(View root) {
        if (root == null) return null;
        if (root instanceof ImageView) {
            if (isAvatarPhysicalMatch(root)) {
                return (ImageView) root;
            }
        }
        if (root instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) root;
            ImageView bestSizeMatch = null;
            ImageView bestNameMatch = null;
            ImageView fallback = null;
            for (View child : findAllViews(vg)) {
                if (child instanceof ImageView) {
                    ImageView iv = (ImageView) child;
                    String cls = iv.getClass().getName();
                    if (cls.contains("Badge") || cls.contains("Vip") || cls.contains("Level")
                            || cls.contains("Arrow") || cls.contains("Status") || cls.contains("Icon")) {
                        continue;
                    }
                    if (cls.contains("Avatar") || cls.contains("Round") || cls.contains("Face") || cls.contains("Head")) {
                        return iv;
                    }
                    float density = 3.0f;
                    try {
                        Resources res = iv.getResources();
                        if (res != null) density = res.getDisplayMetrics().density;
                    } catch (Throwable ignored) { AppLogger.logOnce(TAG, "probe", ignored); }
                    int minPx = (int) (32 * density);
                    int maxPx = (int) (58 * density);
                    int w = iv.getWidth();
                    ViewGroup.LayoutParams lp = iv.getLayoutParams();
                    int lpW = (lp != null) ? lp.width : 0;
                    if ((w >= minPx && w <= maxPx) || (lpW >= minPx && lpW <= maxPx)) {
                        if (bestSizeMatch == null) bestSizeMatch = iv;
                    } else if (cls.contains("ImageView")) {
                        if (bestNameMatch == null) bestNameMatch = iv;
                    } else {
                        if (fallback == null) fallback = iv;
                    }
                }
            }
            if (bestSizeMatch != null) return bestSizeMatch;
            if (bestNameMatch != null) return bestNameMatch;
            if (fallback != null) return fallback;
        }
        return null;
    }

    private static final java.util.Set<Class<?>> sCanvasHookedClasses = Collections.synchronizedSet(new java.util.HashSet<>());

    private static void ensureDispatchDrawHooked(Class<?> clazz) {
        if (clazz == null || clazz == ViewGroup.class || clazz == View.class) return;
        if (!sCanvasHookedClasses.add(clazz)) return;
        try {
            Method m = XposedHelpers.findMethodExactIfExists(clazz, "dispatchDraw", Canvas.class);
            if (m == null) {
                m = XposedHelpers.findMethodExactIfExists(clazz, "onDraw", Canvas.class);
            }
            if (m != null && sHookedMethodSet.add(m)) {
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                        if (!isEnabledRuntime()) return;
                        View v = (View) param.thisObject;
                        Object tag = v.getTag(ID_CUSTOM_AVATAR_TAG);
                        if (tag instanceof String) {
                            String targetId = (String) tag;
                            String customPath = RemoteConfigHelper.getCustomAvatarPath(targetId);
                            if (customPath != null) {
                                Bitmap bm = getOrCreateCircleBitmap(targetId, customPath);
                                if (bm != null && param.args != null && param.args.length > 0 && param.args[0] instanceof Canvas) {
                                    Canvas canvas = (Canvas) param.args[0];
                                    int w = v.getWidth();
                                    int h = v.getHeight();
                                    if (w > 0 && h > 0) {
                                        Rect r = sDrawRect.get();
                                        r.set(0, 0, w, h);
                                        canvas.drawBitmap(bm, null, r, null);
                                    }
                                }
                            }
                        }
                    }
                });
            }
        } catch (Throwable t) {
            AppLogger.d(TAG, "ensureDispatchDrawHooked 安全跳过: " + clazz.getName() + ", " + t.getMessage());
        }
    }

    /**
     * 核心辅助：为头像宿主容器设置自定义头像 ([P1-02] 彻底废除滚动生命周期内的 addView/removeView，保障 120Hz)
     */
    private static boolean hasCustomAvatarTagRecursively(View root) {
        if (root == null) return false;
        if (root.getTag(ID_CUSTOM_AVATAR_TAG) != null
                || root.getTag(com.emoji.reactor.util.QQConstants.ID_CUSTOM_AVATAR_TAG) != null) {
            return true;
        }
        if (root instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) root;
            for (int i = 0; i < vg.getChildCount(); i++) {
                if (hasCustomAvatarTagRecursively(vg.getChildAt(i))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static void clearCustomAvatarViewsRecursively(View v) {
        if (v == null) return;
        boolean hadTag = v.getTag(ID_CUSTOM_AVATAR_TAG) != null
                || v.getTag(com.emoji.reactor.util.QQConstants.ID_CUSTOM_AVATAR_TAG) != null;
        if (hadTag) {
            v.setTag(ID_CUSTOM_AVATAR_TAG, null);
            v.setTag(com.emoji.reactor.util.QQConstants.ID_CUSTOM_AVATAR_TAG, null);
            if (v instanceof ImageView) {
                ((ImageView) v).setImageDrawable(null);
            }
            v.postInvalidate();
        }
        if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                clearCustomAvatarViewsRecursively(vg.getChildAt(i));
            }
        }
    }

    private static void applyOverlayToContainer(ViewGroup vg, String targetId, Bitmap circleBm) {
        if (vg == null) return;

        if (targetId == null || circleBm == null) {
            // 未命中受控目标或一键复原，先检查并定向清空残留位图与状态Tag，再触发重绘 ([P1-01])
            if (hasCustomAvatarTagRecursively(vg)) {
                clearCustomAvatarViewsRecursively(vg);
            }
            return;
        }

        // [P1-01 状态机严格时序]：先清容器历史残余，再为目标打标设图，杜绝自身抹杀
        clearTagRecursively(vg, ID_CUSTOM_AVATAR_TAG);
        clearTagRecursively(vg, com.emoji.reactor.util.QQConstants.ID_CUSTOM_AVATAR_TAG);

        vg.setTag(ID_CUSTOM_AVATAR_TAG, targetId);

        // 查找目标容器既有头像 ImageView 直接设图，绝不在滚动生命周期内 addView/removeView
        ImageView avatarIv = findAvatarImageView(vg);
        if (avatarIv != null) {
            avatarIv.setTag(ID_CUSTOM_AVATAR_TAG, targetId);
            avatarIv.setImageBitmap(circleBm);
            avatarIv.postInvalidate();
        } else {
            // 若无子 ImageView 则由 dispatchDraw 纯 Canvas 绘制，绝不改变视图树拓扑
            ensureDispatchDrawHooked(vg.getClass());
            vg.postInvalidate();
        }
    }

    private static View unpackView(Object obj) {
        if (obj == null) return null;
        if (obj instanceof View) return (View) obj;
        try {
            if (obj.getClass().getName().contains("Lazy")) {
                Object val = XposedHelpers.callMethod(obj, "getValue");
                if (val instanceof View) return (View) val;
            } else {
                Method getValueMethod = XposedHelpers.findMethodExactIfExists(obj.getClass(), "getValue");
                if (getValueMethod != null) {
                    getValueMethod.setAccessible(true);
                    Object val = getValueMethod.invoke(obj);
                    if (val instanceof View) return (View) val;
                }
            }
        } catch (Exception e) {
            AppLogger.d(TAG, "unpackView 安全跳过: " + e.getMessage());
        }
        return null;
    }

    private static List<View> findAllViews(View root) {
        List<View> list = new ArrayList<>();
        collectViews(root, list);
        return list;
    }

    private static void collectViews(View root, List<View> out) {
        if (root == null) return;
        out.add(root);
        if (root instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) root;
            for (int i = 0; i < vg.getChildCount(); i++) {
                collectViews(vg.getChildAt(i), out);
            }
        }
    }

    private static List<ImageView> findAllImageViews(View root) {
        List<ImageView> list = new ArrayList<>();
        collectImageViews(root, list);
        return list;
    }

    private static void collectImageViews(View root, List<ImageView> out) {
        if (root == null) return;
        if (root instanceof ImageView) {
            out.add((ImageView) root);
        }
        if (root instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) root;
            for (int i = 0; i < vg.getChildCount(); i++) {
                collectImageViews(vg.getChildAt(i), out);
            }
        }
    }

    /**
     * 终极核武器防线 1：URLDrawable 全局底层网络请求拦截与重定向（攻克 Qzone 空间头像、动态流及全场景网络头像）
     */
    private void hookURLDrawable(ClassLoader cl) {
        try {
            Class<?> urlDrawableClass = XposedHelpers.findClassIfExists("com.tencent.image.URLDrawable", cl);
            if (urlDrawableClass == null) return;

            XC_MethodHook urlHook = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                    if (!isEnabledRuntime()) return;
                    if (param.args == null || param.args.length == 0) return;

                    Object arg0 = param.args[0];
                    String urlStr = null;
                    if (arg0 instanceof String) {
                        urlStr = (String) arg0;
                    } else if (arg0 instanceof URL) {
                        urlStr = ((URL) arg0).toString();
                    }
                    if (urlStr == null || urlStr.isEmpty()) return;

                    // 头像特征前置过滤：包含官方头像特征域名或路径，严禁拦截聊天普通图片
                    boolean isAvatarUrl = urlStr.contains("qlogo") || urlStr.contains("avatar") || urlStr.contains("head") || urlStr.contains("face");
                    boolean isChatPic = urlStr.contains("gchatpic") || urlStr.contains("c2cpic") 
                            || urlStr.contains("chatthumb") || urlStr.contains("offpic");
                    if (!isAvatarUrl || isChatPic) return;

                    // 检查 URL 是否包含受控账号 (UIN 或 UID) 或标准头像域名特征
                    for (String uin : RemoteConfigHelper.getAllConfiguredUins()) {
                        String uid = UidUinHelper.getUidFromUin(uin);
                        boolean matches = urlStr.contains(uin) || (uid != null && !uid.isEmpty() && urlStr.contains(uid));
                        if (!matches && !sOidbTokenToUinMap.isEmpty()) {
                            for (Map.Entry<String, String> tokenEntry : sOidbTokenToUinMap.entrySet()) {
                                if (uin.equals(tokenEntry.getValue()) && urlStr.contains(tokenEntry.getKey())) {
                                    matches = true;
                                    break;
                                }
                            }
                        }
                        if (matches) {
                            String customPath = RemoteConfigHelper.getCustomAvatarPath(uin);
                            if (customPath != null) {
                                File f = new File(customPath);
                                if (f.exists() && f.length() > 0) {
                                    // 协议级重定向为纯净本地文件 URI (严禁携带 ?t= 参数，防底层解析报 FileNotFoundException)
                                    String localUri = "file://" + customPath;
                                    if (arg0 instanceof String) {
                                        param.args[0] = localUri;
                                    } else {
                                        param.args[0] = new URL("file", "", customPath);
                                    }
                                    AppLogger.i(TAG, "【URLDrawable重定向成功】UIN=" + uin + " -> " + localUri);
                                    return;
                                }
                            }
                        }
                    }
                }
            };

            int count = 0;
            for (Method m : urlDrawableClass.getDeclaredMethods()) {
                if ("getDrawable".equals(m.getName()) && m.getParameterTypes().length >= 1) {
                    Class<?> firstParam = m.getParameterTypes()[0];
                    if ((firstParam == String.class || firstParam == URL.class) && sHookedMethodSet.add(m)) {
                        XposedBridge.hookMethod(m, urlHook);
                        count++;
                    }
                }
            }
            AppLogger.i(TAG, "已成功挂载 URLDrawable 全局网络头像重定向探针 (方法数: " + count + ")！");
        } catch (Throwable t) {
            AppLogger.d(TAG, "hookURLDrawable 异常: " + t.getMessage());
        }
    }

    /**
     * 终极防线 2：FaceDrawable 安全绘制拦截 (零 ClassCastException，直接在其 draw 方法上重画)
     */
    private void hookFaceDrawableSafe(ClassLoader cl) {
        try {
            Class<?> faceDrawableClass = XposedHelpers.findClassIfExists(
                    "com.tencent.mobileqq.app.face.FaceDrawable", cl);
            if (faceDrawableClass == null) return;

            // 1. 工厂方法嗅探与绑定：只记录实例与 UIN 的对应关系，绝不篡改返回类型！
            XC_MethodHook factoryHook = new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                    if (!isEnabledRuntime()) return;
                    Object result = param.getResult();
                    if (result == null || param.args == null || param.args.length == 0) return;

                    for (Object arg : param.args) {
                        String uin = extractUinFromObject(arg);
                        if (uin != null) {
                            faceDrawableUinMap.put(result, uin);
                            return;
                        }
                    }
                }
            };

            for (Method m : faceDrawableClass.getDeclaredMethods()) {
                if ((m.getName().contains("Face") || m.getName().contains("Avatar"))
                        && Drawable.class.isAssignableFrom(m.getReturnType())) {
                    XposedBridge.hookMethod(m, factoryHook);
                }
            }

            // 2. 绘制层拦截：在原生的 draw(Canvas) 触发时，直接重绘自定义位图并短路跳过原图绘制！
            Method drawMethod = XposedHelpers.findMethodExactIfExists(faceDrawableClass, "draw", Canvas.class);
            if (drawMethod != null) {
                XposedBridge.hookMethod(drawMethod, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                        if (!isEnabledRuntime()) return;
                        Object instance = param.thisObject;
                        String uin = faceDrawableUinMap.get(instance);
                        if (uin == null) return;

                        String customPath = RemoteConfigHelper.getCustomAvatarPath(uin);
                        if (customPath == null) return;

                        Bitmap circleBm = getOrCreateCircleBitmap(uin, customPath);
                        if (circleBm == null) return;

                        Canvas canvas = (Canvas) param.args[0];
                        if (canvas != null && instance instanceof Drawable) {
                            Rect bounds = ((Drawable) instance).getBounds();
                            if (bounds != null && bounds.width() > 0 && bounds.height() > 0) {
                                canvas.drawBitmap(circleBm, null, bounds, null);
                                param.setResult(null); // 安全截断原生绘制，零异常风险！
                            }
                        }
                    }
                });
            }
            AppLogger.i(TAG, "已成功挂载 FaceDrawable 安全绘制与绑定探针！");
        } catch (Throwable t) {
            AppLogger.d(TAG, "hookFaceDrawableSafe 异常: " + t.getMessage());
        }
    }

    /**
     * 终极防线 3：QQProAvatarView 全量泛型解包与 Overlay 挂载（攻克好友列表、群成员、会话列表）
     */
    private void hookQQProAvatarView(ClassLoader cl) {
        String[] viewClasses = {
                "com.tencent.mobileqq.proavatar.QQProAvatarView",
                "com.tencent.mobileqq.proavatar.QQProAvatarLayerImageView",
                "com.tencent.mobileqq.vas.avatar.VasAvatar",
                "com.tencent.mobileqq.avatar.dynamicavatar.DynamicAvatarView"
        };

        XC_MethodHook setImageHook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                if (Boolean.TRUE.equals(sIsSettingCustomAvatar.get())) return;
                if (!isEnabledRuntime()) return;
                Object thisObj = param.thisObject;
                if (!(thisObj instanceof View)) return;
                View v = (View) thisObj;
                Object tag = v.getTag(ID_CUSTOM_AVATAR_TAG);
                if (tag == null) {
                    // Tag 为 null 时彻底放行
                    return;
                }
                if (tag instanceof String) {
                    String targetId = (String) tag;
                    String customPath = RemoteConfigHelper.getCustomAvatarPath(targetId);
                    if (customPath != null) {
                        Bitmap circleBm = getOrCreateCircleBitmap(targetId, customPath);
                        if (circleBm != null) {
                            sIsSettingCustomAvatar.set(Boolean.TRUE);
                            try {
                                if ("setImageBitmap".equals(param.method.getName())) {
                                    param.args[0] = circleBm;
                                } else if ("setImageDrawable".equals(param.method.getName())) {
                                    param.args[0] = new BitmapDrawable(v.getResources(), circleBm);
                                }
                            } finally {
                                sIsSettingCustomAvatar.remove();
                            }
                        }
                    }
                }
            }
        };

        for (String clsName : viewClasses) {
            try {
                Class<?> clazz = XposedHelpers.findClassIfExists(clsName, cl);
                if (clazz == null) continue;

                for (Method m : clazz.getMethods()) {
                    String mName = m.getName();
                    if ("setImageDrawable".equals(mName) && m.getParameterTypes().length == 1 && Drawable.class.isAssignableFrom(m.getParameterTypes()[0])) {
                        if (sHookedMethodSet.add(m)) {
                            XposedBridge.hookMethod(m, setImageHook);
                        }
                    } else if ("setImageBitmap".equals(mName) && m.getParameterTypes().length == 1 && Bitmap.class.isAssignableFrom(m.getParameterTypes()[0])) {
                        if (sHookedMethodSet.add(m)) {
                            XposedBridge.hookMethod(m, setImageHook);
                        }
                    }
                }
                for (Method m : clazz.getDeclaredMethods()) {
                    String mName = m.getName();
                    if ("setImageDrawable".equals(mName) && m.getParameterTypes().length == 1 && Drawable.class.isAssignableFrom(m.getParameterTypes()[0])) {
                        if (sHookedMethodSet.add(m)) {
                            XposedBridge.hookMethod(m, setImageHook);
                        }
                    } else if ("setImageBitmap".equals(mName) && m.getParameterTypes().length == 1 && Bitmap.class.isAssignableFrom(m.getParameterTypes()[0])) {
                        if (sHookedMethodSet.add(m)) {
                            XposedBridge.hookMethod(m, setImageHook);
                        }
                    }
                }

                XC_MethodHook viewMethodHook = new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                        if (!isEnabledRuntime()) return;
                        Object target = param.thisObject;
                        if (!(target instanceof View)) return;
                        View v = (View) target;

                        String rawId = null;
                        if (param.args != null) {
                            for (Object arg : param.args) {
                                rawId = extractRawIdFromObject(arg);
                                if (rawId != null) break;
                            }
                        }
                        if (rawId == null) {
                            rawId = extractRawIdFromObject(target);
                        }

                        if (rawId != null) {
                            String customPath = RemoteConfigHelper.getCustomAvatarPath(rawId);
                            if (customPath != null) {
                                Bitmap circleBm = getOrCreateCircleBitmap(rawId, customPath);
                                if (circleBm != null) {
                                    if (v instanceof ViewGroup) {
                                        applyOverlayToContainer((ViewGroup) v, rawId, circleBm);
                                        AppLogger.i(TAG, "【QQProAvatarView容器覆盖成功】ID=" + rawId);
                                    } else if (v instanceof ImageView) {
                                        v.setTag(ID_CUSTOM_AVATAR_TAG, rawId);
                                        ((ImageView) v).setImageBitmap(circleBm);
                                        AppLogger.i(TAG, "【QQProAvatarView ImageView赋值成功】ID=" + rawId);
                                    }
                                    return;
                                }
                            } else {
                                // 视图复用清理：该视图被复用给普通未配置好友，彻底隐藏清除并清空残留位图！
                                if (v instanceof ViewGroup) {
                                    applyOverlayToContainer((ViewGroup) v, null, null);
                                } else if (v instanceof ImageView) {
                                    v.setTag(ID_CUSTOM_AVATAR_TAG, null);
                                    ((ImageView) v).setImageDrawable(null);
                                }
                            }
                        } else {
                            // [P1-1 修复] rawId 提取失败（QQ 版本变动字段改名等）时清理残留 Tag，防幽灵串图。
                            // viewMethodHook 仅挂在数据绑定方法（y/z/load/bind/update/setAvatar/setFace），
                            // dispatchDraw 等绘制方法由 canvasDrawHook 单独处理并 continue 跳过，故此处清理安全。
                            Object staleTag = v.getTag(ID_CUSTOM_AVATAR_TAG);
                            if (staleTag != null) {
                                v.setTag(ID_CUSTOM_AVATAR_TAG, null);
                                if (v instanceof ViewGroup) {
                                    applyOverlayToContainer((ViewGroup) v, null, null);
                                } else if (v instanceof ImageView) {
                                    ((ImageView) v).setImageDrawable(null);
                                }
                                AppLogger.d(TAG, "【QQProAvatarView rawId提取失败清理残留Tag】防幽灵串图");
                            }
                        }
                    }
                };

                if ("com.tencent.mobileqq.proavatar.QQProAvatarView".equals(clsName)) {
                    for (Method m : clazz.getDeclaredMethods()) {
                        AppLogger.d(TAG, "QQProAvatarView方法: " + m.getName() + " " + java.util.Arrays.toString(m.getParameterTypes()));
                    }
                }

                XC_MethodHook canvasDrawHook = new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                        if (!isEnabledRuntime()) return;
                        View v = (View) param.thisObject;
                        Object tag = v.getTag(ID_CUSTOM_AVATAR_TAG);
                        if (tag instanceof String) {
                            String targetId = (String) tag;
                            String customPath = RemoteConfigHelper.getCustomAvatarPath(targetId);
                            if (customPath != null) {
                                Bitmap bm = getOrCreateCircleBitmap(targetId, customPath);
                                if (bm != null && param.args != null && param.args.length > 0 && param.args[0] instanceof Canvas) {
                                    Canvas canvas = (Canvas) param.args[0];
                                    int w = v.getWidth();
                                    int h = v.getHeight();
                                    if (w > 0 && h > 0) {
                                        Rect r = sDrawRect.get();
                                        r.set(0, 0, w, h);
                                        canvas.drawBitmap(bm, null, r, null);
                                    }
                                }
                            }
                        }
                    }
                };

                for (Method m : clazz.getDeclaredMethods()) {
                    String mName = m.getName();
                    // [P1-03 回写覆盖修复·核心] canvasDrawHook 必须同时挂 dispatchDraw/onDraw/draw。
                    // 原 implementation 仅挂 dispatchDraw，但 QQProAvatarView/QQProAvatarLayerImageView 用 onDraw 绘制头像 drawable，
                    // 且 QQ 异步头像加载回写时用重写的自定义设图方法（绕过父类 setImageBitmap/setImageDrawable，imgHook 拦不到），
                    // 导致 bindHook 设的自定义图被 QQ 原图覆盖（用户看到"一瞬间自定义头像→改回原图"）。
                    // 在 onDraw/draw 后据 Tag 重画自定义图，是唯一可靠的兜底覆盖。
                    if ("dispatchDraw".equals(mName) || "onDraw".equals(mName) || "draw".equals(mName)) {
                        if (m.getParameterTypes().length == 1 && m.getParameterTypes()[0] == Canvas.class) {
                            XposedBridge.hookMethod(m, canvasDrawHook);
                        }
                        continue;
                    }
                    if (mName.equals("onMeasure") || mName.equals("onLayout") || mName.equals("onDraw")
                            || mName.equals("draw") || mName.equals("layout")
                            || mName.equals("onTouchEvent") || mName.equals("dispatchTouchEvent") || mName.equals("onSizeChanged")
                            || mName.equals("onWindowVisibilityChanged") || mName.equals("onAttachedToWindow") || mName.equals("onDetachedFromWindow")) {
                        continue;
                    }
                    boolean isTargetMethod = "y".equals(mName) || "z".equals(mName)
                            || mName.contains("load") || mName.contains("bind")
                            || mName.contains("update") || mName.contains("setAvatar")
                            || mName.contains("setFace");
                    if (isTargetMethod && m.getParameterTypes().length > 0) {
                        XposedBridge.hookMethod(m, viewMethodHook);
                    }
                }
                AppLogger.i(TAG, "已成功挂载 " + clsName + " 全量泛型解包与画布绘制探针！");
            } catch (Throwable t) {
                AppLogger.d(TAG, "hookQQProAvatarView 降级: " + clsName + ", " + t.getMessage());
            }
        }
    }

    /**
     * 防线 4：聊天气泡组件全方位深度接管 (AIOAvatarContentComponent)
     */
    private void hookAioAvatarComponent(ClassLoader cl) {
        try {
            Class<?> avatarCompClass = XposedHelpers.findClassIfExists(
                    "com.tencent.mobileqq.aio.msglist.holder.component.avatar.AIOAvatarContentComponent", cl);
            if (avatarCompClass == null) return;

            XC_MethodHook bindHook = new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                    if (!isEnabledRuntime()) return;
                    Object comp = param.thisObject;
                    if (comp == null) return;

                    String uinStr = null;
                    String uidStr = null;

                    // 1. 优先从字段 i (AIOMsgItem) 中提取 MsgRecord (QQ NT 标准架构)
                    try {
                        Field fI = XposedHelpers.findFieldIfExists(comp.getClass(), "i");
                        Object msgItem = fI != null ? fI.get(comp) : null;
                        if (msgItem == null && param.args != null) {
                            for (Object arg : param.args) {
                                if (arg != null && arg.getClass().getName().contains("AIOMsgItem")) {
                                    msgItem = arg;
                                    break;
                                }
                            }
                        }
                        if (msgItem != null) {
                            Object msgRecord = null;
                            try {
                                msgRecord = XposedHelpers.callMethod(msgItem, "getMsgRecord");
                            } catch (Exception e1) {
                                try {
                                    msgRecord = XposedHelpers.getObjectField(msgItem, "msgRecord");
                                } catch (Exception e2) {
                                    AppLogger.d(TAG, "从msgItem获取msgRecord安全跳过: " + e2.getMessage());
                                }
                            }
                            if (msgRecord != null) {
                                try {
                                    long uin = XposedHelpers.getLongField(msgRecord, "senderUin");
                                    if (uin > 10000L) {
                                        uinStr = String.valueOf(uin);
                                    } else {
                                        uinStr = null;
                                    }
                                } catch (Exception ignored) {
                                    uinStr = null;
                                }
                                try {
                                    Object uid = XposedHelpers.getObjectField(msgRecord, "senderUid");
                                    if (uid instanceof String && !((String) uid).isEmpty()) {
                                        uidStr = (String) uid;
                                    }
                                } catch (Exception ignored) {
                                }
                            }
                        }
                    } catch (Exception e) {
                        AppLogger.d(TAG, "从AIOMsgItem提取UIN/UID安全跳过: " + e.getMessage());
                    }

                    // 2. 字段 D 与 E 兜底探测
                    if (uinStr == null) {
                        try {
                            Object d = XposedHelpers.getObjectField(comp, "D");
                            if (d instanceof String && !((String) d).isEmpty()) uinStr = (String) d;
                        } catch (Exception ignored) {
                        }
                    }
                    if (uidStr == null) {
                        try {
                            Object e = XposedHelpers.getObjectField(comp, "E");
                            if (e instanceof String && !((String) e).isEmpty()) uidStr = (String) e;
                        } catch (Exception ignored) {
                        }
                    }

                    // 3. 从方法参数兜底解包
                    if (uinStr == null && param.args != null) {
                        for (Object arg : param.args) {
                            uinStr = extractUinFromObject(arg);
                            if (uinStr != null) break;
                        }
                    }

                    if (uinStr != null && uidStr != null) {
                        UidUinHelper.bindUinAndUid(uinStr, uidStr);
                    }

                    String targetId = (uinStr != null) ? uinStr : uidStr;
                    if (targetId == null) return;

                    // 4. 定位头像视图：优先 z1()，次选字段 f (CommonImageView)，再选 y1()、B1()、h
                    View avatarView = null;
                    try {
                        Method mZ1 = XposedHelpers.findMethodExactIfExists(comp.getClass(), "z1");
                        if (mZ1 != null) {
                            mZ1.setAccessible(true);
                            avatarView = unpackView(mZ1.invoke(comp));
                        }
                    } catch (Exception ignored) {
                    }
                    if (avatarView == null) {
                        try {
                            Field fF = XposedHelpers.findFieldIfExists(comp.getClass(), "f");
                            if (fF != null) {
                                fF.setAccessible(true);
                                avatarView = unpackView(fF.get(comp));
                            }
                        } catch (Exception ignored) {
                        }
                    }
                    if (avatarView == null) {
                        try {
                            Method mY1 = XposedHelpers.findMethodExactIfExists(comp.getClass(), "y1");
                            if (mY1 != null) {
                                mY1.setAccessible(true);
                                avatarView = unpackView(mY1.invoke(comp));
                            }
                        } catch (Exception ignored) {
                        }
                    }
                    if (avatarView == null) {
                        try {
                            avatarView = unpackView(XposedHelpers.callMethod(comp, "B1"));
                        } catch (Exception ignored) {
                        }
                    }
                    if (avatarView == null) {
                        try {
                            avatarView = unpackView(XposedHelpers.getObjectField(comp, "h"));
                        } catch (Exception ignored) {
                        }
                    }

                    if (avatarView != null) {
                        // 为头像视图打上受控 ID Tag，即使后续被 NT ViewBindTarget 异步更新也能精准短路拦截！
                        avatarView.setTag(ID_CUSTOM_AVATAR_TAG, targetId);
                        if (uinStr != null) {
                            avatarView.setTag(com.emoji.reactor.util.QQConstants.ID_CUSTOM_AVATAR_TAG, uinStr);
                        }

                        String customPath = RemoteConfigHelper.getCustomAvatarPath(targetId);
                        if (customPath != null) {
                            Bitmap circleBm = getOrCreateCircleBitmap(targetId, customPath);
                            if (circleBm != null) {
                                if (avatarView instanceof ViewGroup) {
                                    applyOverlayToContainer((ViewGroup) avatarView, targetId, circleBm);
                                } else if (avatarView instanceof ImageView) {
                                    ((ImageView) avatarView).setImageBitmap(circleBm);
                                }
                                AppLogger.i(TAG, "【成功替换气泡头像】ID=" + targetId + " -> " + customPath);
                            }
                        } else {
                            if (avatarView instanceof ViewGroup) {
                                applyOverlayToContainer((ViewGroup) avatarView, null, null);
                            }
                        }
                    }
                }
            };

            for (Method m : avatarCompClass.getDeclaredMethods()) {
                String name = m.getName();
                if ("b1".equals(name) || "H1".equals(name) || "A1".equals(name)
                        || "R0".equals(name) || "V0".equals(name) || "handleUIState".equals(name)
                        || "y2".equals(name) || "h2".equals(name) || "onBindViewHolder".equals(name)
                        || "loadAvatar".equals(name) || name.contains("bindAvatar")) {
                    XposedBridge.hookMethod(m, bindHook);
                }
            }
            AppLogger.d(TAG, "已挂载 AIOAvatarContentComponent 气泡头像兼容探针！");
        } catch (Throwable t) {
            AppLogger.d(TAG, "hookAioAvatarComponent 兼容兜底跳过: " + t.getMessage());
        }
    }

    /**
     * [P1-03] 底层 ImageView 设图切面防回写覆盖 (含 ThreadLocal 防重入死循环守卫)
     * 无论底层异步解码框架何时完成回写，只要目标 View 打上受控 ID_TAG，自动覆写为圆形位图
     */
    private void hookImageViewSafe(ClassLoader cl) {
        try {
            Class<?>[] classes = {
                    ImageView.class,
                    XposedHelpers.findClassIfExists("com.tencent.widget.ThemeImageView", cl),
                    XposedHelpers.findClassIfExists("com.tencent.mobileqq.widget.RoundImageView", cl),
                    XposedHelpers.findClassIfExists("com.tencent.mobileqq.widget.CommonImageView", cl)
            };

            XC_MethodHook imgHook = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                    if (Boolean.TRUE.equals(sIsSettingCustomAvatar.get())) return;
                    if (!isEnabledRuntime()) return;
                    Object thisObj = param.thisObject;
                    if (!(thisObj instanceof ImageView)) return;
                    ImageView iv = (ImageView) thisObj;
                    Object tag = iv.getTag(ID_CUSTOM_AVATAR_TAG);
                    if (!(tag instanceof String)) return;
                    String targetId = (String) tag;
                    String customPath = RemoteConfigHelper.getCustomAvatarPath(targetId);
                    AppLogger.logOnce(TAG, "imgHook诊断", "m=" + param.method.getName() + " cls=" + iv.getClass().getSimpleName() + " id=" + targetId + " path=" + customPath);
                    if (customPath == null) return;
                    Bitmap circleBm = getOrCreateCircleBitmap(targetId, customPath);
                    if (circleBm == null) return;

                    sIsSettingCustomAvatar.set(Boolean.TRUE);
                    try {
                        if ("setImageBitmap".equals(param.method.getName())) {
                            param.args[0] = circleBm;
                        } else if ("setImageDrawable".equals(param.method.getName())) {
                            param.args[0] = new BitmapDrawable(iv.getResources(), circleBm);
                        }
                    } finally {
                        sIsSettingCustomAvatar.remove();
                    }
                }
            };

            for (Class<?> clazz : classes) {
                if (clazz == null) continue;
                for (Method m : clazz.getDeclaredMethods()) {
                    String mName = m.getName();
                    if ("setImageDrawable".equals(mName) && m.getParameterTypes().length == 1 && Drawable.class.isAssignableFrom(m.getParameterTypes()[0])) {
                        if (sHookedMethodSet.add(m)) {
                            XposedBridge.hookMethod(m, imgHook);
                        }
                    } else if ("setImageBitmap".equals(mName) && m.getParameterTypes().length == 1 && Bitmap.class.isAssignableFrom(m.getParameterTypes()[0])) {
                        if (sHookedMethodSet.add(m)) {
                            XposedBridge.hookMethod(m, imgHook);
                        }
                    }
                }
            }
            AppLogger.i(TAG, "已成功挂载 ImageView 底层防回写覆盖安全切面！");
        } catch (Throwable t) {
            AppLogger.d(TAG, "hookImageViewSafe 安全跳过: " + t.getMessage());
        }
    }

    /**
     * 防线 4A：AIO 气泡消息容器全量动态识别与物理定位 (AIOBubbleMsgItemVB)
     * [P1-01] 动态解耦单字母 P，从 itemView 物理定位 35dp~55dp ImageView，执行严格时序状态机
     * [P1-02] 阻断群聊 Native senderUin=0 脏数据，全链路反查与绑定
     */
    private void hookBubbleMsgItemVB(ClassLoader cl) {
        try {
            Class<?> bubbleVbClass = XposedHelpers.findClassIfExists(
                    "com.tencent.mobileqq.aio.msglist.holder.AIOBubbleMsgItemVB", cl);
            if (bubbleVbClass == null) return;

            XC_MethodHook bindHook = new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                    if (!isEnabledRuntime()) return;
                    Object target = param.thisObject;
                    if (target == null) return;

                    View rootView = null;
                    try {
                        Field fE = XposedHelpers.findFieldIfExists(target.getClass(), "e");
                        if (fE != null) {
                            fE.setAccessible(true);
                            Object v = fE.get(target);
                            if (v instanceof View) rootView = (View) v;
                        }
                    } catch (Throwable t) {
                        AppLogger.d(TAG, "从字段 e 获取 rootView 安全跳过: " + t.getMessage());
                    }
                    if (rootView == null) {
                        try {
                            Field fItem = XposedHelpers.findFieldIfExists(target.getClass(), "itemView");
                            if (fItem != null) {
                                fItem.setAccessible(true);
                                Object v = fItem.get(target);
                                if (v instanceof View) rootView = (View) v;
                            }
                        } catch (Throwable t) {
                            AppLogger.d(TAG, "从 itemView 获取 rootView 安全跳过: " + t.getMessage());
                        }
                    }
                    if (!(rootView instanceof ViewGroup)) return;
                    ViewGroup rootVg = (ViewGroup) rootView;

                    Object aioMsgItem = null;
                    if (param.args != null && param.args.length > 0) {
                        for (Object arg : param.args) {
                            if (arg != null && (arg.getClass().getName().contains("AIOMsgItem") || arg.getClass().getName().contains("msglist.a"))) {
                                aioMsgItem = arg;
                                break;
                            }
                        }
                    }
                    if (aioMsgItem == null) {
                        try {
                            Field fM = XposedHelpers.findFieldIfExists(target.getClass(), "m");
                            if (fM != null) {
                                fM.setAccessible(true);
                                aioMsgItem = fM.get(target);
                            }
                        } catch (Throwable t) {
                            AppLogger.d(TAG, "从字段 m 获取 aioMsgItem 安全跳过: " + t.getMessage());
                        }
                    }
                    if (aioMsgItem == null) return;

                    Object msgRecord = null;
                    try {
                        msgRecord = XposedHelpers.callMethod(aioMsgItem, "getMsgRecord");
                    } catch (Throwable t) {
                        try {
                            msgRecord = XposedHelpers.getObjectField(aioMsgItem, "msgRecord");
                        } catch (Throwable t2) {
                            AppLogger.d(TAG, "获取 msgRecord 安全跳过: " + t2.getMessage());
                        }
                    }
                    if (msgRecord == null) return;

                    // 提取 senderUin 与 senderUid (群聊 0 号防御 [P1-02])
                    String senderUinStr = null;
                    String senderUidStr = null;
                    try {
                        long sUin = XposedHelpers.getLongField(msgRecord, "senderUin");
                        if (sUin > 10000L) {
                            senderUinStr = String.valueOf(sUin);
                        }
                    } catch (Throwable t) {
                        AppLogger.d(TAG, "读取 senderUin 安全跳过: " + t.getMessage());
                    }
                    try {
                        Object sUid = XposedHelpers.getObjectField(msgRecord, "senderUid");
                        if (sUid instanceof String && !((String) sUid).trim().isEmpty()) {
                            senderUidStr = ((String) sUid).trim();
                        }
                    } catch (Throwable t) {
                        AppLogger.d(TAG, "读取 senderUid 安全跳过: " + t.getMessage());
                    }

                    if (senderUinStr != null && senderUidStr != null) {
                        UidUinHelper.bindUinAndUid(senderUinStr, senderUidStr);
                    } else if (senderUidStr != null && senderUinStr == null) {
                        String revUin = UidUinHelper.getUinFromUid(senderUidStr);
                        if (revUin != null && !revUin.isEmpty()) {
                            senderUinStr = revUin;
                        }
                    }

                    String targetId = (senderUinStr != null) ? senderUinStr : senderUidStr;
                    AppLogger.d(TAG, "【AIO诊断】senderUin=" + senderUinStr + " senderUid=" + senderUidStr + " -> targetId=" + targetId);

                    // [P1-01 状态机时序严格纠正]：
                    // 步骤 1：先清除整棵子树历史残留 Tag (防止抹杀刚打的 Tag)
                    clearTagRecursively(rootVg, ID_CUSTOM_AVATAR_TAG);
                    clearTagRecursively(rootVg, com.emoji.reactor.util.QQConstants.ID_CUSTOM_AVATAR_TAG);

                    // 步骤 2：定位气泡中的头像 ImageView (32dp ~ 58dp 物理匹配)
                    ImageView avatarIv = findAvatarImageView(rootVg);
                    if (avatarIv == null) return;

                    if (targetId != null) {
                        String customPath = RemoteConfigHelper.getCustomAvatarPath(targetId);
                        AppLogger.d(TAG, "【AIO诊断】targetId=" + targetId + " customPath=" + customPath);
                        if (customPath != null) {
                            Bitmap circleBm = getOrCreateCircleBitmap(targetId, customPath);
                            if (circleBm != null) {
                                // 步骤 3：命中受控目标，为目标打 Tag 并设图
                                rootVg.setTag(ID_CUSTOM_AVATAR_TAG, targetId);
                                avatarIv.setTag(ID_CUSTOM_AVATAR_TAG, targetId);
                                AppLogger.logOnce(TAG, "bindHook设Tag", "cls=" + avatarIv.getClass().getName() + " id=" + targetId);
                                avatarIv.setImageBitmap(circleBm);
                                avatarIv.postInvalidate();
                                AppLogger.i(TAG, "【AIO气泡头像绑定成功】ID=" + targetId);
                                return;
                            }
                        }
                    }

                    // 步骤 4：非受控普通账号定向复用清空 (普通好友绝不抹白，防闪烁)
                    avatarIv.setTag(ID_CUSTOM_AVATAR_TAG, null);
                    rootVg.setTag(ID_CUSTOM_AVATAR_TAG, null);
                }
            };

            // 动态扫描 AIOBubbleMsgItemVB 中参数类型包含 AIOMsgItem 的非抽象方法 (彻底脱钩单字母 P)
            for (Method m : bubbleVbClass.getDeclaredMethods()) {
                if (Modifier.isAbstract(m.getModifiers())) continue;
                Class<?>[] pts = m.getParameterTypes();
                if (pts.length == 1) {
                    String pName = pts[0].getName();
                    if (pName.contains("AIOMsgItem") || pName.contains("msglist.a")) {
                        if (sHookedMethodSet.add(m)) {
                            XposedBridge.hookMethod(m, bindHook);
                            AppLogger.i(TAG, "已挂载 AIOBubbleMsgItemVB 消息绑定方法: " + m.getName());
                        }
                    }
                } else if ("handleUIState".equals(m.getName()) && pts.length == 1) {
                    if (sHookedMethodSet.add(m)) {
                        XposedBridge.hookMethod(m, bindHook);
                    }
                }
            }
        } catch (Throwable t) {
            AppLogger.d(TAG, "hookBubbleMsgItemVB 异常安全跳过: " + t.getMessage());
        }
    }

    /**
     * 防线 4.5：NT 全局异步头像加载框架拦截 (ViewBindTarget / AbsAvatarLoader)
     * QQ NT 消息页面全面推行 com.tencent.qqnt.avatar 新框架，异步下载解码完成后调用 ViewBindTarget.l(Drawable)
     * 在此切面进行精准短路与参数替换，彻底杜绝 QQ 旧头像覆盖！
     */
    private void hookNtAvatarFramework(ClassLoader cl) {
        if (cl == null) return;

        // 1. 精准拦截 ViewBindTarget.l(Drawable) 回调
        try {
            Class<?> viewBindTargetClass = XposedHelpers.findClassIfExists(
                    "com.tencent.qqnt.avatar.impl.core.ViewBindTarget", cl);
            if (viewBindTargetClass != null) {
                XC_MethodHook targetHook = new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                        if (!isEnabledRuntime()) return;
                        Object targetObj = param.thisObject;
                        if (targetObj == null) return;

                        View targetView = extractTargetViewFromBindTarget(targetObj);
                        // 优先从本次绑定的 ViewBindTarget 载荷提取真实目标 ID，防止复用视图残留旧 Tag 误覆写
                        String targetId = extractRawIdFromObject(targetObj);
                        if (targetId == null && targetView != null) {
                            targetId = extractRawIdFromObject(targetView);
                        }
                        if (targetId == null && targetView != null) {
                            Object tag = targetView.getTag(ID_CUSTOM_AVATAR_TAG);
                            if (tag instanceof String) {
                                targetId = (String) tag;
                            }
                        }

                        if (targetId == null) return;

                        String customPath = RemoteConfigHelper.getCustomAvatarPath(targetId);
                        if (customPath != null) {
                            Bitmap circleBm = getOrCreateCircleBitmap(targetId, customPath);
                            if (circleBm != null) {
                                Resources res = targetView != null ? targetView.getResources() : null;
                                BitmapDrawable bd = new BitmapDrawable(res, circleBm);
                                if (param.args != null && param.args.length > 0) {
                                    param.args[0] = bd;
                                }
                                if (targetView instanceof ImageView) {
                                    ((ImageView) targetView).setImageDrawable(bd);
                                } else if (targetView instanceof ViewGroup) {
                                    applyOverlayToContainer((ViewGroup) targetView, targetId, circleBm);
                                }
                                if (targetView != null) {
                                    targetView.setTag(ID_CUSTOM_AVATAR_TAG, targetId);
                                }
                                AppLogger.i(TAG, "【ViewBindTarget 成功拦截并替换为自定义头像】targetId=" + targetId);
                            }
                        } else if (targetView != null && hasCustomAvatarTagRecursively(targetView)) {
                            // 复用给未配置自定义头像的目标时清理残留 Tag，放行本次官方 Drawable 正常渲染
                            clearCustomAvatarViewsRecursively(targetView);
                        }
                    }
                };

                for (Method m : viewBindTargetClass.getDeclaredMethods()) {
                    String name = m.getName();
                    Class<?>[] pts = m.getParameterTypes();
                    if ((pts.length == 1 && Drawable.class.isAssignableFrom(pts[0]))
                            || "l".equals(name) || "onResourceReady".equals(name) || "setDrawable".equals(name)) {
                        if (sHookedMethodSet.add(m)) {
                            XposedBridge.hookMethod(m, targetHook);
                        }
                    }
                }
                AppLogger.i(TAG, "已成功挂载 NT ViewBindTarget 异步头像注入探针！");
            }
        } catch (Exception e) {
            AppLogger.d(TAG, "hook ViewBindTarget 安全跳过: " + e.getMessage());
        }

        // 2. 拦截 AbsAvatarLoader 相关解码与分发回调
        try {
            Class<?> absLoaderClass = XposedHelpers.findClassIfExists(
                    "com.tencent.qqnt.avatar.impl.core.AbsAvatarLoader", cl);
            if (absLoaderClass != null) {
                XC_MethodHook loaderHook = new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                        if (!isEnabledRuntime()) return;
                        if (param.args == null || param.args.length == 0) return;

                        String targetId = null;
                        for (Object arg : param.args) {
                            if (arg == null) continue;
                            targetId = extractRawIdFromObject(arg);
                            if (targetId != null) break;
                        }
                        if (targetId == null) {
                            targetId = extractRawIdFromObject(param.thisObject);
                        }

                        if (targetId == null) return;

                        String customPath = RemoteConfigHelper.getCustomAvatarPath(targetId);
                        if (customPath != null) {
                            Bitmap circleBm = getOrCreateCircleBitmap(targetId, customPath);
                            if (circleBm != null) {
                                for (int i = 0; i < param.args.length; i++) {
                                    if (param.args[i] instanceof Bitmap) {
                                        param.args[i] = circleBm;
                                        AppLogger.i(TAG, "【AbsAvatarLoader 成功替换内存Bitmap】targetId=" + targetId);
                                        break;
                                    }
                                }
                            }
                        }
                    }
                };

                for (Method m : absLoaderClass.getDeclaredMethods()) {
                    String name = m.getName();
                    if ("a".equals(name) || "onAvatarLoaded".equals(name) || "dispatchAvatar".equals(name)) {
                        if (sHookedMethodSet.add(m)) {
                            XposedBridge.hookMethod(m, loaderHook);
                        }
                    }
                }
                AppLogger.i(TAG, "已成功挂载 NT AbsAvatarLoader 探针！");
            }
        } catch (Exception e) {
            AppLogger.d(TAG, "hook AbsAvatarLoader 安全跳过: " + e.getMessage());
        }
    }

    private static View extractTargetViewFromBindTarget(Object targetObj) {
        if (targetObj == null) return null;
        Class<?> curr = targetObj.getClass();
        while (curr != null && curr != Object.class) {
            try {
                Method m = XposedHelpers.findMethodExactIfExists(curr, "getView");
                if (m != null) {
                    m.setAccessible(true);
                    Object v = m.invoke(targetObj);
                    if (v instanceof View) return (View) v;
                }
            } catch (Exception ignored) { AppLogger.logOnce(TAG, "probe", ignored); }
            try {
                for (Field f : curr.getDeclaredFields()) {
                    f.setAccessible(true);
                    Object val = f.get(targetObj);
                    if (val instanceof View) {
                        return (View) val;
                    } else if (val instanceof WeakReference) {
                        Object ref = ((WeakReference<?>) val).get();
                        if (ref instanceof View) {
                            return (View) ref;
                        }
                    }
                }
            } catch (Exception ignored) { AppLogger.logOnce(TAG, "probe", ignored); }
            curr = curr.getSuperclass();
        }
        return null;
    }

    /**
     * 防线 5：NT 最近会话列表专属头像组件拦截（绝不覆盖整行 itemView，仅对真实头像容器生效）
     */
    private void hookRecentChats(ClassLoader cl) {
        String[] viewContainers = {
                "com.tencent.qqnt.chats.view.widget.RecentAvatarViewWrapper",
                "com.tencent.widget.RecentDynamicAvatarView",
                "com.tencent.qqnt.chats.view.widget.DefaultRecentAvatarView"
        };

        XC_MethodHook recentCanvasDrawHook = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                if (!isEnabledRuntime()) return;
                View v = (View) param.thisObject;
                Object tag = v.getTag(ID_CUSTOM_AVATAR_TAG);
                if (tag instanceof String) {
                    String targetId = (String) tag;
                    String customPath = RemoteConfigHelper.getCustomAvatarPath(targetId);
                    if (customPath != null) {
                        Bitmap bm = getOrCreateCircleBitmap(targetId, customPath);
                        if (bm != null && param.args != null && param.args.length > 0 && param.args[0] instanceof Canvas) {
                            Canvas canvas = (Canvas) param.args[0];
                            int w = v.getWidth();
                            int h = v.getHeight();
                            if (w > 0 && h > 0) {
                                // [V-1 修复] 复用 ThreadLocal<Rect>，消除会话列表头像容器每帧 new Rect 的 GC 抖动
                                Rect r = sDrawRect.get();
                                r.set(0, 0, w, h);
                                canvas.drawBitmap(bm, null, r, null);
                            }
                        }
                    }
                }
            }
        };

        for (String clsName : viewContainers) {
            try {
                Class<?> clazz = XposedHelpers.findClassIfExists(clsName, cl);
                if (clazz == null) continue;

                for (Method m : clazz.getDeclaredMethods()) {
                    String mName = m.getName();
                    if (mName.equals("dispatchDraw") || mName.equals("onDraw") || mName.equals("draw")) {
                        if (m.getParameterTypes().length == 1 && m.getParameterTypes()[0] == Canvas.class) {
                            XposedBridge.hookMethod(m, recentCanvasDrawHook);
                        }
                        continue;
                    }
                    if (mName.equals("onMeasure") || mName.equals("onLayout") || mName.equals("layout")
                            || mName.equals("onTouchEvent") || mName.equals("dispatchTouchEvent") || mName.equals("onSizeChanged")) {
                        continue;
                    }
                    Class<?>[] pTypes = m.getParameterTypes();
                    if (pTypes.length == 0) continue;
                    // 关键性能优化：只有包含复杂对象或引用参数的方法才可能携带联系人数据，放行所有引用类型参数（包含 String uid/uin）
                    boolean hasObjectParam = false;
                    for (Class<?> pType : pTypes) {
                        if (!pType.isPrimitive()) {
                            hasObjectParam = true;
                            break;
                        }
                    }
                    if (!hasObjectParam) continue;

                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                            if (!isEnabledRuntime()) return;
                            Object target = param.thisObject;
                            if (!(target instanceof View)) return;
                            View targetView = (View) target;

                            String rawId = null;
                            if (param.args != null) {
                                for (Object arg : param.args) {
                                    rawId = extractRawIdFromObject(arg);
                                    if (rawId != null) break;
                                }
                            }

                            // 关键守卫：仅当当前调用的方法明确携带了联系人数据对象时才处理；若是无数据关联的内部绘制/辅助方法，绝不误触
                            if (rawId == null) {
                                // [P1-1 修复] rawId 提取失败（QQ 版本变动字段改名等）时，若视图残留受控 Tag 必须清理，
                                // 杜绝视图从受控用户复用到普通用户时旧 Tag 残留 → recentCanvasDrawHook 只认 Tag 把旧用户头像盖在新用户头上（幽灵串图）。
                                // 本 Hook 仅挂在数据绑定方法（dispatchDraw/onDraw/draw 已由 recentCanvasDrawHook 单独处理并 continue 跳过），
                                // 故 rawId==null 即绑定方法未能提取 ID，清理是安全的。
                                Object staleTag = targetView.getTag(ID_CUSTOM_AVATAR_TAG);
                                if (staleTag != null) {
                                    targetView.setTag(ID_CUSTOM_AVATAR_TAG, null);
                                    if (targetView instanceof ViewGroup) {
                                        applyOverlayToContainer((ViewGroup) targetView, null, null);
                                    } else if (targetView instanceof ImageView) {
                                        ((ImageView) targetView).setImageDrawable(null);
                                    }
                                    AppLogger.d(TAG, "【hookRecentChats rawId提取失败清理残留Tag】防幽灵串图");
                                }
                                return;
                            }

                            String custom = RemoteConfigHelper.getCustomAvatarPath(rawId);
                            if (custom != null) {
                                Bitmap circleBm = getOrCreateCircleBitmap(rawId, custom);
                                if (circleBm != null) {
                                    if (targetView instanceof ViewGroup) {
                                        applyOverlayToContainer((ViewGroup) targetView, rawId, circleBm);
                                        AppLogger.i(TAG, "【会话列表头像容器精准拦截成功】ID=" + rawId);
                                    } else if (targetView instanceof ImageView) {
                                        targetView.setTag(ID_CUSTOM_AVATAR_TAG, rawId);
                                        ((ImageView) targetView).setImageBitmap(circleBm);
                                        AppLogger.i(TAG, "【会话列表ImageView精准拦截成功】ID=" + rawId);
                                    } else {
                                        // 自绘 View 仅打上 Tag，绝不在主线程调用父容器 addView/removeView 触发 Layout 风暴，由 recentCanvasDrawHook 纯 GPU 绘制！
                                        targetView.setTag(ID_CUSTOM_AVATAR_TAG, rawId);
                                        AppLogger.i(TAG, "【会话列表自绘View精准拦截成功】ID=" + rawId);
                                    }
                                }
                            } else {
                                // 仅当此容器或子节点此前贴了受控头像且当前明确换成其他未受控用户时，才清理旧覆盖层
                                Object currentTag = targetView.getTag(ID_CUSTOM_AVATAR_TAG);
                                if ((currentTag != null && !currentTag.equals(rawId))
                                        || (currentTag == null && hasCustomAvatarTagRecursively(targetView))) {
                                    clearCustomAvatarViewsRecursively(targetView);
                                }
                            }
                        }
                    });
                }
                AppLogger.i(TAG, "已成功挂载 " + clsName + " 会话头像组件探针！");
            } catch (Throwable t) {
                AppLogger.d(TAG, "hookRecentChats 降级: " + clsName + ", " + t.getMessage());
            }
        }

        // 挂载 RecentContactItemHolder 会话列表核心 ViewHolder
        try {
            Class<?> holderClass = XposedHelpers.findClassIfExists(
                    "com.tencent.qqnt.chats.core.adapter.holder.RecentContactItemHolder", cl);
            if (holderClass != null) {
                XC_MethodHook holderHook = new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                        if (!isEnabledRuntime()) return;
                        if (param.args == null || param.args.length == 0) return;
                        Object target = param.thisObject;
                        if (target == null) return;
                        View itemView = null;
                        if (target instanceof androidx.recyclerview.widget.RecyclerView.ViewHolder) {
                            itemView = ((androidx.recyclerview.widget.RecyclerView.ViewHolder) target).itemView;
                        } else {
                            try {
                                itemView = (View) XposedHelpers.getObjectField(target, "itemView");
                            } catch (Exception ignored) { AppLogger.logOnce(TAG, "probe", ignored); }
                        }
                        if (itemView == null) return;

                        Object item = param.args[0];
                        String rawId = extractRawIdFromObject(item);
                        if (rawId == null && param.args.length > 1) {
                            for (int i = 1; i < param.args.length; i++) {
                                rawId = extractRawIdFromObject(param.args[i]);
                                if (rawId != null) break;
                            }
                        }
                        if (rawId != null) {
                            String custom = RemoteConfigHelper.getCustomAvatarPath(rawId);
                            if (custom != null) {
                                Bitmap bm = getOrCreateCircleBitmap(rawId, custom);
                                if (bm != null) {
                                    applyAvatarToRowView(itemView, rawId, bm);
                                    AppLogger.i(TAG, "【RecentContactItemHolder 绑定成功】ID=" + rawId);
                                }
                            } else {
                                clearAvatarFromRowView(itemView);
                            }
                        } else {
                            clearAvatarFromRowView(itemView);
                        }
                    }
                };

                for (Method m : holderClass.getDeclaredMethods()) {
                    if (Modifier.isAbstract(m.getModifiers())) continue;
                    Class<?>[] pts = m.getParameterTypes();
                    if (pts.length == 0) continue;
                    boolean matches = false;
                    for (Class<?> pt : pts) {
                        String ptName = pt.getName();
                        if (ptName.contains("itemdata")
                                || ptName.contains("com.tencent.qqnt.chats.core.adapter.itemdata.b")) {
                            matches = true;
                            break;
                        }
                    }
                    if (matches && sHookedMethodSet.add(m)) {
                        XposedBridge.hookMethod(m, holderHook);
                    }
                }
                AppLogger.i(TAG, "已成功挂载 RecentContactItemHolder 会话列表核心ViewHolder探针！");
            }
        } catch (Throwable t) {
            AppLogger.d(TAG, "hook RecentContactItemHolder 安全跳过: " + t.getMessage());
        }

        // 挂载 ChatsListAdapter.onBindViewHolder
        try {
            Class<?> adapterClass = XposedHelpers.findClassIfExists(
                    "com.tencent.qqnt.chats.core.adapter.ChatsListAdapter", cl);
            if (adapterClass != null) {
                for (Method m : adapterClass.getDeclaredMethods()) {
                    if ("onBindViewHolder".equals(m.getName()) && m.getParameterTypes().length >= 2) {
                        XposedBridge.hookMethod(m, new XC_MethodHook() {
                            @Override
                            protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                                if (!isEnabledRuntime()) return;
                                Object holder = param.args[0];
                                int pos = (Integer) param.args[1];
                                Object adapter = param.thisObject;
                                String rawId = null;
                                try {
                                    Object item = XposedHelpers.callMethod(adapter, "getItem", pos);
                                    rawId = extractRawIdFromObject(item);
                                } catch (Exception e) {
                                    // 试探getItem
                                }
                                if (rawId == null) {
                                    rawId = extractRawIdFromObject(holder);
                                }
                                AppLogger.i(TAG, "【ChatsListAdapter】pos=" + pos + " -> rawId=" + rawId);
                                View row = null;
                                try {
                                    row = (View) XposedHelpers.getObjectField(holder, "itemView");
                                } catch (Exception e) {
                                    // 试探itemView
                                }
                                if (row instanceof ViewGroup) {
                                    if (rawId != null) {
                                        String custom = RemoteConfigHelper.getCustomAvatarPath(rawId);
                                        if (custom != null) {
                                            Bitmap bm = getOrCreateCircleBitmap(rawId, custom);
                                            if (bm != null) {
                                                for (View container : findAllAvatarContainers((ViewGroup) row)) {
                                                    if (container instanceof ViewGroup) {
                                                        applyOverlayToContainer((ViewGroup) container, rawId, bm);
                                                    }
                                                }
                                                AppLogger.i(TAG, "【ChatsListAdapter.onBindViewHolder 头像绑定成功】ID=" + rawId);
                                            }
                                        } else {
                                            clearAvatarFromRowView(row);
                                        }
                                    } else {
                                        // 视图复用清理：若当前项无关联 ID，清除可能遗留的旧覆盖层
                                        clearAvatarFromRowView(row);
                                    }
                                }
                            }
                        });
                    }
                }
                AppLogger.i(TAG, "已成功挂载 ChatsListAdapter 探针！");
            }
        } catch (Throwable t) {
            AppLogger.d(TAG, "ChatsListAdapter 挂载跳过: " + t.getMessage());
        }

        // 挂载 CommonRecentItemBuilder
        try {
            Class<?> builderClass = XposedHelpers.findClassIfExists(
                    "com.tencent.qqnt.chats.core.adapter.builder.CommonRecentItemBuilder", cl);
            if (builderClass != null) {
                for (Method m : builderClass.getDeclaredMethods()) {
                    if (m.getParameterTypes().length >= 2) {
                        XposedBridge.hookMethod(m, new XC_MethodHook() {
                            @Override
                            protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                                if (!isEnabledRuntime()) return;
                                String rawId = null;
                                for (Object arg : param.args) {
                                    rawId = extractRawIdFromObject(arg);
                                    if (rawId != null) break;
                                }
                                if (rawId != null) {
                                    Object result = param.getResult();
                                    View row = null;
                                    if (result instanceof View) {
                                        row = (View) result;
                                    } else {
                                        for (Object arg : param.args) {
                                            if (arg instanceof View) {
                                                row = (View) arg;
                                                break;
                                            }
                                        }
                                    }
                                    if (row instanceof ViewGroup) {
                                        String custom = RemoteConfigHelper.getCustomAvatarPath(rawId);
                                        if (custom != null) {
                                            Bitmap bm = getOrCreateCircleBitmap(rawId, custom);
                                            if (bm != null) {
                                                for (View container : findAllAvatarContainers((ViewGroup) row)) {
                                                    if (container instanceof ViewGroup) {
                                                        applyOverlayToContainer((ViewGroup) container, rawId, bm);
                                                    }
                                                }
                                            }
                                        } else {
                                            for (View container : findAllAvatarContainers((ViewGroup) row)) {
                                                if (container instanceof ViewGroup) {
                                                    applyOverlayToContainer((ViewGroup) container, null, null);
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        });
                    }
                }
                AppLogger.i(TAG, "已成功挂载 CommonRecentItemBuilder 探针！");
            }
        } catch (Throwable t) {
            AppLogger.d(TAG, "CommonRecentItemBuilder 挂载跳过: " + t.getMessage());
        }
    }

    private static List<View> findAllAvatarContainers(ViewGroup root) {
        List<View> list = new ArrayList<>();
        if (root == null) return list;
        String cls = root.getClass().getName();
        if (cls.contains("RecentAvatar") || cls.contains("AvatarLayout") || cls.contains("ProAvatar")
                || cls.contains("DynamicAvatar") || cls.contains("RecentDynamic")) {
            list.add(root);
            return list;
        }
        for (int i = 0; i < root.getChildCount(); i++) {
            View c = root.getChildAt(i);
            if (c instanceof ViewGroup) {
                list.addAll(findAllAvatarContainers((ViewGroup) c));
            }
        }
        return list;
    }

    /**
     * 防线 6：个人主页资料卡专属组件 (严格限定受控 UIN，彻底杜绝陌生人与照片墙串台)
     */
    private void hookProfileCardComponents(ClassLoader cl) {
        String[] targetClasses = {
                "com.tencent.mobileqq.vas.avatar.AvatarLayout",
                "com.tencent.mobileqq.vas.avatar.api.impl.FriendProfileAvatarRedDotApiImpl",
                "com.tencent.mobileqq.profilecard.base.view.ProfileHeaderView",
                "com.tencent.mobileqq.profilecard.template.VasProfileTemplateAvatarView",
                "com.tencent.mobileqq.profilecard.vas.component.VasProfileAvatarComponent",
                "com.tencent.mobileqq.profilecard.vas.component.header.AbsVasProfileHeaderComponent",
                "com.tencent.mobileqq.profilecard.vas.component.header.VasProfileHeaderComponent"
        };

        for (String clsName : targetClasses) {
            try {
                Class<?> clazz = XposedHelpers.findClassIfExists(clsName, cl);
                if (clazz == null) continue;

                XC_MethodHook hook = new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                        if (!isEnabledRuntime()) return;
                        Object target = param.thisObject;
                        if (target == null) return;

                        String uin = null;
                        if (param.args != null) {
                            for (Object arg : param.args) {
                                uin = extractUinFromObject(arg);
                                if (uin != null) break;
                            }
                        }

                        // 如果对象本身是 AvatarLayout，从其 Context 安全抽取当前页面的 UIN
                        if (uin == null && target instanceof ViewGroup && target.getClass().getName().contains("AvatarLayout")) {
                            Activity act = getActivityFromContext(((ViewGroup) target).getContext());
                            if (act != null) {
                                uin = getUinFromIntent(act.getIntent());
                            }
                        }

                        // 关键安全门禁：绝不无脑循环受控列表！未匹配到受控 UIN 直接退出！
                        if (uin == null) return;
                        String customPath = RemoteConfigHelper.getCustomAvatarPath(uin);
                        if (customPath == null) return;

                        Bitmap circleBm = getOrCreateCircleBitmap(uin, customPath);
                        if (circleBm == null) return;

                        ViewGroup vgTarget = null;
                        if (target instanceof ViewGroup) {
                            vgTarget = (ViewGroup) target;
                        } else if (param.args != null) {
                            for (Object arg : param.args) {
                                if (arg instanceof ViewGroup) {
                                    vgTarget = (ViewGroup) arg;
                                    break;
                                }
                            }
                        }

                        if (vgTarget != null) {
                            applyOverlayToContainer(vgTarget, uin, circleBm);
                            AppLogger.i(TAG, "【资料卡专属容器覆盖成功】UIN=" + uin);
                        } else if (target instanceof ImageView) {
                            ((ImageView) target).setTag(ID_CUSTOM_AVATAR_TAG, uin);
                            ((ImageView) target).setImageBitmap(circleBm);
                            AppLogger.i(TAG, "【资料卡ImageView设置成功】UIN=" + uin);
                        }
                    }
                };

                for (Method m : clazz.getDeclaredMethods()) {
                    String mName = m.getName();
                    if (mName.contains("update") || mName.contains("init") || mName.contains("bind")
                            || mName.contains("setAvatar") || mName.contains("RedDot")) {
                        XposedBridge.hookMethod(m, hook);
                    }
                }
                try {
                    XposedHelpers.findAndHookMethod(clazz, "onAttachedToWindow", hook);
                } catch (Exception e) {
                    AppLogger.d(TAG, "hook onAttachedToWindow 跳过: " + e.getMessage());
                }
                AppLogger.i(TAG, "已成功挂载 " + clsName + " 资料卡探针！");
            } catch (Throwable t) {
                AppLogger.d(TAG, "hookProfileCardComponents 降级: " + clsName + ", " + t.getMessage());
            }
        }
    }

    private static WeakReference<Activity> sCurrentResumedActivity = null;

    public static void refreshVisibleAvatarsOnForeground() {
        Activity act = sCurrentResumedActivity != null ? sCurrentResumedActivity.get() : null;
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        act.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                try {
                    View decor = act.getWindow().getDecorView();
                    if (decor instanceof ViewGroup) {
                        ViewGroup root = (ViewGroup) decor;
                        refreshAvatarsRecursively(root);

                        String actName = act.getClass().getName();
                        if (actName.contains("Profile") || actName.contains("Card")) {
                            String uin = getUinFromIntent(act.getIntent());
                            if (uin != null) {
                                String customPath = RemoteConfigHelper.getCustomAvatarPath(uin);
                                Bitmap bm = customPath != null ? getOrCreateCircleBitmap(uin, customPath) : null;
                                findAndApplyAvatarLayoutOnly(root, uin, bm);
                            }
                        }
                        // 关键：触发消息主页列表及全部列表控件刷新！
                        refreshAllListAdapters(root);
                    }
                } catch (Throwable t) {
                    AppLogger.e(TAG, "refreshVisibleAvatarsOnForeground 异常", t);
                }
            }
        });
    }

    private static void refreshAllListAdapters(ViewGroup root) {
        if (root == null) return;
        for (View v : findAllViews(root)) {
            String clsName = v.getClass().getName();
            if (clsName.contains("RecyclerView") || v instanceof androidx.recyclerview.widget.RecyclerView) {
                try {
                    Object adapter = XposedHelpers.callMethod(v, "getAdapter");
                    if (adapter != null) {
                        boolean computing = false;
                        try {
                            computing = (Boolean) XposedHelpers.callMethod(v, "isComputingLayout");
                        } catch (Exception e) {
                            // 检查isComputingLayout
                        }
                        if (computing) {
                            v.post(new Runnable() {
                                @Override
                                public void run() {
                                    try {
                                        Object a = XposedHelpers.callMethod(v, "getAdapter");
                                        if (a != null) XposedHelpers.callMethod(a, "notifyDataSetChanged");
                                    } catch (Exception e) {
                                        // 刷新异常
                                    }
                                }
                            });
                        } else {
                            XposedHelpers.callMethod(adapter, "notifyDataSetChanged");
                        }
                        AppLogger.i(TAG, "【成功触发前台 RecyclerView 刷新】" + adapter.getClass().getName());
                    }
                } catch (Exception e) {
                    AppLogger.d(TAG, "RecyclerView notifyDataSetChanged 安全跳过: " + e.getMessage());
                }
            } else if (v instanceof android.widget.AbsListView) {
                android.widget.AbsListView lv = (android.widget.AbsListView) v;
                Object adapter = lv.getAdapter();
                if (adapter instanceof android.widget.WrapperListAdapter) {
                    adapter = ((android.widget.WrapperListAdapter) adapter).getWrappedAdapter();
                }
                if (adapter instanceof android.widget.BaseAdapter) {
                    ((android.widget.BaseAdapter) adapter).notifyDataSetChanged();
                    AppLogger.i(TAG, "【成功触发前台 AbsListView 刷新】" + adapter.getClass().getName());
                }
            }
        }
    }

    private static void refreshAvatarsRecursively(ViewGroup vg) {
        if (vg == null) return;
        Object tag = vg.getTag(ID_CUSTOM_AVATAR_TAG);
        if (tag instanceof String) {
            String targetId = (String) tag;
            String customPath = RemoteConfigHelper.getCustomAvatarPath(targetId);
            if (customPath != null) {
                Bitmap bm = getOrCreateCircleBitmap(targetId, customPath);
                applyOverlayToContainer(vg, targetId, bm);
            } else {
                applyOverlayToContainer(vg, null, null);
            }
        }
        for (int i = 0; i < vg.getChildCount(); i++) {
            View child = vg.getChildAt(i);
            if (child instanceof ViewGroup) {
                refreshAvatarsRecursively((ViewGroup) child);
            }
        }
    }

    private static volatile long sLastObservedConfigTime = 0L;

    private static boolean checkAndReloadConfigOnResume(Context context) {
        try {
            File configFile = com.emoji.reactor.util.StoragePaths.getQqMediaConfigFile();
            if (!configFile.exists() || configFile.length() == 0) {
                configFile = com.emoji.reactor.util.StoragePaths.getSharedConfigFile();
            }
            if (!configFile.exists() || configFile.length() == 0) {
                configFile = com.emoji.reactor.util.StoragePaths.getSafeMediaConfigFile();
            }
            if (configFile.exists() && configFile.length() > 0) {
                long mod = configFile.lastModified();
                if (mod > 0 && mod != sLastObservedConfigTime) {
                    sLastObservedConfigTime = mod;
                    AppLogger.i(TAG, "【感知到外部配置更新，切回前台即时热重载】mod=" + mod);
                    clearCircleCache();
                    RemoteConfigHelper.invalidateCache();
                    RemoteConfigHelper.reloadFullConfig(context);
                    UidUinHelper.warmUpConfiguredUins();
                    return true;
                }
            }
        } catch (Exception e) {
            AppLogger.d(TAG, "checkAndReloadConfigOnResume 安全跳过: " + e.getMessage());
        }
        return false;
    }

    private void hookProfileActivity(ClassLoader cl) {
        try {
            XposedHelpers.findAndHookMethod(Activity.class, "onPostResume", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                    if (!isEnabledRuntime()) return;
                    Activity act = (Activity) param.thisObject;
                    String actName = act.getClass().getName();
                    // 门禁 4：前置页面类型白名单守卫，杜绝触碰文档在线预览、文件列表及其他二级 Activity
                    boolean isTargetActivity = actName.contains("Profile") || actName.contains("Card")
                            || actName.contains("QZone") || actName.contains("Qzone")
                            || actName.contains("SplashActivity") || actName.contains("MainFragment");
                    if (!isTargetActivity) {
                        return;
                    }
                    sCurrentResumedActivity = new WeakReference<>(act);

                    // 每次用户从外部切回 QQ，自动秒级感知磁盘配置变更（发生变更时才触发重绘）
                    boolean configChanged = checkAndReloadConfigOnResume(act);
                    if (configChanged) {
                        refreshVisibleAvatarsOnForeground();
                    }

                    if (!actName.contains("Profile") && !actName.contains("Card")
                            && !actName.contains("QZone") && !actName.contains("Qzone")) return;

                    Intent it = act.getIntent();
                    String uin = getUinFromIntent(it);
                    if (uin == null) {
                        // 仅当配置真实发生变动时，才触发全量刷新 Adapter，避免日常切前台打断动画
                        if (configChanged) {
                            View decor = act.getWindow().getDecorView();
                            if (decor instanceof ViewGroup) {
                                refreshAllListAdapters((ViewGroup) decor);
                                AppLogger.d(TAG, "【空间Activity感知配置更新，触发全量刷新】" + actName);
                            }
                        }
                        return;
                    }

                    String customPath = RemoteConfigHelper.getCustomAvatarPath(uin);
                    Bitmap circleBm = customPath != null ? getOrCreateCircleBitmap(uin, customPath) : null;

                    // 仅定位专属 AvatarLayout (资源 ID: dk3)，绝不触碰相册与照片墙
                    View decor = act.getWindow().getDecorView();
                    if (decor instanceof ViewGroup) {
                        final ViewGroup finalDecor = (ViewGroup) decor;
                        final String finalUin = uin;
                        final Bitmap finalBm = circleBm;
                        findAndApplyAvatarLayoutOnly(finalDecor, finalUin, finalBm);
                        finalDecor.post(new Runnable() {
                            @Override
                            public void run() {
                                findAndApplyAvatarLayoutOnly(finalDecor, finalUin, finalBm);
                            }
                        });
                        finalDecor.postDelayed(new Runnable() {
                            @Override
                            public void run() {
                                findAndApplyAvatarLayoutOnly(finalDecor, finalUin, finalBm);
                            }
                        }, 250);
                    }
                }
            });
            AppLogger.i(TAG, "已成功挂载 ProfileActivity.onPostResume 资料卡探针！");
        } catch (Throwable t) {
            AppLogger.d(TAG, "hookProfileActivity 异常: " + t.getMessage());
        }
    }

    private static void findAndApplyAvatarLayoutOnly(ViewGroup root, String uin, Bitmap circleBm) {
        if (root == null) return;
        String cls = root.getClass().getName();

        if (cls.contains("AvatarLayout")
                || cls.contains("QzoneAvatar") || cls.contains("QZoneAvatar")
                || cls.contains("FeedProAvatar") || cls.contains("AvatarView")
                || cls.contains("HeaderContainer") || cls.contains("ProAvatar")) {
            applyOverlayToContainer(root, uin, circleBm);
            AppLogger.i(TAG, "【资料卡/空间DecorView精准定位AvatarLayout成功】UIN=" + uin);
            return;
        }

        for (int i = 0; i < root.getChildCount(); i++) {
            View child = root.getChildAt(i);
            if (child instanceof ViewGroup) {
                findAndApplyAvatarLayoutOnly((ViewGroup) child, uin, circleBm);
            }
        }
    }

    /**
     * 防线 7：NT 内核服务单条与批量路径拦截 (IKernelAvatarService$CppProxy)
     */
    private void hookKernelAvatarService(ClassLoader cl) {
        String[] targetClasses = {
                "com.tencent.qqnt.kernel.nativeinterface.IKernelAvatarService$CppProxy"
        };

        for (String clsName : targetClasses) {
            try {
                Class<?> serviceClass = XposedHelpers.findClassIfExists(clsName, cl);
                if (serviceClass == null) continue;

                int count = 0;
                for (Method m : serviceClass.getDeclaredMethods()) {
                    String mName = m.getName();

                    // 1. 单个路径查询
                    if (m.getReturnType() == String.class && (mName.contains("AvatarPath") || mName.contains("avatarPath"))) {
                        XposedBridge.hookMethod(m, new XC_MethodHook() {
                            @Override
                            protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                                if (!isEnabledRuntime()) return;
                                if (param.args == null || param.args.length == 0) return;
                                for (Object arg : param.args) {
                                    String uin = extractUinFromObject(arg);
                                    if (uin != null) {
                                        String custom = RemoteConfigHelper.getCustomAvatarPath(uin);
                                        if (custom != null) {
                                            param.setResult(custom);
                                            AppLogger.i(TAG, "【IKernelAvatarService重定向】ID=" + uin + " -> " + custom);
                                            return;
                                        }
                                    }
                                }
                            }
                        });
                        count++;
                    }

                    // 2. 批量路径查询
                    if (Map.class.isAssignableFrom(m.getReturnType()) && mName.contains("AvatarPath")) {
                        XposedBridge.hookMethod(m, new XC_MethodHook() {
                            @Override
                            protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                                if (!isEnabledRuntime()) return;
                                if (param.args == null || param.args.length == 0) return;
                                Object listArg = null;
                                for (Object arg : param.args) {
                                    if (arg instanceof List) {
                                        listArg = arg;
                                        break;
                                    }
                                }
                                if (listArg == null) return;

                                List<?> list = (List<?>) listArg;
                                Map<Object, Object> resultMap = (param.getResult() instanceof Map)
                                        ? new HashMap<>((Map<?, ?>) param.getResult())
                                        : new HashMap<>();

                                boolean modified = false;
                                for (Object item : list) {
                                    String id = extractUinFromObject(item);
                                    if (id != null) {
                                        String custom = RemoteConfigHelper.getCustomAvatarPath(id);
                                        if (custom != null) {
                                            resultMap.put(item, custom);
                                            modified = true;
                                            AppLogger.i(TAG, "【IKernelAvatarService批量重定向】ID=" + id + " -> " + custom);
                                        }
                                    }
                                }
                                if (modified) {
                                    param.setResult(resultMap);
                                }
                            }
                        });
                        count++;
                    }
                }
                AppLogger.i(TAG, "已成功挂载 " + clsName + " 内核头像服务探针 (方法数: " + count + ")！");
            } catch (Throwable t) {
                AppLogger.e(TAG, "hookKernelAvatarService 异常: " + clsName, t);
            }
        }
    }

    private void hookAvatarDataService(ClassLoader cl) {
        try {
            Class<?> dataServiceClass = XposedHelpers.findClassIfExists(
                    "com.tencent.mobileqq.avatar.api.impl.QQAvatarDataServiceImpl", cl);
            if (dataServiceClass == null) return;

            int count = 0;
            for (Method m : dataServiceClass.getDeclaredMethods()) {
                if ("getCustomFaceFilePath".equals(m.getName())) {
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                            if (!isEnabledRuntime()) return;
                            if (param.args == null || param.args.length == 0) return;
                            for (Object arg : param.args) {
                                String uin = extractUinFromObject(arg);
                                if (uin != null) {
                                    String customPath = RemoteConfigHelper.getCustomAvatarPath(uin);
                                    if (customPath != null) {
                                        param.setResult(customPath);
                                        return;
                                    }
                                }
                            }
                        }
                    });
                    count++;
                } else if ("isFaceFileExist".equals(m.getName())) {
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                            if (!isEnabledRuntime()) return;
                            if (param.args == null || param.args.length == 0) return;
                            for (Object arg : param.args) {
                                String uin = extractUinFromObject(arg);
                                if (uin != null) {
                                    String customPath = RemoteConfigHelper.getCustomAvatarPath(uin);
                                    if (customPath != null) {
                                        param.setResult(Boolean.TRUE);
                                        return;
                                    }
                                }
                            }
                        }
                    });
                    count++;
                } else if ("getBitmapFromCache".equals(m.getName())) {
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                            if (!isEnabledRuntime()) return;
                            if (param.args == null || param.args.length == 0) return;
                            for (Object arg : param.args) {
                                String uin = extractUinFromObject(arg);
                                if (uin != null) {
                                    String customPath = RemoteConfigHelper.getCustomAvatarPath(uin);
                                    if (customPath != null) {
                                        Bitmap circleBm = getOrCreateCircleBitmap(uin, customPath);
                                        if (circleBm != null) {
                                            param.setResult(circleBm);
                                            return;
                                        }
                                    }
                                }
                            }
                        }
                    });
                    count++;
                }
            }
            AppLogger.i(TAG, "已成功挂载 QQAvatarDataServiceImpl 头像服务探针 (方法数: " + count + ")！");
        } catch (Throwable t) {
            AppLogger.e(TAG, "hookAvatarDataService 异常", t);
        }
    }

    private void hookFaceDecoder(ClassLoader cl) {
        String[] decoderClasses = {
                "com.tencent.mobileqq.app.face.FaceDecoder",
                "com.tencent.mobileqq.util.FaceDecoder",
                "com.tencent.mobileqq.avatar.api.impl.QQAvatarServiceImpl"
        };
        for (String clsName : decoderClasses) {
            try {
                Class<?> clazz = XposedHelpers.findClassIfExists(clsName, cl);
                if (clazz == null) continue;
                int count = 0;
                for (Method m : clazz.getDeclaredMethods()) {
                    if (!sHookedMethodSet.add(m)) continue;
                    String mName = m.getName();
                    if (mName.equals("getBitmapFromCache") && Bitmap.class.isAssignableFrom(m.getReturnType())) {
                        XposedBridge.hookMethod(m, new XC_MethodHook() {
                            @Override
                            protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                                if (!isEnabledRuntime()) return;
                                if (param.args == null || param.args.length == 0) return;
                                for (Object arg : param.args) {
                                    String uin = extractUinFromObject(arg);
                                    if (uin != null) {
                                        String customPath = RemoteConfigHelper.getCustomAvatarPath(uin);
                                        if (customPath != null) {
                                            Bitmap circleBm = getOrCreateCircleBitmap(uin, customPath);
                                            if (circleBm != null) {
                                                param.setResult(circleBm);
                                                return;
                                            }
                                        }
                                    }
                                }
                            }
                        });
                        count++;
                    } else if ("onDecodeTaskCompleted".equals(mName) && m.getParameterTypes().length >= 4) {
                        XposedBridge.hookMethod(m, new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                                if (!isEnabledRuntime()) return;
                                if (param.args == null || param.args.length < 4) return;
                                String uin = extractUinFromObject(param.args[2]);
                                if (uin != null) {
                                    String customPath = RemoteConfigHelper.getCustomAvatarPath(uin);
                                    if (customPath != null) {
                                        Bitmap circleBm = getOrCreateCircleBitmap(uin, customPath);
                                        if (circleBm != null) {
                                            param.args[3] = circleBm;
                                            AppLogger.i(TAG, "【FaceDecoder.onDecodeTaskCompleted 替换成功】UIN=" + uin);
                                        }
                                    }
                                }
                            }
                        });
                        count++;
                    }
                }
                AppLogger.i(TAG, "已成功挂载 " + clsName + " 头像缓存探针 (方法数: " + count + ")！");
            } catch (Throwable t) {
                AppLogger.d(TAG, "hookFaceDecoder 降级: " + clsName + ", " + t.getMessage());
            }
        }
    }

    private static volatile Field sRecentPeerUinField = null;
    private static volatile Field sRecentPeerUidField = null;
    private static volatile Method sRecentGetPeerUinMethod = null;
    private static volatile Method sRecentGetPeerUidMethod = null;
    private static volatile boolean sRecentContactInfoFieldsResolved = false;

    private void hookRecentContactInfo(ClassLoader cl) {
        try {
            Class<?> recentClass = XposedHelpers.findClassIfExists(
                    "com.tencent.qqnt.kernel.nativeinterface.RecentContactInfo", cl);
            if (recentClass == null) return;

            Method getAvatarPathMethod = XposedHelpers.findMethodExactIfExists(recentClass, "getAvatarPath");
            if (getAvatarPathMethod != null) {
                XposedBridge.hookMethod(getAvatarPathMethod, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                        if (!isEnabledRuntime()) return;
                        if (!sRecentContactInfoFieldsResolved) {
                            synchronized (CustomAvatarFeature.class) {
                                if (!sRecentContactInfoFieldsResolved) {
                                    Class<?> cls = param.thisObject.getClass();
                                    sRecentPeerUinField = XposedHelpers.findFieldIfExists(cls, "peerUin");
                                    if (sRecentPeerUinField != null) sRecentPeerUinField.setAccessible(true);
                                    sRecentGetPeerUinMethod = XposedHelpers.findMethodExactIfExists(cls, "getPeerUin");
                                    if (sRecentGetPeerUinMethod != null) sRecentGetPeerUinMethod.setAccessible(true);
                                    sRecentPeerUidField = XposedHelpers.findFieldIfExists(cls, "peerUid");
                                    if (sRecentPeerUidField != null) sRecentPeerUidField.setAccessible(true);
                                    sRecentGetPeerUidMethod = XposedHelpers.findMethodExactIfExists(cls, "getPeerUid");
                                    if (sRecentGetPeerUidMethod != null) sRecentGetPeerUidMethod.setAccessible(true);
                                    sRecentContactInfoFieldsResolved = true;
                                }
                            }
                        }

                        long peerUin = 0L;
                        String peerUid = null;
                        try {
                            if (sRecentPeerUinField != null) {
                                Object val = sRecentPeerUinField.get(param.thisObject);
                                if (val instanceof Number) peerUin = ((Number) val).longValue();
                            }
                        } catch (Exception e) {
                            AppLogger.d(TAG, "读取 sRecentPeerUinField 安全跳过: " + e.getMessage());
                        }
                        if (peerUin == 0L && sRecentGetPeerUinMethod != null) {
                            try {
                                Object val = sRecentGetPeerUinMethod.invoke(param.thisObject);
                                if (val instanceof Number) peerUin = ((Number) val).longValue();
                            } catch (Exception e) {
                                AppLogger.d(TAG, "调用 sRecentGetPeerUinMethod 安全跳过: " + e.getMessage());
                            }
                        }
                        try {
                            if (sRecentPeerUidField != null) {
                                Object val = sRecentPeerUidField.get(param.thisObject);
                                if (val instanceof String) peerUid = (String) val;
                            }
                        } catch (Exception e) {
                            AppLogger.d(TAG, "读取 sRecentPeerUidField 安全跳过: " + e.getMessage());
                        }
                        if (peerUid == null && sRecentGetPeerUidMethod != null) {
                            try {
                                Object val = sRecentGetPeerUidMethod.invoke(param.thisObject);
                                if (val instanceof String) peerUid = (String) val;
                            } catch (Exception e) {
                                AppLogger.d(TAG, "调用 sRecentGetPeerUidMethod 安全跳过: " + e.getMessage());
                            }
                        }

                        if (peerUin > 0 && peerUid != null) {
                            UidUinHelper.bindUinAndUid(String.valueOf(peerUin), peerUid);
                        }
                        String targetId = (peerUin > 0) ? String.valueOf(peerUin) : peerUid;
                        if (targetId != null) {
                            String customPath = RemoteConfigHelper.getCustomAvatarPath(targetId);
                            if (customPath != null) {
                                param.setResult(customPath);
                                AppLogger.i(TAG, "【RecentContactInfo头像重定向成功】target=" + targetId + " -> " + customPath);
                            }
                        }
                    }
                });
                AppLogger.i(TAG, "已成功挂载 RecentContactInfo#getAvatarPath 会话列表头像重定向探针！");
            }
        } catch (Throwable t) {
            AppLogger.e(TAG, "hookRecentContactInfo 异常", t);
        }
    }

    private void hookMemberInfo(ClassLoader cl) {
        try {
            Class<?> memberClass = XposedHelpers.findClassIfExists(
                    "com.tencent.qqnt.kernel.nativeinterface.MemberInfo", cl);
            if (memberClass == null) return;

            Method getAvatarPathMethod = XposedHelpers.findMethodExactIfExists(memberClass, "getAvatarPath");
            if (getAvatarPathMethod != null) {
                XposedBridge.hookMethod(getAvatarPathMethod, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                        if (!isEnabledRuntime()) return;
                        long uin = 0L;
                        String uid = null;
                        try {
                            uin = XposedHelpers.getLongField(param.thisObject, "uin");
                        } catch (Exception e) {
                            // 字段uin读取
                        }
                        try {
                            uid = (String) XposedHelpers.getObjectField(param.thisObject, "uid");
                        } catch (Exception e) {
                            // 字段uid读取
                        }
                        if (uin > 0 && uid != null) {
                            UidUinHelper.bindUinAndUid(String.valueOf(uin), uid);
                        }
                        String targetId = (uin > 0) ? String.valueOf(uin) : uid;
                        if (targetId != null) {
                            String customPath = RemoteConfigHelper.getCustomAvatarPath(targetId);
                            if (customPath != null) {
                                param.setResult(customPath);
                            }
                        }
                    }
                });
                AppLogger.i(TAG, "已成功挂载 MemberInfo#getAvatarPath 群成员头像重定向探针！");
            }
        } catch (Throwable t) {
            AppLogger.e(TAG, "hookMemberInfo 异常", t);
        }
    }

    private static final java.util.Set<Class<?>> hookedAdapterClassSet = Collections.synchronizedSet(new java.util.HashSet<>());

    private static void applyAvatarToRowView(View row, String uin, Bitmap bm) {
        if (row == null || uin == null || bm == null) return;

        // [P1-01 严格时序]：先清整棵子树历史残余，再为目标打标设图，杜绝自身抹杀
        clearTagRecursively(row, ID_CUSTOM_AVATAR_TAG);
        clearTagRecursively(row, com.emoji.reactor.util.QQConstants.ID_CUSTOM_AVATAR_TAG);

        row.setTag(ID_CUSTOM_AVATAR_TAG, Boolean.TRUE);

        // 1. 递归扫描 itemView 子节点，根据物理特征定位头像 ImageView ([P0-01])
        ImageView targetIv = findAvatarImageView(row);
        if (targetIv != null) {
            targetIv.setTag(ID_CUSTOM_AVATAR_TAG, uin);
            if (targetIv.getParent() instanceof ViewGroup) {
                ((ViewGroup) targetIv.getParent()).setTag(ID_CUSTOM_AVATAR_TAG, uin);
            }
            targetIv.setImageBitmap(bm);
            targetIv.postInvalidate();
            AppLogger.i(TAG, "【列表Row绑定物理特征头像ImageView成功】UIN=" + uin);
            return;
        }

        // 2. 现代专属头像容器匹配（QQProAvatarView / VasAvatar / AvatarLayout / RecentAvatar 等）
        for (View v : findAllViews(row)) {
            String clsName = v.getClass().getName();
            if (clsName.contains("QQProAvatarView") || clsName.contains("VasAvatar") || clsName.contains("AvatarLayout")
                    || clsName.contains("RecentAvatar") || clsName.contains("AsyncImageView") || clsName.contains("FeedProAvatar")
                    || clsName.contains("QzoneAvatar") || clsName.contains("AvatarView") || clsName.contains("UserAvatar")) {
                if (v instanceof ViewGroup) {
                    applyOverlayToContainer((ViewGroup) v, uin, bm);
                    AppLogger.i(TAG, "【列表专属头像控件覆盖成功】UIN=" + uin);
                    return;
                } else if (v instanceof ImageView) {
                    v.setTag(ID_CUSTOM_AVATAR_TAG, uin);
                    ((ImageView) v).setImageBitmap(bm);
                    AppLogger.i(TAG, "【列表专属头像ImageView覆盖成功】UIN=" + uin);
                    return;
                } else {
                    v.setTag(ID_CUSTOM_AVATAR_TAG, uin);
                    ensureDispatchDrawHooked(v.getClass());
                    v.postInvalidate();
                    AppLogger.i(TAG, "【列表专属自绘头像View打标成功】UIN=" + uin);
                    return;
                }
            }
        }
    }

    private static void clearAvatarFromRowView(View row) {
        if (row == null) return;
        // 关键性能优化：若整棵子树从未绑定过自定义头像，无分配短路跳过，避免无效重绘
        if (!hasCustomAvatarTagRecursively(row)) {
            return;
        }
        clearCustomAvatarViewsRecursively(row);
    }

    private static volatile Boolean sIsSandHookRuntime;

    /**
     * 精准识别当前是否运行在 SandHook（如旧版 LSPatch/太极）兼容层上。
     * 在 FPA / LSPosed (LSPlant) 环境下返回 false，保持原有行为 100% 不变。
     */
    static boolean isSandHookRuntime() {
        Boolean cached = sIsSandHookRuntime;
        if (cached != null) return cached;
        boolean detected = false;
        try {
            ClassLoader[] loaders = new ClassLoader[] {
                    XposedBridge.class.getClassLoader(),
                    CustomAvatarFeature.class.getClassLoader()
            };
            for (ClassLoader cl : loaders) {
                if (cl == null) continue;
                try {
                    Class.forName("com.swift.sandhook.xposedcompat.methodgen.DynamicBridge", false, cl);
                    detected = true;
                    break;
                } catch (ClassNotFoundException ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
        sIsSandHookRuntime = detected;
        return detected;
    }

    private void hookRecyclerView(ClassLoader cl) {
        if (isSandHookRuntime()) {
            AppLogger.i(TAG, "检测到 SandHook 运行环境，跳过 RecyclerView 动态 Adapter Hook 以防止 Android 10 ART/GC 崩溃");
            return;
        }
        String[] rvClasses = {
                "androidx.recyclerview.widget.RecyclerView",
                "com.tencent.widget.RecyclerView"
        };
        for (String rvCls : rvClasses) {
            try {
                Class<?> clazz = XposedHelpers.findClassIfExists(rvCls, cl);
                if (clazz == null) continue;
                for (Method m : clazz.getDeclaredMethods()) {
                    if ("setAdapter".equals(m.getName()) && m.getParameterTypes().length == 1) {
                        if (sHookedMethodSet.add(m)) {
                            XposedBridge.hookMethod(m, new XC_MethodHook() {
                                @Override
                                protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                                    if (!isEnabledRuntime()) return;
                                    if (param.args != null && param.args.length > 0 && param.args[0] != null) {
                                        hookDynamicRecyclerViewAdapter(param.args[0].getClass());
                                    }
                                }
                            });
                        }
                    }
                }
                AppLogger.i(TAG, "已成功挂载 RecyclerView.setAdapter: " + rvCls);
            } catch (Throwable t) {
                AppLogger.d(TAG, "hookRecyclerView 跳过: " + rvCls + ", " + t.getMessage());
            }
        }
    }

    private void hookDynamicRecyclerViewAdapter(Class<?> clazz) {
        if (clazz == null || isSandHookRuntime() || !hookedAdapterClassSet.add(clazz)) return;
        try {
            Class<?> curr = clazz;
            while (curr != null && curr != Object.class) {
                String cName = curr.getName();
                if (cName.equals("androidx.recyclerview.widget.RecyclerView$Adapter")
                        || cName.equals("com.tencent.widget.RecyclerView$Adapter")) {
                    break;
                }
                for (Method m : curr.getDeclaredMethods()) {
                    if (Modifier.isAbstract(m.getModifiers())) continue;
                    if ("onBindViewHolder".equals(m.getName()) && m.getParameterTypes().length >= 2) {
                        if (!sHookedMethodSet.add(m)) continue;
                        XposedBridge.hookMethod(m, new XC_MethodHook() {
                            @Override
                            protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                                if (!isEnabledRuntime()) return;
                                if (param.args == null || param.args.length < 2) return;
                                Object holder = param.args[0];
                                if (!(param.args[1] instanceof Number)) return;
                                int pos = ((Number) param.args[1]).intValue();
                                Object adapter = param.thisObject;
                                String rawId = null;
                                try {
                                    Object item = XposedHelpers.callMethod(adapter, "getItem", pos);
                                    rawId = extractRawIdFromObject(item);
                                } catch (Exception e) {
                                    // 试探getItem
                                }
                                if (rawId == null) {
                                    rawId = extractRawIdFromObject(holder);
                                }
                                View row = null;
                                try {
                                    row = (View) XposedHelpers.getObjectField(holder, "itemView");
                                } catch (Exception e) {
                                    // 试探itemView
                                }
                                if (row == null && holder instanceof androidx.recyclerview.widget.RecyclerView.ViewHolder) {
                                    row = ((androidx.recyclerview.widget.RecyclerView.ViewHolder) holder).itemView;
                                }
                                if (row != null) {
                                    if (rawId != null) {
                                        String custom = RemoteConfigHelper.getCustomAvatarPath(rawId);
                                        if (custom != null) {
                                            Bitmap bm = getOrCreateCircleBitmap(rawId, custom);
                                            if (bm != null) {
                                                applyAvatarToRowView(row, rawId, bm);
                                                AppLogger.i(TAG, "【动态RecyclerView适配器绑定成功】Adapter=" + adapter.getClass().getSimpleName() + ", ID=" + rawId);
                                            }
                                        } else {
                                            clearAvatarFromRowView(row);
                                        }
                                    } else {
                                        // 若当前项无法直接提取 ID (例如缺少 getItem 方法的通用 RecyclerView)，仅在原先持有受控 Tag 时清理
                                        if (row.getTag(ID_CUSTOM_AVATAR_TAG) != null) {
                                            clearAvatarFromRowView(row);
                                        }
                                    }
                                }
                            }
                        });
                    }
                }
                curr = curr.getSuperclass();
            }
            AppLogger.i(TAG, "已成功动态挂载 RecyclerView 适配器: " + clazz.getName());
        } catch (Throwable t) {
            AppLogger.d(TAG, "hookDynamicRecyclerViewAdapter 异常: " + clazz.getName() + ", " + t.getMessage());
        }
    }

    private void hookDynamicAdapterClass(Class<?> clazz) {
        if (clazz == null || !hookedAdapterClassSet.add(clazz)) return;
        try {
            Class<?> curr = clazz;
            while (curr != null && curr != Object.class) {
                String cName = curr.getName();
                if (cName.equals("android.widget.BaseAdapter") || cName.equals("android.widget.ListAdapter") || cName.equals("android.widget.Adapter")) {
                    break;
                }
                for (Method m : curr.getDeclaredMethods()) {
                    if (Modifier.isAbstract(m.getModifiers())) continue;
                    if (!sHookedMethodSet.add(m)) continue;
                    if ("getView".equals(mNameCheck(m)) && m.getParameterTypes().length == 3) {
                        XposedBridge.hookMethod(m, new XC_MethodHook() {
                            @Override
                            protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                                if (!isEnabledRuntime()) return;
                                View row = (View) param.getResult();
                                if (row == null) return;
                                Object adapter = param.thisObject;
                                int pos = (Integer) param.args[0];
                                String rawId = null;
                                try {
                                    Object item = XposedHelpers.callMethod(adapter, "getItem", pos);
                                    rawId = extractRawIdFromObject(item);
                                    if (rawId != null) {
                                        AppLogger.i(TAG, "【动态适配器命中getItem】pos=" + pos + ", rawId=" + rawId + ", item=" + item.getClass().getName());
                                    }
                                } catch (Exception e) {
                                    // 试探getItem
                                }
                                if (rawId != null) {
                                    String custom = RemoteConfigHelper.getCustomAvatarPath(rawId);
                                    if (custom != null) {
                                        Bitmap bm = getOrCreateCircleBitmap(rawId, custom);
                                         if (bm != null) {
                                             applyAvatarToRowView(row, rawId, bm);
                                         }
                                     } else {
                                         clearAvatarFromRowView(row);
                                     }
                                 }
                             }
                         });
                     } else if ("getChildView".equals(mNameCheck(m)) && m.getParameterTypes().length == 5) {
                         XposedBridge.hookMethod(m, new XC_MethodHook() {
                             @Override
                             protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                                 if (!isEnabledRuntime()) return;
                                 View row = (View) param.getResult();
                                 if (row == null) return;
                                 Object adapter = param.thisObject;
                                 int gPos = (Integer) param.args[0];
                                 int cPos = (Integer) param.args[1];
                                 String rawId = null;
                                 try {
                                     Object item = XposedHelpers.callMethod(adapter, "getChild", gPos, cPos);
                                     rawId = extractRawIdFromObject(item);
                                 } catch (Exception e) {
                                     // 试探getChild
                                 }
                                 if (rawId != null) {
                                     String custom = RemoteConfigHelper.getCustomAvatarPath(rawId);
                                     if (custom != null) {
                                         Bitmap bm = getOrCreateCircleBitmap(rawId, custom);
                                         if (bm != null) {
                                             applyAvatarToRowView(row, rawId, bm);
                                         }
                                     } else {
                                         clearAvatarFromRowView(row);
                                     }
                                 }
                            }
                        });
                    }
                }
                curr = curr.getSuperclass();
            }
            AppLogger.i(TAG, "已成功动态挂载适配器: " + clazz.getName());
        } catch (Throwable t) {
            AppLogger.d(TAG, "hookDynamicAdapterClass 异常: " + clazz.getName() + ", " + t.getMessage());
        }
    }

    private static String mNameCheck(Method m) {
        return m != null ? m.getName() : "";
    }

    private void hookListAdapters(ClassLoader cl) {
        String[] adapterClasses = {
                "com.tencent.mobileqq.friend.group.GroupListAdapter",
                "com.tencent.mobileqq.adapter.ak",
                "com.tencent.mobileqq.activity.TroopMemberListActivity$u",
                "com.tencent.mobileqq.activity.TroopMemberListActivity$TroopMemberListAdapter",
                "com.tencent.mobileqq.activity.contacts.friend.BuddyListAdapter",
                "com.tencent.mobileqq.adapter.BuddyListAdapter",
                "com.tencent.mobileqq.troop.memberlist.TroopMemberListAdapter",
                "com.tencent.mobileqq.activity.TroopMemberListActivity"
        };
        for (String clsName : adapterClasses) {
            try {
                Class<?> clazz = XposedHelpers.findClassIfExists(clsName, cl);
                if (clazz == null) continue;
                hookDynamicAdapterClass(clazz);
            } catch (Throwable t) {
                AppLogger.d(TAG, "hookListAdapters 降级: " + clsName + ", " + t.getMessage());
            }
        }

        // 挂载好友列表核心解码回调 ak.onDecodeTaskCompleted
        try {
            Class<?> akClass = XposedHelpers.findClassIfExists("com.tencent.mobileqq.adapter.ak", cl);
            if (akClass != null) {
                for (Method m : akClass.getDeclaredMethods()) {
                    if ("onDecodeTaskCompleted".equals(m.getName()) && m.getParameterTypes().length >= 4) {
                        XposedBridge.hookMethod(m, new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                                if (!isEnabledRuntime()) return;
                                if (param.args == null || param.args.length < 4) return;
                                String uin = extractUinFromObject(param.args[2]);
                                if (uin != null) {
                                    String custom = RemoteConfigHelper.getCustomAvatarPath(uin);
                                    if (custom != null) {
                                        Bitmap circleBm = getOrCreateCircleBitmap(uin, custom);
                                        if (circleBm != null) {
                                            param.args[3] = circleBm;
                                            AppLogger.i(TAG, "【ak.onDecodeTaskCompleted 替换成功】UIN=" + uin);
                                        }
                                    }
                                }
                            }
                        });
                    }
                }
            }
        } catch (Exception e) {
            AppLogger.d(TAG, "hook akClass 跳过: " + e.getMessage());
        }

        // 精准挂载 TroopMemberListActivity 列表项赋值 setItemViewValue
        try {
            Class<?> troopMemberActClass = XposedHelpers.findClassIfExists("com.tencent.mobileqq.activity.TroopMemberListActivity", cl);
            if (troopMemberActClass != null) {
                for (Method m : troopMemberActClass.getDeclaredMethods()) {
                    if ("setItemViewValue".equals(m.getName()) && m.getParameterTypes().length >= 2) {
                        XposedBridge.hookMethod(m, new XC_MethodHook() {
                            @Override
                            protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                                if (!isEnabledRuntime()) return;
                                Object holder = param.args[0];
                                Object item = param.args[1];
                                String rawId = extractRawIdFromObject(item);
                                if (rawId == null) {
                                    rawId = extractRawIdFromObject(holder);
                                }
                                if (rawId != null) {
                                    String custom = RemoteConfigHelper.getCustomAvatarPath(rawId);
                                    View row = null;
                                    if (holder instanceof View) {
                                        row = (View) holder;
                                    } else if (holder != null) {
                                        try {
                                            row = (View) XposedHelpers.getObjectField(holder, "itemView");
                                        } catch (Exception e) {
                                            // 试探itemView
                                        }
                                        if (row == null) {
                                            try {
                                                row = (View) XposedHelpers.getObjectField(holder, "a");
                                            } catch (Exception e) {
                                                // 试探a
                                            }
                                        }
                                    }
                                    if (row != null) {
                                        if (custom != null) {
                                            Bitmap bm = getOrCreateCircleBitmap(rawId, custom);
                                            if (bm != null) {
                                                applyAvatarToRowView(row, rawId, bm);
                                                AppLogger.i(TAG, "【setItemViewValue成功注入群成员头像】ID=" + rawId);
                                            }
                                        } else {
                                            clearAvatarFromRowView(row);
                                        }
                                    }
                                }
                            }
                        });
                    }
                }
            }
        } catch (Exception e) {
            AppLogger.d(TAG, "hook troopMemberActClass 跳过: " + e.getMessage());
        }
    }

    private void hookLibra(ClassLoader cl) {
        if (cl == null) return;
        try {
            Class<?> optionClass = XposedHelpers.findClassIfExists("com.tencent.libra.request.Option", cl);
            if (optionClass == null) return;

            XC_MethodHook urlHook = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                    if (!isEnabledRuntime()) return;
                    if (param.args == null || param.args.length == 0) return;
                    Object arg = param.args[0];
                    if (!(arg instanceof String)) return;
                    String urlStr = (String) arg;
                    if (urlStr.isEmpty()) return;

                    boolean isAvatarUrl = urlStr.contains("qlogo") || urlStr.contains("avatar") 
                            || urlStr.contains("head") || urlStr.contains("face");
                    boolean isChatPic = urlStr.contains("gchatpic") || urlStr.contains("c2cpic") 
                            || urlStr.contains("chatthumb") || urlStr.contains("offpic");
                    if (!isAvatarUrl || isChatPic) return;

                    // 1. 优先尝试从 Option 实例的 targetView 或 model 提取目标 UIN
                    String targetId = null;
                    try {
                        Method mGetView = XposedHelpers.findMethodExactIfExists(param.thisObject.getClass(), "getTargetView");
                        if (mGetView != null) {
                            Object v = mGetView.invoke(param.thisObject);
                            if (v instanceof View) targetId = extractRawIdFromObject(v);
                        }
                    } catch (Exception e) {
                        AppLogger.d(TAG, "getTargetView 反射安全跳过: " + e.getMessage());
                    }
                    if (targetId == null) {
                        try {
                            Field fView = XposedHelpers.findFieldIfExists(param.thisObject.getClass(), "targetView");
                            if (fView != null) {
                                Object v = fView.get(param.thisObject);
                                if (v instanceof View) targetId = extractRawIdFromObject(v);
                            }
                        } catch (Exception e) {
                            AppLogger.d(TAG, "targetView 字段读取安全跳过: " + e.getMessage());
                        }
                    }
                    if (targetId == null) {
                        try {
                            Field fModel = XposedHelpers.findFieldIfExists(param.thisObject.getClass(), "model");
                            if (fModel != null) {
                                Object m = fModel.get(param.thisObject);
                                targetId = extractRawIdFromObject(m);
                            }
                        } catch (Exception e) {
                            AppLogger.d(TAG, "model 字段读取安全跳过: " + e.getMessage());
                        }
                    }
                    if (targetId != null) {
                        String customPath = RemoteConfigHelper.getCustomAvatarPath(targetId);
                        if (customPath != null) {
                            learnOidbToken(urlStr, targetId);
                            param.args[0] = "file://" + customPath;
                            AppLogger.i(TAG, "【Libra Option.setUrl 命中TargetView重定向】UIN=" + targetId + " -> file://" + customPath);
                            return;
                        }
                    }

                    // 2. 检查 URL 是否直接包含 UIN 或已学习到的 OIDB Token
                    for (String uin : RemoteConfigHelper.getAllConfiguredUins()) {
                        String uid = UidUinHelper.getUidFromUin(uin);
                        boolean matches = urlStr.contains(uin) || (uid != null && !uid.isEmpty() && urlStr.contains(uid));
                        if (!matches && !sOidbTokenToUinMap.isEmpty()) {
                            for (Map.Entry<String, String> tokenEntry : sOidbTokenToUinMap.entrySet()) {
                                if (uin.equals(tokenEntry.getValue()) && urlStr.contains(tokenEntry.getKey())) {
                                    matches = true;
                                    break;
                                }
                            }
                        }
                        if (matches) {
                            String customPath = RemoteConfigHelper.getCustomAvatarPath(uin);
                            if (customPath != null) {
                                File f = new File(customPath);
                                if (f.exists() && f.length() > 0) {
                                    param.args[0] = "file://" + customPath;
                                    AppLogger.i(TAG, "【Libra Option.setUrl 重定向成功】UIN=" + uin + " -> " + customPath);
                                    return;
                                }
                            }
                        }
                    }
                }
            };

            java.util.Set<Method> allMethods = new java.util.HashSet<>();
            allMethods.addAll(java.util.Arrays.asList(optionClass.getDeclaredMethods()));
            allMethods.addAll(java.util.Arrays.asList(optionClass.getMethods()));
            for (Method m : allMethods) {
                String mName = m.getName();
                if (("setUrl".equals(mName) || "setRequestUrl".equals(mName) || "load".equals(mName))
                        && m.getParameterTypes().length == 1 && m.getParameterTypes()[0] == String.class
                        && sHookedMethodSet.add(m)) {
                    XposedBridge.hookMethod(m, urlHook);
                }
            }
            AppLogger.i(TAG, "已成功挂载 Tencent Libra 图片框架探针！");
        } catch (Throwable t) {
            AppLogger.d(TAG, "hookLibra 异常: " + t.getMessage());
        }
    }

    private void hookQzone(ClassLoader cl) {
        if (cl == null) return;
        String[] qzoneClasses = {
                "com.qzone.reborn.feedx.widget.QZoneUserAvatarView",
                "com.qzone.cover.ui.QzoneAvatarDecorator",
                "com.qzone.cover.ui.QzoneFacadeDecorator",
                "com.qzone.reborn.feedpro.widget.avatar.QzoneFeedProAvatarView",
                "com.qzone.reborn.feedpro.widget.avatar.QzoneAvatarView",
                "com.qzone.module.feedcomponent.ui.AvatarView",
                "com.qzone.widget.AsyncImageView",
                "cooperation.qzone.util.QZoneFaceUtils",
                "cooperation.qzone.widget.QzoneAvatarView",
                "com.tencent.qzone.view.QzoneAvatarView",
                "com.tencent.qzone.image.ImageLoader",
                "com.qzone.module.feedcomponent.ui.FeedViewBuilder"
        };
        for (String clsName : qzoneClasses) {
            try {
                Class<?> clazz = XposedHelpers.findClassIfExists(clsName, cl);
                if (clazz == null) continue;

                // 针对 QzoneAvatarDecorator 与 QzoneFacadeDecorator 权威底层 Drawable 拦截
                if ("com.qzone.cover.ui.QzoneAvatarDecorator".equals(clsName) || "com.qzone.cover.ui.QzoneFacadeDecorator".equals(clsName)) {
                    Context appCtx = MainHook.getAppContext();
                    android.content.res.Resources res = appCtx != null ? appCtx.getResources() : null;
                    for (Method m : clazz.getDeclaredMethods()) {
                        if ("i".equals(m.getName()) && m.getParameterTypes().length == 1
                                && Drawable.class.isAssignableFrom(m.getReturnType()) && sHookedMethodSet.add(m)) {
                            XposedBridge.hookMethod(m, new XC_MethodHook() {
                                @Override
                                protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                                    if (!isEnabledRuntime()) return;
                                    if (param.args == null || param.args.length == 0) return;
                                    String rawId = extractRawIdFromObject(param.args[0]);
                                    if (rawId != null) {
                                        String custom = RemoteConfigHelper.getCustomAvatarPath(rawId);
                                        if (custom != null) {
                                            Bitmap bm = getOrCreateCircleBitmap(rawId, custom);
                                            if (bm != null) {
                                                param.setResult(new android.graphics.drawable.BitmapDrawable(res, bm));
                                                AppLogger.i(TAG, "【" + clsName + ".i 拦截头像成功】ID=" + rawId);
                                            }
                                        }
                                    }
                                }
                            });
                        }
                    }
                    AppLogger.i(TAG, "已成功挂载 " + clsName + " 探针！");
                    continue;
                }

                // 针对 FeedViewBuilder 动态流模型与视图挂载
                if ("com.qzone.module.feedcomponent.ui.FeedViewBuilder".equals(clsName)) {
                    for (Method m : clazz.getDeclaredMethods()) {
                        if ("setFeedViewData".equals(m.getName()) && sHookedMethodSet.add(m)) {
                            XposedBridge.hookMethod(m, new XC_MethodHook() {
                                @Override
                                protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                                    if (!isEnabledRuntime()) return;
                                    if (param.args == null || param.args.length < 3) return;
                                    Object feedData = param.args[2];
                                    if (feedData == null) return;
                                    String rawId = extractRawIdFromObject(feedData);
                                    if (rawId != null) {
                                        String custom = RemoteConfigHelper.getCustomAvatarPath(rawId);
                                        if (custom != null) {
                                            mutateAvatarUrlInFeedData(feedData, rawId, "file://" + custom);
                                            Object feedView = param.args[1];
                                            if (feedView instanceof View) {
                                                Bitmap bm = getOrCreateCircleBitmap(rawId, custom);
                                                if (bm != null) {
                                                    applyAvatarToRowView((View) feedView, rawId, bm);
                                                    AppLogger.i(TAG, "【FeedViewBuilder注入头像成功】ID=" + rawId);
                                                }
                                            }
                                        }
                                    }
                                }
                            });
                        }
                    }
                    AppLogger.i(TAG, "已成功挂载 FeedViewBuilder#setFeedViewData 探针！");
                    continue;
                }

                // 针对 AsyncImageView 的精准 URL 拦截
                if ("com.qzone.widget.AsyncImageView".equals(clsName)) {
                    for (Method m : clazz.getDeclaredMethods()) {
                        String mName = m.getName();
                        if (mName.equals("onMeasure") || mName.equals("onLayout") || mName.equals("onDraw") || mName.equals("dispatchDraw")) continue;
                        Class<?>[] pts = m.getParameterTypes();
                        if (pts.length > 0 && pts[0] == String.class && sHookedMethodSet.add(m)) {
                            XposedBridge.hookMethod(m, new XC_MethodHook() {
                                @Override
                                protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                                    if (!isEnabledRuntime()) return;
                                    if (param.args == null || param.args.length == 0) return;
                                    Object arg0 = param.args[0];
                                    if (arg0 instanceof String) {
                                        String url = (String) arg0;
                                        for (String uin : RemoteConfigHelper.getAllConfiguredUins()) {
                                            boolean matches = url.contains(uin);
                                            if (!matches && !sOidbTokenToUinMap.isEmpty()) {
                                                for (Map.Entry<String, String> tokenEntry : sOidbTokenToUinMap.entrySet()) {
                                                    if (uin.equals(tokenEntry.getValue()) && url.contains(tokenEntry.getKey())) {
                                                        matches = true;
                                                        break;
                                                    }
                                                }
                                            }
                                            if (matches) {
                                                String custom = RemoteConfigHelper.getCustomAvatarPath(uin);
                                                if (custom != null) {
                                                    param.args[0] = "file://" + custom;
                                                    AppLogger.i(TAG, "【AsyncImageView URL重定向成功】UIN=" + uin + " -> file://" + custom);
                                                    return;
                                                }
                                            }
                                        }
                                    }
                                }
                            });
                        }
                    }
                    AppLogger.i(TAG, "已成功挂载 com.qzone.widget.AsyncImageView 探针！");
                    continue;
                }

                for (Method m : clazz.getDeclaredMethods()) {
                    if (!sHookedMethodSet.add(m)) continue;
                    String mName = m.getName();
                    if (Bitmap.class.isAssignableFrom(m.getReturnType())) {
                        XposedBridge.hookMethod(m, new XC_MethodHook() {
                            @Override
                            protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                                if (!isEnabledRuntime()) return;
                                if (param.args == null || param.args.length == 0) return;
                                for (Object arg : param.args) {
                                    String rawId = extractRawIdFromObject(arg);
                                    if (rawId != null) {
                                        String custom = RemoteConfigHelper.getCustomAvatarPath(rawId);
                                        if (custom != null) {
                                            Bitmap bm = getOrCreateCircleBitmap(rawId, custom);
                                            if (bm != null) {
                                                param.setResult(bm);
                                                AppLogger.i(TAG, "【QZoneFaceUtils拦截成功】ID=" + rawId);
                                                return;
                                            }
                                        }
                                    }
                                }
                            }
                        });
                    } else if (String.class.isAssignableFrom(m.getReturnType()) && (mName.contains("Face") || mName.contains("Avatar") || mName.contains("Url") || mName.contains("url"))) {
                        XposedBridge.hookMethod(m, new XC_MethodHook() {
                            @Override
                            protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                                if (!isEnabledRuntime()) return;
                                if (param.args == null || param.args.length == 0) return;
                                String rawId = null;
                                for (Object arg : param.args) {
                                    rawId = extractRawIdFromObject(arg);
                                    if (rawId != null) break;
                                }
                                if (rawId != null) {
                                    String custom = RemoteConfigHelper.getCustomAvatarPath(rawId);
                                    if (custom != null) {
                                        Object orig = param.getResult();
                                        if (orig instanceof String) {
                                            learnOidbToken((String) orig, rawId);
                                        }
                                        param.setResult("file://" + custom);
                                        AppLogger.i(TAG, "【QZoneFaceUtils getFaceUrl 拦截成功】ID=" + rawId + " -> file://" + custom);
                                        return;
                                    }
                                }
                            }
                        });
                    } else if (mName.contains("Avatar") || mName.contains("Face") || mName.contains("Feed") || mName.contains("User")
                            || mName.contains("bind") || mName.contains("update") || mName.contains("load")) {
                        if (m.getParameterTypes().length == 0) continue;
                        if (mName.equals("onMeasure") || mName.equals("onLayout") || mName.equals("onDraw") || mName.equals("dispatchDraw")
                                || mName.equals("setImageBitmap") || mName.equals("setImageDrawable") || mName.equals("setImageURI") || mName.equals("setTag")) {
                            continue;
                        }

                        XposedBridge.hookMethod(m, new XC_MethodHook() {
                            @Override
                            protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                                if (!isEnabledRuntime()) return;
                                if (Boolean.TRUE.equals(sIsSettingQzoneImage.get())) return;
                                try {
                                    sIsSettingQzoneImage.set(Boolean.TRUE);
                                    Object target = param.thisObject;
                                    String rawId = null;
                                    if (param.args != null) {
                                        for (Object arg : param.args) {
                                            rawId = extractRawIdFromObject(arg);
                                            if (rawId != null) {
                                                if (arg instanceof String) {
                                                    learnOidbToken((String) arg, rawId);
                                                }
                                                break;
                                            }
                                        }
                                    }
                                    if (rawId == null) {
                                        rawId = extractRawIdFromObject(target);
                                    }
                                    if (rawId != null) {
                                        String custom = RemoteConfigHelper.getCustomAvatarPath(rawId);
                                        if (custom != null) {
                                            Bitmap bm = getOrCreateCircleBitmap(rawId, custom);
                                            if (bm != null) {
                                                if (target instanceof ViewGroup) {
                                                    applyOverlayToContainer((ViewGroup) target, rawId, bm);
                                                } else if (target instanceof ImageView) {
                                                    ((ImageView) target).setTag(ID_CUSTOM_AVATAR_TAG, rawId);
                                                    ((ImageView) target).setImageBitmap(bm);
                                                }
                                                AppLogger.i(TAG, "【QzoneAvatarView设置成功】ID=" + rawId);
                                            }
                                        } else {
                                            if (target instanceof ViewGroup) {
                                                applyOverlayToContainer((ViewGroup) target, null, null);
                                            } else if (target instanceof ImageView) {
                                                ((ImageView) target).setTag(ID_CUSTOM_AVATAR_TAG, null);
                                            }
                                        }
                                    }
                                } finally {
                                    sIsSettingQzoneImage.remove();
                                }
                            }
                        });
                    }
                }
                AppLogger.i(TAG, "已成功挂载 " + clsName + " Qzone探针！");
            } catch (Throwable t) {
                AppLogger.d(TAG, "hookQzone 降级: " + clsName + ", " + t.getMessage());
            }
        }
    }

    private static void mutateAvatarUrlInFeedData(Object obj, String rawId, String newUrl) {
        mutateAvatarUrlInFeedData(obj, rawId, newUrl, 0);
    }

    private static void mutateAvatarUrlInFeedData(Object obj, String rawId, String newUrl, int depth) {
        if (obj == null || depth > 3) return;
        try {
            String[] urlFields = {"avatarUrl", "logo", "iconUrl", "url", "headUrl", "portrait"};
            for (String fName : urlFields) {
                try {
                    Object v = XposedHelpers.getObjectField(obj, fName);
                    if (v instanceof String) {
                        String oldUrl = (String) v;
                        if (!oldUrl.startsWith("file://")) {
                            learnOidbToken(oldUrl, rawId);
                        }
                        XposedHelpers.setObjectField(obj, fName, newUrl);
                    }
                } catch (Exception ignored) { AppLogger.logOnce(TAG, "probe", ignored); }
            }
            String[] subFields = {"cellUserInfo", "user", "userInfo", "cellUser", "userKey", "commInfo"};
            for (String sf : subFields) {
                try {
                    Object sub = XposedHelpers.getObjectField(obj, sf);
                    if (sub != null && sub != obj) {
                        mutateAvatarUrlInFeedData(sub, rawId, newUrl, depth + 1);
                    }
                } catch (Exception ignored) { AppLogger.logOnce(TAG, "probe", ignored); }
            }
        } catch (Exception ignored) { AppLogger.logOnce(TAG, "probe", ignored); }
    }

    private static void hookStUser(ClassLoader cl) {
        if (cl == null) return;
        try {
            Class<?> stUserClass = XposedHelpers.findClassIfExists("com.tencent.qqnt.kernel.nativeinterface.StUser", cl);
            if (stUserClass != null) {
                Method getPortraitMethod = XposedHelpers.findMethodExactIfExists(stUserClass, "getPortrait");
                if (getPortraitMethod != null && sHookedMethodSet.add(getPortraitMethod)) {
                    XposedBridge.hookMethod(getPortraitMethod, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                            if (!isEnabledRuntime()) return;
                            try {
                                Object obj = param.thisObject;
                                if (obj == null) return;
                                String uin = extractRawIdFromObject(XposedHelpers.getObjectField(obj, "uin"));
                                String uid = extractRawIdFromObject(XposedHelpers.getObjectField(obj, "uid"));
                                if (uin != null && uid != null) {
                                    UidUinHelper.bindUinAndUid(uin, uid);
                                }
                                String targetId = (uin != null && !uin.isEmpty()) ? uin : uid;
                                if (targetId == null) return;
                                String custom = RemoteConfigHelper.getCustomAvatarPath(targetId);
                                if (custom != null) {
                                    Object orig = param.getResult();
                                    if (orig instanceof String) {
                                        learnOidbToken((String) orig, targetId);
                                    }
                                    String localUri = "file://" + custom;
                                    param.setResult(localUri);
                                    AppLogger.i(TAG, "【StUser.getPortrait 源头拦截成功】ID=" + targetId + " -> " + localUri);
                                }
                            } catch (Throwable t) {
                                AppLogger.d(TAG, "getPortrait hook 安全跳过: " + t.getMessage());
                            }
                        }
                    });
                }

                Method getUinMethod = XposedHelpers.findMethodExactIfExists(stUserClass, "getUin");
                if (getUinMethod != null && sHookedMethodSet.add(getUinMethod)) {
                    XposedBridge.hookMethod(getUinMethod, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                            if (!isEnabledRuntime()) return;
                            try {
                                Object obj = param.thisObject;
                                if (obj == null) return;
                                String uin = extractRawIdFromObject(param.getResult());
                                String uid = extractRawIdFromObject(XposedHelpers.getObjectField(obj, "uid"));
                                if (uin != null && uid != null) {
                                    UidUinHelper.bindUinAndUid(uin, uid);
                                }
                            } catch (Throwable t) {
                                AppLogger.d(TAG, "getUin hook 安全跳过: " + t.getMessage());
                            }
                        }
                    });
                }
                AppLogger.i(TAG, "已成功挂载 NT StUser 空间/动态用户模型探针！");
            }

            Class<?> stFeedCellUserInfoClass = XposedHelpers.findClassIfExists("com.tencent.qqnt.kernel.nativeinterface.StFeedCellUserInfo", cl);
            if (stFeedCellUserInfoClass != null) {
                Method getUserMethod = XposedHelpers.findMethodExactIfExists(stFeedCellUserInfoClass, "getUser");
                if (getUserMethod != null && sHookedMethodSet.add(getUserMethod)) {
                    XposedBridge.hookMethod(getUserMethod, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                            if (!isEnabledRuntime()) return;
                            try {
                                Object user = param.getResult();
                                if (user == null) return;
                                String uin = extractRawIdFromObject(XposedHelpers.getObjectField(user, "uin"));
                                String uid = extractRawIdFromObject(XposedHelpers.getObjectField(user, "uid"));
                                String targetId = (uin != null && !uin.isEmpty()) ? uin : uid;
                                if (targetId != null) {
                                    String custom = RemoteConfigHelper.getCustomAvatarPath(targetId);
                                    if (custom != null) {
                                        Object portraitObj = XposedHelpers.getObjectField(user, "portrait");
                                        if (portraitObj instanceof String) {
                                            String portrait = (String) portraitObj;
                                            if (!portrait.startsWith("file://")) {
                                                learnOidbToken(portrait, targetId);
                                            }
                                        }
                                        XposedHelpers.setObjectField(user, "portrait", "file://" + custom);
                                        AppLogger.i(TAG, "【StFeedCellUserInfo.getUser 篡改 portrait 成功】ID=" + targetId);
                                    }
                                }
                            } catch (Throwable t) {
                                AppLogger.d(TAG, "getUser hook 安全跳过: " + t.getMessage());
                            }
                        }
                    });
                }
                AppLogger.i(TAG, "已成功挂载 NT StFeedCellUserInfo 探针！");
            }
        } catch (Throwable t) {
            AppLogger.d(TAG, "hookStUser 异常: " + t.getMessage());
        }
    }

    private static Bitmap getOrCreateCircleBitmap(String uin, String filePath) {
        if (uin == null || filePath == null) return null;
        File f = new File(filePath);
        if (!f.exists() || f.length() == 0) return null;

        long currentMod = f.lastModified();
        Long cachedMod = avatarLastModifiedMap.get(uin);
        if (cachedMod != null && cachedMod != currentMod) {
            circleBitmapCache.remove(uin);
            avatarLastModifiedMap.remove(uin);
        }

        Bitmap cached = circleBitmapCache.get(uin);
        if (cached != null && !cached.isRecycled()) {
            return cached;
        }

        try {
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(filePath, opts);
            int origW = opts.outWidth;
            int origH = opts.outHeight;
            int sampleSize = 1;
            while ((origW / sampleSize) > 512 || (origH / sampleSize) > 512) {
                sampleSize *= 2;
            }
            opts.inJustDecodeBounds = false;
            opts.inSampleSize = sampleSize;
            opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
            Bitmap raw = BitmapFactory.decodeFile(filePath, opts);
            if (raw == null) return null;

            Bitmap circle = createCircleBitmap(raw);
            if (raw != circle) {
                raw.recycle();
            }
            if (circle != null) {
                circleBitmapCache.put(uin, circle);
                avatarLastModifiedMap.put(uin, currentMod);
            }
            return circle;
        } catch (Throwable t) {
            AppLogger.e(TAG, "getOrCreateCircleBitmap 异常: " + uin, t);
            return null;
        }
    }

    private static Bitmap createCircleBitmap(Bitmap source) {
        if (source == null) return null;
        int size = Math.min(source.getWidth(), source.getHeight());
        Bitmap output = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(output);
        Paint paint = new Paint();
        paint.setAntiAlias(true);
        BitmapShader shader = new BitmapShader(source, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
        paint.setShader(shader);
        float r = size / 2f;
        canvas.drawCircle(r, r, r, paint);
        return output;
    }
}
