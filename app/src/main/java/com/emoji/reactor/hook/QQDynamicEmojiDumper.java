package com.emoji.reactor.hook;

import android.content.ContentResolver;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.View;

import com.emoji.reactor.data.ConfigContentProvider;
import com.emoji.reactor.model.DefaultPresets;
import com.emoji.reactor.util.AppLogger;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * QQ 运行时动态表情自适应捕获引擎 (QQDynamicEmojiDumper)
 * 1. 彻底移除了向 /sdcard 写文件与写图片的陈旧代码，全链路接入 ConfigContentProvider 跨进程沙箱通道
 * 2. 采用两阶段增量协商机制：第一阶段比对缺失 ID，第二阶段增量原子传输图片二进制
 * 3. 严格落实合法 ID 门禁（>= 0，完整保留 0 号“微笑”表情）
 */
public class QQDynamicEmojiDumper {

    private static final String TAG = "QQEmojiReactor_Dumper";

    private static HandlerThread dumpThread;
    private static Handler dumpHandler;
    private static final Set<String> discoveredKeys = Collections.synchronizedSet(new HashSet<>());
    private static final Set<Integer> builtInFaceIdSet = new HashSet<>();

    static {
        for (int id : DefaultPresets.ALL_OFFICIAL_FACE_IDS) {
            builtInFaceIdSet.add(id);
        }
    }

    private static volatile ClassLoader hostClassLoader;
    private static final AtomicInteger syncRetryCount = new AtomicInteger(0);
    private static volatile long sLastSyncTimestamp = 0L;

    public static synchronized void init(ClassLoader cl) {
        if (cl == null) return;
        hostClassLoader = cl;

        if (dumpThread == null) {
            dumpThread = new HandlerThread("EmojiDumper-Thread");
            dumpThread.setUncaughtExceptionHandler((thread, ex) -> {
                AppLogger.e(TAG, "EmojiDumper-Thread 拦截到未捕获异常，防止宿主闪退", ex);
            });
            dumpThread.start();
            dumpHandler = new Handler(dumpThread.getLooper());
        }

        // 1. 挂载被动安全监听探针
        attachRealtimeSniffers(cl);

        // 2. 宿主启动后立即补齐当前用户空间（含双开 User 999）的 .nomedia 防护并刷新 MediaStore
        if (dumpHandler != null) {
            final ClassLoader targetCl = cl;
            dumpHandler.postDelayed(() -> {
                try {
                    Context ctx = getHostContext(targetCl);
                    if (ctx != null) {
                        com.emoji.reactor.util.StoragePaths.refreshMediaStoreAfterNoMedia(ctx);
                    }
                } catch (Throwable t) {
                    AppLogger.d(TAG, "宿主启动补齐 .nomedia 安全跳过: " + t.getMessage());
                }
            }, 3000L);
            // 3. 宿主完全就绪后再执行首次同步
            dumpHandler.postDelayed(() -> syncOfficialEmojisFromHost(targetCl), 10000L);
        }
    }

    /**
     * 主动触发对接 QQ 宿主官方表情中枢 QQSysAndEmojiResMgr，全量同步新表情
     */
    public static void syncOfficialEmojisFromHost(ClassLoader cl) {
        if (cl == null) {
            cl = hostClassLoader;
        }
        if (cl == null) return;
        if (hostClassLoader == null) {
            hostClassLoader = cl;
        }
        if (dumpHandler == null) {
            init(cl);
        }
        final ClassLoader targetCl = cl;

        long now = System.currentTimeMillis();
        if (now - sLastSyncTimestamp < 5000L) {
            return;
        }
        sLastSyncTimestamp = now;

        if (dumpHandler != null) {
            dumpHandler.post(() -> {
                try {
                    doSyncOfficialEmojis(targetCl);
                } catch (Throwable t) {
                    AppLogger.d(TAG, "dumpHandler 执行 doSyncOfficialEmojis 异常安全兜底: " + t.getMessage());
                }
            });
        }
    }

    public static class EmojiSyncBinder extends android.os.Binder {
        @Override
        protected boolean onTransact(int code, android.os.Parcel data, android.os.Parcel reply, int flags) throws android.os.RemoteException {
            if (code == 1) {
                AppLogger.i(TAG, "📢 收到来自模块 UI 的直接 Binder RPC 同步指令！");
                if (reply != null) {
                    reply.writeNoException();
                    reply.writeInt(1);
                }
                syncOfficialEmojisFromHost(hostClassLoader);
                return true;
            }
            return super.onTransact(code, data, reply, flags);
        }
    }

    private static volatile EmojiSyncBinder sSyncBinder = null;
    private static volatile android.os.FileObserver sEmojiDirObserver = null;

    public static void registerSyncBinderToProvider(Context context) {
        if (context == null) return;
        try {
            if (sSyncBinder == null) {
                sSyncBinder = new EmojiSyncBinder();
            }
            Bundle extras = new Bundle();
            extras.putBinder(ConfigContentProvider.KEY_SYNC_BINDER, sSyncBinder);
            context.getContentResolver().call(ConfigContentProvider.CONTENT_URI, ConfigContentProvider.METHOD_REGISTER_SYNC_BINDER, null, extras);
            AppLogger.i(TAG, "已向 ConfigContentProvider 成功注册宿主直接 Binder 句柄");
        } catch (Throwable t) {
            AppLogger.d(TAG, "registerSyncBinderToProvider 异常安全跳过: " + t.getMessage());
        }
    }

    private static void setupEmojiDirObserver(Context context, ClassLoader cl) {
        if (context == null || sEmojiDirObserver != null) return;
        try {
            File emojiDir = new File(context.getFilesDir(), "emoji");
            if (!emojiDir.exists()) emojiDir.mkdirs();
            sEmojiDirObserver = new android.os.FileObserver(emojiDir.getAbsolutePath(), android.os.FileObserver.CLOSE_WRITE | android.os.FileObserver.MOVED_TO) {
                @Override
                public void onEvent(int event, String path) {
                    if (path != null && (path.endsWith(".png") || path.endsWith(".webp"))) {
                        AppLogger.d(TAG, "【FileObserver检测到表情下载落盘闭合】path=" + path);
                        if (dumpHandler != null) {
                            dumpHandler.removeCallbacksAndMessages(null);
                            dumpHandler.postDelayed(() -> doSyncOfficialEmojis(cl), 1500L);
                        }
                    }
                }
            };
            sEmojiDirObserver.startWatching();
            AppLogger.i(TAG, "已成功启动 QQ 官方表情下载目录 FileObserver 监听");
        } catch (Throwable t) {
            AppLogger.d(TAG, "setupEmojiDirObserver 安全跳过: " + t.getMessage());
        }
    }

    private static void doSyncOfficialEmojis(ClassLoader cl) {
        if (cl == null) return;
        boolean willRetryLater = false;
        ContentResolver cr = null;
        try {
            // 环境就绪守卫：严格验证宿主 Application 及其 PackageName 是否已完全就绪
            if (!isHostEnvironmentReady(cl)) {
                AppLogger.d(TAG, "宿主 Application 尚未就绪，延迟 2 秒后重试同步官方表情");
                if (dumpHandler != null && syncRetryCount.incrementAndGet() <= 6) {
                    dumpHandler.postDelayed(() -> {
                        sLastSyncTimestamp = 0L;
                        syncOfficialEmojisFromHost(cl);
                    }, 2000L);
                }
                willRetryLater = true;
                return;
            }
            syncRetryCount.set(0);

            Context context = getHostContext(cl);
            if (context == null) return;
            cr = context.getContentResolver();
            if (cr == null) return;

            // 注册 Binder 句柄并开启目录落盘文件监听
            registerSyncBinderToProvider(context);
            setupEmojiDirObserver(context, cl);

            String[] mgrClassNames = {
                    "com.tencent.mobileqq.emoticon.QQSysAndEmojiResMgr",
                    "com.tencent.qqnt.emotion.utils.QQSysAndEmojiResMgr"
            };
            Class<?> mgrClass = null;
            for (String cName : mgrClassNames) {
                try {
                    mgrClass = XposedHelpers.findClassIfExists(cName, cl);
                    if (mgrClass != null) break;
                } catch (Throwable t) {
                    AppLogger.d(TAG, "findClassIfExists " + cName + " 安全跳过: " + t.getMessage());
                }
            }
            if (mgrClass == null) {
                AppLogger.d(TAG, "未找到 QQSysAndEmojiResMgr 类，跳过主动同步");
                return;
            }

            Object mgr = null;
            try {
                mgr = XposedHelpers.callStaticMethod(mgrClass, "getInstance");
            } catch (Throwable t) {
                AppLogger.d(TAG, "QQSysAndEmojiResMgr.getInstance() 安全跳过: " + t.getMessage());
            }
            if (mgr == null) return;

            Object resImpl = null;
            try {
                resImpl = XposedHelpers.callMethod(mgr, "getResImpl", 1);
            } catch (Throwable t) {
                AppLogger.d(TAG, "getResImpl(1) 安全跳过: " + t.getMessage());
            }
            // [同步诊断] 表情中枢反射链路断点定位
            AppLogger.d(TAG, "【同步诊断】resImpl=" + (resImpl == null ? "null" : resImpl.getClass().getName()));

            // 驱动 QQ 官方表情下载引擎 ([P0-03])：主动触发本地缺失表情资源的官方引擎下载
            triggerOfficialDownloadEngine(mgr, resImpl, mgrClass);

            Set<Integer> allLocalIds = new java.util.LinkedHashSet<>();
            if (resImpl != null) {
                collectLocalIds(allLocalIds, resImpl, "getOrderList");
                int s1 = allLocalIds.size();
                collectLocalIds(allLocalIds, resImpl, "getAniStickerOrderList");
                int s2 = allLocalIds.size();
                collectLocalIds(allLocalIds, resImpl, "getExtAniStickerOrderList");
                int s3 = allLocalIds.size();
                AppLogger.d(TAG, "【同步诊断】resImpl 列表收集: getOrderList=" + s1 + ", +AniSticker=" + (s2 - s1) + ", +ExtAniSticker=" + (s3 - s2));
            }
            // 遍历 QQSysFaceUtil.Companion.h() 获取当前 QQ 全量官方注册的表情 ID 集合，合并到待同步列表中
            collectOfficialRegisteredFaceIds(cl, allLocalIds);
            AppLogger.d(TAG, "【同步诊断】collectOfficialRegisteredFaceIds 合并后 allLocalIds.size=" + allLocalIds.size());

            // [问题B修复] 三级自适应兜底：老版精确方法名在混淆类上失效（新版 resImpl=com.tencent.mobileqq.emoticon.kernel.n，
            // getOrderList/getAniStickerOrderList/QQSysFaceUtil.h() 全部不存在）→ 按【返回类型】自适应遍历，版本免疫。
            if (allLocalIds.isEmpty() && resImpl != null) {
                AppLogger.d(TAG, "【同步诊断】精确方法名收集为 0，启用 resImpl 返回类型自适应遍历...");
                collectIdsAuto(allLocalIds, resImpl, "resImpl");
            }
            if (allLocalIds.isEmpty() && mgr != null) {
                AppLogger.d(TAG, "【同步诊断】resImpl 自适应仍为 0，启用 mgr 返回类型自适应遍历...");
                collectIdsAuto(allLocalIds, mgr, "mgr");
            }
            if (allLocalIds.isEmpty()) {
                Object companion = getSysFaceUtilCompanion(cl);
                if (companion != null) {
                    AppLogger.d(TAG, "【同步诊断】mgr 自适应仍为 0，启用 QQSysFaceUtil.Companion 自适应遍历...");
                    collectIdsAuto(allLocalIds, companion, "Companion");
                }
            }
            AppLogger.d(TAG, "【同步诊断】全链路收集完成 allLocalIds.size=" + allLocalIds.size());

            Map<String, Integer> serverToLocalMap = new HashMap<>();
            JSONArray syncJsonArray = new JSONArray();

            for (int localId : allLocalIds) {
                if (localId < 0) continue;
                try {
                    int serverId = -1;
                    if (resImpl != null) {
                        try {
                            Object sidObj = XposedHelpers.callMethod(resImpl, "getServerId", localId);
                            if (sidObj instanceof Number) {
                                serverId = ((Number) sidObj).intValue();
                            }
                        } catch (Throwable ignored) {
                            AppLogger.logOnce(TAG, "probe", ignored);
                        }
                    }
                    if (serverId < 0) {
                        serverId = convertLocalToServer(cl, localId);
                    }
                    if (serverId < 0) { // 严格小于 0，0 号表情“微笑”完全合法保留！
                        continue;
                    }

                    String cleanId = String.valueOf(serverId);
                    serverToLocalMap.put(cleanId, localId);

                    // 内置 416 小黄脸底库已内置在 apk 资源中，无需重复同步与传输图片
                    if (builtInFaceIdSet.contains(serverId)) {
                        continue;
                    }

                    String name = "";
                    if (resImpl != null) {
                        try {
                            Object descObj = XposedHelpers.callMethod(resImpl, "getDescription", localId);
                            if (descObj instanceof String) {
                                name = cleanDescription((String) descObj);
                            }
                        } catch (Throwable ignored) {
                            AppLogger.logOnce(TAG, "probe", ignored);
                        }
                    }
                    if (name.isEmpty()) {
                        name = loadSysFaceDescriptionByLocalId(cl, localId);
                    }
                    // [名称修复] sys_emoji_config.json 官方清单兜底（版本免疫，新版混淆内核唯一可靠名称来源）
                    if (name.isEmpty() || name.startsWith("新表情 ") || name.startsWith("表情 ")) {
                        try {
                            Map<String, String> nameMap = getSysEmojiNameMap(context);
                            if (nameMap != null) {
                                String real = nameMap.get(cleanId);
                                if (real != null && !real.isEmpty()) name = real;
                            }
                        } catch (Throwable ignored) {
                            AppLogger.logOnce(TAG, "probe", ignored);
                        }
                    }
                    // [问题B修复] 占位名最终兜底，保证表情可同步（否则名称过滤会把全部条目拦光）。
                    // 占位名不匹配 "新表情 "/"表情 " 前缀过滤条件；真实名称可由实时嗅探 (onEmojiDiscovered) 后续补全。
                    if (name.isEmpty() || name.startsWith("新表情 ") || name.startsWith("表情 ")) {
                        name = "表情_" + cleanId;
                    }

                    // 过滤：如果提取不到真实有效图片资源，坚决不上报该条目到第一阶段元数据中！
                    if (!hasSysFaceResource(cl, context, resImpl, mgr, localId, serverId)) {
                        AppLogger.d(TAG, "跳过未下载或无本地资源的表情: serverId=" + serverId + ", localId=" + localId + ", name=" + name);
                        continue;
                    }

                    JSONObject itemObj = new JSONObject();
                    itemObj.put("emojiId", cleanId);
                    itemObj.put("emojiType", 1L);
                    itemObj.put("name", name);
                    itemObj.put("timestamp", System.currentTimeMillis());
                    syncJsonArray.put(itemObj);

                } catch (Throwable t) {
                    AppLogger.d(TAG, "同步解析官方表情 localId=" + localId + " 安全跳过: " + t.getMessage());
                }
            }

            if (syncJsonArray.length() == 0) {
                AppLogger.i(TAG, "没有检测到需要同步的动态新表情，官方底库(" + com.emoji.reactor.model.DefaultPresets.ALL_OFFICIAL_FACE_IDS.length + "款)已完全覆盖");
                // [问题B修复·核心] 反射 ID 收集在新版混淆内核上整体失效 → 启用文件驱动同步兜底（版本免疫）
                doSyncFromFileScan(context, cr);
                return;
            }
            AppLogger.d(TAG, "【同步诊断】通过全部过滤后待上报元数据条数=" + syncJsonArray.length());

            // 第一阶段协商：元数据同步并查询缺失图片
            String jsonStr = syncJsonArray.toString();
            Bundle resBundle = null;
            try {
                resBundle = cr.call(ConfigContentProvider.CONTENT_URI, ConfigContentProvider.METHOD_SAVE_DYNAMIC_FACES, jsonStr, null);
            } catch (Throwable t) {
                AppLogger.d(TAG, "ContentResolver call METHOD_SAVE_DYNAMIC_FACES 失败: " + t.getMessage());
            }
            if (resBundle == null) {
                AppLogger.d(TAG, "第一阶段协商返回为空，终止后续图片传输");
                return;
            }

            ArrayList<String> missingIds = resBundle.getStringArrayList(ConfigContentProvider.KEY_MISSING_FACE_IDS);

            // 第二阶段增量图片传输：实施单条表情独立传输（单次 IPC Payload < 50KB），杜绝 TransactionTooLargeException
            if (missingIds != null && !missingIds.isEmpty()) {
                AppLogger.i(TAG, "检测到缺失图片数量: " + missingIds.size() + "，开始原生二进制增量传输...");
                for (String missingId : missingIds) {
                    if (missingId == null || missingId.trim().isEmpty()) continue;
                    String cleanMissingId = missingId.trim();
                    Integer localIdObj = serverToLocalMap.get(cleanMissingId);
                    int sId = -1;
                    try {
                        sId = Integer.parseInt(cleanMissingId);
                    } catch (Throwable ignored) { AppLogger.logOnce(TAG, "probe", ignored); }
                    int localId = localIdObj != null ? localIdObj : convertServerToLocal(cl, sId);

                    byte[] faceBytes = null;
                    try {
                        // 优先流式提取原生动图二进制流（APNG / WEBP / PNG），严禁篡改动图多帧
                        faceBytes = extractSysFaceBytes(cl, context, resImpl, mgr, localId, sId);
                        if (faceBytes != null && faceBytes.length > 0) {
                            Bundle b = new Bundle();
                            b.putByteArray(ConfigContentProvider.KEY_FACE_BYTES, faceBytes);
                            cr.call(ConfigContentProvider.CONTENT_URI, ConfigContentProvider.METHOD_SAVE_DYNAMIC_FACE_IMAGE, cleanMissingId, b);
                        } else {
                            AppLogger.d(TAG, "未提取到原生表情数据: serverId=" + cleanMissingId);
                        }
                    } catch (Throwable t) {
                        AppLogger.d(TAG, "传输动态表情图片失败: " + cleanMissingId + ", " + t.getMessage());
                    } finally {
                        faceBytes = null; // 传输完毕后立即释放 byte[] 引用，杜绝 TransactionTooLargeException
                    }
                }

                AppLogger.i(TAG, "【动态表情增量传输完成】");
            } else {
                AppLogger.i(TAG, "所有动态表情图片均已在模块沙箱中存在");
            }

        } catch (Throwable t) {
            AppLogger.d(TAG, "doSyncOfficialEmojis 安全跳过: " + t.getMessage());
        } finally {
            if (!willRetryLater && cr != null) {
                try {
                    cr.call(ConfigContentProvider.CONTENT_URI, ConfigContentProvider.METHOD_DYNAMIC_SYNC_COMPLETE, null, null);
                    AppLogger.i(TAG, "【动态表情同步终结】已发送 METHOD_DYNAMIC_SYNC_COMPLETE 通知");
                } catch (Throwable t) {
                    AppLogger.d(TAG, "发送 METHOD_DYNAMIC_SYNC_COMPLETE 失败: " + t.getMessage());
                }
            }
        }
    }

    /**
     * 驱动 QQ 官方表情下载引擎 ([P0-03])
     * 扫描 mgrClass 和 resImpl.getClass() 的声明方法，查找包含 download、check、update 的方法并安全调用
     */
    private static void triggerOfficialDownloadEngine(Object mgr, Object resImpl, Class<?> mgrClass) {
        if (mgr != null && mgrClass != null) {
            invokeEngineMethods(mgrClass, mgr);
        }
        if (resImpl != null) {
            invokeEngineMethods(resImpl.getClass(), resImpl);
        }
    }

    private static void invokeEngineMethods(Class<?> clazz, Object target) {
        if (clazz == null || target == null) return;
        try {
            for (Method m : clazz.getDeclaredMethods()) {
                String name = m.getName().toLowerCase();
                if (name.contains("download") || name.contains("check") || name.contains("update")) {
                    m.setAccessible(true);
                    try {
                        Class<?>[] pTypes = m.getParameterTypes();
                        if (pTypes.length == 0) {
                            m.invoke(target);
                            AppLogger.d(TAG, "调用官方表情引擎方法(0参数): " + m.getName());
                        } else if (pTypes.length == 1 && (pTypes[0] == int.class || pTypes[0] == Integer.class)) {
                            m.invoke(target, 1);
                            AppLogger.d(TAG, "调用官方表情引擎方法(int=1): " + m.getName());
                        }
                    } catch (Throwable ignored) {
                        AppLogger.logOnce(TAG, "probe", ignored);
                    }
                }
            }
        } catch (Throwable t) {
            AppLogger.d(TAG, "invokeEngineMethods 安全跳过: " + t.getMessage());
        }
    }

    /**
     * 遍历 QQSysFaceUtil.Companion.h() 获取当前 QQ 全量官方注册的表情 ID 集合，合并到待同步列表中
     */
    private static void collectOfficialRegisteredFaceIds(ClassLoader cl, Set<Integer> allLocalIds) {
        if (cl == null || allLocalIds == null) return;
        try {
            Object companion = getSysFaceUtilCompanion(cl);
            if (companion != null) {
                Method mH = XposedHelpers.findMethodExactIfExists(companion.getClass(), "h");
                if (mH != null) {
                    Object res = mH.invoke(companion);
                    collectIdsFromObject(allLocalIds, res);
                }
            }
            String[] utilClassNames = {
                    "com.tencent.mobileqq.emoticon.QQSysFaceUtil",
                    "com.tencent.qqnt.emotion.utils.QQSysFaceUtil"
            };
            for (String clsName : utilClassNames) {
                Class<?> cls = XposedHelpers.findClassIfExists(clsName, cl);
                if (cls != null) {
                    Method mH = XposedHelpers.findMethodExactIfExists(cls, "h");
                    if (mH != null) {
                        Object res = mH.invoke(null);
                        collectIdsFromObject(allLocalIds, res);
                    }
                }
            }
        } catch (Throwable t) {
            AppLogger.d(TAG, "collectOfficialRegisteredFaceIds 安全跳过: " + t.getMessage());
        }
    }

    private static void collectIdsFromObject(Set<Integer> out, Object listObj) {
        if (out == null || listObj == null) return;
        if (listObj instanceof int[]) {
            for (int id : (int[]) listObj) out.add(id);
        } else if (listObj instanceof Integer[]) {
            for (Integer id : (Integer[]) listObj) {
                if (id != null) out.add(id);
            }
        } else if (listObj instanceof Iterable<?>) {
            for (Object item : (Iterable<?>) listObj) {
                if (item instanceof Number) {
                    out.add(((Number) item).intValue());
                } else if (item != null) {
                    try {
                        out.add(Integer.parseInt(item.toString().trim()));
                    } catch (Throwable ignored) {
                        AppLogger.logOnce(TAG, "probe", ignored);
                    }
                }
            }
        } else if (listObj instanceof Map<?, ?>) {
            for (Object key : ((Map<?, ?>) listObj).keySet()) {
                if (key instanceof Number) {
                    out.add(((Number) key).intValue());
                } else if (key != null) {
                    try {
                        out.add(Integer.parseInt(key.toString().trim()));
                    } catch (Throwable ignored) {
                        AppLogger.logOnce(TAG, "probe", ignored);
                    }
                }
            }
        }
    }

    /**
     * [问题B修复·版本免疫] 自适应 ID 收集：新版 QQ 混淆后 resImpl/Companion 的方法名变为单字母，
     * 旧版精确方法名（getOrderList/getAniStickerOrderList/QQSysFaceUtil.h()）整体失效。
     * 本方法按【返回类型】识别：遍历对象全部无参方法，凡返回 List/Collection/Map/数组 的 getter，
     * 逐个调用并收集其中可解析的 Integer 元素。混淆单字母方法名也能命中。
     * 排除名称含写操作词（set/put/remove/clear/add/init/update/save/delete）的方法，规避 invoke 副作用。
     */
    private static void collectIdsAuto(Set<Integer> out, Object target, String sourceLabel) {
        if (out == null || target == null) return;
        int before = out.size();
        try {
            Class<?> clazz = target.getClass();
            java.util.LinkedHashSet<String> hitMethods = new java.util.LinkedHashSet<>();
            Method[] methods = clazz.getDeclaredMethods();
            for (Method m : methods) {
                try {
                    Class<?> rt = m.getReturnType();
                    boolean isCollection = java.util.Collection.class.isAssignableFrom(rt)
                            || Map.class.isAssignableFrom(rt)
                            || rt.isArray();
                    if (!isCollection) continue;
                    if (m.getParameterTypes().length != 0) continue;
                    String name = m.getName().toLowerCase();
                    if (name.contains("set") || name.contains("put") || name.contains("remove")
                            || name.contains("clear") || name.contains("add") || name.contains("init")
                            || name.contains("update") || name.contains("save") || name.contains("delete")
                            || name.contains("load") || name.contains("download")) continue;
                    m.setAccessible(true);
                    Object res = m.invoke(target);
                    collectIdsFromObject(out, res);
                    if (out.size() > before) {
                        hitMethods.add(m.getName() + "->" + rt.getSimpleName());
                        before = out.size();
                    }
                } catch (Throwable ignored) {
                    AppLogger.logOnce(TAG, "probe", ignored);
                }
            }
            if (!hitMethods.isEmpty()) {
                AppLogger.d(TAG, "【同步诊断】" + sourceLabel + " 自适应收集命中方法: " + hitMethods + ", 累计ID=" + out.size());
            }
        } catch (Throwable t) {
            AppLogger.d(TAG, sourceLabel + " collectIdsAuto 安全跳过: " + t.getMessage());
        }
    }

    // ===================== [问题B修复] 表情资源文件索引（版本免疫） =====================
    // 递归扫描 QQ 表情落盘目录 (files/emoji/)，建立 serverId/localId → 资源文件列表 映射。
    // 不依赖任何混淆类名/方法名/硬编码路径。
    private static volatile Map<Integer, List<File>> sEmojiFileIndex = null;
    private static volatile long sEmojiFileIndexTimestamp = 0L;
    private static volatile boolean sEmojiFileIndexBuilding = false;
    private static final long EMOJI_INDEX_TTL_MS = 10 * 60 * 1000L;

    private static Map<Integer, List<File>> getEmojiFileIndex(Context context) {
        if (context == null) return null;
        long now = System.currentTimeMillis();
        Map<Integer, List<File>> cached = sEmojiFileIndex;
        if (cached != null && now - sEmojiFileIndexTimestamp < EMOJI_INDEX_TTL_MS) {
            return cached;
        }
        synchronized (QQDynamicEmojiDumper.class) {
            if (sEmojiFileIndex != null && System.currentTimeMillis() - sEmojiFileIndexTimestamp < EMOJI_INDEX_TTL_MS) {
                return sEmojiFileIndex;
            }
            if (sEmojiFileIndexBuilding) return sEmojiFileIndex;
            sEmojiFileIndexBuilding = true;
            try {
                File emojiRoot = new File(context.getFilesDir(), "emoji");
                Map<Integer, List<File>> idx = new HashMap<>();
                scanEmojiDirRecursive(emojiRoot, idx, 0);
                sEmojiFileIndex = idx;
                sEmojiFileIndexTimestamp = System.currentTimeMillis();
                AppLogger.d(TAG, "【同步诊断】表情资源文件索引构建完成: " + idx.size() + " 个ID, root=" + emojiRoot.getAbsolutePath());
                // [诊断] 打印索引样本，确认新版 QQ 表情落盘结构与 ID 提取规则有效性
                int printed = 0;
                StringBuilder sb = new StringBuilder("【文件索引样本】");
                for (Map.Entry<Integer, List<File>> e : idx.entrySet()) {
                    for (File f : e.getValue()) {
                        sb.append("\n  id=").append(e.getKey()).append(" -> ").append(f.getAbsolutePath());
                        printed++;
                        if (printed >= 15) break;
                    }
                    if (printed >= 15) break;
                }
                AppLogger.d(TAG, sb.toString());
                return idx;
            } catch (Throwable t) {
                AppLogger.d(TAG, "getEmojiFileIndex 构建异常安全跳过: " + t.getMessage());
                return sEmojiFileIndex;
            } finally {
                sEmojiFileIndexBuilding = false;
            }
        }
    }

    private static void scanEmojiDirRecursive(File dir, Map<Integer, List<File>> idx, int depth) {
        if (dir == null || !dir.isDirectory() || depth > 6) return;
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File f : children) {
            if (f == null) continue;
            if (f.isDirectory()) {
                scanEmojiDirRecursive(f, idx, depth + 1);
                continue;
            }
            String name = f.getName().toLowerCase();
            if (name.endsWith(".png") || name.endsWith(".webp") || name.endsWith(".apng") || name.endsWith(".gif")) {
                Integer id = extractEmojiIdFromPath(f);
                if (id != null) {
                    List<File> list = idx.get(id);
                    if (list == null) {
                        list = new ArrayList<>();
                        idx.put(id, list);
                    }
                    list.add(f);
                }
            }
        }
    }

    /**
     * 从资源文件路径提取表情 ID：文件名纯数字优先，其次父目录名纯数字。
     * 兼容 "face_123.png / 123.png / 123.webp" 与老版 "EmojiSystermResource/<serverId>/xxx.png" 结构。
     *
     * QQ 9.2.80 实测命名为 "&lt;serverId&gt;_&lt;frame&gt;.png"(如 369_0.png / 5_0.png),
     * ID 是下划线【前】的 serverId。旧实现误取后缀帧号, 导致 356 个资源全被归到 id=0,
     * 图标索引等于全废 —— 这里改为前缀优先, 后缀仅作兼容兜底。
     */
    private static Integer extractEmojiIdFromPath(File f) {
        if (f == null) return null;
        String name = f.getName();
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        int underscore = base.lastIndexOf('_');
        if (underscore > 0) {
            Integer prefix = parsePureInt(base.substring(0, underscore));
            if (prefix != null) return prefix;
            Integer suffix = parsePureInt(base.substring(underscore + 1));
            if (suffix != null) return suffix;
        }
        Integer direct = parsePureInt(base);
        if (direct != null) return direct;
        File parent = f.getParentFile();
        if (parent != null) {
            return parsePureInt(parent.getName());
        }
        return null;
    }

    private static Integer parsePureInt(String s) {
        if (s == null || s.isEmpty() || s.length() > 9) return null;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') return null;
        }
        try {
            return Integer.parseInt(s);
        } catch (Throwable t) {
            return null;
        }
    }

    /** [问题B修复] 文件索引兜底查找：优先 serverId，其次 localId */
    private static List<File> findEmojiFilesById(Context context, int serverId, int localId) {
        Map<Integer, List<File>> idx = getEmojiFileIndex(context);
        if (idx == null || idx.isEmpty()) return null;
        List<File> hit = idx.get(serverId);
        if (hit == null || hit.isEmpty()) {
            hit = idx.get(localId);
        }
        return hit;
    }

    /**
     * 在 QQ 进程内直读官方表情资源位图 (供 FaceMetaStore / 表情面板显示图标)。
     *
     * 与 Dumper 的"共享目录同步"不同: 这里不需要把 356 个资源复制出去,
     * QQ 进程对自身 files/emoji/ 有完整读权限, 直接按 ID 从已建好的文件索引取原图,
     * 因此面板/输入框可为全量官方表情显示真实图标, 不再降级成文字名称。
     * 动图 (APNG/WEBP) 取静态首帧, 显示用途足够。
     */
    public static Bitmap loadOfficialFaceBitmap(int faceId) {
        try {
            // 只读已构建缓存: 该方法会被主线程(点击表情插入输入框)调用,
            // 绝不能在此触发全目录递归扫描, 否则会造成可感知卡顿。
            // 索引由 Dumper 在 QQ 启动时构建, TTL 10 分钟。
            Map<Integer, List<File>> idx = sEmojiFileIndex;
            if (idx == null || idx.isEmpty()) return null;
            List<File> files = idx.get(faceId);
            if (files == null || files.isEmpty()) return null;
            for (File f : files) {
                if (f == null || !f.exists() || f.length() <= 0) continue;
                String n = f.getName().toLowerCase();
                if (!n.endsWith(".png") && !n.endsWith(".webp")
                        && !n.endsWith(".apng") && !n.endsWith(".gif")) continue;
                Bitmap bm = BitmapFactory.decodeFile(f.getAbsolutePath());
                if (bm != null) return bm;
            }
        } catch (Throwable t) {
            AppLogger.d(TAG, "loadOfficialFaceBitmap 安全跳过: " + t.getMessage());
        }
        return null;
    }

    private static void collectLocalIds(Set<Integer> out, Object resImpl, String methodName) {
        if (resImpl == null || methodName == null) return;
        try {
            Method m = XposedHelpers.findMethodExactIfExists(resImpl.getClass(), methodName);
            if (m == null) return;
            Object listObj = m.invoke(resImpl);
            collectIdsFromObject(out, listObj);
        } catch (Throwable t) {
            AppLogger.d(TAG, "collectLocalIds " + methodName + " 安全跳过: " + t.getMessage());
        }
    }

    /**
     * 判断当前表情在本地是否有有效资源（文件或 Drawable）
     */
    private static boolean hasSysFaceResource(ClassLoader cl, Context context, Object resImpl, Object mgr, int localId, int serverId) {
        if (serverId < 0) {
            serverId = convertLocalToServer(cl, localId);
        }

        if (context != null && serverId >= 0) {
            String[] basePaths = {
                    "emoji/BaseEmojiSyastems/EmojiSystermResource/" + serverId,
                    "emoji/BaseEmojiSystems/EmojiSystemResource/" + serverId,
                    "emoji/EmojiSystermResource/" + serverId,
                    "emoji/" + serverId
            };
            for (String bp : basePaths) {
                File baseDir = new File(context.getFilesDir(), bp);
                if (baseDir.exists() && baseDir.isDirectory()) {
                    File[] files = baseDir.listFiles();
                    if (files != null && files.length > 0) return true;
                }
            }
        }

        try {
            String aniResPath = null;
            if (resImpl != null) {
                Method mAni = XposedHelpers.findMethodExactIfExists(resImpl.getClass(), "getAniStickerResPath", int.class);
                if (mAni != null) {
                    Object pathObj = mAni.invoke(resImpl, localId);
                    if (pathObj instanceof String) aniResPath = (String) pathObj;
                }
            }
            if (aniResPath == null && mgr != null) {
                Method mMgrAni = XposedHelpers.findMethodExactIfExists(mgr.getClass(), "getAniStickerResPath", int.class);
                if (mMgrAni != null) {
                    Object pathObj = mMgrAni.invoke(mgr, localId);
                    if (pathObj instanceof String) aniResPath = (String) pathObj;
                }
            }
            if (aniResPath != null && new File(aniResPath).exists()) {
                return true;
            }
        } catch (Throwable ignored) {
            AppLogger.logOnce(TAG, "probe", ignored);
        }

        if (resImpl != null) {
            try {
                Object d = XposedHelpers.callMethod(resImpl, "getDrawable", localId);
                if (d instanceof Drawable) return true;
            } catch (Throwable ignored) {
                AppLogger.logOnce(TAG, "probe", ignored);
            }
        }

        if (loadSysFaceDrawableByLocalId(cl, context, localId) != null) {
            return true;
        }

        if (loadSysFaceDrawableFromUtil(cl, localId) != null) {
            return true;
        }

        // [问题B修复] 反射路径全失败时（新版混淆类），用表情资源文件索引兜底判定资源存在性
        List<File> filesById = findEmojiFilesById(context, serverId, localId);
        return filesById != null && !filesById.isEmpty();
    }

    /**
     * [P1-01, P1-02] 原生动图流式提取方法：
     * 优先读取本地磁盘中的原生文件数据（APNG / WEBP / PNG 二进制原始流），直接从 aniResPath、
     * mFile.invoke(drawable) 返回的文件或路径，或 QQ NT 本地资源目录中以二进制读取 byte[]，严禁调用 Bitmap.compress 篡改动图多帧；
     * 只有在无法读取到原生文件时才将 Drawable 转为 Bitmap 压缩作为极端保底。
     */
    public static byte[] extractSysFaceBytes(ClassLoader cl, Context context, Object resImpl, Object mgr, int localId, int serverId) {
        if (serverId < 0) {
            serverId = convertLocalToServer(cl, localId);
        }

        // [问题B修复] 文件索引兜底通道（版本免疫，优先尝试）：反射通道全部依赖混淆类方法名，
        // 新版 QQ 上可能整体失效；文件索引直读 QQ 表情落盘原文件，保真 APNG/WEBP 动图原始流。
        List<File> filesById = findEmojiFilesById(context, serverId, localId);
        if (filesById != null && !filesById.isEmpty()) {
            for (File f : filesById) {
                byte[] bytes = readFileBytes(f);
                if (bytes != null && bytes.length > 0) {
                    AppLogger.d(TAG, "【同步诊断】文件索引命中表情资源: id=" + serverId + "/" + localId + " -> " + f.getAbsolutePath());
                    return bytes;
                }
            }
        }

        // 优先通道 0：QQ NT 本地表情资源目录扫描（保持 APNG / WEBP 原生动图原始二进制流）
        if (context != null && serverId >= 0) {
            String[] basePaths = {
                    "emoji/BaseEmojiSyastems/EmojiSystermResource/" + serverId,
                    "emoji/BaseEmojiSystems/EmojiSystemResource/" + serverId,
                    "emoji/EmojiSystermResource/" + serverId,
                    "emoji/" + serverId
            };
            String[] relCandidates = {
                    "apng/" + serverId + ".png",
                    "apng/aio.png",
                    "apng/" + serverId + ".webp",
                    "apng/aio.webp",
                    "static/" + serverId + ".png",
                    "static/aio.png",
                    serverId + ".png",
                    "aio.png",
                    "static.png",
                    "preview.png",
                    "static/" + serverId + ".webp"
            };
            for (String bp : basePaths) {
                File baseDir = new File(context.getFilesDir(), bp);
                if (!baseDir.exists()) continue;
                for (String rel : relCandidates) {
                    File f = new File(baseDir, rel);
                    byte[] bytes = readFileBytes(f);
                    if (bytes != null && bytes.length > 0) {
                        return bytes;
                    }
                }
            }
        }

        // 优先通道 1：AniSticker 磁盘资源路径原生文件
        try {
            String aniResPath = null;
            if (resImpl != null) {
                Method mAni = XposedHelpers.findMethodExactIfExists(resImpl.getClass(), "getAniStickerResPath", int.class);
                if (mAni != null) {
                    Object pathObj = mAni.invoke(resImpl, localId);
                    if (pathObj instanceof String) aniResPath = (String) pathObj;
                }
            }
            if (aniResPath == null && mgr != null) {
                Method mMgrAni = XposedHelpers.findMethodExactIfExists(mgr.getClass(), "getAniStickerResPath", int.class);
                if (mMgrAni != null) {
                    Object pathObj = mMgrAni.invoke(mgr, localId);
                    if (pathObj instanceof String) aniResPath = (String) pathObj;
                }
            }
            if (aniResPath != null) {
                File f = new File(aniResPath);
                if (f.exists()) {
                    if (f.isFile()) {
                        byte[] bytes = readFileBytes(f);
                        if (bytes != null && bytes.length > 0) return bytes;
                    } else if (f.isDirectory()) {
                        String[] candidateNames = {"apng.png", "aio.png", "aniSticker.png", "preview.png", "static.png", "static.webp"};
                        for (String cName : candidateNames) {
                            File candFile = new File(f, cName);
                            byte[] bytes = readFileBytes(candFile);
                            if (bytes != null && bytes.length > 0) return bytes;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
            AppLogger.logOnce(TAG, "probe", ignored);
        }

        // 优先通道 2：从 Drawable 获取原生文件对象/路径
        Drawable d = null;
        if (resImpl != null) {
            try {
                Object obj = XposedHelpers.callMethod(resImpl, "getDrawable", localId);
                if (obj instanceof Drawable) d = (Drawable) obj;
            } catch (Throwable ignored) {
                AppLogger.logOnce(TAG, "probe", ignored);
            }
        }
        if (d == null) {
            d = loadSysFaceDrawableByLocalId(cl, context, localId);
        }
        if (d == null) {
            d = loadSysFaceDrawableFromUtil(cl, localId);
        }

        if (d != null) {
            byte[] bytesFromDrawableFile = extractBytesFromDrawableFile(d);
            if (bytesFromDrawableFile != null && bytesFromDrawableFile.length > 0) {
                return bytesFromDrawableFile;
            }
            // 极端保底：无法获取原生文件时，才转为 Bitmap 压缩
            return drawableToBytes(d);
        }

        return null;
    }

    private static boolean isValidImageHeader(byte[] data) {
        if (data == null || data.length < 12) return false;
        // PNG / APNG: 89 50 4E 47
        if ((data[0] & 0xFF) == 0x89 && data[1] == 'P' && data[2] == 'N' && data[3] == 'G') {
            return true;
        }
        // GIF: 47 49 46 38
        if (data[0] == 'G' && data[1] == 'I' && data[2] == 'F' && data[3] == '8') {
            return true;
        }
        // WEBP: RIFF....WEBP
        if (data[0] == 'R' && data[1] == 'I' && data[2] == 'F' && data[3] == 'F'
                && data[8] == 'W' && data[9] == 'E' && data[10] == 'B' && data[11] == 'P') {
            return true;
        }
        // JPEG: FF D8 FF
        if ((data[0] & 0xFF) == 0xFF && (data[1] & 0xFF) == 0xD8 && (data[2] & 0xFF) == 0xFF) {
            return true;
        }
        return false;
    }

    private static byte[] readFileBytes(File file) {
        if (file == null || !file.exists() || !file.isFile() || file.length() < 512L) {
            return null;
        }
        if (file.length() > 5 * 1024 * 1024) { // 单张图片安全阈值 5MB
            return null;
        }
        try (FileInputStream fis = new FileInputStream(file)) {
            byte[] data = new byte[(int) file.length()];
            int totalRead = 0;
            while (totalRead < data.length) {
                int read = fis.read(data, totalRead, data.length - totalRead);
                if (read == -1) break;
                totalRead += read;
            }
            if (totalRead > 0 && isValidImageHeader(data)) {
                return data;
            }
            return null;
        } catch (Throwable t) {
            AppLogger.d(TAG, "readFileBytes 安全跳过: " + t.getMessage());
            return null;
        }
    }

    private static byte[] extractBytesFromDrawableFile(Drawable drawable) {
        if (drawable == null) return null;
        try {
            String[] methodCandidates = {"getFileInLocal", "getFile", "getFilePath", "getLocalPath"};
            for (String mName : methodCandidates) {
                Method m = XposedHelpers.findMethodExactIfExists(drawable.getClass(), mName);
                if (m != null) {
                    Object fObj = m.invoke(drawable);
                    if (fObj instanceof File) {
                        byte[] b = readFileBytes((File) fObj);
                        if (b != null) return b;
                    } else if (fObj instanceof String) {
                        byte[] b = readFileBytes(new File((String) fObj));
                        if (b != null) return b;
                    }
                }
            }
            // 尝试从字段反射查找 File 或 String 路径
            Class<?> cls = drawable.getClass();
            while (cls != null && cls != Object.class) {
                for (Field f : cls.getDeclaredFields()) {
                    if (File.class.isAssignableFrom(f.getType())) {
                        f.setAccessible(true);
                        Object val = f.get(drawable);
                        if (val instanceof File) {
                            byte[] b = readFileBytes((File) val);
                            if (b != null) return b;
                        }
                    }
                }
                cls = cls.getSuperclass();
            }
        } catch (Throwable ignored) {
            AppLogger.logOnce(TAG, "probe", ignored);
        }
        return null;
    }

    private static Drawable loadSysFaceDrawableFromUtil(ClassLoader cl, int localId) {
        if (cl == null) return null;
        try {
            Object companion = getSysFaceUtilCompanion(cl);
            if (companion != null) {
                Method m = XposedHelpers.findMethodExactIfExists(companion.getClass(), "getFaceDrawableFromLocal", int.class);
                if (m == null) {
                    m = XposedHelpers.findMethodExactIfExists(companion.getClass(), "getFaceDrawable", int.class);
                }
                if (m != null) {
                    Object d2 = m.invoke(companion, localId);
                    if (d2 instanceof Drawable) {
                        return (Drawable) d2;
                    }
                }
            }
            Class<?> utilCls = XposedHelpers.findClassIfExists("com.tencent.mobileqq.emoticon.QQSysFaceUtil", cl);
            if (utilCls != null) {
                Method m = XposedHelpers.findMethodExactIfExists(utilCls, "getFaceDrawableFromLocal", int.class);
                if (m != null) {
                    Object d2 = m.invoke(null, localId);
                    if (d2 instanceof Drawable) {
                        return (Drawable) d2;
                    }
                }
            }
        } catch (Throwable ignored) {
            AppLogger.logOnce(TAG, "probe", ignored);
        }
        return null;
    }

    private static byte[] drawableToBytes(Drawable drawable) {
        Bitmap bm = drawableToBitmap(drawable);
        if (bm == null) return null;
        try (ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            bm.compress(Bitmap.CompressFormat.PNG, 100, baos);
            return baos.toByteArray();
        } catch (Throwable t) {
            return null;
        }
    }

    private static void attachRealtimeSniffers(ClassLoader cl) {
        // 嗅探 A：Hook AniStickerLottieView
        try {
            Class<?> lottieViewClass = XposedHelpers.findClassIfExists(
                    "com.tencent.qqnt.aio.anisticker.view.AniStickerLottieView", cl);
            if (lottieViewClass != null) {
                for (Method m : lottieViewClass.getDeclaredMethods()) {
                    Class<?>[] pts = m.getParameterTypes();
                    if (pts.length >= 1) {
                        try {
                            XposedBridge.hookMethod(m, new XC_MethodHook() {
                                @Override
                                protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                                    handleAniStickerMethodInvoked(param);
                                }
                            });
                        } catch (Throwable t) {
                            AppLogger.d(TAG, "hook AniSticker 方法安全跳过: " + t.getMessage());
                        }
                    }
                }
                AppLogger.i(TAG, "已挂载 AniStickerLottieView 实时嗅探探针");
            }
        } catch (Throwable t) {
            AppLogger.d(TAG, "挂载 AniStickerLottieView 跳过: " + t.getMessage());
        }

        // 嗅探 B：Hook AIO 消息项绑定
        try {
            Class<?> baseHolderClass = XposedHelpers.findClassIfExists(
                    "com.tencent.mobileqq.aio.msglist.holder.component.BaseContentComponent", cl);
            if (baseHolderClass != null) {
                for (Method m : baseHolderClass.getDeclaredMethods()) {
                    if (m.getName().toLowerCase().contains("bind") && m.getParameterTypes().length > 0) {
                        try {
                            XposedBridge.hookMethod(m, new XC_MethodHook() {
                                @Override
                                protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                                    handleComponentBindInvoked(param);
                                }
                            });
                        } catch (Throwable t) {
                            AppLogger.d(TAG, "hook BaseContentComponent bind 安全跳过: " + t.getMessage());
                        }
                    }
                }
            }
        } catch (Throwable t) {
            AppLogger.d(TAG, "挂载 BaseContentComponent 探针跳过: " + t.getMessage());
        }
    }

    private static void handleAniStickerMethodInvoked(XC_MethodHook.MethodHookParam param) {
        if (param == null || param.args == null) return;
        for (Object arg : param.args) {
            if (arg == null) continue;
            try {
                String stickerId = findStringOrNumberField(arg, "stickerId", "faceId", "id", "aniStickerId");
                String name = findStringOrNumberField(arg, "name", "text", "description", "qdes");
                if (stickerId != null && !stickerId.isEmpty()) {
                    Context ctx = null;
                    if (param.thisObject instanceof View) {
                        ctx = ((View) param.thisObject).getContext();
                    }
                    onEmojiDiscovered(stickerId, 1L, name, null, null, ctx);
                }
            } catch (Throwable t) {
                AppLogger.d(TAG, "handleAniStickerMethodInvoked 安全跳过: " + t.getMessage());
            }
        }
    }

    private static void handleComponentBindInvoked(XC_MethodHook.MethodHookParam param) {
        if (param == null || param.args == null) return;
        for (Object arg : param.args) {
            if (arg == null) continue;
            try {
                Object msgRecord = null;
                if (arg.getClass().getName().contains("AIOMsgItem")) {
                    msgRecord = XposedHelpers.callMethod(arg, "getMsgRecord");
                } else if (arg.getClass().getName().contains("MsgRecord")) {
                    msgRecord = arg;
                }

                if (msgRecord != null) {
                    sniffMsgRecordElements(msgRecord);
                }
            } catch (Throwable t) {
                AppLogger.d(TAG, "handleComponentBindInvoked 安全跳过: " + t.getMessage());
            }
        }
    }

    public static void sniffMsgRecordElements(Object msgRecord) {
        if (msgRecord == null) return;
        try {
            // 1. 嗅探贴表情
            List<?> emojiLikes = null;
            try {
                emojiLikes = (List<?>) XposedHelpers.getObjectField(msgRecord, "emojiLikesList");
            } catch (Throwable t) {
                try {
                    emojiLikes = (List<?>) XposedHelpers.callMethod(msgRecord, "getEmojiLikesList");
                } catch (Throwable t2) {
                    AppLogger.d(TAG, "getEmojiLikesList 安全跳过: " + t2.getMessage());
                }
            }
            if (emojiLikes != null && !emojiLikes.isEmpty()) {
                for (Object likeItem : emojiLikes) {
                    if (likeItem == null) continue;
                    try {
                        String emojiId = (String) XposedHelpers.getObjectField(likeItem, "emojiId");
                        long emojiType = XposedHelpers.getLongField(likeItem, "emojiType");
                        if (emojiId != null && !emojiId.trim().isEmpty()) {
                            onEmojiDiscovered(emojiId.trim(), emojiType, null, null, null, null);
                        }
                    } catch (Throwable t) {
                        AppLogger.d(TAG, "读取emojiLikes元素安全跳过: " + t.getMessage());
                    }
                }
            }

            // 2. 嗅探文本气泡内 faceElement
            List<?> elements = null;
            try {
                elements = (List<?>) XposedHelpers.getObjectField(msgRecord, "elements");
            } catch (Throwable t) {
                AppLogger.d(TAG, "读取elements安全跳过: " + t.getMessage());
            }
            if (elements != null && !elements.isEmpty()) {
                for (Object elem : elements) {
                    if (elem == null) continue;
                    try {
                        Object faceElem = XposedHelpers.getObjectField(elem, "faceElement");
                        if (faceElem != null) {
                            int faceIndex = XposedHelpers.getIntField(faceElem, "faceIndex");
                            int faceType = XposedHelpers.getIntField(faceElem, "faceType");
                            String faceText = (String) XposedHelpers.getObjectField(faceElem, "faceText");
                            if (faceText != null) faceText = faceText.replace("/", "");

                            long type = (faceType == 2 || faceIndex >= 1000) ? 2L : 1L;
                            onEmojiDiscovered(String.valueOf(faceIndex), type, faceText, null, null, null);
                        }
                    } catch (Throwable t) {
                        AppLogger.d(TAG, "读取faceElement安全跳过: " + t.getMessage());
                    }
                }
            }
        } catch (Throwable t) {
            AppLogger.d(TAG, "sniffMsgRecordElements 安全跳过: " + t.getMessage());
        }
    }

    // [名称修复·活水] 聊天实时嗅探到的表情名称（faceText），QQ 进程内存活期间累积，
    // doSyncFromFileScan 构建元数据时优先采用（覆盖经典小黄脸等官方清单外的表情名称）
    private static final Map<String, String> sSniffedNameMap = new java.util.concurrent.ConcurrentHashMap<>();

    public static void onEmojiDiscovered(String emojiId, long emojiType, String name, String sourcePath, Drawable optionalDrawable, Context context) {
        if (emojiId == null || emojiId.trim().isEmpty()) return;
        final String cleanId = emojiId.trim();
        // [名称修复] 嗅探到真实名称先记入活水表（在 dedup 之前，保证同名表情后续刷新也能拿到名称）
        if (name != null && !name.trim().isEmpty()) {
            String cleaned = name.trim();
            if (cleaned.startsWith("/")) cleaned = cleanDescription(cleaned);
            if (!cleaned.isEmpty()) {
                sSniffedNameMap.put(cleanId, cleaned);
            }
        }
        final String key = emojiType + "_" + cleanId;

        if (discoveredKeys.contains(key)) {
            return;
        }

        // 内置 416 款官方小黄脸完全不需要额外同步
        if (emojiType == 1L) {
            try {
                int idNum = Integer.parseInt(cleanId);
                if (builtInFaceIdSet.contains(idNum)) {
                    discoveredKeys.add(key);
                    return;
                }
            } catch (NumberFormatException e) {
                AppLogger.d(TAG, "parseInt builtInFaceId 安全跳过: " + e.getMessage());
            }
        }

        discoveredKeys.add(key);
        AppLogger.i(TAG, "【嗅探到新表情】ID: " + cleanId + ", Type: " + emojiType + ", 调度异步全量增量同步...");
        syncOfficialEmojisFromHost(hostClassLoader);
    }

    /**
     * [问题B修复·文件驱动同步] 反射 ID 收集在新版混淆内核（kernel.n，方法名单字母化）上整体失效时的兜底同步路径：
     * 直接扫描 QQ 表情落盘目录 (files/emoji/) 建立文件索引，以落盘文件为准同步元数据与图片二进制。
     * 版本免疫：不依赖任何混淆类名/方法名/硬编码资源路径。
     */
    private static void doSyncFromFileScan(Context context, ContentResolver cr) {
        try {
            if (context == null || cr == null) return;
            Map<Integer, List<File>> idx = getEmojiFileIndex(context);
            if (idx == null || idx.isEmpty()) {
                AppLogger.d(TAG, "【文件驱动同步】表情资源目录为空或索引构建失败，跳过");
                return;
            }
            JSONArray syncJsonArray = new JSONArray();
            List<Integer> sortedIds = new ArrayList<>(idx.keySet());
            Collections.sort(sortedIds);
            for (Integer id : sortedIds) {
                if (id == null || id <= 0) continue;
                if (builtInFaceIdSet.contains(id)) continue;
                String cleanId = String.valueOf(id);
                // [名称修复] 四级名称来源：聊天嗅探 faceText > 经典小黄脸通用对照表 > 官方面板清单 > 占位名。
                // 经典对照表覆盖 QQNT 已下架但仍在流通的经典表情（17/40/44 等底库外 ID）。
                String faceName = sSniffedNameMap.get(cleanId);
                if (faceName == null || faceName.isEmpty()) {
                    try {
                        int idNum = Integer.parseInt(cleanId);
                        String classic = com.emoji.reactor.model.DefaultPresets.CLASSIC_FACE_NAME_MAP.get(idNum);
                        if (classic != null && !classic.isEmpty()) faceName = classic;
                    } catch (Throwable ignored) {
                        AppLogger.logOnce(TAG, "probe", ignored);
                    }
                }
                if (faceName == null || faceName.isEmpty()) {
                    try {
                        Map<String, String> nameMap = getSysEmojiNameMap(context);
                        if (nameMap != null) {
                            String real = nameMap.get(cleanId);
                            if (real != null && !real.isEmpty()) faceName = real;
                        }
                    } catch (Throwable ignored) {
                        AppLogger.logOnce(TAG, "probe", ignored);
                    }
                }
                if (faceName == null || faceName.isEmpty()) {
                    faceName = "表情_" + cleanId;
                }
                JSONObject itemObj = new JSONObject();
                itemObj.put("emojiId", cleanId);
                itemObj.put("emojiType", 1L);
                itemObj.put("name", faceName);
                itemObj.put("timestamp", System.currentTimeMillis());
                syncJsonArray.put(itemObj);
            }
            AppLogger.d(TAG, "【文件驱动同步】候选表情数=" + syncJsonArray.length() + " / 索引ID数=" + idx.size());
            if (syncJsonArray.length() == 0) {
                AppLogger.i(TAG, "【文件驱动同步】目录内表情均已被官方底库(" + com.emoji.reactor.model.DefaultPresets.ALL_OFFICIAL_FACE_IDS.length + "款)覆盖");
                return;
            }
            Bundle resBundle = null;
            try {
                resBundle = cr.call(ConfigContentProvider.CONTENT_URI, ConfigContentProvider.METHOD_SAVE_DYNAMIC_FACES, syncJsonArray.toString(), null);
            } catch (Throwable t) {
                // [共享目录兜底] 模块 App 进程被系统回收后 AMS 清除其 Provider 发布记录 → Unknown authority。
                // 此时改写 QQ 自身 media 共享目录（QQ 必可写、模块 App 具 MANAGE_EXTERNAL_STORAGE 必可读），
                // 由模块 App 下次打开时扫描导入，彻底解耦两进程生死。
                AppLogger.d(TAG, "【文件驱动同步】Provider 通道失败（模块进程可能已死），转共享目录兜底: " + t.getMessage());
                writeFacesToSharedMedia(context, syncJsonArray, idx);
                return;
            }
            if (resBundle == null) {
                AppLogger.d(TAG, "【文件驱动同步】Provider 返回为空，转共享目录兜底");
                writeFacesToSharedMedia(context, syncJsonArray, idx);
                return;
            }
            ArrayList<String> missingIds = resBundle.getStringArrayList(ConfigContentProvider.KEY_MISSING_FACE_IDS);
            if (missingIds == null || missingIds.isEmpty()) {
                AppLogger.i(TAG, "【文件驱动同步】所有表情图片均已在模块沙箱中存在");
                return;
            }
            AppLogger.i(TAG, "【文件驱动同步】检测到缺失图片数量: " + missingIds.size() + "，开始原文件直读增量传输...");
            for (String missingId : missingIds) {
                if (missingId == null || missingId.trim().isEmpty()) continue;
                String cleanMissingId = missingId.trim();
                int sId = -1;
                try {
                    sId = Integer.parseInt(cleanMissingId);
                } catch (Throwable ignored) {
                    AppLogger.logOnce(TAG, "filescan-parse", ignored);
                }
                if (sId < 0) continue;
                List<File> files = idx.get(sId);
                if (files == null || files.isEmpty()) continue;
                // 优先动图文件：apng / aio / webp 命名的资源保真优先
                File best = null;
                for (File f : files) {
                    String n = f.getName().toLowerCase();
                    if (best == null || n.contains("apng") || n.contains("aio") || n.endsWith(".webp")) {
                        if (best == null || n.contains("apng") || n.contains("aio") || n.endsWith(".webp")) {
                            best = f;
                        }
                    }
                }
                byte[] bytes = readFileBytes(best);
                if (bytes != null && bytes.length > 0) {
                    Bundle b = new Bundle();
                    b.putByteArray(ConfigContentProvider.KEY_FACE_BYTES, bytes);
                    try {
                        cr.call(ConfigContentProvider.CONTENT_URI, ConfigContentProvider.METHOD_SAVE_DYNAMIC_FACE_IMAGE, cleanMissingId, b);
                        AppLogger.d(TAG, "【文件驱动同步】传输表情图片: " + cleanMissingId + " <- " + best.getAbsolutePath() + " (" + bytes.length + "B)");
                    } catch (Throwable t) {
                        AppLogger.d(TAG, "【文件驱动同步】传输失败: " + cleanMissingId + ", " + t.getMessage());
                    } finally {
                        bytes = null; // 传输完毕立即释放，杜绝 Binder 事务过大
                    }
                }
            }
            AppLogger.i(TAG, "【文件驱动同步】增量传输完成");
        } catch (Throwable t) {
            AppLogger.d(TAG, "doSyncFromFileScan 安全跳过: " + t.getMessage());
        }
    }

    /**
     * [共享目录兜底] QQ 将表情图片与元数据写入自身 media 共享目录：
     * /sdcard/Android/media/com.tencent.mobileqq/emoji_reactor/qq_faces/face_<id>.png + faces_meta.json
     * QQ 对自身 media 目录必可写；模块 App 具 MANAGE_EXTERNAL_STORAGE 必可读。
     * 模块 App 在打开编辑方案页时扫描导入（EditGroupActivity.importFacesFromQqMedia）。
     */
    private static void writeFacesToSharedMedia(Context context, JSONArray syncJsonArray, Map<Integer, List<File>> idx) {
        try {
            File outDir = com.emoji.reactor.util.StoragePaths.getQqMediaFacesDir();
            if (!outDir.exists()) outDir.mkdirs();
            com.emoji.reactor.util.StoragePaths.ensureNoMedia(outDir);
            int written = 0;
            for (int i = 0; i < syncJsonArray.length(); i++) {
                JSONObject obj = syncJsonArray.getJSONObject(i);
                String cleanId = obj.optString("emojiId", "");
                int sId;
                try {
                    sId = Integer.parseInt(cleanId);
                } catch (Throwable t) {
                    continue;
                }
                List<File> files = idx.get(sId);
                if (files == null || files.isEmpty()) continue;
                File best = pickBestFaceFile(files);
                if (best == null) continue;
                byte[] bytes = readFileBytes(best);
                if (bytes == null || bytes.length == 0) continue;
                File dst = new File(outDir, "face_" + cleanId + ".dat");
                try (java.io.FileOutputStream fos = new java.io.FileOutputStream(dst, false)) {
                    fos.write(bytes);
                    fos.flush();
                    fos.getFD().sync();
                }
                written++;
                bytes = null; // 立即释放，杜绝 Binder/内存压力
            }
            File metaFile = new File(outDir, "faces_meta.json");
            try (java.io.FileOutputStream fos = new java.io.FileOutputStream(metaFile, false)) {
                fos.write(syncJsonArray.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                fos.flush();
                fos.getFD().sync();
            }
            AppLogger.i(TAG, "【文件驱动同步·共享目录】已写入 " + written + " 张表情图 + 元数据 -> " + outDir.getAbsolutePath() + " (等待模块 App 导入)");
        } catch (Throwable t) {
            AppLogger.d(TAG, "writeFacesToSharedMedia 安全跳过: " + t.getMessage());
        }
    }

    /** 动图优先选文件：apng / aio / webp 命名的资源保真优先 */
    private static File pickBestFaceFile(List<File> files) {
        File best = null;
        for (File f : files) {
            if (f == null || !f.exists() || f.length() <= 0) continue;
            if (best == null) {
                best = f;
                continue;
            }
            String n = f.getName().toLowerCase();
            String bn = best.getName().toLowerCase();
            boolean nAnim = n.contains("apng") || n.contains("aio") || n.endsWith(".webp");
            boolean bAnim = bn.contains("apng") || bn.contains("aio") || bn.endsWith(".webp");
            if (nAnim && !bAnim) {
                best = f;
            }
        }
        return best;
    }

    /**
     * [名称源侦察] 摸清新版 QQ 表情名称的真实存储位置：
     * 1. files/emoji 目录树（含全部文件类型——可能存在 manifest/json/描述文件）
     * 2. databases 目录清单（QQNT 表情数据可能入 SQLite）
     * 3. shared_prefs 文件清单（传统名称映射可能入 SP）
     */
    private static void dumpNameSources(Context context) {
        try {
            File filesDir = context.getFilesDir();
            File emojiRoot = new File(filesDir, "emoji");
            StringBuilder sb = new StringBuilder("【名称源侦察】emoji 目录树:\n");
            File[] lv1 = emojiRoot.listFiles();
            if (lv1 != null) {
                for (File d1 : lv1) {
                    if (d1.isDirectory()) {
                        sb.append("  [DIR]").append(d1.getName()).append("/\n");
                        File[] lv2 = d1.listFiles();
                        if (lv2 != null) {
                            int m = 0;
                            for (File d2 : lv2) {
                                if (m++ >= 10) {
                                    sb.append("    ...(共 ").append(lv2.length).append(" 项)\n");
                                    break;
                                }
                                sb.append("    ").append(d2.getName())
                                        .append(d2.isDirectory() ? "/" : " (" + d2.length() + "B)").append("\n");
                            }
                        }
                    } else {
                        sb.append("  [FILE]").append(d1.getName()).append(" (").append(d1.length()).append("B)\n");
                    }
                }
            }
            AppLogger.d(TAG, sb.toString());

            File dbDir = new File(filesDir.getParentFile(), "databases");
            File[] dbs = dbDir.listFiles();
            StringBuilder sb2 = new StringBuilder("【名称源侦察】databases(").append(dbs != null ? dbs.length : 0).append("): ");
            if (dbs != null) {
                for (File f : dbs) sb2.append(f.getName()).append(" ");
            }
            AppLogger.d(TAG, sb2.toString());

            File spDir = new File(filesDir.getParentFile(), "shared_prefs");
            File[] sps = spDir.listFiles();
            if (sps != null) {
                for (File f : sps) {
                    String n = f.getName().toLowerCase();
                    // 只打印疑似表情/表情名称相关的 SP，避免日志爆炸
                    if (n.contains("emot") || n.contains("face") || n.contains("emoji") || n.contains("sticker")) {
                        AppLogger.d(TAG, "【名称源侦察】疑似表情SP: " + f.getName() + " (" + f.length() + "B)");
                    }
                }
            }
            // [经典表情名称侦察] name_file/name_file_back 库 + nt_db 内核库目录 + QQ assets 经典表情配置
            dumpSqliteRecon(filesDir.getParentFile());
            try {
                // nt_db 位于 databases/nt_db/（QQNT 内核库目录），经典小黄脸名称可能存于内核表情表
                File ntDbDir = new File(new File(filesDir.getParentFile(), "databases"), "nt_db");
                File[] ntFiles = ntDbDir.listFiles();
                if (ntFiles != null) {
                    StringBuilder sbNt = new StringBuilder("【名称源侦察】databases/nt_db 目录 (" + ntFiles.length + " 项): ");
                    int c2 = 0;
                    for (File f : ntFiles) {
                        if (c2++ >= 25) {
                            sbNt.append("...");
                            break;
                        }
                        sbNt.append(f.getName()).append(f.isDirectory() ? "/" : "(" + f.length() + "B)").append(" ");
                    }
                    AppLogger.d(TAG, sbNt.toString());
                    // [内核表情库侦察] nt_qq_<hash>/emoji.db 是 NT 内核表情数据库，经典小黄脸名称大概率在此
                    File kernelDir = null;
                    for (File f : ntFiles) {
                        if (f.isDirectory() && f.getName().startsWith("nt_qq_")) {
                            kernelDir = f;
                            break;
                        }
                    }
                    if (kernelDir != null) {
                        File[] kernelFiles = kernelDir.listFiles();
                        if (kernelFiles != null) {
                            StringBuilder sbK = new StringBuilder("【名称源侦察】内核库目录 " + kernelDir.getName() + " (" + kernelFiles.length + " 项): ");
                            int kc = 0;
                            for (File kf : kernelFiles) {
                                if (kc++ >= 30) {
                                    sbK.append("...");
                                    break;
                                }
                                sbK.append(kf.getName()).append(" ");
                            }
                            AppLogger.d(TAG, sbK.toString());
                            for (File kf : kernelFiles) {
                                if (kf.isDirectory() || kf.length() <= 0) continue;
                                String kfn = kf.getName().toLowerCase();
                                if (!kfn.contains("emoji") && !kfn.contains("face") && !kfn.contains("emot")) continue;
                                android.database.sqlite.SQLiteDatabase db = null;
                                try {
                                    db = android.database.sqlite.SQLiteDatabase.openDatabase(kf.getAbsolutePath(), null, android.database.sqlite.SQLiteDatabase.OPEN_READONLY);
                                    android.database.Cursor tc = db.rawQuery("SELECT name FROM sqlite_master WHERE type='table'", null);
                                    java.util.List<String> tables = new ArrayList<>();
                                    while (tc != null && tc.moveToNext()) tables.add(tc.getString(0));
                                    if (tc != null) tc.close();
                                    AppLogger.d(TAG, "【DB侦察】内核库 " + kf.getName() + " 表(" + tables.size() + "): " + tables);
                                    int shown = 0;
                                    for (String table : tables) {
                                        if (shown++ >= 3) break;
                                        try {
                                            android.database.Cursor rc = db.rawQuery("SELECT * FROM \"" + table + "\" LIMIT 2", null);
                                            String[] cols = rc.getColumnNames();
                                            StringBuilder sbRow = new StringBuilder("【DB侦察】内核库." + table + " 列: ");
                                            for (String c : cols) sbRow.append(c).append(" ");
                                            sbRow.append("\n  样本: ");
                                            int rowCount = 0;
                                            while (rc.moveToNext() && rowCount < 2) {
                                                StringBuilder row = new StringBuilder("{");
                                                for (int i = 0; i < cols.length && i < 14; i++) {
                                                    int type = rc.getType(i);
                                                    String val;
                                                    if (type == android.database.Cursor.FIELD_TYPE_BLOB) {
                                                        byte[] b = rc.getBlob(i);
                                                        val = "BLOB[" + (b != null ? b.length : 0) + "]";
                                                    } else {
                                                        val = rc.getString(i);
                                                        if (val != null && val.length() > 40) val = val.substring(0, 40) + "..";
                                                    }
                                                    row.append(cols[i]).append("=").append(val).append(", ");
                                                }
                                                row.append("} ");
                                                sbRow.append(row);
                                                rowCount++;
                                            }
                                            rc.close();
                                            AppLogger.d(TAG, sbRow.toString());
                                        } catch (Throwable t) {
                                            AppLogger.d(TAG, "【DB侦察】内核库." + table + " 读取安全跳过: " + t.getMessage());
                                        }
                                    }
                                } catch (Throwable t) {
                                    AppLogger.d(TAG, "【DB侦察】内核库 " + kf.getName() + " 打开安全跳过: " + t.getMessage());
                                } finally {
                                    if (db != null) {
                                        try {
                                            db.close();
                                        } catch (Throwable ignored) {
                                            AppLogger.logOnce(TAG, "probe", ignored);
                                        }
                                    }
                                }
                            }
                        }
                    }
                    // 对目录内候选 SQLite 侦察表情相关表
                    for (File f : ntFiles) {
                        if (f.isDirectory() || f.length() <= 0) continue;
                        String fn = f.getName().toLowerCase();
                        if (!fn.startsWith("nt_db") && !fn.contains("face") && !fn.contains("emot")) continue;
                        android.database.sqlite.SQLiteDatabase db = null;
                        try {
                            db = android.database.sqlite.SQLiteDatabase.openDatabase(f.getAbsolutePath(), null, android.database.sqlite.SQLiteDatabase.OPEN_READONLY);
                            android.database.Cursor tc = db.rawQuery("SELECT name FROM sqlite_master WHERE type='table'", null);
                            StringBuilder sbTables = new StringBuilder("【DB侦察】databases/nt_db/" + f.getName() + " 表: ");
                            int tc2 = 0;
                            while (tc != null && tc.moveToNext()) {
                                String tn = tc.getString(0);
                                if (tc2++ <= 40) sbTables.append(tn).append(" ");
                            }
                            if (tc != null) tc.close();
                            AppLogger.d(TAG, sbTables.toString());
                        } catch (Throwable t) {
                            AppLogger.d(TAG, "【DB侦察】databases/nt_db/" + f.getName() + " 非SQLite或只读跳过: " + t.getMessage());
                        } finally {
                            if (db != null) {
                                try {
                                    db.close();
                                } catch (Throwable ignored) {
                                    AppLogger.logOnce(TAG, "probe", ignored);
                                }
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {
                AppLogger.logOnce(TAG, "probe", ignored);
            }
            try {
                String[] assetsDirs = {"emoji", "emoji_new", "sysface", "face"};
                for (String ad : assetsDirs) {
                    try {
                        String[] items = context.getAssets().list(ad);
                        if (items != null && items.length > 0) {
                            StringBuilder sbAssets = new StringBuilder("【名称源侦察】assets/" + ad + " (" + items.length + "): ");
                            int c = 0;
                            for (String it : items) {
                                if (c++ >= 12) {
                                    sbAssets.append("...");
                                    break;
                                }
                                sbAssets.append(it).append(" ");
                            }
                            AppLogger.d(TAG, sbAssets.toString());
                        }
                    } catch (Throwable ignored) {
                        AppLogger.logOnce(TAG, "probe", ignored);
                    }
                }
            } catch (Throwable ignored) {
                AppLogger.logOnce(TAG, "probe", ignored);
            }
        } catch (Throwable t) {
            AppLogger.d(TAG, "dumpNameSources 安全跳过: " + t.getMessage());
        }
    }

    /** [经典表情名称侦察] 只读打开候选 SQLite，打印表结构与样本行 */
    private static void dumpSqliteRecon(File dataDir) {
        String[] targets = {"name_file", "name_file_back", "tk_file", "nt_db", "1377918740.db", "2648971263.db"};
        for (String name : targets) {
            File f = new File(new File(dataDir, "databases"), name);
            if (!f.exists() || f.length() <= 0) continue;
            android.database.sqlite.SQLiteDatabase db = null;
            try {
                db = android.database.sqlite.SQLiteDatabase.openDatabase(f.getAbsolutePath(), null, android.database.sqlite.SQLiteDatabase.OPEN_READONLY);
                android.database.Cursor tc = db.rawQuery("SELECT name FROM sqlite_master WHERE type='table'", null);
                java.util.List<String> tables = new ArrayList<>();
                while (tc != null && tc.moveToNext()) tables.add(tc.getString(0));
                if (tc != null) tc.close();
                // nt_db 等大库只关注表情相关表
                boolean isBigDb = name.startsWith("nt_db") || name.endsWith(".db");
                java.util.List<String> focus = new ArrayList<>();
                for (String t : tables) {
                    if (t.startsWith("android_")) continue;
                    String tl = t.toLowerCase();
                    if (!isBigDb || tl.contains("emot") || tl.contains("face") || tl.contains("emoji") || tl.contains("sticker") || tl.contains("name")) {
                        focus.add(t);
                    }
                }
                AppLogger.d(TAG, "【DB侦察】" + name + " 总表数=" + tables.size() + " 表情相关表: " + (focus.size() > 20 ? focus.subList(0, 20) + "...共" + focus.size() : focus));
                int shown = 0;
                for (String table : focus) {
                    if (shown++ >= 4) {
                        AppLogger.d(TAG, "【DB侦察】" + name + " 其余表省略");
                        break;
                    }
                    try {
                        // 列结构（含类型）——name_file 等库列是 BLOB，先看 schema
                        android.database.Cursor sc = db.rawQuery("PRAGMA table_info(\"" + table + "\")", null);
                        StringBuilder schema = new StringBuilder("【DB侦察】" + name + "." + table + " 列结构: ");
                        while (sc.moveToNext()) {
                            // cid, name, type, notnull, dflt_value, pk
                            schema.append(sc.getString(1)).append(":").append(sc.getString(2)).append(" ");
                        }
                        sc.close();
                        AppLogger.d(TAG, schema.toString());
                        android.database.Cursor rc = db.rawQuery("SELECT * FROM \"" + table + "\" LIMIT 2", null);
                        String[] cols = rc.getColumnNames();
                        StringBuilder sbRow = new StringBuilder("【DB侦察】" + name + "." + table + " 样本: ");
                        int rowCount = 0;
                        while (rc.moveToNext() && rowCount < 2) {
                            StringBuilder row = new StringBuilder("{");
                            for (int i = 0; i < cols.length && i < 10; i++) {
                                int type = rc.getType(i);
                                String val;
                                if (type == android.database.Cursor.FIELD_TYPE_BLOB) {
                                    byte[] b = rc.getBlob(i);
                                    int hl = Math.min(b != null ? b.length : 0, 16);
                                    StringBuilder hex = new StringBuilder("BLOB[" + (b != null ? b.length : 0) + "]=");
                                    for (int k = 0; k < hl; k++) hex.append(String.format("%02x", b[k]));
                                    val = hex.toString();
                                } else {
                                    val = rc.getString(i);
                                    if (val != null && val.length() > 40) val = val.substring(0, 40) + "..";
                                }
                                row.append(cols[i]).append("=").append(val).append(", ");
                            }
                            row.append("} ");
                            sbRow.append(row);
                            rowCount++;
                        }
                        rc.close();
                        AppLogger.d(TAG, sbRow.toString());
                    } catch (Throwable t) {
                        AppLogger.d(TAG, "【DB侦察】" + name + "." + table + " 读取安全跳过: " + t.getMessage());
                    }
                }
            } catch (Throwable t) {
                AppLogger.d(TAG, "【DB侦察】" + name + " 打开安全跳过: " + t.getMessage());
            } finally {
                if (db != null) {
                    try {
                        db.close();
                    } catch (Throwable ignored) {
                        AppLogger.logOnce(TAG, "probe", ignored);
                    }
                }
            }
        }
    }

    /** 递归扫描 JSON 树，列出所有含 emojiId 对象的路径与样本（侦察 17/40/44 等经典表情所在结构） */
    private static void collectAllEmojiIds(Object node, String path, StringBuilder sb) {
        try {
            if (node instanceof JSONObject) {
                JSONObject obj = (JSONObject) node;
                if (obj.has("emojiId")) {
                    sb.append("\n  [").append(path).append("] emojiId=").append(obj.optString("emojiId"))
                            .append(" describe=").append(obj.optString("describe", ""))
                            .append(" emojiType=").append(obj.optString("emojiType", obj.optString("emoji_type", "")));
                    return; // 叶子节点不再深入
                }
                java.util.Iterator<String> it = obj.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    Object v = obj.opt(k);
                    if (v instanceof JSONObject || v instanceof JSONArray) {
                        collectAllEmojiIds(v, path + "." + k, sb);
                    }
                }
            } else if (node instanceof JSONArray) {
                JSONArray arr = (JSONArray) node;
                for (int i = 0; i < arr.length(); i++) {
                    collectAllEmojiIds(arr.opt(i), path + "[" + i + "]", sb);
                }
            }
        } catch (Throwable ignored) {
            AppLogger.logOnce(TAG, "probe", ignored);
        }
    }

    /** [名称源侦察] dump 官方表情配置清单头部，确认 JSON 结构与名称字段 */
    private static void dumpSysEmojiConfig(Context context) {
        try {
            File cfg = new File(new File(context.getFilesDir(), "emoji"), "sys_emoji_config.json");
            if (!cfg.exists()) {
                AppLogger.d(TAG, "【sys_emoji_config】文件不存在: " + cfg.getAbsolutePath());
                return;
            }
            byte[] buf = new byte[(int) Math.min(cfg.length(), 3000)];
            try (java.io.FileInputStream fis = new java.io.FileInputStream(cfg)) {
                int off = 0, r;
                while (off < buf.length && (r = fis.read(buf, off, buf.length - off)) > 0) {
                    off += r;
                }
            }
            AppLogger.d(TAG, "【sys_emoji_config 头部】len=" + cfg.length() + " content=" + new String(buf, 0, buf.length, java.nio.charset.StandardCharsets.UTF_8));

            // [结构侦察] 打印顶层 key 与各分组特征，定位经典小黄脸（17/40/44 等）所在结构
            try {
                String fullJson = null;
                JSONObject root = new JSONObject(new String(java.nio.file.Files.readAllBytes(cfg.toPath()), java.nio.charset.StandardCharsets.UTF_8));
                java.util.Iterator<String> keys = root.keys();
                StringBuilder sb = new StringBuilder("【sys_emoji_config 顶层keys】");
                while (keys.hasNext()) sb.append(keys.next()).append(" ");
                AppLogger.d(TAG, sb.toString());
                JSONObject normalPanel = root.optJSONObject("normalPanelResult");
                if (normalPanel != null) {
                    java.util.Iterator<String> npKeys = normalPanel.keys();
                    StringBuilder sb2 = new StringBuilder("【normalPanelResult keys】");
                    while (npKeys.hasNext()) sb2.append(npKeys.next()).append(" ");
                    AppLogger.d(TAG, sb2.toString());
                }
                // 深度扫描：递归找所有含 "emojiId" 字段的数组路径，统计每组 emojiId 范围样本
                StringBuilder sb3 = new StringBuilder("【全量emojiId扫描】");
                collectAllEmojiIds(root, "$", sb3);
                AppLogger.d(TAG, sb3.toString());
            } catch (Throwable t) {
                AppLogger.d(TAG, "结构侦察安全跳过: " + t.getMessage());
            }
        } catch (Throwable t) {
            AppLogger.d(TAG, "dumpSysEmojiConfig 安全跳过: " + t.getMessage());
        }
    }

    // ===================== [名称修复] 官方表情配置清单名称映射 =====================
    // emoji/sys_emoji_config.json 是 QQ 表情面板的完整元数据清单（emojiId + describe 真实名称 + 官方下载 URL），
    // 纯 JSON 文件，版本完全免疫，不依赖任何混淆类/方法名。
    private static volatile Map<String, String> sSysEmojiNameMap = null;
    private static volatile long sSysEmojiNameMapTimestamp = 0L;
    /** emojiId → 官方原始 describe (形如 "/妲己"), 发送 FaceElement 的 faceText/compatText 必须用它 */
    private static volatile Map<String, String> sOfficialDescribeMap = null;
    /** emojiId → 官方完整元数据条目 (emojiType / aniStickerPackId / aniStickerId 等协议字段) */
    private static volatile Map<String, JSONObject> sSysEmojiMetaMap = null;

    /**
     * 取 QQ 本地官方表情元数据 (用于判定超级表情并补齐 FaceElement 协议字段)。
     * 数据源是 QQ 自己下载的 files/emoji/sys_emoji_config.json, 与当前客户端版本完全对齐,
     * 不使用外部镜像 (外部镜像可能缺 520 等本地仍可发送的表情)。
     */
    public static JSONObject getSysEmojiMeta(int emojiId) {
        Map<String, JSONObject> m = sSysEmojiMetaMap;
        if (m == null) {
            getSysEmojiNameMap(MainHook.getAppContext());
            m = sSysEmojiMetaMap;
        }
        return m == null ? null : m.get(String.valueOf(emojiId));
    }

    /**
     * 取官方表情描述文本 (带 "/")。
     * QQ 原生发送的 FaceElement.faceText 就是 "/名称" 格式 (见 sniffMsgRecordElements 的 replace("/", "")),
     * 旧客户端/其它端在 faceIndex 无法解析时会靠该文本反查表情, 因此必须与官方一致。
     */
    public static String getOfficialDescribe(int emojiId) {
        Map<String, String> m = sOfficialDescribeMap;
        if (m == null) {
            getSysEmojiNameMap(MainHook.getAppContext());
            m = sOfficialDescribeMap;
        }
        return m == null ? null : m.get(String.valueOf(emojiId));
    }

    private static Map<String, String> getSysEmojiNameMap(Context context) {
        if (context == null) return null;
        long now = System.currentTimeMillis();
        Map<String, String> cached = sSysEmojiNameMap;
        if (cached != null && now - sSysEmojiNameMapTimestamp < 60000L) {
            return cached;
        }
        synchronized (QQDynamicEmojiDumper.class) {
            if (sSysEmojiNameMap != null && System.currentTimeMillis() - sSysEmojiNameMapTimestamp < 60000L) {
                return sSysEmojiNameMap;
            }
            try {
                File cfg = new File(new File(context.getFilesDir(), "emoji"), "sys_emoji_config.json");
                if (!cfg.exists() || cfg.length() <= 0) return null;
                byte[] buf = new byte[(int) cfg.length()];
                try (java.io.FileInputStream fis = new java.io.FileInputStream(cfg)) {
                    int off = 0, r;
                    while (off < buf.length && (r = fis.read(buf, off, buf.length - off)) > 0) {
                        off += r;
                    }
                }
                String json = new String(buf, 0, buf.length, java.nio.charset.StandardCharsets.UTF_8);
                JSONObject root = new JSONObject(json);
                Map<String, String> map = new HashMap<>();
                Map<String, String> descMap = new HashMap<>();
                Map<String, JSONObject> metaMap = new HashMap<>();
                List<String> panelNames = new ArrayList<>();
                boolean loggedSuperSample = false;
                int superCount = 0;
                // [名称修复·全覆盖] 遍历全部面板分组：normalPanelResult(常规) / superPanelResult(超级) /
                // otherPanelResult(其他) / redHeartPanelResult(红心)，任一含 SysEmojiGroupList 的面板全部纳入。
                // 508+ 等新批次 SUPER_EMOJI 位于 superPanelResult 等非常规面板。
                java.util.Iterator<String> panelKeys = root.keys();
                int totalItems = 0;
                while (panelKeys.hasNext()) {
                    String pk = panelKeys.next();
                    JSONObject panel = root.optJSONObject(pk);
                    if (panel == null) continue;
                    JSONArray groups = panel.optJSONArray("SysEmojiGroupList");
                    if (groups == null) continue;
                    panelNames.add(pk);
                    for (int g = 0; g < groups.length(); g++) {
                        JSONObject grp = groups.optJSONObject(g);
                        if (grp == null) continue;
                        JSONArray list = grp.optJSONArray("SysEmojiList");
                        if (list == null) continue;
                        for (int i = 0; i < list.length(); i++) {
                            JSONObject item = list.optJSONObject(i);
                            if (item == null) continue;
                            String id = item.optString("emojiId", "").trim();
                            String desc = item.optString("describe", "").trim();
                            if (id.isEmpty() || desc.isEmpty()) continue;
                            // describe 形如 "/流泪"，复用 cleanDescription 去掉 "/" 与方括号
                            String name = cleanDescription(desc);
                            if (name.isEmpty()) continue;
                            map.put(id, name);
                            descMap.put(id, desc);
                            totalItems++;
                            // QQ 9.2.80 本地配置的 emojiType 是字符串 (SUPER_EMOJI),
                            // aniStickerPackId / aniStickerId 与原生 FaceElement 的
                            // packId / stickerId 逐字段吻合, 二者共同作为超级表情判据。
                            int packId = item.optInt("aniStickerPackId", 0);
                            int stickerId = item.optInt("aniStickerId", 0);
                            // emojiType 在本机配置中是字符串 "SUPER_EMOJI" (不是数字),
                            // 520 位于 otherPanelResult 且 aniSticker* 全 0, 但同样是超级表情。
                            String emojiType = item.optString("emojiType", "");
                            boolean isSuper = emojiType.toUpperCase().contains("SUPER")
                                    || packId > 0 || stickerId > 0
                                    || pk.toLowerCase().contains("super");
                            if (isSuper) superCount++;
                            // 副本中附加面板归属, 不污染 QQ 自己的配置对象
                            JSONObject metaItem = new JSONObject(item.toString());
                            try {
                                metaItem.put("_panel", pk);
                                metaItem.put("_isSuper", isSuper);
                            } catch (Throwable ignored) {
                                AppLogger.logOnce(TAG, "probe", ignored);
                            }
                            metaMap.put(id, metaItem);
                            if (!loggedSuperSample) {
                                loggedSuperSample = true;
                                AppLogger.i(TAG, "【协议侦察】配置条目字段样本 id=" + id
                                        + " | panel=" + pk + " | keys=" + item.names());
                            }
                            if ("524".equals(id) || "520".equals(id) || "510".equals(id)) {
                                AppLogger.i(TAG, "【协议侦察】目标表情 id=" + id
                                        + " | panel=" + pk
                                        + " | emojiType=" + item.opt("emojiType")
                                        + ",packId=" + packId + ",stickerId=" + stickerId
                                        + ",interactPack=" + item.opt("interactStickerPackId")
                                        + ",interactId=" + item.opt("interactStickerId")
                                        + ",qzoneCode=" + item.opt("qzoneCode")
                                        + ",qcid=" + item.opt("qcid")
                                        + ",anim=" + item.opt("animationWidth") + "x" + item.opt("animationHeigh")
                                        + ",isHide=" + item.opt("isHide")
                                        + ",describe=" + desc);
                            }
                        }
                    }
                }
                sSysEmojiNameMap = map;
                sOfficialDescribeMap = descMap;
                sSysEmojiMetaMap = metaMap;
                sSysEmojiNameMapTimestamp = System.currentTimeMillis();
                AppLogger.i(TAG, "【名称修复】sys_emoji_config.json 全面板解析成功: " + map.size()
                        + " 个名称映射 (累计遍历 " + totalItems + " 项, 超级表情 " + superCount
                        + " 个, panels=" + panelNames + ")");
                return map;
            } catch (Throwable t) {
                AppLogger.d(TAG, "getSysEmojiNameMap 安全跳过: " + t.getMessage());
                return null;
            }
        }
    }

    private static Object getSysFaceUtilCompanion(ClassLoader cl) {
        if (cl == null) return null;
        try {
            Class<?> cls = XposedHelpers.findClassIfExists("com.tencent.qqnt.emotion.utils.QQSysFaceUtil", cl);
            if (cls != null) {
                Field[] fields = cls.getDeclaredFields();
                for (Field f : fields) {
                    if (f.getType().getName().contains("Companion")) {
                        f.setAccessible(true);
                        Object obj = f.get(null);
                        if (obj != null) return obj;
                    }
                }
                try {
                    return XposedHelpers.getStaticObjectField(cls, "a");
                } catch (Throwable ignored) { AppLogger.logOnce(TAG, "probe", ignored); }
                try {
                    return XposedHelpers.getStaticObjectField(cls, "Companion");
                } catch (Throwable ignored) { AppLogger.logOnce(TAG, "probe", ignored); }
            }
        } catch (Throwable ignored) { AppLogger.logOnce(TAG, "probe", ignored); }
        return null;
    }

    private static String cleanDescription(String desc) {
        if (desc == null) return "";
        String s = desc.trim();
        s = s.replace("[", "").replace("]", "").replace("/", "").trim();
        return s;
    }

    private static int convertLocalToServer(ClassLoader cl, int localId) {
        if (cl == null) return localId;
        Object companion = getSysFaceUtilCompanion(cl);
        if (companion != null) {
            String[] companionMethods = {"b", "convertLocalToSever", "convertLocalToServer"};
            for (String mName : companionMethods) {
                try {
                    Method m = XposedHelpers.findMethodExactIfExists(companion.getClass(), mName, int.class);
                    if (m != null) {
                        Object res = m.invoke(companion, localId);
                        if (res instanceof Number) {
                            return ((Number) res).intValue();
                        }
                    }
                } catch (Throwable ignored) { AppLogger.logOnce(TAG, "probe", ignored); }
            }
        }

        String[] utilClassNames = {
                "com.tencent.mobileqq.emoticon.QQSysFaceUtil",
                "com.tencent.qqnt.emotion.utils.QQSysFaceUtil"
        };
        for (String clsName : utilClassNames) {
            try {
                Class<?> cls = XposedHelpers.findClassIfExists(clsName, cl);
                if (cls != null) {
                    Method m = XposedHelpers.findMethodExactIfExists(cls, "convertLocalToSever", int.class);
                    if (m == null) {
                        m = XposedHelpers.findMethodExactIfExists(cls, "convertLocalToServer", int.class);
                    }
                    if (m != null) {
                        return (int) m.invoke(null, localId);
                    }
                }
            } catch (Throwable t) {
                AppLogger.d(TAG, "convertLocalToServer 安全跳过: " + t.getMessage());
            }
        }
        return localId;
    }

    private static int convertServerToLocal(ClassLoader cl, int serverId) {
        if (cl == null) return serverId;
        Object companion = getSysFaceUtilCompanion(cl);
        if (companion != null) {
            String[] companionMethods = {"a", "convertToLocal", "convertServerToLocal"};
            for (String mName : companionMethods) {
                try {
                    Method m = XposedHelpers.findMethodExactIfExists(companion.getClass(), mName, int.class);
                    if (m != null) {
                        Object res = m.invoke(companion, serverId);
                        if (res instanceof Number) {
                            return ((Number) res).intValue();
                        }
                    }
                } catch (Throwable ignored) { AppLogger.logOnce(TAG, "probe", ignored); }
            }
        }

        String[] utilClassNames = {
                "com.tencent.mobileqq.emoticon.QQSysFaceUtil",
                "com.tencent.qqnt.emotion.utils.QQSysFaceUtil"
        };
        for (String clsName : utilClassNames) {
            try {
                Class<?> cls = XposedHelpers.findClassIfExists(clsName, cl);
                if (cls != null) {
                    Method m = XposedHelpers.findMethodExactIfExists(cls, "convertToLocal", int.class);
                    if (m != null) {
                        Object res = m.invoke(null, serverId);
                        if (res instanceof Number) {
                            return ((Number) res).intValue();
                        }
                    }
                }
            } catch (Throwable t) {
                AppLogger.d(TAG, "convertServerToLocal 安全跳过: " + t.getMessage());
            }
        }
        return serverId;
    }

    private static String loadSysFaceDescriptionByLocalId(ClassLoader cl, int localId) {
        if (cl == null) return "";
        Object companion = getSysFaceUtilCompanion(cl);
        if (companion != null) {
            String[] companionMethods = {"g", "getFaceDescription", "getDescription"};
            for (String mName : companionMethods) {
                try {
                    Method m = XposedHelpers.findMethodExactIfExists(companion.getClass(), mName, int.class);
                    if (m != null) {
                        Object desc = m.invoke(companion, localId);
                        if (desc instanceof String) {
                            String cleaned = cleanDescription((String) desc);
                            if (!cleaned.isEmpty()) return cleaned;
                        }
                    }
                } catch (Throwable ignored) { AppLogger.logOnce(TAG, "probe", ignored); }
            }
        }

        String[] utilClassNames = {
                "com.tencent.mobileqq.emoticon.QQSysFaceUtil",
                "com.tencent.qqnt.emotion.utils.QQSysFaceUtil"
        };
        for (String clsName : utilClassNames) {
            try {
                Class<?> utilCls = XposedHelpers.findClassIfExists(clsName, cl);
                if (utilCls == null) continue;
                Method m = XposedHelpers.findMethodExactIfExists(utilCls, "getFaceDescription", int.class);
                if (m != null) {
                    Object desc = m.invoke(null, localId);
                    if (desc instanceof String && !((String) desc).trim().isEmpty()) {
                        return cleanDescription((String) desc);
                    }
                }
            } catch (Throwable t) {
                AppLogger.d(TAG, "getFaceDescription 安全跳过: " + t.getMessage());
            }
        }
        return "";
    }

    private static Drawable loadSysFaceDrawableByLocalId(ClassLoader cl, Context ctx, int localId) {
        if (cl == null) return null;
        Object companion = getSysFaceUtilCompanion(cl);
        if (companion != null) {
            String[] companionMethods = {"getFaceDrawable", "getFaceDrawableFromLocal"};
            for (String mName : companionMethods) {
                try {
                    Method m = XposedHelpers.findMethodExactIfExists(companion.getClass(), mName, int.class);
                    if (m != null) {
                        Object d = m.invoke(companion, localId);
                        if (d instanceof Drawable) return (Drawable) d;
                    }
                } catch (Throwable ignored) { AppLogger.logOnce(TAG, "probe", ignored); }
            }
        }

        String[] utilClassNames = {
                "com.tencent.mobileqq.emoticon.QQSysFaceUtil",
                "com.tencent.qqnt.emotion.utils.QQSysFaceUtil"
        };
        for (String clsName : utilClassNames) {
            try {
                Class<?> utilCls = XposedHelpers.findClassIfExists(clsName, cl);
                if (utilCls == null) continue;
                Method m = XposedHelpers.findMethodExactIfExists(utilCls, "getFaceDrawable", int.class);
                if (m != null) {
                    Object d = m.invoke(null, localId);
                    if (d instanceof Drawable) return (Drawable) d;
                }
            } catch (Throwable t) {
                AppLogger.d(TAG, "getFaceDrawable 安全跳过: " + t.getMessage());
            }
        }
        return null;
    }

    private static String findStringOrNumberField(Object target, String... candidateNames) {
        if (target == null) return null;
        Class<?> c = target.getClass();
        while (c != null && c != Object.class) {
            for (String name : candidateNames) {
                try {
                    Field f = c.getDeclaredField(name);
                    f.setAccessible(true);
                    Object val = f.get(target);
                    if (val != null) {
                        return String.valueOf(val);
                    }
                } catch (NoSuchFieldException ignored) {
                } catch (Throwable t) {
                    AppLogger.d(TAG, "findStringOrNumberField 读取字段安全跳过: " + t.getMessage());
                }
            }
            c = c.getSuperclass();
        }
        return null;
    }

    private static Bitmap drawableToBitmap(Drawable drawable) {
        if (drawable == null) return null;
        try {
            int w = drawable.getIntrinsicWidth() > 0 ? Math.min(drawable.getIntrinsicWidth(), 360) : 128;
            int h = drawable.getIntrinsicHeight() > 0 ? Math.min(drawable.getIntrinsicHeight(), 360) : 128;
            Bitmap bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bitmap);
            drawable.setBounds(0, 0, w, h);
            drawable.draw(canvas);
            return bitmap;
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean isHostEnvironmentReady(ClassLoader cl) {
        if (cl == null) return false;
        try {
            Context ctx = getHostContext(cl);
            if (ctx == null) return false;
            String pkg = ctx.getPackageName();
            return pkg != null && !pkg.isEmpty();
        } catch (Throwable t) {
            return false;
        }
    }

    private static Context getHostContext(ClassLoader cl) {
        if (cl == null) return null;
        try {
            Class<?> mobileQQCls = XposedHelpers.findClassIfExists("mqq.app.MobileQQ", cl);
            if (mobileQQCls != null) {
                Object mqq = XposedHelpers.getStaticObjectField(mobileQQCls, "sMobileQQ");
                if (mqq instanceof Context) {
                    try {
                        if (((Context) mqq).getPackageName() != null) {
                            return (Context) mqq;
                        }
                    } catch (Throwable ignored) {
                        AppLogger.logOnce(TAG, "probe", ignored);
                    }
                }
            }
        } catch (Throwable ignored) {
            AppLogger.logOnce(TAG, "probe", ignored);
        }
        return null;
    }
}
