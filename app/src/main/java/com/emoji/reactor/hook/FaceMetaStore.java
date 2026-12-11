package com.emoji.reactor.hook;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import com.emoji.reactor.model.DefaultPresets;
import com.emoji.reactor.util.AppLogger;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.util.HashMap;
import java.util.Map;

/**
 * QQ 官方表情落盘资源仓库 (FaceMetaStore)
 * 数据源: QQDynamicEmojiDumper 落盘的共享 media 目录:
 *   /sdcard/Android/media/com.tencent.mobileqq/emoji_reactor/qq_faces/face_&lt;id&gt;.png
 *   /sdcard/Android/media/com.tencent.mobileqq/emoji_reactor/qq_faces/faces_meta.json (emojiId → 官方中文名)
 *
 * 权限说明: 目录位于 QQ 的 Android/media 共享媒体区, QQ 进程内直读;
 * 模块 App 持 MANAGE_EXTERNAL_STORAGE 亦可直读, 供设置页/浮窗两端共用。
 *
 * 名称解析优先级: faces_meta.json → DefaultPresets.CLASSIC_FACE_NAME_MAP → "表情ID" 兜底
 * 图标加载优先级: 落盘 PNG → (调用方兜底) QQ 进程内 QQSysAndEmojiResMgr 反射
 *
 * v1.5.2: faces_meta.json 仅包含 Dumper 同步的"面板已下架经典表情"(约 37 个),
 * 并非 QQ 官方表情全集。表情库/面板白名单不再以该集合为准做过滤,
 * 发送转换的名称表改为 [经典全量名称表 + 落盘新增表情] 合并 (见 getNameToIdMap)。
 */
public final class FaceMetaStore {

    private static final String TAG = "QQEmojiReactor_FaceMeta";
    public static final String FACES_DIR =
            "/sdcard/Android/media/com.tencent.mobileqq/emoji_reactor/qq_faces";
    private static final String META_FILE_NAME = "faces_meta.json";
    /** 名称表缓存有效期: 5 分钟 (Dumper 后台会持续同步新增表情) */
    private static final long NAME_CACHE_TTL_MS = 5 * 60 * 1000L;

    private static volatile Map<Integer, String> sNameCache;
    private static volatile long sNameCacheAtMs = 0L;

    private FaceMetaStore() {
    }

    private static File getFacesDir() {
        return com.emoji.reactor.util.StoragePaths.getQqMediaFacesDir();
    }

    /**
     * 表情名称解析: ID → 官方中文名 (落盘 meta 优先, 经典表兜底, 最终降级 "表情ID")
     */
    public static String resolveName(int faceId) {
        Map<Integer, String> meta = getNameMap();
        String n = meta != null ? meta.get(faceId) : null;
        if (n != null && !n.trim().isEmpty()) return n;
        try {
            String classic = cleanName(DefaultPresets.CLASSIC_FACE_NAME_MAP.get(faceId));
            if (!classic.isEmpty()) return classic;
        } catch (Exception e) {
            AppLogger.logOnce(TAG, "resolveName", e);
        }
        return "表情" + faceId;
    }

    /**
     * 有落盘 PNG 图标的表情 ID 集合 (供 UI 判断可用性, 不再用作表情库/白名单过滤条件)
     * QQ 官方表情全集见 DefaultPresets.ALL_OFFICIAL_FACE_IDS / CLASSIC_FACE_NAME_MAP。
     */
    public static Map<Integer, String> getVerifiedFaces() {
        Map<Integer, String> meta = getNameMap();
        return meta != null ? new HashMap<>(meta) : new HashMap<>();
    }

    /**
     * 全量官方表情 名称 → ID 映射 (发送拦截器解析 [表情名] 标记使用)
     * 合并来源: DefaultPresets.CLASSIC_FACE_NAME_MAP (340+ 官方 ID 名称表)
     *           + faces_meta.json (Dumper 同步的新增/下架经典表情, 同名时优先覆盖)
     * 名称统一去除全部空白字符, 避免落盘 JSON 折行/空格导致标记匹配失败。
     */
    public static Map<String, Integer> getNameToIdMap() {
        Map<String, Integer> map = new HashMap<>();
        try {
            for (Map.Entry<Integer, String> e : DefaultPresets.CLASSIC_FACE_NAME_MAP.entrySet()) {
                String name = cleanName(e.getValue());
                if (!name.isEmpty()) map.put(name, e.getKey());
            }
        } catch (Throwable t) {
            AppLogger.d(TAG, "经典名称表合并安全跳过: " + t.getMessage());
        }
        Map<Integer, String> meta = getNameMap();
        if (meta != null) {
            for (Map.Entry<Integer, String> e : meta.entrySet()) {
                String name = cleanName(e.getValue());
                if (!name.isEmpty()) map.put(name, e.getKey());
            }
        }
        return map;
    }

    /** 去除全部空白字符 (含换行/空格/全角空格), 保证 [标记] 与名称表严格一致 */
    public static String cleanName(String s) {
        return s == null ? "" : s.replaceAll("\\s+", "").replace("　", "");
    }

    /**
     * 名称 → ID 反查 (发送拦截器解析 [表情名] 标记使用)
     */
    public static Integer resolveIdByName(String name) {
        if (name == null || name.trim().isEmpty()) return null;
        Map<Integer, String> meta = getNameMap();
        if (meta != null) {
            String target = cleanName(name);
            for (Map.Entry<Integer, String> e : meta.entrySet()) {
                if (target.equals(e.getValue())) return e.getKey();
            }
        }
        return null;
    }

    /**
     * 从落盘 PNG 加载表情位图 (调用方须在子线程执行, 文件缺失返回 null)
     * 通道 1: 共享 media 目录 Dumper 已同步的 face_&lt;id&gt;.png (约 37 个)
     * 通道 2: QQ 进程内直读自身 files/emoji/ 官方资源索引 (修正 ID 提取后覆盖 356 个 ID)
     *         该通道让面板/输入框对全量官方表情都能显示真实图标, 不再只剩文字名称。
     */
    public static Bitmap loadFaceBitmap(int faceId) {
        try {
            File f = getFaceFile(faceId);
            if (f.exists() && f.length() > 0) {
                Bitmap bm = BitmapFactory.decodeFile(f.getAbsolutePath());
                if (bm != null) return bm;
            }
        } catch (Throwable t) {
            AppLogger.d(TAG, "loadFaceBitmap 共享目录通道安全跳过: " + t.getMessage());
        }
        try {
            return QQDynamicEmojiDumper.loadOfficialFaceBitmap(faceId);
        } catch (Throwable t) {
            AppLogger.d(TAG, "loadFaceBitmap QQ 资源通道安全跳过: " + t.getMessage());
        }
        return null;
    }

    /**
     * 落盘表情 PNG 文件句柄 (供判断存在性/大小)
     */
    public static File getFaceFile(int faceId) {
        File dir = getFacesDir();
        File dat = new File(dir, "face_" + faceId + ".dat");
        if (dat.exists() && dat.length() > 0) {
            return dat;
        }
        return new File(dir, "face_" + faceId + ".png");
    }

    /**
     * 名称表加载 (带 TTL 缓存; 解析失败返回空表, 不抛异常)
     */
    private static Map<Integer, String> getNameMap() {
        long now = android.os.SystemClock.elapsedRealtime();
        if (sNameCache != null && (now - sNameCacheAtMs) < NAME_CACHE_TTL_MS) {
            return sNameCache;
        }
        synchronized (FaceMetaStore.class) {
            now = android.os.SystemClock.elapsedRealtime();
            if (sNameCache != null && (now - sNameCacheAtMs) < NAME_CACHE_TTL_MS) {
                return sNameCache;
            }
            Map<Integer, String> map = new HashMap<>();
            try {
                File meta = new File(FACES_DIR, META_FILE_NAME);
                if (meta.exists() && meta.length() > 0) {
                    byte[] buf = new byte[(int) Math.min(meta.length(), 512 * 1024L)];
                    try (FileInputStream fis = new FileInputStream(meta)) {
                        int off = 0;
                        int n;
                        while (off < buf.length && (n = fis.read(buf, off, buf.length - off)) > 0) {
                            off += n;
                        }
                    }
                    JSONArray arr = new JSONArray(new String(buf, "UTF-8"));
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject o = arr.optJSONObject(i);
                        if (o == null) continue;
                        int id = o.optInt("emojiId", -1);
                        String name = cleanName(o.optString("name", ""));
                        if (id >= 0 && !name.isEmpty()) {
                            map.put(id, name);
                        }
                    }
                    AppLogger.i(TAG, "faces_meta.json 加载完成: " + map.size() + " 条官方名称");
                }
            } catch (Throwable t) {
                AppLogger.d(TAG, "parse faces_meta.json 安全跳过: " + t.getMessage());
            }
            sNameCache = map;
            sNameCacheAtMs = android.os.SystemClock.elapsedRealtime();
            return map;
        }
    }
}
