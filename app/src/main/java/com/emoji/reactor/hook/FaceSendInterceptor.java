package com.emoji.reactor.hook;

import android.content.Context;

import com.emoji.reactor.util.AppLogger;
import com.emoji.reactor.util.QQConstants;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * "发表情"发送拦截器 (FaceSendInterceptor)
 *
 * 交互契约 (用户要求): 表情先插入聊天输入框 (以 [表情名] 文本标记),
 * 用户可单独发送或与文字混排; 点击发送时在内核 sendMsg 入口拦截,
 * 把文本中的 [表情名] 标记转换为官方 FaceElement, 效果与原生 QQ 表情一致。
 *
 * 部署策略 (v1.5.2 重构):
 *   1. 类级多候选 hook, 不依赖 QRoute 实例, 覆盖 QQ 9.x 的 Java 层与内核层发送入口
 *      (MsgServiceImpl / IKernelMsgService$CppProxy / QRoute 实例类);
 *   2. 每次 ensureHooked 都幂等补齐 (按 类+签名 去重), 支持 QQ 延迟加载实现类;
 *   3. elements 参数按"含 [标记] 文本"动态定位, 不假设固定下标;
 *   4. 通过 param.args[idx] = newList 替换参数 (绝不原地 clear/addAll, 规避不可变 List);
 *   5. 反射提取文本按字段类型/名称自适应, 不硬编码单一字段名;
 *   6. 全链路 Info 级诊断日志, 任何一次发送都能从 logcat 看出命中与放行原因。
 *
 * 作用域 (用户要求): 私聊 (chatType==1) 与群聊 (chatType==2) 均转换;
 * 该约束只针对本功能, reverse-specs.md 中"贴表情仅群聊"的旧约束不适用于发送链路。
 * 名称→ID 映射取 FaceMetaStore 全量官方名称表, 用户手打的无关 [xx] 文本不受影响。
 */
public final class FaceSendInterceptor {

    private static final String TAG = "QQEmojiReactor_SendHook";

    /** [表情名] 标记匹配 (名称 1~24 字符, 不允许嵌套中括号) */
    private static final Pattern TOKEN_PATTERN = Pattern.compile("\\[([^\\[\\]]{1,24})\\]");

    /** sendMsg 宿主类候选 (类级 hook, 无需先取得实例) */
    private static final String[] SENDMSG_HOST_CLASSES = {
            "com.tencent.qqnt.msg.api.impl.MsgServiceImpl",
            "com.tencent.qqnt.kernel.nativeinterface.IKernelMsgService$CppProxy",
            "com.tencent.qqnt.msg.api.IMsgService"
    };

    /** 已挂钩方法集合 (类名#方法名#参数签名, 幂等去重) */
    private static final Set<String> sHookedMethods = ConcurrentHashMap.newKeySet();
    private static volatile long sLastTryAtMs = 0L;
    private static volatile int sHookedTotal = 0;
    /** 部署重试最小间隔: 1 秒 (补齐延迟加载类, 开销可忽略) */
    private static final long RETRY_INTERVAL_MS = 1000L;

    /**  MsgElement 字段缓存 (按类) */
    private static final Map<Class<?>, Field[]> sFieldCache = new ConcurrentHashMap<>();
    /** 已记录的 sendMsg 签名摘要 (避免无标记发送刷屏, 按签名去重) */
    private static final Set<String> sLoggedSignatures = ConcurrentHashMap.newKeySet();
    /** 本次会话用户从面板插入过的标记 (名称→ID), 优先于文件名称表, 规避跨进程读取异常 */
    private static final Map<String, Integer> sPendingTokens = new ConcurrentHashMap<>();

    private FaceSendInterceptor() {
    }

    /**
     * 确保 sendMsg 拦截已部署 (幂等, 多时机调用安全: 功能初始化/打开面板/插入标记)
     */
    public static void ensureHooked() {
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - sLastTryAtMs < RETRY_INTERVAL_MS) return;
        sLastTryAtMs = now;

        ClassLoader cl = MainHook.getClassLoader();
        if (cl == null) {
            AppLogger.i(TAG, "部署跳过: ClassLoader 未就绪");
            return;
        }

        int added = 0;
        // 通道 A: 类级候选 (Java 层实现 + 内核 native 代理)
        for (String className : SENDMSG_HOST_CLASSES) {
            try {
                Class<?> cls = XposedHelpers.findClassIfExists(className, cl);
                if (cls != null) added += hookSendMsgMethods(cls);
            } catch (Throwable t) {
                AppLogger.i(TAG, "候选类 " + className + " 部署跳过: " + t);
            }
        }

        // 通道 B: QRoute.api(IMsgService) 实际实例类 (覆盖动态实现/代理)
        try {
            Object instance = QQMsgSender.resolveMsgServiceInstance(cl);
            if (instance != null) added += hookSendMsgMethods(instance.getClass());
        } catch (Throwable t) {
            AppLogger.i(TAG, "实例类部署跳过: " + t);
        }

        sHookedTotal += added;
        if (added > 0 || sLoggedSignatures.add("deploy#" + sHookedTotal)) {
            AppLogger.i(TAG, "sendMsg 拦截部署: 本次新增 " + added
                    + " 个方法, 累计 " + sHookedTotal + " 个");
        }
        if (sHookedTotal == 0) {
            AppLogger.i(TAG, "警告: 尚未命中任何 sendMsg 方法, 将在下次交互时重试");
        }
    }

    /** 挂钩指定类的全部 sendMsg 方法 (要求至少含一个 List 参数) */
    private static int hookSendMsgMethods(Class<?> cls) {
        int n = 0;
        Method[] methods;
        try {
            methods = cls.getDeclaredMethods();
        } catch (Throwable t) {
            return 0;
        }
        for (Method m : methods) {
            if (!"sendMsg".equals(m.getName())) continue;
            if (Modifier.isAbstract(m.getModifiers())) continue;
            if (!hasListParam(m.getParameterTypes())) continue;
            String key = cls.getName() + "#" + m.getName() + "#" + signature(m.getParameterTypes());
            if (!sHookedMethods.add(key)) continue;
            try {
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                        try {
                            handleSend(param);
                        } catch (Throwable t) {
                            AppLogger.e(TAG, "handleSend 异常: " + t, t);
                        }
                    }
                });
                n++;
                AppLogger.i(TAG, "已拦截 " + key);
            } catch (Throwable t) {
                AppLogger.i(TAG, "hook 失败 " + key + " -> " + t);
            }
        }
        return n;
    }

    private static boolean hasListParam(Class<?>[] pts) {
        for (Class<?> p : pts) {
            if (p == ArrayList.class || List.class.isAssignableFrom(p)) return true;
        }
        return false;
    }

    private static String signature(Class<?>[] pts) {
        if (pts == null) return "unknown";
        StringBuilder sb = new StringBuilder();
        for (Class<?> p : pts) {
            if (sb.length() > 0) sb.append(',');
            sb.append(p == null ? "null" : p.getSimpleName());
        }
        return sb.toString();
    }

    // ==================== 发送转换 ====================

    private static void handleSend(XC_MethodHook.MethodHookParam param) {
        Object[] args = param.args;
        if (args == null || args.length == 0) return;

        String sig = "unknown";
        try {
            if (param.method instanceof Method) {
                sig = signature(((Method) param.method).getParameterTypes());
            }
        } catch (Throwable ignored) {
            AppLogger.logOnce(TAG, "probe", ignored);
        }

        // 动态定位 elements: 遍历全部 List 参数, 选"含 [标记] 文本"的那个
        int targetIdx = -1;
        List<Object> target = null;
        for (int i = 0; i < args.length; i++) {
            if (!(args[i] instanceof List)) continue;
            @SuppressWarnings("unchecked")
            List<Object> list = (List<Object>) args[i];
            for (Object el : list) {
                String t = extractText(el);
                if (t != null && t.indexOf('[') >= 0) {
                    targetIdx = i;
                    target = list;
                    break;
                }
            }
            if (targetIdx >= 0) break;
        }

        if (targetIdx < 0) {
            // 抓「QQ 原生面板发送」的表情元素结构: 用户用自带表情面板发一个表情时,
            // 这里会打印权威的 faceIndex/faceType/faceText/compatText 等字段值,
            // 用于对比我们构造的元素, 定位跨端显示不一致的协议差异。
            for (int i = 0; i < args.length; i++) {
                if (!(args[i] instanceof List)) continue;
                for (Object el : (List<?>) args[i]) {
                    String d = dumpFaceElementValues(el);
                    if (d != null) AppLogger.i(TAG, "原生表情元素结构: " + sig + " | " + d);
                    // 录制 QQ 自带面板发出的完整 FaceElement 结构, 供后续同 ID 发送 1:1 回放
                    QQMsgSender.captureNativeFaceTemplate(el);
                }
            }
            // 无标记的普通消息: 每个签名只记录一次, 附带元素结构诊断便于定位反射适配问题
            String key = "nomark#" + sig;
            if (sLoggedSignatures.add(key)) {
                StringBuilder sb = new StringBuilder("sendMsg 命中 (无 [标记] 文本, 正常放行): ").append(sig);
                for (int i = 0; i < args.length; i++) {
                    if (!(args[i] instanceof List)) continue;
                    @SuppressWarnings("unchecked")
                    List<Object> l = (List<Object>) args[i];
                    sb.append(" | args[").append(i).append("] size=").append(l.size());
                    if (!l.isEmpty()) {
                        Object first = l.get(0);
                        sb.append(" first=").append(first == null ? "null" : first.getClass().getName());
                        sb.append(" text=").append(String.valueOf(extractText(first)));
                        sb.append(" fields=").append(fieldNames(first));
                    }
                }
                AppLogger.i(TAG, sb.toString());
            }
            return;
        }

        AppLogger.i(TAG, "sendMsg 命中含 [标记] 文本: " + sig + " | elements@args[" + targetIdx + "]");

        // 作用域: 私聊(C2C=1) 与群聊(GROUP=2) 均转换 (读取失败放行转换)
        if (!isSupportedChat(args[0])) {
            AppLogger.i(TAG, "非私聊/群聊会话, 跳过转换");
            return;
        }

        // 开关守卫
        Context ctx = MainHook.getAppContext();
        if (ctx == null) {
            AppLogger.i(TAG, "Context 未就绪, 跳过转换");
            return;
        }
        if (!RemoteConfigHelper.isModuleEnabled(ctx)
                || !RemoteConfigHelper.isFeatureEnabled(ctx, FacePanelHook.KEY, true)) {
            AppLogger.i(TAG, "模块/功能开关关闭, 跳过转换");
            return;
        }

        Map<String, Integer> nameToId = FaceMetaStore.getNameToIdMap();
        // 用户本次从面板插入的标记优先级最高 (避免落盘 meta 在 QQ 进程读取失败导致转换丢失)
        nameToId.putAll(sPendingTokens);
        if (nameToId.isEmpty()) {
            AppLogger.i(TAG, "表情名称表为空, 跳过转换");
            return;
        }

        ClassLoader cl = MainHook.getClassLoader();
        if (cl == null) return;

        List<Object> rebuilt = new ArrayList<>(target.size() + 4);
        boolean changed = false;
        for (Object el : target) {
            String text = extractText(el);
            if (text != null && text.indexOf('[') >= 0) {
                List<Object> parts = parseAndBuild(cl, text, nameToId);
                if (parts != null && !parts.isEmpty()) {
                    rebuilt.addAll(parts);
                    changed = true;
                    continue;
                }
            }
            rebuilt.add(el);
        }

        if (!changed) {
            AppLogger.i(TAG, "标记未匹配任何官方表情名, 保持原文本 (名称表 " + nameToId.size() + " 条)");
            return;
        }

        // 关键: 替换参数引用而非原地修改 (QQ Kotlin 常用不可变 List, clear/addAll 会抛异常)
        Object replacement = new ArrayList<>(rebuilt);
        param.args[targetIdx] = replacement;
        AppLogger.i(TAG, "转换完成: " + target.size() + " 个元素 → " + rebuilt.size()
                + " 个元素 (已替换 args[" + targetIdx + "])");
    }

    /**
     * 解析文本中的标记并构建元素序列; 无有效标记时返回 null (保持原元素)
     */
    private static List<Object> parseAndBuild(ClassLoader cl, String text, Map<String, Integer> nameToId) {
        Matcher m = TOKEN_PATTERN.matcher(text);
        List<Object> parts = null;
        int last = 0;
        while (m.find()) {
            String name = m.group(1);
            Integer id = nameToId.get(cleanName(name));
            if (id == null) continue;

            if (parts == null) parts = new ArrayList<>(4);
            String before = text.substring(last, m.start());
            if (!before.isEmpty()) {
                Object tEl = QQMsgSender.buildTextMsgElement(cl, before);
                if (tEl != null) parts.add(tEl);
            }
            // faceType 传 -1 = 由 QQ 本地表情配置 / 原生模板自动决定 (超级表情需 faceType=3)
            Object fEl = QQMsgSender.buildFaceMsgElement(cl, id, -1, name);
            if (fEl != null) {
                parts.add(fEl);
                AppLogger.i(TAG, "标记 [" + name + "] → FaceElement(id=" + id + ")");
            } else {
                AppLogger.e(TAG, "FaceElement 构建失败 (id=" + id + ", name=" + name + "), 整体回退", null);
                return null;
            }
            last = m.end();
        }
        if (parts == null) return null;
        String tail = text.substring(last);
        if (!tail.isEmpty()) {
            Object tEl = QQMsgSender.buildTextMsgElement(cl, tail);
            if (tEl != null) parts.add(tEl);
        }
        return parts;
    }

    /**
     * 记录用户刚从浮窗插入的 [表情名] 标记 (发送时优先据此转换, 不依赖文件读取)
     */
    public static void notePendingToken(int faceId, String faceName) {
        String key = cleanName(faceName);
        if (key.isEmpty() || faceId < 0) return;
        if (sPendingTokens.size() > 128) sPendingTokens.clear();
        sPendingTokens.put(key, faceId);
        AppLogger.i(TAG, "登记待转换标记 [" + faceName + "] → id=" + faceId);
    }

    private static String cleanName(String s) {
        return s == null ? "" : s.replaceAll("\\s+", "").replace("　", "");
    }

    // ==================== 自适应反射读取 ====================

    /**
     * MsgElement → 文本内容。
     * 自适应策略: 只读取"文本容器"字段 (字段名含 text) 中的 String 内容,
     * 或元素自身字段名含 content 的 String 字段; 表情/图片元素不会被误判。
     */
    private static String extractText(Object el) {
        if (el == null) return null;
        Class<?> cls = el.getClass();
        Field[] fields = sFieldCache.get(cls);
        if (fields == null) {
            fields = collectFields(cls);
            sFieldCache.put(cls, fields);
        }
        for (Field f : fields) {
            try {
                String fn = f.getName().toLowerCase();
                Class<?> ft = f.getType();
                if (ft == String.class) {
                    if (fn.contains("content") || fn.contains("text")) {
                        Object v = f.get(el);
                        if (v instanceof String) return (String) v;
                    }
                    continue;
                }
                if (ft.isPrimitive() || !fn.contains("text")) continue;
                // textElement / text 容器对象
                Object holder = f.get(el);
                if (holder != null) {
                    String s = readStringContent(holder);
                    if (s != null) return s;
                }
            } catch (Throwable ignored) {
                AppLogger.logOnce(TAG, "probe", ignored);
            }
        }
        // 兜底: 协议类字段名被混淆时, 遍历其余对象字段尝试提取文本;
        // 排除表情/图片/商城/回复等非文本容器 (误读文本不含 [ 时不会影响转换结果)
        for (Field f : fields) {
            try {
                Class<?> ft = f.getType();
                if (ft.isPrimitive() || ft == String.class) continue;
                if (List.class.isAssignableFrom(ft) || Map.class.isAssignableFrom(ft)) continue;
                String fn = f.getName().toLowerCase();
                if (fn.contains("face") || fn.contains("pic") || fn.contains("market")
                        || fn.contains("reply") || fn.contains("attr") || fn.contains("gray")) continue;
                Object holder = f.get(el);
                if (holder == null) continue;
                String s = readStringContent(holder);
                if (s != null && !s.isEmpty()) return s;
            } catch (Throwable ignored) {
                AppLogger.logOnce(TAG, "probe", ignored);
            }
        }
        return null;
    }

    private static String readStringContent(Object holder) {
        Class<?> hc = holder.getClass();
        Field[] fields = sFieldCache.get(hc);
        if (fields == null) {
            fields = collectFields(hc);
            sFieldCache.put(hc, fields);
        }
        String fallback = null;
        for (Field f : fields) {
            if (f.getType() != String.class) continue;
            try {
                Object v = f.get(holder);
                if (!(v instanceof String) || ((String) v).isEmpty()) continue;
                String fn = f.getName().toLowerCase();
                // content / text 命名字段优先, 其余 String 字段仅作兜底
                if (fn.contains("content") || fn.contains("text")) return (String) v;
                if (fallback == null) fallback = (String) v;
            } catch (Throwable ignored) {
                AppLogger.logOnce(TAG, "probe", ignored);
            }
        }
        return fallback;
    }

    private static Field[] collectFields(Class<?> cls) {
        List<Field> out = new ArrayList<>();
        Class<?> cur = cls;
        while (cur != null && cur != Object.class) {
            try {
                for (Field f : cur.getDeclaredFields()) {
                    if (!Modifier.isStatic(f.getModifiers())) out.add(f);
                }
            } catch (Throwable ignored) {
                AppLogger.logOnce(TAG, "probe", ignored);
            }
            cur = cur.getSuperclass();
        }
        for (Field f : out) {
            try {
                f.setAccessible(true);
            } catch (Throwable ignored) {
                AppLogger.logOnce(TAG, "probe", ignored);
            }
        }
        return out.toArray(new Field[0]);
    }

    /** 打印 MsgElement 内 FaceElement 的全部基础字段值 (抓 QQ 原生发送结构) */
    private static String dumpFaceElementValues(Object el) {
        if (el == null) return null;
        try {
            Field[] elFields = sFieldCache.get(el.getClass());
            if (elFields == null) {
                elFields = collectFields(el.getClass());
                sFieldCache.put(el.getClass(), elFields);
            }
            Object fe = null;
            for (Field f : elFields) {
                if ("faceElement".equals(f.getName())) {
                    fe = f.get(el);
                    break;
                }
            }
            if (fe == null) return null;
            Field[] ffs = sFieldCache.get(fe.getClass());
            if (ffs == null) {
                ffs = collectFields(fe.getClass());
                sFieldCache.put(fe.getClass(), ffs);
            }
            StringBuilder sb = new StringBuilder("{");
            for (Field f : ffs) {
                Object v = f.get(fe);
                if (v == null) continue;
                if (!(v instanceof Number || v instanceof CharSequence || v instanceof Boolean)) continue;
                if (sb.length() > 1) sb.append(',');
                sb.append(f.getName()).append('=').append(v);
            }
            return sb.append('}').toString();
        } catch (Throwable t) {
            return null;
        }
    }

    private static String fieldNames(Object obj) {
        if (obj == null) return "[]";
        Field[] fields = sFieldCache.get(obj.getClass());
        if (fields == null) {
            fields = collectFields(obj.getClass());
            sFieldCache.put(obj.getClass(), fields);
        }
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < Math.min(fields.length, 14); i++) {
            if (i > 0) sb.append(',');
            sb.append(fields[i].getName()).append(':').append(fields[i].getType().getSimpleName());
        }
        return sb.append(']').toString();
    }

    /**
     * Contact.chatType 会话类型判定: 私聊(1)/群聊(2) 放行转换。
     * 非 Contact 对象 (如 CppProxy 入口的 long 参数) 或字段读取失败时返回 true 放行,
     * 避免误伤内核层发送链路。
     */
    private static boolean isSupportedChat(Object contact) {
        if (contact == null) return true;
        try {
            Field[] fields = sFieldCache.get(contact.getClass());
            if (fields == null) {
                fields = collectFields(contact.getClass());
                sFieldCache.put(contact.getClass(), fields);
            }
            for (Field f : fields) {
                if (!f.getName().toLowerCase().contains("chattype")) continue;
                Object v = f.get(contact);
                if (v instanceof Number) {
                    int type = ((Number) v).intValue();
                    return type == QQConstants.CHAT_TYPE_C2C
                            || type == QQConstants.CHAT_TYPE_GROUP;
                }
            }
        } catch (Throwable ignored) {
            AppLogger.logOnce(TAG, "probe", ignored);
        }
        return true;
    }
}
