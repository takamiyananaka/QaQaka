package com.emoji.reactor.data;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import com.emoji.reactor.model.DefaultPresets;
import com.emoji.reactor.model.EmojiItem;
import com.emoji.reactor.util.AppLogger;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * 单一事实来源表情融合与私有克隆持久化仓库 (HybridEmojiRepository)
 * 1. 严格按 QQ 官方内部 ID 升序平铺排布（0 ~ 507+）
 * 2. 官方内置 416 款超清正版表情绝对优先，杜绝外部文件覆盖
 * 3. 单一事实来源 (Single Source of Truth)：
 *    - 元数据直接读取私有 SharedPreferences (dynamic_faces_cache)
 *    - 图片路径取自模块私有沙箱 (live_faces/face_<emojiId>.png)
 * 4. 120Hz 零阻塞性能保障：双重检测锁内存热缓存 + 异步线程池加载
 */
public class HybridEmojiRepository {

    private static final String TAG = "QQEmojiReactor_Repo";
    public static final String DYNAMIC_PREF_NAME = "dynamic_faces_cache";
    public static final String KEY_DYNAMIC_FACES = "faces_json";

    public interface Callback<T> {
        void onResult(T result);
    }

    private static volatile List<EmojiItem> sCachedMergedSysfaces;
    private static volatile int dynamicCapturedCount = 0;

    private static final ThreadPoolExecutor sExecutor = new ThreadPoolExecutor(
            1, 2, 60L, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(64),
            r -> {
                Thread t = new Thread(r, "HybridEmojiRepo-Async");
                t.setDaemon(true);
                return t;
            },
            new ThreadPoolExecutor.DiscardOldestPolicy()
    );

    private static final Handler sMainHandler = new Handler(Looper.getMainLooper());

    public static synchronized void invalidateCache() {
        sCachedMergedSysfaces = null;
    }

    public static int getOfficialFaceCount() {
        return DefaultPresets.ALL_OFFICIAL_FACE_IDS.length;
    }

    public static int getDynamicallyCapturedCount(Context context) {
        if (sCachedMergedSysfaces == null) {
            getMergedSysfaces(context);
        }
        return dynamicCapturedCount;
    }

    /**
     * 120Hz 零阻塞异步加载全量融合小黄脸表情
     */
    public static void loadMergedSysfacesAsync(Context context, Callback<List<EmojiItem>> callback) {
        if (callback == null) return;
        List<EmojiItem> cached = sCachedMergedSysfaces;
        if (cached != null && !cached.isEmpty()) {
            sMainHandler.post(() -> callback.onResult(new ArrayList<>(cached)));
            return;
        }

        final Context appCtx = (context != null) ? context.getApplicationContext() : null;
        sExecutor.execute(() -> {
            List<EmojiItem> list = getMergedSysfaces(appCtx);
            sMainHandler.post(() -> callback.onResult(list));
        });
    }

    /**
     * 获取全量小黄脸表情——统一表情库驱动（单一事实来源）。
     * 库条目两种图片形态：
     *  - builtin=true ：图片引用 APK drawable face_<id>（首次播种的官方底库条目）
     *  - builtin=false：图片引用模块私有 live_faces/face_<id>.png（QQ 同步入库条目）
     * 数量 = 库总数（随 QQ 同步动态增长），不再存在"静态 416 + 动态层"双体系。
     */
    public static List<EmojiItem> getMergedSysfaces(Context context) {
        List<EmojiItem> cached = sCachedMergedSysfaces;
        if (cached != null && !cached.isEmpty()) {
            return cached;
        }

        synchronized (HybridEmojiRepository.class) {
            if (sCachedMergedSysfaces != null && !sCachedMergedSysfaces.isEmpty()) {
                return sCachedMergedSysfaces;
            }

            // 统一表情库：自动播种 + 吸收 Provider 暂存队列
            LibraryStore.ensureLibrary(context);
            LibraryStore.absorbSpQueue(context);
            JSONArray entries = LibraryStore.readAllEntries(context);

            File localFacesDir = (context != null) ? new File(context.getFilesDir(), "live_faces") : null;
            List<EmojiItem> result = new ArrayList<>(entries.length());
            int dynamicCount = 0;

            for (int i = 0; i < entries.length(); i++) {
                try {
                    JSONObject obj = entries.getJSONObject(i);
                    String emojiId = obj.optString("emojiId", "").trim();
                    if (emojiId.isEmpty() || "-1".equals(emojiId)) continue;
                    String name = obj.optString("name", "").trim();
                    if (name.isEmpty()) name = "表情_" + emojiId;
                    long emojiType = obj.optLong("emojiType", 1L);
                    boolean builtin = obj.optBoolean("builtin", false);

                    if (builtin) {
                        // 种子条目：图片引用 APK drawable（adapter 经 getEmojiDrawableRes 命中）
                        try {
                            int idNum = Integer.parseInt(emojiId);
                            if (idNum < 0) continue;
                            result.add(new EmojiItem(idNum, name, EmojiItem.TYPE_SYSFACE, null));
                        } catch (NumberFormatException nfe) {
                            continue;
                        }
                    } else {
                        // QQ 同步条目：图片取自模块私有沙箱，严格无图不上架（绝不上架无图幽灵）
                        String validPath = null;
                        if (localFacesDir != null) {
                            File privImg = new File(localFacesDir, "face_" + emojiId + ".png");
                            if (privImg.exists() && privImg.length() > 0) {
                                validPath = privImg.getAbsolutePath();
                            }
                        }
                        if (validPath == null) continue;
                        result.add(new EmojiItem(emojiId, emojiType, name, null, validPath, true));
                        dynamicCount++;
                    }
                } catch (Throwable t) {
                    AppLogger.d(TAG, "解析库条目安全跳过: " + t.getMessage());
                }
            }

            dynamicCapturedCount = dynamicCount;
            AppLogger.i(TAG, "【统一表情库】载入完成: " + result.size() + " 条 (其中 QQ 同步条目 " + dynamicCount + ")");

            // 严格按 QQ 官方内部 ID 升序平铺排序
            Collections.sort(result, (a, b) -> {
                String idA = (a != null) ? a.getRawEmojiId() : "";
                String idB = (b != null) ? b.getRawEmojiId() : "";
                boolean isNumA = isNumeric(idA);
                boolean isNumB = isNumeric(idB);
                if (isNumA && isNumB) {
                    try {
                        int numA = Integer.parseInt(idA);
                        int numB = Integer.parseInt(idB);
                        return Integer.compare(numA, numB);
                    } catch (NumberFormatException ignored) {
                        return idA.compareTo(idB);
                    }
                } else if (isNumA) {
                    return -1; // 纯数字小黄脸优先按数值升序排布
                } else if (isNumB) {
                    return 1;
                } else {
                    return idA.compareTo(idB); // 非纯数字 ID 严格按字典序稳定排布
                }
            });

            sCachedMergedSysfaces = new ArrayList<>(result);
            return sCachedMergedSysfaces;
        }
    }

    /**
     * 获取全量 Emoji 表情（1368 款全量，含青蛙 🐸）
     */
    public static List<EmojiItem> getAllEmojis(Context context) {
        return DefaultPresets.getAllSupportedEmojis(context);
    }

    private static boolean isNumeric(String str) {
        if (str == null || str.isEmpty()) return false;
        for (int i = 0; i < str.length(); i++) {
            if (!Character.isDigit(str.charAt(i))) {
                return false;
            }
        }
        return true;
    }
}
