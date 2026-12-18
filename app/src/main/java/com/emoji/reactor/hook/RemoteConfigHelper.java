package com.emoji.reactor.hook;

import android.content.ContentResolver;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;

import com.emoji.reactor.data.ConfigContentProvider;
import com.emoji.reactor.data.ConfigManager;
import com.emoji.reactor.model.DefaultPresets;
import com.emoji.reactor.model.EmojiGroup;
import com.emoji.reactor.model.GroupEmojiItem;
import com.emoji.reactor.util.AppLogger;
import com.emoji.reactor.util.StoragePaths;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

import de.robv.android.xposed.XSharedPreferences;

/**
 * 跨进程配置安全读取器（四重持久化穿透版）
 * 无论主 App 是否被系统划掉或处于后台，QQ 进程均能 100% 保持用户自定义方案与开关状态
 */
public class RemoteConfigHelper {

    private static final String TAG = "QQEmojiReactor_Config";
    public static final String PACKAGE_NAME = "com.emoji.reactor";
    private static final String QQ_LOCAL_PREF_NAME = "emoji_reactor_qq_cache";

    public static final String PROVIDER_AUTHORITY = "com.emoji.reactor.provider";
    public static final String METHOD_GET_CONFIG = "get_config";
    public static final String KEY_GROUPS_JSON = "groups_json";
    public static final String KEY_IS_ENABLED = "is_enabled";

    private static android.net.Uri getProviderUri() {
        return android.net.Uri.parse("content://" + PROVIDER_AUTHORITY);
    }

    private static volatile List<EmojiGroup> memoryCachedGroups;
    private static volatile List<Integer> memoryFacePanelIds;
    private static volatile Boolean memoryEnabled = null;
    private static volatile String memoryCustomIconBase64 = null;
    private static final Map<String, Boolean> memoryFeatureMap = new java.util.concurrent.ConcurrentHashMap<>();
    private static final Map<String, String> memoryCustomAvatarMap = new java.util.concurrent.ConcurrentHashMap<>();
    private static volatile java.util.Set<String> sCachedConfiguredUins = null;
    private static final Map<String, String> sUidToUinMap = new java.util.concurrent.ConcurrentHashMap<>();
    // [P0-2 修复] 按需 Provider 拉取的去重集合：本会话已尝试拉取的 uin，避免渲染热路径反复 IPC
    private static final java.util.Set<String> sProviderFetchedUins =
            java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>());
    private static volatile boolean sAvatarsConfigLoaded = false;
    private static volatile XSharedPreferences xsp;

    /**
     * 清除内存缓存，强制下次读取重新从四重穿透层加载（供广播热刷新调用）
     */
    public static synchronized void invalidateCache() {
        memoryCachedGroups = null;
        memoryFacePanelIds = null;
        memoryEnabled = null;
        memoryCustomIconBase64 = null;
        memoryFeatureMap.clear();
        memoryCustomAvatarMap.clear();
        sCachedConfiguredUins = null;
        sUidToUinMap.clear();
        sProviderFetchedUins.clear();
        sAvatarsConfigLoaded = false;
        AppLogger.i(TAG, "已重置 QQ 进程内配置内存缓存");
    }

    /**
     * 获取全局 Context (自动兜底)
     */
    public static Context getSafeContext(Context preferred) {
        if (preferred != null) return preferred;
        return MainHook.getAppContext();
    }

    public static String getCustomMenuIconBase64(Context context) {
        if (memoryCustomIconBase64 != null) {
            return memoryCustomIconBase64;
        }
        Context ctx = getSafeContext(context);
        reloadFullConfig(ctx);
        return memoryCustomIconBase64 != null ? memoryCustomIconBase64 : "";
    }

    private static boolean isFileValid(String path) {
        if (path == null || path.isEmpty()) return false;
        try {
            File f = new File(path);
            return f.exists() && f.length() > 0 && f.canRead();
        } catch (Exception e) {
            AppLogger.d(TAG, "isFileValid 异常安全跳过: " + e.getMessage());
            return false;
        }
    }

    /**
     * 判断字符串是否为 5~12 位纯数字格式的 QQ 号 (UIN)
     */
    public static boolean isNumericUin(String s) {
        if (s == null) return false;
        s = s.trim();
        int len = s.length();
        if (len < 5 || len > 12) return false;
        for (int i = 0; i < len; i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        try {
            long val = Long.parseLong(s);
            if (val <= 10000L) return false;
        } catch (Exception e) {
            return false;
        }
        return true;
    }

    /**
     * 判断字符串是否为 QQ NT UID 格式
     * 带 "u_" 前缀（8~32位），或 8~16 位包含字母/下划线/连字符（[a-zA-Z0-9_-]+ 且含非数字）
     */
    public static boolean isNtUid(String s) {
        if (s == null) return false;
        s = s.trim();
        int len = s.length();
        if (s.startsWith("u_") && len >= 8 && len <= 32) {
            return true;
        }
        if (len >= 8 && len <= 16) {
            boolean hasNonDigit = false;
            for (int i = 0; i < len; i++) {
                char c = s.charAt(i);
                boolean isAllowed = (c >= '0' && c <= '9')
                        || (c >= 'a' && c <= 'z')
                        || (c >= 'A' && c <= 'Z')
                        || c == '_' || c == '-';
                if (!isAllowed) {
                    return false;
                }
                if (c < '0' || c > '9') {
                    hasNonDigit = true;
                }
            }
            return hasNonDigit;
        }
        return false;
    }

    public static String getCustomAvatarPath(String id) {
        if (id == null || id.trim().isEmpty()) return null;
        id = id.trim();

        if (!isModuleEnabled() || !isFeatureEnabled("feature_custom_avatar", true)) {
            return null;
        }

        if (!sAvatarsConfigLoaded) {
            synchronized (RemoteConfigHelper.class) {
                if (!sAvatarsConfigLoaded) {
                    reloadFullConfig(getSafeContext(null));
                    sAvatarsConfigLoaded = true;
                }
            }
        }

        // 1. 直接命中高速缓存 (若已缓存且物理文件有效，瞬时 O(1) 返回)
        String directPath = memoryCustomAvatarMap.get(id);
        if (directPath != null && isFileValid(directPath)) {
            return directPath;
        }

        // 2. 双向映射互查
        String mappedId = null;
        if (isNtUid(id)) {
            mappedId = sUidToUinMap.get(id);
            if (mappedId == null || mappedId.isEmpty()) {
                mappedId = UidUinHelper.getUinFromUid(id);
            }
            if (mappedId != null && !mappedId.isEmpty()) {
                sUidToUinMap.put(id, mappedId);
            }
        } else if (isNumericUin(id)) {
            mappedId = UidUinHelper.getUidFromUin(id);
            if (mappedId != null && !mappedId.isEmpty()) {
                sUidToUinMap.put(mappedId, id);
            }
        }

        if (mappedId != null && !mappedId.isEmpty()) {
            String mappedPath = memoryCustomAvatarMap.get(mappedId);
            if (mappedPath != null && isFileValid(mappedPath)) {
                memoryCustomAvatarMap.put(id, mappedPath);
                return mappedPath;
            }
        }

        // 3. 确定关联的目标 UIN
        String targetUin = (mappedId != null && !mappedId.isEmpty()) ? mappedId : id;

        // 4. 严格受控过滤：白名单受控判定扩展为双向容错，保护正常好友与群友
        java.util.Set<String> configuredUins = getAllConfiguredUins();
        boolean isConfigured = configuredUins.contains(targetUin)
                || configuredUins.contains(id)
                || memoryCustomAvatarMap.containsKey(targetUin)
                || memoryCustomAvatarMap.containsKey(id);
        if (!isConfigured) {
            return null;
        }

        // 5. 检查 QQ 内部私有目录 (/data/user/0/com.tencent.mobileqq/files/emoji_reactor/custom_avatars/<uin>.png)
        File qqInternal = new File(getQqAvatarDir(null), targetUin + ".png");
        if (qqInternal.exists() && qqInternal.length() > 0 && qqInternal.canRead()) {
            String validPath = qqInternal.getAbsolutePath();
            memoryCustomAvatarMap.put(id, validPath);
            AppLogger.i(TAG, "【命中QQ私有目录头像】ID=" + id + " -> " + validPath);
            return validPath;
        }
        if (!targetUin.equals(id)) {
            File qqInternalFallback = new File(getQqAvatarDir(null), id + ".png");
            if (qqInternalFallback.exists() && qqInternalFallback.length() > 0 && qqInternalFallback.canRead()) {
                String validPath = qqInternalFallback.getAbsolutePath();
                memoryCustomAvatarMap.put(id, validPath);
                AppLogger.i(TAG, "【命中QQ私有目录头像(兜底)】ID=" + id + " -> " + validPath);
                return validPath;
            }
        }

        // 6. 检查 QQ 自身媒体目录镜像 (Android/media/com.tencent.mobileqq/emoji_reactor/custom_avatars/<uin>.png)
        String mediaHit = checkAndLoadFromMedia(id, targetUin);
        if (mediaHit != null) {
            return mediaHit;
        }
        if (!targetUin.equals(id)) {
            String mediaFallbackHit = checkAndLoadFromMedia(id, id);
            if (mediaFallbackHit != null) {
                return mediaFallbackHit;
            }
        }

        // 7. 检查之前 directPath 是否有效
        if (directPath != null && isFileValid(directPath)) {
            return directPath;
        }

        // 8. [P0-2 修复] 本地无文件兜底：按需经 Provider METHOD_GET_AVATAR_BYTES 单条拉取头像二进制写盘。
        //    每会话每 uin 仅拉取一次（sProviderFetchedUins 去重），结果缓存进 memoryCustomAvatarMap。
        //    替代原 get_config Bundle 全量打包（致 Binder 1MB 溢出 → 配置通道失败 → 头像功能整体失效，症状①）。
        String fetched = tryFetchAvatarFromProvider(targetUin);
        if (fetched != null) {
            memoryCustomAvatarMap.put(id, fetched);
            return fetched;
        }
        if (!targetUin.equals(id)) {
            String fetched2 = tryFetchAvatarFromProvider(id);
            if (fetched2 != null) {
                memoryCustomAvatarMap.put(id, fetched2);
                return fetched2;
            }
        }

        return null;
    }

    /**
     * [P0-2 修复] 按需经 Provider 单条拉取头像二进制并写盘，会话级去重防反复 IPC。
     */
    private static String tryFetchAvatarFromProvider(String uin) {
        if (uin == null || uin.isEmpty() || !isAllowedAvatarKey(uin)) return null;
        if (!sProviderFetchedUins.add(uin)) return null; // 本会话已尝试过
        try {
            return fetchAndCacheAvatarFromProvider(getSafeContext(null), uin);
        } catch (Throwable t) {
            AppLogger.d(TAG, "tryFetchAvatarFromProvider 安全跳过: " + uin + ", " + t.getMessage());
            return null;
        }
    }

    private static String checkAndLoadFromMedia(String cacheKey, String targetKey) {
        File qqMediaAvatar = StoragePaths.getQqAvatarFile(targetKey);
        if (qqMediaAvatar.exists() && qqMediaAvatar.length() > 0) {
            if (isFileValid(qqMediaAvatar.getAbsolutePath())) {
                String validPath = qqMediaAvatar.getAbsolutePath();
                memoryCustomAvatarMap.put(cacheKey, validPath);
                AppLogger.i(TAG, "【命中QQ媒体目录头像】ID=" + cacheKey + " -> " + validPath);
                return validPath;
            } else {
                // 如果媒体目录文件存在但跨应用权限受限，尝试直接以流模式读出并写入私有目录
                try (FileInputStream fis = new FileInputStream(qqMediaAvatar)) {
                    byte[] b = new byte[(int) qqMediaAvatar.length()];
                    int r = fis.read(b);
                    if (r > 0) {
                        File written = writeAvatarToQqInternal(null, targetKey, b);
                        if (written != null && written.exists()) {
                            String validPath = written.getAbsolutePath();
                            memoryCustomAvatarMap.put(cacheKey, validPath);
                            AppLogger.i(TAG, "【媒体目录文件转存QQ私有目录成功】ID=" + cacheKey + " -> " + validPath);
                            return validPath;
                        }
                    }
                } catch (Exception e) {
                    AppLogger.d(TAG, "从媒体目录转存QQ私有目录异常: " + e.getMessage());
                }
            }
        }
        return null;
    }

    public static File getQqAvatarDir(Context context) {
        Context ctx = getSafeContext(context);
        if (ctx != null) {
            try {
                File dir = new File(ctx.getFilesDir(), "emoji_reactor/custom_avatars");
                if (!dir.exists()) dir.mkdirs();
                return dir;
            } catch (Exception e) {
                AppLogger.d(TAG, "getQqAvatarDir 获取私有目录安全跳过: " + e.getMessage());
            }
        }
        File fallback = new File("/data/data/com.tencent.mobileqq/files/emoji_reactor/custom_avatars");
        if (!fallback.exists()) fallback.mkdirs();
        return fallback;
    }

    /**
     * 合法自定义头像键校验：仅接受 5~12 位纯数字 UIN 或 QQ NT UID ("u_" 前缀 8~32 位)。
     * 杜绝路径穿越字符 (../, /, \, :) 等被当作 uin 拼入文件名。
     */
    private static boolean isAllowedAvatarKey(String uin) {
        if (uin == null) return false;
        return isNumericUin(uin) || isNtUid(uin);
    }

    /**
     * [P0-1 安全修复] 头像 imagePath 白名单：canonical path 必须落在受控头像目录之内。
     * 受控根目录：QQ 私有头像目录、QQ 媒体头像目录、模块 App 自身 files 目录。
     * 杜绝 imagePath 指向 QQ 任意文件被 BitmapFactory.decodeFile 读出展示（任意读）。
     */
    public static boolean isAvatarPathAllowed(String path) {
        if (path == null || path.isEmpty()) return false;
        try {
            File f = new File(path).getCanonicalFile();
            String fp = f.getAbsolutePath();
            java.util.List<File> roots = new ArrayList<>(3);
            roots.add(getQqAvatarDir(null).getCanonicalFile());
            File mediaDir = StoragePaths.getQqMediaAvatarsDir();
            if (mediaDir != null) roots.add(mediaDir.getCanonicalFile());
            // 模块 App 自身 files 目录（裁剪暂存等）
            Context modCtx = null;
            try {
                // 模块 App 上下文仅在模块 App 进程内可用；QQ 进程内此通道走 Provider，imagePath 通常已落在上面两个根
                Class<?> mh = Class.forName("com.emoji.reactor.hook.MainHook");
                java.lang.reflect.Method getApp = mh.getMethod("getAppContext");
                Object ctx = getApp.invoke(null);
                if (ctx instanceof Context) modCtx = (Context) ctx;
            } catch (Throwable ignored) { AppLogger.logOnce(TAG, "modCtx-lookup", ignored); }
            if (modCtx != null) {
                roots.add(modCtx.getFilesDir().getCanonicalFile());
            }
            for (File root : roots) {
                String rp = root.getAbsolutePath();
                if (fp.equals(rp) || fp.startsWith(rp + File.separator)) {
                    return true;
                }
            }
        } catch (Throwable t) {
            AppLogger.d(TAG, "isAvatarPathAllowed 校验异常: " + t.getMessage());
        }
        return false;
    }

    /**
     * [P0-1 安全修复] 孤儿头像清理（带双重校验）：
     * 仅删除①文件名(去 .png)为合法 UIN/UID、②canonical path 位于目标目录内、③且不在 incomingActiveUins 集合中的 .png。
     * 杜绝攻击者构造空/部分 JSON 触发批量删除非头像文件或越界文件。
     */
    private static void purgeOrphanAvatars(File dir, java.util.Set<String> incomingActiveUins) {
        if (dir == null || !dir.exists() || !dir.isDirectory()) return;
        File[] files = dir.listFiles();
        if (files == null) return;
        String dirCanon;
        try {
            dirCanon = dir.getCanonicalPath();
        } catch (Throwable t) {
            AppLogger.d(TAG, "purgeOrphanAvatars 获取目录 canonical 失败: " + t.getMessage());
            return;
        }
        for (File of : files) {
            String name = of.getName();
            if (!name.endsWith(".png")) continue;
            String u = name.substring(0, name.length() - 4);
            // 校验①：文件名必须是合法 UIN/UID
            if (!isAllowedAvatarKey(u)) {
                continue;
            }
            // 校验②：canonical path 必须位于目标目录内
            try {
                String ofCanon = of.getCanonicalPath();
                if (!ofCanon.equals(dirCanon) && !ofCanon.startsWith(dirCanon + File.separator)) {
                    continue;
                }
            } catch (Throwable t) {
                continue;
            }
            // 校验③：不在活跃集合中即删除
            if (!incomingActiveUins.contains(u)) {
                of.delete();
                AppLogger.i(TAG, "【物理删除已停用头像】" + of.getAbsolutePath());
            }
        }
    }

    public static File writeAvatarToQqInternal(Context context, String uin, byte[] bytes) {
        if (uin == null || uin.isEmpty() || bytes == null || bytes.length == 0) return null;
        // [P0-1 安全修复] uin 必须是合法 UIN/UID，杜绝 "../shared_prefs/evil" 等路径穿越
        if (!isAllowedAvatarKey(uin)) {
            AppLogger.w(TAG, "writeAvatarToQqInternal 拒绝非合法 uin: " + uin);
            return null;
        }
        try {
            File dir = getQqAvatarDir(context);
            if (!dir.exists()) dir.mkdirs();
            File target = new File(dir, uin + ".png");
            // [P0-1 安全修复] canonical path 必须位于头像目录内，双重防穿越
            String targetCanon = target.getCanonicalPath();
            String dirCanon = dir.getCanonicalPath();
            if (!targetCanon.startsWith(dirCanon + File.separator) && !targetCanon.equals(dirCanon)) {
                AppLogger.w(TAG, "writeAvatarToQqInternal 拒绝越界路径: " + targetCanon + " (dir=" + dirCanon + ")");
                return null;
            }
            try (java.io.FileOutputStream fos = new java.io.FileOutputStream(target, false)) {
                fos.write(bytes);
                fos.flush();
                try {
                    fos.getFD().sync();
                } catch (Exception e) {
                    AppLogger.d(TAG, "writeAvatarToQqInternal sync 安全跳过: " + e.getMessage());
                }
            }
            return target;
        } catch (Throwable t) {
            AppLogger.e(TAG, "writeAvatarToQqInternal 异常: " + uin, t);
            return null;
        }
    }

    public static String fetchAndCacheAvatarFromProvider(Context context, String uin) {
        if (uin == null || uin.isEmpty()) return null;
        Context ctx = getSafeContext(context);
        if (ctx == null) return null;
        try {
            ContentResolver cr = ctx.getContentResolver();
            Bundle b = cr.call(getProviderUri(), ConfigContentProvider.METHOD_GET_AVATAR_BYTES, uin, null);
            if (b != null && b.containsKey(ConfigContentProvider.KEY_AVATAR_BYTES)) {
                byte[] bytes = b.getByteArray(ConfigContentProvider.KEY_AVATAR_BYTES);
                if (bytes != null && bytes.length > 0) {
                    File target = writeAvatarToQqInternal(ctx, uin, bytes);
                    if (target != null && target.exists() && target.length() > 0) {
                        String absPath = target.getAbsolutePath();
                        memoryCustomAvatarMap.put(uin, absPath);
                        AppLogger.i(TAG, "【成功从Provider同步头像到QQ私有目录】UIN=" + uin + " -> " + absPath);
                        return absPath;
                    }
                }
            }
        } catch (Throwable t) {
            AppLogger.d(TAG, "fetchAndCacheAvatarFromProvider 异常: " + t.getMessage());
        }
        return null;
    }

    public static void linkUidToUin(String uid, String uin) {
        if (uid == null || uin == null) return;
        uid = uid.trim();
        uin = uin.trim();
        if (uid.isEmpty() || uin.isEmpty()) return;
        try {
            long uinNum = Long.parseLong(uin);
            if (uinNum <= 10000L) return;
        } catch (Exception e) {
            return;
        }
        sUidToUinMap.put(uid, uin);
        sUidToUinMap.put(uin, uid);
        String path = memoryCustomAvatarMap.get(uin);
        if (path != null) {
            memoryCustomAvatarMap.put(uid, path);
            sCachedConfiguredUins = null;
        }
    }

    public static java.util.Set<String> getAllConfiguredUins() {
        if (!sAvatarsConfigLoaded) {
            synchronized (RemoteConfigHelper.class) {
                if (!sAvatarsConfigLoaded) {
                    reloadFullConfig(getSafeContext(null));
                    sAvatarsConfigLoaded = true;
                }
            }
        }
        java.util.Set<String> cached = sCachedConfiguredUins;
        if (cached != null) {
            return cached;
        }
        java.util.Set<String> set = new java.util.HashSet<>();
        for (String k : memoryCustomAvatarMap.keySet()) {
            if (k != null && !k.isEmpty() && !isNtUid(k)) {
                set.add(k);
            }
        }
        java.util.Set<String> unmodifiable = Collections.unmodifiableSet(set);
        sCachedConfiguredUins = unmodifiable;
        return unmodifiable;
    }

    public static java.util.Set<String> getAllCustomAvatarUins() {
        if (!sAvatarsConfigLoaded) {
            synchronized (RemoteConfigHelper.class) {
                if (!sAvatarsConfigLoaded) {
                    reloadFullConfig(getSafeContext(null));
                    sAvatarsConfigLoaded = true;
                }
            }
        }
        return new java.util.HashSet<>(memoryCustomAvatarMap.keySet());
    }

    public static boolean isModuleEnabled() {
        return isModuleEnabled(null);
    }

    public static boolean isModuleEnabled(Context context) {
        if (memoryEnabled != null) {
            return memoryEnabled;
        }
        Context ctx = getSafeContext(context);
        reloadFullConfig(ctx);
        if (memoryEnabled != null) {
            return memoryEnabled;
        }
        memoryEnabled = true;
        return true;
    }

    /**
     * 纯内存只读查询功能开关缓存，绝不在热路径触发同步 IPC 或文件 I/O
     */
    public static Boolean getCachedFeatureEnabled(String key) {
        if (key == null) return null;
        return memoryFeatureMap.get(key);
    }

    public static boolean isFeatureEnabled(String key, boolean defaultVal) {
        return isFeatureEnabled(null, key, defaultVal);
    }

    public static boolean isFeatureEnabled(Context context, String key, boolean defaultVal) {
        if (key == null) return defaultVal;
        Boolean cached = memoryFeatureMap.get(key);
        if (cached != null) {
            return cached;
        }
        Context ctx = getSafeContext(context);
        reloadFullConfig(ctx);
        Boolean res = memoryFeatureMap.get(key);
        if (res != null) {
            return res;
        }
        memoryFeatureMap.put(key, defaultVal);
        return defaultVal;
    }

    /**
     * 获取用户配置的全部表情方案（多重安全穿透保障，永久保留用户自定义方案）
     */
    public static List<EmojiGroup> getGroups(Context context) {
        if (memoryCachedGroups != null && !memoryCachedGroups.isEmpty()) {
            return memoryCachedGroups;
        }
        Context ctx = getSafeContext(context);
        reloadFullConfig(ctx);
        if (memoryCachedGroups != null && !memoryCachedGroups.isEmpty()) {
            return memoryCachedGroups;
        }
        return DefaultPresets.getDefaultGroups();
    }

    /**
     * 获取"发表情"面板白名单表情 ID 列表（QQ 进程内四重穿透读取，保持用户选择顺序）
     */
    public static List<Integer> getFacePanelIds(Context context) {
        List<Integer> cached = memoryFacePanelIds;
        if (cached != null) {
            return cached;
        }
        Context ctx = getSafeContext(context);
        reloadFullConfig(ctx);
        cached = memoryFacePanelIds;
        if (cached != null) {
            return cached;
        }
        return new ArrayList<>();
    }

    /**
     * 解析面板白名单 ID JSON（保序，仅接受 >= 0 的合法 ID）
     */
    private static List<Integer> parseFacePanelIds(String jsonStr) {
        List<Integer> list = new ArrayList<>();
        if (jsonStr == null || jsonStr.trim().isEmpty()) return list;
        try {
            JSONArray array = new JSONArray(jsonStr);
            for (int i = 0; i < array.length(); i++) {
                int id = array.optInt(i, -1);
                if (id >= 0) list.add(id);
            }
        } catch (Throwable t) {
            AppLogger.d(TAG, "parseFacePanelIds 安全跳过: " + t.getMessage());
        }
        return list;
    }

    /**
     * 四重穿透核心：全量配置重载并写入 QQ 本地缓存镜像
     */
    public static synchronized void reloadFullConfig(Context context) {
        boolean loaded = false;
        Context ctx = getSafeContext(context);

        // 通道 1：从 ContentProvider 拉取（App 活跃时实时穿透）
        if (ctx != null) {
            try {
                ContentResolver cr = ctx.getContentResolver();
                Bundle bundle = cr.call(getProviderUri(), METHOD_GET_CONFIG, null, null);
                if (bundle != null) {
                    if (bundle.containsKey(KEY_IS_ENABLED)) {
                        boolean en = bundle.getBoolean(KEY_IS_ENABLED, true);
                        memoryEnabled = en;
                    }
                    if (bundle.containsKey(ConfigContentProvider.KEY_CUSTOM_ICON_BASE64)) {
                        memoryCustomIconBase64 = bundle.getString(ConfigContentProvider.KEY_CUSTOM_ICON_BASE64, "");
                    }
                    for (String k : bundle.keySet()) {
                        if (k.startsWith("feature_")) {
                            memoryFeatureMap.put(k, bundle.getBoolean(k, true));
                        }
                    }
                    String str = bundle.getString(KEY_GROUPS_JSON, null);
                    if (str != null && !str.trim().isEmpty() && !str.equals("[]")) {
                        List<EmojiGroup> groups = parseGroupsJson(str);
                        if (!groups.isEmpty()) {
                            memoryCachedGroups = groups;
                        }
                    }
                    String panelIdsStr = bundle.getString(ConfigContentProvider.KEY_FACE_PANEL_IDS_JSON, null);
                    if (panelIdsStr != null && !panelIdsStr.trim().isEmpty()) {
                        memoryFacePanelIds = parseFacePanelIds(panelIdsStr);
                    }
                    String avatarsStr = bundle.getString(ConfigContentProvider.KEY_CUSTOM_AVATARS_JSON, null);
                    if (avatarsStr != null && !avatarsStr.trim().isEmpty()) {
                        parseCustomAvatarsJson(avatarsStr);
                        // [P0-2 修复] 头像二进制不再随 get_config Bundle 打包（防 Binder 溢出），
                        // 改为 getCustomAvatarPath 渲染时按需经 METHOD_GET_AVATAR_BYTES 单条拉取（见 getCustomAvatarPath 兜底）。
                        UidUinHelper.warmUpConfiguredUins();
                    }
                    cacheFullToQqStorage(ctx);
                    loaded = true;
                }
            } catch (Exception e) {
                AppLogger.d(TAG, "Provider 通道 1 失败安全跳过: " + e.getMessage());
            }
        }

        // 通道 2 & 3：从系统公共共享目录或媒体目录文件读取 (config.json)
        if (!loaded) {
            String fileJson = readStringFromFile(StoragePaths.getQqMediaConfigFile());
            if (fileJson == null || fileJson.trim().isEmpty()) {
                fileJson = readStringFromFile(StoragePaths.getSharedConfigFile());
            }
            if (fileJson == null || fileJson.trim().isEmpty()) {
                fileJson = readStringFromFile(StoragePaths.getSafeMediaConfigFile());
            }

            if (fileJson != null && !fileJson.trim().isEmpty()) {
                try {
                    if (fileJson.trim().startsWith("{")) {
                        JSONObject jsonObject = new JSONObject(fileJson);
                        if (jsonObject.has(ConfigManager.KEY_ENABLED)) {
                            memoryEnabled = jsonObject.optBoolean(ConfigManager.KEY_ENABLED, true);
                        }
                        if (jsonObject.has(ConfigManager.KEY_CUSTOM_ICON)) {
                            memoryCustomIconBase64 = jsonObject.optString(ConfigManager.KEY_CUSTOM_ICON, "");
                        }
                        Iterator<String> keys = jsonObject.keys();
                        while (keys.hasNext()) {
                            String k = keys.next();
                            if (k.startsWith("feature_")) {
                                memoryFeatureMap.put(k, jsonObject.optBoolean(k, true));
                            }
                        }
                        if (jsonObject.has(ConfigManager.KEY_GROUPS)) {
                            JSONArray gArr = jsonObject.optJSONArray(ConfigManager.KEY_GROUPS);
                            if (gArr != null) {
                                List<EmojiGroup> groups = parseGroupsJson(gArr.toString());
                                if (!groups.isEmpty()) {
                                    memoryCachedGroups = groups;
                                }
                            }
                        }
                        if (jsonObject.has(ConfigManager.KEY_FACE_PANEL_IDS)) {
                            memoryFacePanelIds = parseFacePanelIds(jsonObject.optString(ConfigManager.KEY_FACE_PANEL_IDS, "[]"));
                        }
                        if (jsonObject.has(ConfigManager.KEY_CUSTOM_AVATARS)) {
                            JSONArray aArr = jsonObject.optJSONArray(ConfigManager.KEY_CUSTOM_AVATARS);
                            if (aArr != null) {
                                parseCustomAvatarsJson(aArr.toString());
                            }
                        }
                    } else if (fileJson.trim().startsWith("[")) {
                        List<EmojiGroup> groups = parseGroupsJson(fileJson);
                        if (!groups.isEmpty()) {
                            memoryCachedGroups = groups;
                        }
                    }
                    if (ctx != null) cacheFullToQqStorage(ctx);
                    loaded = true;
                } catch (Exception e) {
                    AppLogger.d(TAG, "文件通道 2/3 解析安全跳过: " + e.getMessage());
                }
            }
        }

        // 通道 4：从 QQ 自身的私有 SharedPreferences 镜像中读取（即使主 App 被彻底划掉也永久生效！）
        if (!loaded && ctx != null) {
            try {
                SharedPreferences qqSp = ctx.getSharedPreferences(QQ_LOCAL_PREF_NAME, Context.MODE_PRIVATE);
                if (qqSp.contains(ConfigManager.KEY_ENABLED)) {
                    memoryEnabled = qqSp.getBoolean(ConfigManager.KEY_ENABLED, true);
                }
                if (qqSp.contains(ConfigManager.KEY_CUSTOM_ICON)) {
                    memoryCustomIconBase64 = qqSp.getString(ConfigManager.KEY_CUSTOM_ICON, "");
                }
                for (Map.Entry<String, ?> entry : qqSp.getAll().entrySet()) {
                    if (entry.getKey().startsWith("feature_") && entry.getValue() instanceof Boolean) {
                        memoryFeatureMap.put(entry.getKey(), (Boolean) entry.getValue());
                    }
                }
                String str = qqSp.getString(ConfigManager.KEY_GROUPS, null);
                if (str != null && !str.trim().isEmpty()) {
                    List<EmojiGroup> groups = parseGroupsJson(str);
                    if (!groups.isEmpty()) {
                        memoryCachedGroups = groups;
                    }
                }
                String pStr = qqSp.getString(ConfigManager.KEY_FACE_PANEL_IDS, null);
                if (pStr != null && !pStr.trim().isEmpty()) {
                    memoryFacePanelIds = parseFacePanelIds(pStr);
                }
                String aStr = qqSp.getString(ConfigManager.KEY_CUSTOM_AVATARS, null);
                if (aStr != null && !aStr.trim().isEmpty()) {
                    parseCustomAvatarsJson(aStr);
                    UidUinHelper.warmUpConfiguredUins();
                }
            } catch (Exception e) {
                AppLogger.d(TAG, "QQ 本地 SP 镜像读取安全跳过: " + e.getMessage());
            }
        }

        // 通道 5：从 XSharedPreferences 兜底
        if (!loaded) {
            try {
                if (xsp == null) {
                    xsp = new XSharedPreferences(PACKAGE_NAME, ConfigManager.PREF_NAME);
                } else {
                    xsp.reload();
                }
                if (memoryEnabled == null) {
                    memoryEnabled = xsp.getBoolean(ConfigManager.KEY_ENABLED, true);
                }
                if (memoryCustomIconBase64 == null) {
                    memoryCustomIconBase64 = xsp.getString(ConfigManager.KEY_CUSTOM_ICON, "");
                }
                for (Map.Entry<String, ?> entry : xsp.getAll().entrySet()) {
                    if (entry.getKey().startsWith("feature_") && entry.getValue() instanceof Boolean) {
                        memoryFeatureMap.put(entry.getKey(), (Boolean) entry.getValue());
                    }
                }
                if (memoryCachedGroups == null) {
                    String str = xsp.getString(ConfigManager.KEY_GROUPS, null);
                    if (str != null && !str.trim().isEmpty()) {
                        List<EmojiGroup> groups = parseGroupsJson(str);
                        if (!groups.isEmpty()) {
                            memoryCachedGroups = groups;
                        }
                    }
                }
                if (memoryFacePanelIds == null) {
                    String pStr = xsp.getString(ConfigManager.KEY_FACE_PANEL_IDS, null);
                    if (pStr != null && !pStr.trim().isEmpty()) {
                        memoryFacePanelIds = parseFacePanelIds(pStr);
                    }
                }
                String aStr = xsp.getString(ConfigManager.KEY_CUSTOM_AVATARS, null);
                if (aStr != null && !aStr.trim().isEmpty()) {
                    parseCustomAvatarsJson(aStr);
                }
            } catch (Exception e) {
                AppLogger.d(TAG, "XSharedPreferences 通道 5 读取安全跳过: " + e.getMessage());
            }
        }
    }

    private static String readStringFromFile(File file) {
        if (file == null || !file.exists() || file.length() < 2) return null;
        try (FileInputStream fis = new FileInputStream(file)) {
            byte[] buf = new byte[(int) file.length()];
            int len = fis.read(buf);
            if (len > 0) {
                return new String(buf, 0, len, StandardCharsets.UTF_8);
            }
        } catch (Throwable t) {
            AppLogger.d(TAG, "readStringFromFile 无法直读 " + file.getAbsolutePath() + ": " + t.getMessage());
        }
        return null;
    }

    private static void cacheFullToQqStorage(Context context) {
        if (context == null) return;
        try {
            SharedPreferences qqSp = context.getSharedPreferences(QQ_LOCAL_PREF_NAME, Context.MODE_PRIVATE);
            SharedPreferences.Editor editor = qqSp.edit();
            if (memoryEnabled != null) {
                editor.putBoolean(ConfigManager.KEY_ENABLED, memoryEnabled);
            }
            if (memoryCustomIconBase64 != null) {
                editor.putString(ConfigManager.KEY_CUSTOM_ICON, memoryCustomIconBase64);
            }
            for (Map.Entry<String, Boolean> entry : memoryFeatureMap.entrySet()) {
                editor.putBoolean(entry.getKey(), entry.getValue());
            }
            if (memoryCachedGroups != null && !memoryCachedGroups.isEmpty()) {
                editor.putString(ConfigManager.KEY_GROUPS, groupsToJsonString(memoryCachedGroups));
            }
            if (memoryFacePanelIds != null && !memoryFacePanelIds.isEmpty()) {
                JSONArray pArr = new JSONArray();
                for (Integer id : memoryFacePanelIds) {
                    if (id != null && id >= 0) pArr.put(id.intValue());
                }
                editor.putString(ConfigManager.KEY_FACE_PANEL_IDS, pArr.toString());
            }
            editor.putString(ConfigManager.KEY_CUSTOM_AVATARS, customAvatarsToJsonString());
            editor.apply();
        } catch (Exception e) {
            AppLogger.d(TAG, "cacheFullToQqStorage 安全跳过: " + e.getMessage());
        }
    }

    public static String groupsToJsonString(List<EmojiGroup> groups) {
        if (groups == null) return "[]";
        try {
            JSONArray array = new JSONArray();
            for (EmojiGroup g : groups) {
                if (g == null) continue;
                JSONObject obj = new JSONObject();
                obj.put("id", g.getId());
                obj.put("name", g.getName());
                obj.put("delay", g.getDelayMs());
                JSONArray items = new JSONArray();
                for (GroupEmojiItem item : g.getItems()) {
                    if (item == null) continue;
                    JSONObject it = new JSONObject();
                    it.put("emojiId", item.getEmojiId());
                    it.put("emojiType", item.getEmojiType());
                    items.put(it);
                }
                obj.put("emojis", items);
                array.put(obj);
            }
            return array.toString();
        } catch (Throwable t) {
            return "[]";
        }
    }

    /**
     * 通用自适应方案解析器（同时支持最新 GroupEmojiItem 对象与旧版数字 ID）
     */
    public static List<EmojiGroup> parseGroupsJson(String jsonStr) {
        List<EmojiGroup> list = new ArrayList<>();
        if (jsonStr == null || jsonStr.trim().isEmpty()) return list;

        try {
            JSONArray array = new JSONArray(jsonStr);
            for (int i = 0; i < array.length(); i++) {
                JSONObject obj = array.getJSONObject(i);
                String id = obj.optString("id");
                String name = obj.optString("name", "方案" + (i + 1));
                int delay = obj.optInt("delay", 100);

                List<GroupEmojiItem> items = new ArrayList<>();
                JSONArray emojisArr = obj.optJSONArray("emojis");
                if (emojisArr != null) {
                    for (int j = 0; j < emojisArr.length(); j++) {
                        Object elem = emojisArr.get(j);
                        if (elem instanceof JSONObject) {
                            JSONObject itemObj = (JSONObject) elem;
                            String emojiId = itemObj.optString("emojiId", "");
                            long emojiType = itemObj.optLong("emojiType", 1L);
                            items.add(new GroupEmojiItem(emojiId, emojiType));
                        } else if (elem instanceof Number) {
                            int legacyId = ((Number) elem).intValue();
                            items.add(new GroupEmojiItem(legacyId));
                        } else if (elem instanceof String) {
                            String strVal = (String) elem;
                            try {
                                int legacyId = Integer.parseInt(strVal);
                                items.add(new GroupEmojiItem(legacyId));
                            } catch (NumberFormatException e) {
                                items.add(new GroupEmojiItem(strVal, 1L));
                            }
                        }
                    }
                }
                list.add(EmojiGroup.fromItems(id, name, items, delay));
            }
        } catch (Throwable t) {
            AppLogger.e(TAG, "解析配置 JSON 异常", t);
        }
        return list;
    }

    public static String customAvatarsToJsonString() {
        try {
            JSONArray array = new JSONArray();
            synchronized (memoryCustomAvatarMap) {
                for (Map.Entry<String, String> entry : memoryCustomAvatarMap.entrySet()) {
                    if (entry.getKey() != null && !entry.getKey().isEmpty() && entry.getValue() != null) {
                        JSONObject obj = new JSONObject();
                        obj.put("uin", entry.getKey());
                        obj.put("enabled", true);
                        obj.put("imagePath", entry.getValue());
                        array.put(obj);
                    }
                }
            }
            return array.toString();
        } catch (Throwable t) {
            return "[]";
        }
    }

    public static boolean parseCustomAvatarsJson(String jsonStr) {
        if (jsonStr == null || jsonStr.trim().isEmpty()) return false;
        jsonStr = jsonStr.trim();
        if (jsonStr.startsWith("'") && jsonStr.endsWith("'")) {
            jsonStr = jsonStr.substring(1, jsonStr.length() - 1).trim();
        }
        try {
            JSONArray arr = new JSONArray(jsonStr);
            java.util.Set<String> incomingActiveUins = new java.util.HashSet<>();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject obj = arr.getJSONObject(i);
                String uin = obj.optString("uin", "").trim();
                boolean enabled = obj.optBoolean("enabled", true);
                String imagePath = obj.optString("imagePath", "");
                String base64 = obj.optString("imageBase64", "");
                long lastModified = obj.optLong("lastModified", System.currentTimeMillis());

                // [P0-1 安全修复] uin 必须是合法 UIN/UID，杜绝路径穿越键进入映射表与 incomingActiveUins
                if (!isAllowedAvatarKey(uin)) {
                    AppLogger.w(TAG, "parseCustomAvatarsJson 拒绝非合法 uin，跳过: " + uin);
                    continue;
                }
                if (enabled) {
                    incomingActiveUins.add(uin);
                    if (!base64.isEmpty()) {
                        try {
                            byte[] bytes = android.util.Base64.decode(base64, android.util.Base64.DEFAULT);
                            File qqFile = writeAvatarToQqInternal(null, uin, bytes);
                            if (qqFile != null && qqFile.exists()) {
                                qqFile.setLastModified(lastModified);
                                memoryCustomAvatarMap.put(uin, qqFile.getAbsolutePath());
                                AppLogger.i(TAG, "【Base64直写QQ私有目录成功】UIN=" + uin + " -> " + qqFile.getAbsolutePath() + " (ts=" + lastModified + ")");
                                continue;
                            }
                        } catch (Throwable t) {
                            AppLogger.e(TAG, "Base64 解码写入私有目录异常: " + uin, t);
                        }
                    }
                    if (!imagePath.isEmpty()) {
                        // [P0-1 安全修复] imagePath 必须落在受控头像目录内，杜绝指向 QQ 任意文件被解码展示(任意读)
                        if (!isAvatarPathAllowed(imagePath)) {
                            AppLogger.w(TAG, "parseCustomAvatarsJson 拒绝越界 imagePath，跳过: " + imagePath);
                            continue;
                        }
                        memoryCustomAvatarMap.put(uin, imagePath);
                        AppLogger.i(TAG, "成功载入自定义头像配置: UIN=" + uin + " -> " + imagePath);
                    }
                }
            }

            // 物理遍历并彻底清理 QQ 内部私有目录中已被删除或禁用的孤儿头像文件！
            // [P0-1 安全修复] 删除前双重校验：① 文件名(去.png)必须是合法 UIN/UID；② canonical path 必须位于头像目录内。
            // 杜绝攻击者构造空/部分 JSON 触发批量删除非头像文件或越界文件。
            File qqInternalDir = getQqAvatarDir(null);
            purgeOrphanAvatars(qqInternalDir, incomingActiveUins);

            // 清理 QQ 媒体目录孤儿头像文件
            File qqMediaAvatarsDir = StoragePaths.getQqMediaAvatarsDir();
            purgeOrphanAvatars(qqMediaAvatarsDir, incomingActiveUins);

            // 内存映射表全量 Diff 清理
            for (String cachedKey : new java.util.HashSet<>(memoryCustomAvatarMap.keySet())) {
                if (cachedKey == null || cachedKey.isEmpty()) continue;
                String checkUin = isNtUid(cachedKey) ? UidUinHelper.getUinFromUid(cachedKey) : cachedKey;
                if (checkUin != null && !incomingActiveUins.contains(checkUin)) {
                    memoryCustomAvatarMap.remove(cachedKey);
                }
            }
            sCachedConfiguredUins = null;

            sAvatarsConfigLoaded = true;
            UidUinHelper.warmUpConfiguredUins();
            try {
                Context safeCtx = getSafeContext(null);
                if (safeCtx != null) {
                    cacheFullToQqStorage(safeCtx);
                }
            } catch (Exception e) {
                AppLogger.d(TAG, "parseCustomAvatarsJson cacheFull 安全跳过: " + e.getMessage());
            }
            return true;
        } catch (Throwable t) {
            AppLogger.e(TAG, "parseCustomAvatarsJson 异常: " + t.getMessage(), t);
            return false;
        }
    }
}
