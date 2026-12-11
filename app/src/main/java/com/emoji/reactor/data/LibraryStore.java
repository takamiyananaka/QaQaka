package com.emoji.reactor.data;

import android.content.Context;
import android.content.SharedPreferences;

import com.emoji.reactor.util.AppLogger;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Set;

/**
 * 统一表情库 (LibraryStore) —— 单一事实来源 (Single Source of Truth)
 *
 * 架构决策（消除"静态底库 + 动态层"双体系）：
 * APK 内置的 416 款仅作为【首次种子】播种进库，此后库为自增长的单一实体：
 * QQ 每同步到新表情（含被官方面板下架但仍在流通的经典表情）一律入库；
 * 表情选择器只读库，显示数量 = 库总数（动态变化）。
 *
 * 存储：files/emoji_library/library.json（元数据）。
 * 图片引用两种形态（条目 builtin 标志区分，零图片 IO）：
 *  - builtin=true  ：图片引用 APK drawable face_<id>（种子条目，图片资产随 APK）
 *  - builtin=false ：图片引用模块私有 live_faces/face_<id>.png（QQ 同步条目）
 *
 * 入库通道：
 *  ①共享目录 meta（QQ 进程写入，模块进程导入——两进程生死解耦）
 *  ②dynamic_faces_cache SP（QQ 经 Provider 推送的暂存队列，读库时自动吸收合并）
 */
public class LibraryStore {

    private static final String TAG = "QQEmojiReactor_Lib";
    private static final String LIB_DIR = "emoji_library";
    private static final String LIB_META = "library.json";
    private static final Object LOCK = new Object();
    private static volatile JSONArray sCachedLibrary;

    private static File metaFile(Context context) {
        File dir = new File(context.getFilesDir(), LIB_DIR);
        if (!dir.exists()) dir.mkdirs();
        return new File(dir, LIB_META);
    }

    /**
     * 确保库存在：不存在时播种——
     * 种子 A：APK assets qq_official_sysfaces.json（官方底库 ID+名称，builtin=true）
     * 种子 B：dynamic_faces_cache SP（历史动态层存量迁移，builtin=false）
     */
    public static void ensureLibrary(Context context) {
        if (context == null) return;
        synchronized (LOCK) {
            File f = metaFile(context);
            if (f.exists() && f.length() > 0) return;
            JSONArray lib = new JSONArray();
            Set<String> ids = new HashSet<>();
            try {
                // 种子 A：官方底库（builtin，图片走 APK drawable）
                try (java.io.InputStream is = context.getAssets().open("qq_official_sysfaces.json")) {
                    byte[] buf = new byte[is.available()];
                    int off = 0, r;
                    while (off < buf.length && (r = is.read(buf, off, buf.length - off)) > 0) off += r;
                    JSONArray arr = new JSONArray(new String(buf, 0, off, StandardCharsets.UTF_8));
                    long ts = System.currentTimeMillis();
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject obj = arr.getJSONObject(i);
                        String id = obj.optString("id", "").trim();
                        String name = obj.optString("name", "").trim();
                        if (id.isEmpty() || ids.contains(id)) continue;
                        JSONObject entry = new JSONObject();
                        entry.put("emojiId", id);
                        entry.put("emojiType", 1L);
                        entry.put("name", name);
                        entry.put("builtin", true);
                        entry.put("timestamp", ts);
                        lib.put(entry);
                        ids.add(id);
                    }
                    AppLogger.i(TAG, "【表情库】播种官方底库条目: " + (lib.length()));
                } catch (Throwable t) {
                    AppLogger.d(TAG, "【表情库】assets 底库播种安全跳过: " + t.getMessage());
                }
                // 种子 B：历史动态层 SP 存量迁移（builtin=false，图片走 live_faces）
                try {
                    SharedPreferences sp = context.getSharedPreferences(HybridEmojiRepository.DYNAMIC_PREF_NAME, Context.MODE_PRIVATE);
                    String str = sp.getString(HybridEmojiRepository.KEY_DYNAMIC_FACES, null);
                    if (str != null && !str.trim().isEmpty()) {
                        JSONArray arr = new JSONArray(str);
                        long ts = System.currentTimeMillis();
                        for (int i = 0; i < arr.length(); i++) {
                            JSONObject obj = arr.getJSONObject(i);
                            String id = obj.optString("emojiId", "").trim();
                            if (id.isEmpty() || ids.contains(id)) continue;
                            JSONObject entry = new JSONObject();
                            entry.put("emojiId", id);
                            entry.put("emojiType", obj.optLong("emojiType", 1L));
                            entry.put("name", obj.optString("name", "表情_" + id));
                            entry.put("builtin", false);
                            entry.put("timestamp", ts);
                            lib.put(entry);
                            ids.add(id);
                        }
                    }
                } catch (Throwable t) {
                    AppLogger.d(TAG, "【表情库】SP 存量迁移安全跳过: " + t.getMessage());
                }
                save(context, lib);
                AppLogger.i(TAG, "【表情库】统一表情库初始化完成: 共 " + lib.length() + " 条 (底库种子 " + ids.size() + ")");
            } catch (Throwable t) {
                AppLogger.e(TAG, "ensureLibrary 异常", t);
            }
        }
    }

    /**
     * [入库通道②] 吸收 dynamic_faces_cache SP 暂存队列（QQ 经 Provider 推送的数据）：
     * 新增条目入库 + 存量占位名升级为真名。每次读库前调用，保证 Provider 通道数据不丢。
     */
    public static void absorbSpQueue(Context context) {
        if (context == null) return;
        try {
            SharedPreferences sp = context.getSharedPreferences(HybridEmojiRepository.DYNAMIC_PREF_NAME, Context.MODE_PRIVATE);
            String str = sp.getString(HybridEmojiRepository.KEY_DYNAMIC_FACES, null);
            if (str == null || str.trim().isEmpty()) return;
            JSONArray spArr = new JSONArray(str);
            JSONArray lib = readAllEntries(context);
            Set<String> ids = new HashSet<>();
            for (int i = 0; i < lib.length(); i++) {
                ids.add(lib.getJSONObject(i).optString("emojiId", ""));
            }
            boolean changed = false;
            for (int i = 0; i < spArr.length(); i++) {
                JSONObject obj = spArr.getJSONObject(i);
                String id = obj.optString("emojiId", "").trim();
                if (id.isEmpty()) continue;
                String newName = obj.optString("name", "").trim();
                boolean hasRealName = !newName.isEmpty() && !newName.startsWith("表情_");
                if (ids.contains(id)) {
                    // 占位名升级
                    if (hasRealName) {
                        for (int j = 0; j < lib.length(); j++) {
                            JSONObject m = lib.getJSONObject(j);
                            if (id.equals(m.optString("emojiId", ""))
                                    && m.optString("name", "").startsWith("表情_")) {
                                m.put("name", newName);
                                changed = true;
                                break;
                            }
                        }
                    }
                } else {
                    JSONObject entry = new JSONObject();
                    entry.put("emojiId", id);
                    entry.put("emojiType", obj.optLong("emojiType", 1L));
                    entry.put("name", newName.isEmpty() ? "表情_" + id : newName);
                    entry.put("builtin", false);
                    entry.put("timestamp", obj.optLong("timestamp", System.currentTimeMillis()));
                    lib.put(entry);
                    ids.add(id);
                    changed = true;
                }
            }
            if (changed) {
                save(context, lib);
                AppLogger.i(TAG, "【表情库】吸收 Provider 暂存队列完成: 库总数 " + lib.length());
            }
        } catch (Throwable t) {
            AppLogger.d(TAG, "absorbSpQueue 安全跳过: " + t.getMessage());
        }
    }

    /**
     * [入库通道①] 应用 QQ 共享目录 meta（QQ 进程写入的元数据数组）：
     * 新表情入库（builtin=false，图片由调用方先行复制到 live_faces）+ 存量占位名升级。
     * 返回本次新增条数（renamed 由内部计数，经 Toast 文案由调用方另行处理）。
     */
    public static int applyFromSharedMedia(Context context, JSONArray metaArr, int[] renamedOut) {
        int imported = 0;
        if (context == null || metaArr == null) return 0;
        synchronized (LOCK) {
            try {
                ensureLibrary(context);
                absorbSpQueue(context);
                JSONArray lib = readAllEntries(context);
                Set<String> ids = new HashSet<>();
                for (int i = 0; i < lib.length(); i++) {
                    ids.add(lib.getJSONObject(i).optString("emojiId", ""));
                }
                for (int i = 0; i < metaArr.length(); i++) {
                    JSONObject obj = metaArr.getJSONObject(i);
                    String id = obj.optString("emojiId", "").trim();
                    if (id.isEmpty()) continue;
                    String newName = obj.optString("name", "").trim();
                    boolean hasRealName = !newName.isEmpty() && !newName.startsWith("表情_");
                    if (ids.contains(id)) {
                        if (hasRealName && renamedOut != null) {
                            for (int j = 0; j < lib.length(); j++) {
                                JSONObject m = lib.getJSONObject(j);
                                if (id.equals(m.optString("emojiId", ""))
                                        && m.optString("name", "").startsWith("表情_")) {
                                    m.put("name", newName);
                                    renamedOut[0]++;
                                    changed();
                                    break;
                                }
                            }
                        }
                        continue;
                    }
                    JSONObject entry = new JSONObject();
                    entry.put("emojiId", id);
                    entry.put("emojiType", obj.optLong("emojiType", 1L));
                    entry.put("name", newName.isEmpty() ? "表情_" + id : newName);
                    entry.put("builtin", false);
                    entry.put("timestamp", obj.optLong("timestamp", System.currentTimeMillis()));
                    lib.put(entry);
                    ids.add(id);
                    imported++;
                    changed();
                }
                save(context, lib);
            } catch (Throwable t) {
                AppLogger.d(TAG, "applyFromSharedMedia 安全跳过: " + t.getMessage());
            }
        }
        return imported;
    }

    private static void changed() {
        // 占位名升级等就地修改后置脏（save 前无需额外处理，最终统一 save）
    }

    /** 读全量库条目（含自动播种与 SP 吸收） */
    public static JSONArray readAllEntries(Context context) {
        if (context == null) return new JSONArray();
        JSONArray cached = sCachedLibrary;
        if (cached != null) return cached;
        synchronized (LOCK) {
            ensureLibrary(context);
            File f = metaFile(context);
            try {
                if (f.exists() && f.length() > 0) {
                    byte[] buf = new byte[(int) f.length()];
                    try (FileInputStream fis = new FileInputStream(f)) {
                        int off = 0, r;
                        while (off < buf.length && (r = fis.read(buf, off, buf.length - off)) > 0) off += r;
                    }
                    JSONArray arr = new JSONArray(new String(buf, 0, buf.length, StandardCharsets.UTF_8));
                    sCachedLibrary = arr;
                    return arr;
                }
            } catch (Throwable t) {
                AppLogger.d(TAG, "readAllEntries 安全跳过: " + t.getMessage());
            }
            JSONArray empty = new JSONArray();
            sCachedLibrary = empty;
            return empty;
        }
    }

    public static void save(Context context, JSONArray lib) {
        if (context == null || lib == null) return;
        synchronized (LOCK) {
            try {
                File f = metaFile(context);
                try (FileOutputStream fos = new FileOutputStream(f, false)) {
                    fos.write(lib.toString().getBytes(StandardCharsets.UTF_8));
                    fos.flush();
                    fos.getFD().sync();
                }
                sCachedLibrary = lib;
            } catch (Throwable t) {
                AppLogger.d(TAG, "save 安全跳过: " + t.getMessage());
            }
        }
    }

    public static void invalidateCache() {
        sCachedLibrary = null;
    }

    /** 库总数（动态） */
    public static int getCount(Context context) {
        return readAllEntries(context).length();
    }
}
