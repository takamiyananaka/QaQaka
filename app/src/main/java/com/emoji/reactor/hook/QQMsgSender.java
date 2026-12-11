package com.emoji.reactor.hook;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import com.emoji.reactor.util.AppLogger;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * QQ NT 内核消息发送器 (QQMsgSender)
 * 权威溯源: TimTool QQSendMsgTool/CreateElement + QAuxiliary sendMsg 指纹匹配模式
 *
 * 发送通道(按优先级):
 *   通道 1: QRoute.api(IMsgService).sendMsg(Contact, ArrayList<MsgElement>, IOperateCallback)  — QQ NT 9.1.x+ 3 参数签名
 *   通道 2: IKernelMsgService(CppProxy).sendMsg(Contact, MsgRecord, ArrayList, Map, ArrayList, SendMsgParams, Callback) — 9.0.x 7 参数签名
 *
 * 表情元素构建(按优先级):
 *   通道 1: IMsgUtilApi.createFaceElement(int faceIndex, int faceType, String faceText) 官方工厂
 *   通道 2: 反射直构 MsgElement(elementType=6) + FaceElement(faceIndex/faceId 双字段版本探测)
 *
 * 单独发送: elements 仅含 1 个 FaceElement
 * 句中混排: elements 按 [TextElement, FaceElement, TextElement...] 顺序交替(与官方聊天一致)
 * 效果一致性: 与 QQ 官方"发表情"走完全相同的内核 sendMsg 通道与 FaceElement 协议结构
 */
public class QQMsgSender {

    private static final String TAG = "QQEmojiReactor_Sender";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    /** 防抖：同一表情 800ms 内禁止重复触发（防连点刷屏，正常单人手点不受影响） */
    private static final long DEBOUNCE_MS = 800L;
    private static volatile long sLastSendTimeMs = 0L;
    private static volatile String sLastSendKey = "";

    public interface OnSendResultListener {
        void onResult(int code, String err);
    }

    /**
     * 发送一条纯表情消息（小黄脸官方表情, faceType=1）
     *
     * @param context  宿主 Activity/Context
     * @param chatType 会话类型 (2=群聊)
     * @param peerUid  会话 peerUid
     * @param faceId   官方表情 ID
     * @param faceName 表情名称 (写入 faceText, 保证会话列表摘要与撤回提示可读)
     */
    public static void sendFaceMessage(Context context, int chatType, String peerUid, int faceId, String faceName) {
        sendFaceMessage(context, chatType, peerUid, faceId, 1, faceName, null);
    }

    /**
     * 发送一条纯表情消息（完整参数版）
     *
     * @param faceType 1=小黄脸, 2=原生 Emoji
     */
    public static void sendFaceMessage(Context context, int chatType, String peerUid, int faceId,
                                       int faceType, String faceName, OnSendResultListener listener) {
        if (context == null || peerUid == null || peerUid.trim().isEmpty()) {
            AppLogger.e(TAG, "sendFaceMessage 参数非法: context 或 peerUid 为空", null);
            return;
        }
        if (faceId < 0) {
            AppLogger.e(TAG, "sendFaceMessage 参数非法: faceId < 0", null);
            return;
        }

        // 防抖熔断：防连点刷屏触发风控
        String sendKey = chatType + ":" + peerUid + ":" + faceId;
        long now = android.os.SystemClock.elapsedRealtime();
        synchronized (QQMsgSender.class) {
            if (sendKey.equals(sLastSendKey) && (now - sLastSendTimeMs) < DEBOUNCE_MS) {
                showToast(context, "发送过于频繁，请稍候");
                return;
            }
            sLastSendKey = sendKey;
            sLastSendTimeMs = now;
        }

        ClassLoader cl = MainHook.getClassLoader();
        if (cl == null) {
            AppLogger.e(TAG, "宿主 ClassLoader 未就绪，无法发送", null);
            showToast(context, "发送失败: QQ 环境未就绪");
            return;
        }

        try {
            // 1. 构造 Contact (复用 QQKernelProbe 双包名穿透实现)
            Object contact = QQKernelProbe.createContact(cl, chatType, peerUid.trim(), "");
            if (contact == null) {
                AppLogger.e(TAG, "Contact 构造失败", null);
                showToast(context, "发送失败: Contact 构造异常");
                return;
            }

            // 2. 构建表情元素
            Object faceElement = buildFaceMsgElement(cl, faceId, faceType, faceName);
            if (faceElement == null) {
                AppLogger.e(TAG, "FaceElement 构建失败 (ID: " + faceId + ")", null);
                showToast(context, "发送失败: 表情元素构建异常");
                return;
            }
            ArrayList<Object> elements = new ArrayList<>(1);
            elements.add(faceElement);

            // 3. 多通道发送
            boolean dispatched = false;
            Exception lastErr = null;

            // 通道 1: QRoute 3 参数签名 (QQ NT 9.1.x+ / 9.2.80 基线)
            try {
                dispatched = sendViaQRoute(cl, contact, elements, listener);
            } catch (Exception e) {
                lastErr = e;
                AppLogger.d(TAG, "QRoute 3 参数通道安全跳过: " + e.getMessage());
            }

            // 通道 2: KernelService 7 参数签名兜底 (9.0.x)
            if (!dispatched) {
                try {
                    dispatched = sendViaKernelService(cl, contact, elements, listener);
                } catch (Exception e) {
                    lastErr = e;
                    AppLogger.d(TAG, "KernelService 7 参数通道安全跳过: " + e.getMessage());
                }
            }

            if (dispatched) {
                AppLogger.i(TAG, "成功派发内核 sendMsg (faceId=" + faceId + ", faceType=" + faceType + ", chatType=" + chatType + ")");
            } else {
                AppLogger.e(TAG, "全部发送通道均未命中 sendMsg 签名",
                        lastErr != null ? lastErr : new Exception("no channel matched"));
                showToast(context, "发送失败: 未匹配到 QQ 发送接口 (QQ 版本可能已更新)");
            }
        } catch (Throwable t) {
            AppLogger.e(TAG, "sendFaceMessage 发生异常 (faceId=" + faceId + ")", t);
            showToast(context, "发送异常: " + t.getMessage());
        }
    }

    // ==================== 通道 1: QRoute 3 参数签名 ====================

    /**
     * QRoute 双包名候选 (权威溯源: TimTool QQEnvTool.getQRouteApi 确认为
     * com.tencent.mobileqq.qroute.QRoute; com.tencent.qqnt.qroute.QRoute 为旧版兜底)
     */
    private static final String[] QROUTE_CLASS_NAMES = {
            "com.tencent.mobileqq.qroute.QRoute",
            "com.tencent.qqnt.qroute.QRoute"
    };

    /**
     * 统一 QRoute 服务获取: QRoute.api(IMsgService/IMsgUtilApi.class)
     */
    private static Object getQRouteApi(ClassLoader cl, Class<?> apiClass) {
        if (cl == null || apiClass == null) return null;
        for (String cn : QROUTE_CLASS_NAMES) {
            try {
                Class<?> qrouteCls = XposedHelpers.findClassIfExists(cn, cl);
                if (qrouteCls == null) continue;
                Object api = XposedHelpers.callStaticMethod(qrouteCls, "api", apiClass);
                if (api != null) return api;
            } catch (Throwable t) {
                AppLogger.d(TAG, "QRoute.api(" + apiClass.getSimpleName() + ") via " + cn + " 安全跳过: " + t.getMessage());
            }
        }
        return null;
    }

    private static boolean sendViaQRoute(ClassLoader cl, Object contact, ArrayList<Object> elements,
                                         OnSendResultListener listener) throws Exception {
        Class<?> imsgServiceCls = XposedHelpers.findClassIfExists(
                "com.tencent.qqnt.msg.api.IMsgService", cl);
        if (imsgServiceCls == null) {
            AppLogger.e(TAG, "通道1: IMsgService 类不存在", null);
            return false;
        }

        // QRoute.api(IMsgService.class) — TimTool QQEnvTool.getQRouteApi 权威模式
        Object msgService = getQRouteApi(cl, imsgServiceCls);
        if (msgService == null) {
            AppLogger.e(TAG, "通道1: QRoute.api(IMsgService) 返回 null (双包名均未命中)", null);
            return false;
        }

        // 精确指纹: sendMsg(Contact, ArrayList, Callback-interface) 3 参数, void 返回
        Method target = null;
        for (Method m : msgService.getClass().getDeclaredMethods()) {
            if (!"sendMsg".equals(m.getName())) continue;
            Class<?>[] pts = m.getParameterTypes();
            if (pts.length != 3) continue;
            if (!pts[0].getName().contains("Contact")) continue;
            if (pts[1] != ArrayList.class && !ArrayList.class.isAssignableFrom(pts[1])) continue;
            if (!pts[2].isInterface()) continue;
            target = m;
            break;
        }
        if (target == null) {
            // 兜底: 按 IMsgService 接口声明匹配(实现类方法列表可能因 CppProxy 代理结构而不完整)
            for (Method m : imsgServiceCls.getDeclaredMethods()) {
                if (!"sendMsg".equals(m.getName())) continue;
                Class<?>[] pts = m.getParameterTypes();
                if (pts.length == 3 && pts[0].getName().contains("Contact")
                        && pts[1] == ArrayList.class && pts[2].isInterface()) {
                    target = m;
                    break;
                }
            }
        }
        if (target == null) {
            // 诊断日志: 列出实现类上全部 sendMsg 签名, 便于版本演进时快速对齐指纹
            StringBuilder sb = new StringBuilder("通道1: 实现类 sendMsg 签名未命中 3 参数指纹, 实际候选: ");
            for (Method m : msgService.getClass().getDeclaredMethods()) {
                if ("sendMsg".equals(m.getName())) {
                    sb.append("(").append(m.getParameterCount()).append("参:");
                    for (Class<?> pt : m.getParameterTypes()) {
                        sb.append(pt.getSimpleName()).append(",");
                    }
                    sb.append(") ");
                }
            }
            AppLogger.e(TAG, sb.toString(), null);
            return false;
        }

        Class<?> callbackCls = target.getParameterTypes()[2];
        Object callback = Proxy.newProxyInstance(cl, new Class<?>[]{callbackCls}, (proxy, method, args) -> {
            String name = method.getName();
            if ("equals".equals(name)) return proxy == (args != null && args.length > 0 ? args[0] : null);
            if ("hashCode".equals(name)) return System.identityHashCode(proxy);
            if ("toString".equals(name)) return "SendFaceCallback@" + Integer.toHexString(System.identityHashCode(proxy));
            // IOperateCallback.onResult(int code, String err)
            if ("onResult".equals(name) && args != null && args.length >= 1 && args[0] instanceof Number) {
                int code = ((Number) args[0]).intValue();
                String err = args.length >= 2 && args[1] != null ? args[1].toString() : "";
                AppLogger.i(TAG, "内核 sendMsg 回调 -> code=" + code + (err.isEmpty() ? "" : ", err=" + err));
                if (listener != null) listener.onResult(code, err);
            }
            return null;
        });

        target.setAccessible(true);
        target.invoke(msgService, contact, elements, callback);
        return true;
    }

    // ==================== 通道 2: KernelService 7 参数签名兜底 ====================

    private static boolean sendViaKernelService(ClassLoader cl, Object contact, ArrayList<Object> elements,
                                                OnSendResultListener listener) throws Exception {
        Object kernelService = QQKernelProbe.getOrFindKernelServicePublic(cl);
        if (kernelService == null) {
            return false;
        }

        // 7 参数指纹: (Contact, MsgRecord, ArrayList<MsgElement>, Map<String,byte[]>,
        //              ArrayList<SendReplyMsgExtra>, SendMsgParams, Callback)
        Method target = null;
        Class<?> cur = kernelService.getClass();
        while (cur != null && cur != Object.class && target == null) {
            for (Method m : cur.getDeclaredMethods()) {
                if (!"sendMsg".equals(m.getName())) continue;
                Class<?>[] pts = m.getParameterTypes();
                if (pts.length != 7) continue;
                if (!pts[0].getName().contains("Contact")) continue;
                if (pts[2] != ArrayList.class && !ArrayList.class.isAssignableFrom(pts[2])) continue;
                if (!pts[3].isAssignableFrom(Map.class) && !Map.class.isAssignableFrom(pts[3])) continue;
                if (!pts[4].isAssignableFrom(ArrayList.class) && !ArrayList.class.isAssignableFrom(pts[4])) continue;
                if (!pts[6].isInterface()) continue;
                target = m;
                break;
            }
            if (target == null) cur = cur.getSuperclass();
        }
        if (target == null) {
            return false;
        }

        Class<?> callbackCls = target.getParameterTypes()[6];
        Object callback = Proxy.newProxyInstance(cl, new Class<?>[]{callbackCls}, (proxy, method, args) -> {
            String name = method.getName();
            if ("equals".equals(name)) return proxy == (args != null && args.length > 0 ? args[0] : null);
            if ("hashCode".equals(name)) return System.identityHashCode(proxy);
            if ("toString".equals(name)) return "SendFaceCallback@" + Integer.toHexString(System.identityHashCode(proxy));
            if ("onResult".equals(name) && args != null && args.length >= 1 && args[0] instanceof Number) {
                int code = ((Number) args[0]).intValue();
                String err = args.length >= 2 && args[1] != null ? args[1].toString() : "";
                AppLogger.i(TAG, "内核 sendMsg(7参) 回调 -> code=" + code + (err.isEmpty() ? "" : ", err=" + err));
                if (listener != null) listener.onResult(code, err);
            }
            return null;
        });

        Object[] args = new Object[7];
        args[0] = contact;
        args[1] = null;                      // sourceMsgRecord: 非引用回复场景传 null
        args[2] = elements;
        args[3] = new HashMap<String, byte[]>();
        args[4] = new ArrayList<>();
        args[5] = null;                      // SendMsgParams: 官方允许为空(使用默认发送参数)
        args[6] = callback;

        target.setAccessible(true);
        target.invoke(kernelService, args);
        return true;
    }

    // ==================== QQ 原生 FaceElement 结构录制 / 回放 ====================
    /**
     * 跨端一致性修复 (v1.5.5)。QQ 9.2.80 原生发送「超级表情 /朵莉亚」实测结构:
     *   faceIndex=524, faceText=/朵莉亚, faceType=3, packId=4, stickerId=114,
     *   stickerType=1, sourceType=1, randomType=1, 其余数值 0 / 字符串空串。
     * 此前我们只填 faceIndex + faceType=1 + faceText, PC QQ / iPhone QQ / TIM 按
     * 「经典小黄脸」解释 5xx 越界 ID, 回退成其它黄色圆脸; 手机端因本地有完整
     * 超级表情表而兜底渲染正确, 造成「只有自己手机看着对」。
     *
     * 通道 A (最精确): 拦截 QQ 自带面板原生发送, 录制完整 FaceElement 字段并落盘,
     *   之后同 ID 1:1 回放, 无需推断任何字段语义。
     * 通道 B (全覆盖): 从 QQ 本地 files/emoji/sys_emoji_config.json 读取
     *   emojiType / aniStickerPackId / aniStickerId, 按官方协议补齐超级表情字段。
     */
    private static final File NATIVE_TEMPLATE_FILE =
            new File(FaceMetaStore.FACES_DIR, "native_face_templates.json");
    private static final Map<Integer, JSONObject> sNativeTemplates = new ConcurrentHashMap<>();
    private static volatile boolean sTemplateLoaded = false;

    /** 录制 QQ 原生表情元素 (由 FaceSendInterceptor 在无标记发送分支调用) */
    public static void captureNativeFaceTemplate(Object msgElement) {
        try {
            JSONObject tpl = dumpFaceTemplate(msgElement);
            if (tpl == null || tpl.length() < 10) return;      // 过滤我们自造的残缺元素
            int id = tpl.optInt("faceIndex", -1);
            int type = tpl.optInt("faceType", -1);
            if (id < 0 || type == 1) return;                   // 经典小黄脸无需模板
            JSONObject prev = sNativeTemplates.get(id);
            if (prev != null && prev.length() >= tpl.length()) return;
            sNativeTemplates.put(id, tpl);
            AppLogger.i(TAG, "已录制原生表情结构: id=" + id + ", faceType=" + type
                    + ", 字段=" + tpl.length() + " (累计 " + sNativeTemplates.size() + " 个)");
            persistNativeTemplates();
        } catch (Throwable t) {
            AppLogger.d(TAG, "captureNativeFaceTemplate 安全跳过: " + t.getMessage());
        }
    }

    private static JSONObject getNativeTemplate(int faceId) {
        if (!sTemplateLoaded) loadNativeTemplates();
        return sNativeTemplates.get(faceId);
    }

    private static synchronized void loadNativeTemplates() {
        if (sTemplateLoaded) return;
        sTemplateLoaded = true;
        try {
            if (!NATIVE_TEMPLATE_FILE.exists() || NATIVE_TEMPLATE_FILE.length() <= 0) return;
            byte[] buf = new byte[(int) NATIVE_TEMPLATE_FILE.length()];
            try (FileInputStream fis = new FileInputStream(NATIVE_TEMPLATE_FILE)) {
                int off = 0, r;
                while (off < buf.length && (r = fis.read(buf, off, buf.length - off)) > 0) off += r;
            }
            JSONObject root = new JSONObject(new String(buf, StandardCharsets.UTF_8));
            Iterator<String> keys = root.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                JSONObject v = root.optJSONObject(k);
                if (v == null || v.length() < 10) continue;
                try {
                    sNativeTemplates.put(Integer.parseInt(k), v);
                } catch (NumberFormatException ignored) {
                }
            }
            AppLogger.i(TAG, "原生表情模板已加载: " + sNativeTemplates.size() + " 个");
        } catch (Throwable t) {
            AppLogger.d(TAG, "loadNativeTemplates 安全跳过: " + t.getMessage());
        }
    }

    private static synchronized void persistNativeTemplates() {
        try {
            File dir = NATIVE_TEMPLATE_FILE.getParentFile();
            if (dir != null && !dir.exists() && !dir.mkdirs()) return;
            JSONObject root = new JSONObject();
            for (Map.Entry<Integer, JSONObject> e : sNativeTemplates.entrySet()) {
                root.put(String.valueOf(e.getKey()), e.getValue());
            }
            try (FileOutputStream fos = new FileOutputStream(NATIVE_TEMPLATE_FILE, false)) {
                fos.write(root.toString().getBytes(StandardCharsets.UTF_8));
            }
        } catch (Throwable t) {
            AppLogger.d(TAG, "persistNativeTemplates 安全跳过: " + t.getMessage());
        }
    }

    /** 把 MsgElement 内的 FaceElement 全部基础字段值导出为 JSON */
    private static JSONObject dumpFaceTemplate(Object msgElement) {
        try {
            if (msgElement == null) return null;
            Object fe = null;
            Class<?> c = msgElement.getClass();
            while (c != null && c != Object.class) {
                try {
                    Field f = c.getDeclaredField("faceElement");
                    f.setAccessible(true);
                    fe = f.get(msgElement);
                    break;
                } catch (NoSuchFieldException e) {
                    c = c.getSuperclass();
                }
            }
            if (fe == null) return null;
            JSONObject out = new JSONObject();
            Class<?> fc = fe.getClass();
            while (fc != null && fc != Object.class) {
                for (Field f : fc.getDeclaredFields()) {
                    if (Modifier.isStatic(f.getModifiers())) continue;
                    try {
                        f.setAccessible(true);
                        Object v = f.get(fe);
                        if (v == null) continue;
                        String name = f.getName();
                        if (v instanceof Byte || v instanceof Short || v instanceof Integer) {
                            out.put(name, ((Number) v).intValue());
                        } else if (v instanceof Long) {
                            out.put(name, ((Number) v).longValue());
                        } else if (v instanceof Float || v instanceof Double) {
                            out.put(name, ((Number) v).doubleValue());
                        } else if (v instanceof Boolean) {
                            out.put(name, (Boolean) v);
                        } else if (v instanceof CharSequence) {
                            out.put(name, v.toString());
                        }
                    } catch (Throwable ignored) {
                        AppLogger.logOnce(TAG, "probe", ignored);
                    }
                }
                fc = fc.getSuperclass();
            }
            return out;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 按字段类型把模板值 1:1 写回新建的 FaceElement, 返回成功字段数 */
    private static int applyFaceTemplate(Object fe, JSONObject tpl) {
        int applied = 0;
        Class<?> c = fe.getClass();
        while (c != null && c != Object.class) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers()) || !tpl.has(f.getName())) continue;
                Object v = tpl.opt(f.getName());
                if (v == null || v == JSONObject.NULL) continue;
                try {
                    f.setAccessible(true);
                    Class<?> t = f.getType();
                    if (t == int.class) f.setInt(fe, asInt(v));
                    else if (t == long.class) f.setLong(fe, asLong(v));
                    else if (t == short.class) f.setShort(fe, (short) asInt(v));
                    else if (t == byte.class) f.setByte(fe, (byte) asInt(v));
                    else if (t == boolean.class && v instanceof Boolean) f.setBoolean(fe, (Boolean) v);
                    else if (t == String.class && v instanceof String) f.set(fe, v);
                    else continue;
                    applied++;
                } catch (Throwable ignored) {
                    AppLogger.logOnce(TAG, "probe", ignored);
                }
            }
            c = c.getSuperclass();
        }
        return applied;
    }

    private static int asInt(Object v) {
        if (v instanceof Number) return ((Number) v).intValue();
        try {
            return Integer.parseInt(String.valueOf(v));
        } catch (Throwable t) {
            return 0;
        }
    }

    private static long asLong(Object v) {
        if (v instanceof Number) return ((Number) v).longValue();
        try {
            return Long.parseLong(String.valueOf(v));
        } catch (Throwable t) {
            return 0L;
        }
    }

    /** 原生 FaceElement 的 String 字段是空串而非 null, 统一初始化以对齐 JNI 序列化 */
    private static void initEmptyStrings(Object fe) {
        Class<?> c = fe.getClass();
        while (c != null && c != Object.class) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers()) || f.getType() != String.class) continue;
                try {
                    f.setAccessible(true);
                    if (f.get(fe) == null) f.set(fe, "");
                } catch (Throwable ignored) {
                    AppLogger.logOnce(TAG, "probe", ignored);
                }
            }
            c = c.getSuperclass();
        }
    }

    // ==================== 表情元素构建 ====================

    /**
     * 构建单个表情 MsgElement
     * 通道 1: 反射直构 MsgElement(elementType=6) + FaceElement (faceIndex/faceId 双字段探测)
     *         — 字段级确定性赋值, 优先采用 (工厂方法 int 参数语义存在版本歧义风险)
     * 通道 2: IMsgUtilApi.createFaceElement(int, int, String) 官方工厂兜底
     */
    public static Object buildFaceMsgElement(ClassLoader cl, int faceId, int faceType, String faceText) {
        if (cl == null || faceId < 0) return null;
        String safeText = (faceText == null || faceText.trim().isEmpty()) ? String.valueOf(faceId) : faceText.trim();
        // 官方协议格式: faceText/compatText 必须是 "/名称" (QQ 原生发送即如此,
        // 其它端在 faceIndex 查不到时会靠该文本反查表情). 优先取 QQ 本地官方清单 describe。
        String official = QQDynamicEmojiDumper.getOfficialDescribe(faceId);
        String officialText = (official == null || official.trim().isEmpty())
                ? "/" + safeText : official.trim();
        if (!officialText.startsWith("/")) officialText = "/" + officialText;

        // 通道 0: QQ 原生结构 1:1 回放 (最精确, 由 captureNativeFaceTemplate 录制)
        JSONObject nativeTpl = getNativeTemplate(faceId);
        if (nativeTpl != null) {
            try {
                Class<?> meCls0 = XposedHelpers.findClassIfExists(
                        "com.tencent.qqnt.kernel.nativeinterface.MsgElement", cl);
                Class<?> feCls0 = XposedHelpers.findClassIfExists(
                        "com.tencent.qqnt.kernel.nativeinterface.FaceElement", cl);
                if (meCls0 != null && feCls0 != null) {
                    Object me0 = meCls0.getDeclaredConstructor().newInstance();
                    setIntAny(me0, "elementType", 6);
                    Object fe0 = feCls0.getDeclaredConstructor().newInstance();
                    initEmptyStrings(fe0);
                    int applied = applyFaceTemplate(fe0, nativeTpl);
                    setStringAny(fe0, "faceText", officialText);
                    trySetStringField(fe0, "compatText", officialText);
                    if (setObjectAny(me0, "faceElement", fe0)) {
                        AppLogger.i(TAG, "FaceElement 原生模板回放: id=" + faceId
                                + ", faceType=" + nativeTpl.optInt("faceType", -1)
                                + ", 字段=" + applied + ", text=" + officialText);
                        return me0;
                    }
                }
            } catch (Throwable t) {
                AppLogger.e(TAG, "原生模板回放失败 (faceId=" + faceId + "), 转协议推导", t);
            }
        }

        // 通道 1: 反射直构 (TCQT MsgElement/FaceElement 协议结构, 字段名权威确认)
        try {
            Class<?> msgElementCls = XposedHelpers.findClassIfExists(
                    "com.tencent.qqnt.kernel.nativeinterface.MsgElement", cl);
            Class<?> faceElementCls = XposedHelpers.findClassIfExists(
                    "com.tencent.qqnt.kernel.nativeinterface.FaceElement", cl);
            if (msgElementCls != null && faceElementCls != null) {
                Object msgElement = msgElementCls.getDeclaredConstructor().newInstance();
                // 字段级赋值优先, setter 兜底 (QQ 版本可能只有字段或只有 setter)
                if (!setIntAny(msgElement, "elementType", 6)) {
                    AppLogger.e(TAG, "MsgElement.elementType 设置失败 (6=FaceElement)", null);
                }

                Object faceElement = faceElementCls.getDeclaredConstructor().newInstance();
                // 原生 FaceElement 的 String 字段是空串而非 null, 统一初始化对齐 JNI 序列化
                initEmptyStrings(faceElement);
                // 版本兼容: 新版字段名 faceIndex, 旧版 faceId — 双字段探测设置
                boolean idSet = trySetIntField(faceElement, "faceIndex", faceId);
                if (!idSet) {
                    idSet = trySetIntField(faceElement, "faceId", faceId);
                }
                if (!idSet) {
                    AppLogger.e(TAG, "FaceElement 既无 faceIndex 也无 faceId 字段", null);
                } else {
                    // faceType 判定依据 QQ 本地 sys_emoji_config.json:
                    //   emojiType 是字符串 ("SUPER_EMOJI" = 超级表情), 且
                    //   aniStickerPackId/aniStickerId 与原生 FaceElement.packId/stickerId
                    //   完全一致 (524 → 4/114), 因此以「emojiType / 动画贴纸字段 /
                    //   超级面板归属」为判据, 5xx 新批次作兜底。
                    //   经典小黄脸 → faceType=1; 超级表情 → faceType=3 并补齐附加字段,
                    //   否则 PC / iPhone / TIM 会把 5xx 当经典表情 ID 解释而成别的黄脸。
                    JSONObject meta = QQDynamicEmojiDumper.getSysEmojiMeta(faceId);
                    int packId = meta == null ? 0 : meta.optInt("aniStickerPackId", 0);
                    int stickerId = meta == null ? 0 : meta.optInt("aniStickerId", 0);
                    boolean metaIsSuper = meta != null && meta.optBoolean("_isSuper", false);
                    boolean isSuperFace = metaIsSuper || packId > 0 || stickerId > 0 || faceId >= 500;
                    int effectiveType = faceType;
                    String typeSource;
                    if (isSuperFace) {
                        effectiveType = 3;
                        setIntAny(faceElement, "packId", packId);
                        setIntAny(faceElement, "stickerId", stickerId);
                        setIntAny(faceElement, "stickerType", 1);
                        setIntAny(faceElement, "sourceType", 1);
                        setIntAny(faceElement, "randomType", 1);
                        typeSource = "本地配置[超级表情 packId=" + packId + ",stickerId=" + stickerId + "]";
                    } else {
                        if (effectiveType < 0) effectiveType = 1;
                        typeSource = meta == null ? "无本地元数据[经典兜底]" : "本地配置[经典表情]";
                    }
                    if (!setIntAny(faceElement, "faceType", effectiveType)) {
                        AppLogger.e(TAG, "FaceElement faceType 设置失败", null);
                    }
                    if (!setStringAny(faceElement, "faceText", officialText)) {
                        AppLogger.d(TAG, "faceText 设置跳过 (仅影响会话摘要可读性)");
                    }
                    // compatText: 旧客户端兼容文本, 必须与官方 "/名称" 一致 (字段存在则设置)
                    trySetStringField(faceElement, "compatText", officialText);
                    if (setObjectAny(msgElement, "faceElement", faceElement)) {
                        AppLogger.i(TAG, "FaceElement 反射直构完成: faceIndex=" + faceId
                                + ", faceType=" + effectiveType + ", faceText=" + officialText
                                + " | " + typeSource
                                + (official == null ? " [官方清单无此ID, 用名称兜底]" : " [官方describe]"));
                        return msgElement;
                    }
                    AppLogger.e(TAG, "MsgElement.faceElement 设置失败, 转官方工厂兜底", null);
                }
            }
        } catch (Throwable t) {
            AppLogger.e(TAG, "反射直构 FaceElement 异常 (faceId=" + faceId + ")", t);
        }

        // 通道 2: 官方工厂方法兜底
        try {
            Class<?> imsgUtilApiCls = XposedHelpers.findClassIfExists(
                    "com.tencent.qqnt.msg.api.IMsgUtilApi", cl);
            if (imsgUtilApiCls != null) {
                Object msgUtilApi = getQRouteApi(cl, imsgUtilApiCls);
                if (msgUtilApi != null) {
                    // 3 参数: createFaceElement(int faceIndex, int faceType, String faceText)
                    for (Method m : msgUtilApi.getClass().getDeclaredMethods()) {
                        if (!"createFaceElement".equals(m.getName())) continue;
                        Class<?>[] pts = m.getParameterTypes();
                        if (pts.length == 3 && pts[0] == int.class && pts[1] == int.class && pts[2] == String.class) {
                            m.setAccessible(true);
                            Object result = m.invoke(msgUtilApi, faceId, faceType, officialText);
                            AppLogger.i(TAG, "FaceElement 官方工厂构建完成 (faceId=" + faceId + ")");
                            return result;
                        }
                    }
                }
            }
        } catch (Throwable t) {
            AppLogger.d(TAG, "IMsgUtilApi.createFaceElement 工厂通道安全跳过: " + t.getMessage());
        }
        return null;
    }

    /**
     * 解析 IMsgService 实例 (FaceSendInterceptor 部署 sendMsg 拦截使用)
     */
    public static Object resolveMsgServiceInstance(ClassLoader cl) {
        if (cl == null) return null;
        try {
            Class<?> imsgServiceCls = XposedHelpers.findClassIfExists(
                    "com.tencent.qqnt.msg.api.IMsgService", cl);
            if (imsgServiceCls == null) return null;
            return getQRouteApi(cl, imsgServiceCls);
        } catch (Throwable t) {
            AppLogger.d(TAG, "resolveMsgServiceInstance 安全跳过: " + t.getMessage());
            return null;
        }
    }

    /**
     * 构建文本 MsgElement (句中混排使用)
     */
    public static Object buildTextMsgElement(ClassLoader cl, String text) {
        if (cl == null || text == null || text.isEmpty()) return null;
        try {
            Class<?> msgElementCls = XposedHelpers.findClassIfExists(
                    "com.tencent.qqnt.kernel.nativeinterface.MsgElement", cl);
            Class<?> textElementCls = XposedHelpers.findClassIfExists(
                    "com.tencent.qqnt.kernel.nativeinterface.TextElement", cl);
            if (msgElementCls == null || textElementCls == null) {
                return null;
            }
            Object msgElement = msgElementCls.getDeclaredConstructor().newInstance();
            if (!setIntAny(msgElement, "elementType", 1)) { // 1 = TextElement
                AppLogger.d(TAG, "buildTextMsgElement: elementType 设置失败");
                return null;
            }
            Object textElement = textElementCls.getDeclaredConstructor().newInstance();
            if (!setStringAny(textElement, "content", text)) {
                AppLogger.d(TAG, "buildTextMsgElement: content 设置失败");
                return null;
            }
            if (!setObjectAny(msgElement, "textElement", textElement)) {
                AppLogger.d(TAG, "buildTextMsgElement: textElement 设置失败");
                return null;
            }
            return msgElement;
        } catch (Throwable t) {
            AppLogger.d(TAG, "buildTextMsgElement 安全跳过: " + t.getMessage());
            return null;
        }
    }

    /** 字段优先 + setter 兜底的通用赋值 (QQ 协议类字段名稳定, setter 随版本可能缺失) */
    private static boolean setIntAny(Object target, String fieldName, int value) {
        if (trySetIntField(target, fieldName, value)) return true;
        try {
            XposedHelpers.callMethod(target, setterName(fieldName), value);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean setStringAny(Object target, String fieldName, String value) {
        if (trySetStringField(target, fieldName, value)) return true;
        try {
            XposedHelpers.callMethod(target, setterName(fieldName), value);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean setObjectAny(Object target, String fieldName, Object value) {
        if (trySetObjectField(target, fieldName, value)) return true;
        try {
            XposedHelpers.callMethod(target, setterName(fieldName), value);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static String setterName(String fieldName) {
        return "set" + Character.toUpperCase(fieldName.charAt(0)) + fieldName.substring(1);
    }

    private static boolean trySetObjectField(Object target, String fieldName, Object value) {
        try {
            Class<?> c = target.getClass();
            while (c != null && c != Object.class) {
                try {
                    java.lang.reflect.Field f = c.getDeclaredField(fieldName);
                    if (f.getType().isAssignableFrom(value.getClass())) {
                        f.setAccessible(true);
                        f.set(target, value);
                        return true;
                    }
                    return false;
                } catch (NoSuchFieldException e) {
                    c = c.getSuperclass();
                }
            }
        } catch (Throwable t) {
            AppLogger.d(TAG, "trySetObjectField 安全跳过: " + fieldName);
        }
        return false;
    }

    private static boolean trySetIntField(Object target, String fieldName, int value) {
        try {
            Class<?> c = target.getClass();
            while (c != null && c != Object.class) {
                try {
                    java.lang.reflect.Field f = c.getDeclaredField(fieldName);
                    f.setAccessible(true);
                    f.setInt(target, value);
                    return true;
                } catch (NoSuchFieldException e) {
                    c = c.getSuperclass();
                }
            }
        } catch (Throwable t) {
            AppLogger.d(TAG, "trySetIntField 安全跳过: " + fieldName);
        }
        return false;
    }

    private static boolean trySetStringField(Object target, String fieldName, String value) {
        try {
            Class<?> c = target.getClass();
            while (c != null && c != Object.class) {
                try {
                    java.lang.reflect.Field f = c.getDeclaredField(fieldName);
                    if (f.getType() == String.class) {
                        f.setAccessible(true);
                        f.set(target, value);
                        return true;
                    }
                } catch (NoSuchFieldException e) {
                    // 继续向父类探测
                }
                c = c.getSuperclass();
            }
        } catch (Throwable t) {
            AppLogger.d(TAG, "trySetStringField 安全跳过: " + fieldName);
        }
        return false;
    }

    private static void showToast(Context context, String text) {
        if (context == null) return;
        MAIN.post(() -> {
            try {
                Toast.makeText(context, text, Toast.LENGTH_SHORT).show();
            } catch (Throwable t) {
                AppLogger.d(TAG, "showToast 安全忽略: " + t.getMessage());
            }
        });
    }
}
