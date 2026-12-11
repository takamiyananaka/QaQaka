package com.emoji.reactor.feature.impl;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;

import com.emoji.reactor.R;
import com.emoji.reactor.feature.BaseFeature;
import com.emoji.reactor.feature.helper.BubbleBadgeHelper;
import com.emoji.reactor.hook.RemoteConfigHelper;
import com.emoji.reactor.hook.UidUinHelper;
import com.emoji.reactor.util.AppLogger;
import com.emoji.reactor.util.ProtoHelper;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.emoji.reactor.hook.MainHook;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 消息防撤回核心功能特征 (AntiRecallFeature)
 * 融合 QAuxiliary 与 TimTool / TCQT 业界权威方案：
 * 1. 核心闸门前置拦截：在 MSF 网络总闸门 (IQQNTWrapperSession$CppProxy#onMsfPush) 捕获撤回数据包
 * 2. 虚假序号篡改法 (Rewrite MsgSeq to 1)：将推送包中的目标撤回序号篡改为 1，并放行给 C++ NT 内核。
 *    C++ 正常响应网络状态，但在本地 SQLite 中寻找 msgSeq=1 查无此人，绝对不执行删库，消息完好保留在本地！
 * 3. 监听器双重短路：同步短路 IKernelMsgListener#onMsgRecall 与 onMsgDelete
 * 4. 气泡视觉胶囊徽标：在聊天气泡内容顶端优雅挂载红底白字「已撤回」胶囊标签，静默拦截零弹窗打扰
 */
public class AntiRecallFeature extends BaseFeature {

    public static final String KEY = "feature_anti_recall";
    private static final String TAG = "AntiRecallFeature";
    private static final int MAX_TRACKED_SEQS = 4096;
    private static final int MAX_PERSISTED_GRAY_TIP_KEYS = 2000;
    private static final String PREFS_DEDUP = "qaqaka_anti_recall_dedup";
    private static final String PREF_KEY_GRAY_TIPS = "injected_gray_tips_v1";
    private static final String EXTRA_INFO_SYNC_RESULTS = "qaqaka_info_sync_results";
    private static final String EXTRA_INFO_SYNC_SESSION = "qaqaka_info_sync_session";
    private static final long INFO_SYNC_RECHECK_DELAY_MS = 200L;

    public static final Set<RecallKey> recalledKeys = createLruKeySet(MAX_TRACKED_SEQS);
    private static final Set<String> injectedGrayTipKeys = createLruStringSet(MAX_PERSISTED_GRAY_TIP_KEYS);
    private static volatile boolean sGrayTipDedupLoaded = false;
    private static final Set<Class<?>> hookedListenerClasses = Collections.synchronizedSet(new HashSet<>());
    private static volatile Handler sMainHandler;

    private static Handler getMainHandler() {
        Handler h = sMainHandler;
        if (h == null) {
            synchronized (AntiRecallFeature.class) {
                h = sMainHandler;
                if (h == null) {
                    h = new Handler(Looper.getMainLooper());
                    sMainHandler = h;
                }
            }
        }
        return h;
    }

    public static final class RecallKey {
        public final int chatType;
        public final String peerUid;
        public final long msgSeq;

        public RecallKey(int chatType, String peerUid, long msgSeq) {
            this.chatType = chatType;
            this.peerUid = peerUid != null ? peerUid.trim() : "";
            this.msgSeq = msgSeq;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof RecallKey)) return false;
            RecallKey that = (RecallKey) o;
            return chatType == that.chatType
                    && msgSeq == that.msgSeq
                    && peerUid.equals(that.peerUid);
        }

        @Override
        public int hashCode() {
            int result = chatType;
            result = 31 * result + peerUid.hashCode();
            result = 31 * result + (int) (msgSeq ^ (msgSeq >>> 32));
            return result;
        }

        @Override
        public String toString() {
            return "RecallKey{chatType=" + chatType + ", peerUid='" + peerUid + "', msgSeq=" + msgSeq + '}';
        }
    }

    private static Set<RecallKey> createLruKeySet(final int maxEntries) {
        Map<RecallKey, Boolean> map = Collections.synchronizedMap(new LinkedHashMap<RecallKey, Boolean>(128, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<RecallKey, Boolean> eldest) {
                return size() > maxEntries;
            }
        });
        return Collections.newSetFromMap(map);
    }

    private static Set<String> createLruStringSet(final int maxEntries) {
        Map<String, Boolean> map = Collections.synchronizedMap(new LinkedHashMap<String, Boolean>(256, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                return size() > maxEntries;
            }
        });
        return Collections.newSetFromMap(map);
    }

    private static void ensureGrayTipDedupLoaded() {
        if (sGrayTipDedupLoaded) return;
        synchronized (injectedGrayTipKeys) {
            if (sGrayTipDedupLoaded) return;
            try {
                Context ctx = MainHook.getAppContext();
                if (ctx != null) {
                    SharedPreferences sp = ctx.getSharedPreferences(PREFS_DEDUP, Context.MODE_PRIVATE);
                    String raw = sp.getString(PREF_KEY_GRAY_TIPS, "");
                    if (raw != null && !raw.isEmpty()) {
                        for (String item : raw.split("\n")) {
                            String trimmed = item.trim();
                            if (!trimmed.isEmpty()) {
                                injectedGrayTipKeys.add(trimmed);
                            }
                        }
                    }
                    sGrayTipDedupLoaded = true;
                }
            } catch (Exception e) {
                AppLogger.d(TAG, "加载灰条去重缓存跳过: " + e.getMessage());
            }
        }
    }

    public static boolean isGrayTipAlreadyInjected(int chatType, String peerUid, long msgSeq) {
        if (msgSeq <= 1) return true;
        String safeUid = peerUid != null ? peerUid.trim() : "";
        if (safeUid.isEmpty()) return true;
        ensureGrayTipDedupLoaded();
        return injectedGrayTipKeys.contains(chatType + ":" + safeUid + ":" + msgSeq);
    }

    public static boolean markGrayTipInjectedIfNew(int chatType, String peerUid, long msgSeq) {
        if (msgSeq <= 1) return false;
        String safeUid = peerUid != null ? peerUid.trim() : "";
        if (safeUid.isEmpty()) return false;
        ensureGrayTipDedupLoaded();
        String key = chatType + ":" + safeUid + ":" + msgSeq;
        boolean isNew;
        String snapshot = null;
        synchronized (injectedGrayTipKeys) {
            if (injectedGrayTipKeys.contains(key)) {
                return false;
            }
            injectedGrayTipKeys.add(key);
            isNew = true;
            StringBuilder sb = new StringBuilder(injectedGrayTipKeys.size() * 24);
            for (String k : injectedGrayTipKeys) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(k);
            }
            snapshot = sb.toString();
        }
        if (isNew && snapshot != null) {
            try {
                Context ctx = MainHook.getAppContext();
                if (ctx != null) {
                    ctx.getSharedPreferences(PREFS_DEDUP, Context.MODE_PRIVATE)
                            .edit()
                            .putString(PREF_KEY_GRAY_TIPS, snapshot)
                            .apply();
                }
            } catch (Exception e) {
                AppLogger.d(TAG, "持久化灰条去重缓存跳过: " + e.getMessage());
            }
        }
        return true;
    }

    @Override
    public String getKey() {
        return KEY;
    }

    @Override
    public int getTitleRes() {
        return R.string.feature_anti_recall_title;
    }

    @Override
    public int getDescRes() {
        return R.string.feature_anti_recall_desc;
    }

    @Override
    public boolean isDefaultEnabled() {
        return true;
    }

    public static boolean isEnabledRuntime() {
        return RemoteConfigHelper.isModuleEnabled() && RemoteConfigHelper.isFeatureEnabled(KEY, true);
    }

    public static boolean isRecalled(int chatType, String peerUid, long msgSeq) {
        if (!isEnabledRuntime()) return false;
        if (msgSeq <= 1) return false;
        String safeUid = peerUid != null ? peerUid.trim() : "";
        if (chatType == 0 && safeUid.isEmpty()) {
            return false;
        }
        if (recalledKeys.contains(new RecallKey(chatType, safeUid, msgSeq))) {
            return true;
        }
        if (chatType == 1 && !safeUid.isEmpty()) {
            if (safeUid.contains("u_")) {
                String mappedUin = UidUinHelper.getUinFromUid(safeUid);
                if (mappedUin != null && !mappedUin.isEmpty() && !mappedUin.equals(safeUid)) {
                    if (recalledKeys.contains(new RecallKey(1, mappedUin, msgSeq))) {
                        recalledKeys.add(new RecallKey(1, safeUid, msgSeq));
                        return true;
                    }
                }
            } else if (UidUinHelper.isDigits(safeUid)) {
                String mappedUid = UidUinHelper.getUidFromUin(safeUid);
                if (mappedUid != null && !mappedUid.isEmpty() && !mappedUid.equals(safeUid)) {
                    if (recalledKeys.contains(new RecallKey(1, mappedUid, msgSeq))) {
                        recalledKeys.add(new RecallKey(1, safeUid, msgSeq));
                        return true;
                    }
                }
            }
        }
        return false;
    }

    public static void markRecalled(int chatType, String peerUid, long msgSeq) {
        if (msgSeq <= 1) return;
        String safeUid = peerUid != null ? peerUid.trim() : "";
        if (chatType == 0 && safeUid.isEmpty()) {
            return;
        }
        recalledKeys.add(new RecallKey(chatType, safeUid, msgSeq));

        if (chatType == 1 && !safeUid.isEmpty()) {
            if (UidUinHelper.isDigits(safeUid)) {
                String mappedUid = UidUinHelper.getUidFromUin(safeUid);
                if (mappedUid != null && !mappedUid.isEmpty() && !mappedUid.equals(safeUid)) {
                    recalledKeys.add(new RecallKey(1, mappedUid, msgSeq));
                    AppLogger.d(TAG, "markRecalled 双键入库 (UIN->UID): " + safeUid + " <=> " + mappedUid + ", seq=" + msgSeq);
                }
            } else if (safeUid.contains("u_")) {
                String mappedUin = UidUinHelper.getUinFromUid(safeUid);
                if (mappedUin != null && !mappedUin.isEmpty() && !mappedUin.equals(safeUid)) {
                    recalledKeys.add(new RecallKey(1, mappedUin, msgSeq));
                    AppLogger.d(TAG, "markRecalled 双键入库 (UID->UIN): " + safeUid + " <=> " + mappedUin + ", seq=" + msgSeq);
                }
            }
        }
    }

    @Override
    public void onInit(ClassLoader cl) throws Throwable {
        UidUinHelper.init(cl);
        hookMsfPushGate(cl);
        hookKernelMsgListenerRegistration(cl);
        hookBubbleMsgItemVB(cl);
        hookAioMsgItem(cl);
    }

    /**
     * 防线 1：拦截 MSF 网络推送总闸门 (IQQNTWrapperSession$CppProxy#onMsfPush)
     * 同时接管 MsgPush (单条实时推送) 与 InfoSyncPush (同步批次推送)
     */
    private void hookMsfPushGate(ClassLoader cl) {
        try {
            Class<?> cppProxyClass = XposedHelpers.findClassIfExists(
                    "com.tencent.qqnt.kernel.nativeinterface.IQQNTWrapperSession$CppProxy", cl);
            if (cppProxyClass == null) {
                cppProxyClass = XposedHelpers.findClassIfExists(
                        "com.tencent.qqnt.kernel.nativeinterface.IQQNTWrapperSession", cl);
            }
            if (cppProxyClass == null) return;

            int hookedCount = 0;
            for (Method m : cppProxyClass.getDeclaredMethods()) {
                if ("onMsfPush".equals(m.getName())) {
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                            if (!isEnabledRuntime()) return;
                            if (param == null || param.args == null || param.args.length < 2) return;

                            String cmd = param.args[0] instanceof String ? (String) param.args[0] : "";
                            byte[] protoBuf = param.args[1] instanceof byte[] ? (byte[]) param.args[1] : null;

                            if (protoBuf == null || protoBuf.length < 5) return;

                            // 1. 处理在线单条/批量推送 (MsgPush)
                            // 单一真实源原则 [P0-03]：在线撤回仅篡改 seq=1 阻断删库，绝对不调用手动补灰条接口，放行内核自发原生灰条
                            if ("trpc.msg.olpush.OlPushService.MsgPush".equals(cmd) || cmd.contains("MsgPush")) {
                                List<RewriteResult> results = new ArrayList<>(4);
                                byte[] rewritten = rewriteMsgPush(protoBuf, results);
                                if (rewritten != null && !results.isEmpty()) {
                                    param.args[1] = rewritten;
                                    for (RewriteResult res : results) {
                                        for (Long targetSeq : res.realSeqs) {
                                            if (targetSeq == null || targetSeq <= 1) continue;
                                            markRecalled(res.chatType, res.peerUid, targetSeq);
                                            AppLogger.i(TAG, "【在线防撤回成功】已篡改 " + res.desc + " 撤回包序号为1! 真实被撤回 chatType="
                                                    + res.chatType + ", peerUid=" + res.peerUid + ", Seq=" + targetSeq);
                                            final long fSeq = targetSeq;
                                            final int cType = res.chatType;
                                            final String pUid = res.peerUid;
                                            if (!pUid.isEmpty()) {
                                                getMainHandler().post(() -> BubbleBadgeHelper.notifyMessageRecalledRealtime(cType, pUid, fSeq));
                                            }
                                        }
                                    }
                                }
                            }
                            // 2. 处理同步批次推送 (InfoSyncPush)
                            // 单一真实源原则 [P0-03]：后台同步由模块物理剔除撤回指令(Drop)阻断删库，内核零感知不会生成灰条，
                            // 改为在 afterHookedMethod（内核处理同批次新消息后）精准补录单条灰条，且绝不静默吞没撤回提示
                            else if ("trpc.msg.register_proxy.RegisterProxy.InfoSyncPush".equals(cmd) || cmd.contains("InfoSyncPush")) {
                                List<RewriteResult> results = new ArrayList<>(4);
                                byte[] rewritten = rewriteInfoSyncPush(protoBuf, results);
                                if (rewritten != null && !results.isEmpty()) {
                                    param.args[1] = rewritten;
                                    for (RewriteResult res : results) {
                                        for (Long targetSeq : res.realSeqs) {
                                            if (targetSeq == null || targetSeq <= 1) continue;
                                            markRecalled(res.chatType, res.peerUid, targetSeq);
                                            AppLogger.i(TAG, "【后台同步防撤回成功】已剔除同步批次 " + res.desc + " 撤回记录! chatType="
                                                    + res.chatType + ", peerUid=" + res.peerUid + ", Seq=" + targetSeq);
                                        }
                                    }
                                    param.setObjectExtra(EXTRA_INFO_SYNC_RESULTS, results);
                                    param.setObjectExtra(EXTRA_INFO_SYNC_SESSION, param.thisObject);
                                }
                            }
                        }

                        @Override
                        protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                            if (param == null || param.hasThrowable() || !isEnabledRuntime()) return;
                            Object extra = param.getObjectExtra(EXTRA_INFO_SYNC_RESULTS);
                            if (!(extra instanceof List)) return;
                            Object sessionObj = param.getObjectExtra(EXTRA_INFO_SYNC_SESSION);
                            if (sessionObj == null) sessionObj = param.thisObject;
                            List<?> rawList = (List<?>) extra;
                            for (Object item : rawList) {
                                if (!(item instanceof RewriteResult)) continue;
                                RewriteResult res = (RewriteResult) item;
                                for (Long targetSeq : res.realSeqs) {
                                    if (targetSeq == null || targetSeq <= 1) continue;
                                    final long fSeq = targetSeq;
                                    final int cType = res.chatType;
                                    final String pUid = res.peerUid;
                                    if (!isGrayTipAlreadyInjected(cType, pUid, fSeq)) {
                                        injectLocalRecallGrayTip(sessionObj, cType, pUid, fSeq);
                                    }
                                    if (!pUid.isEmpty()) {
                                        getMainHandler().post(() -> BubbleBadgeHelper.notifyMessageRecalledRealtime(cType, pUid, fSeq));
                                    }
                                }
                            }
                        }
                    });
                    hookedCount++;
                }
            }
            AppLogger.i(TAG, "已成功在 IQQNTWrapperSession 挂载 MSF Push 网络总闸门探针 (方法数: " + hookedCount + ")！");

        } catch (Throwable t) {
            AppLogger.e(TAG, "hookMsfPushGate 异常", t);
        }
    }

    /**
     * 防线 2：拦截 IKernelMsgListener 回调作为次级防护 (支持字符串与数字 Seq 转换)
     */
    private void hookKernelMsgListenerRegistration(ClassLoader cl) {
        String[] targetClasses = {
                "com.tencent.qqnt.kernel.nativeinterface.IKernelMsgService$CppProxy",
                "com.tencent.qqnt.kernel.nativeinterface.IKernelMsgService",
                "com.tencent.qqnt.msg.api.impl.MsgServiceImpl"
        };

        for (String className : targetClasses) {
            try {
                Class<?> clazz = XposedHelpers.findClassIfExists(className, cl);
                if (clazz == null) continue;

                for (Method m : clazz.getDeclaredMethods()) {
                    String mName = m.getName();
                    if (mName.contains("addKernelMsgListener") || mName.contains("addMsgListener")) {
                        XposedBridge.hookMethod(m, new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                                if (param.args == null || param.args.length == 0) return;
                                Object listenerObj = param.args[param.args.length - 1];
                                if (listenerObj != null) {
                                    hookListenerInstance(listenerObj);
                                }
                            }
                        });
                    }
                }
            } catch (Exception e) {
                AppLogger.d(TAG, "hookMsgService 监听器安全跳过: " + e.getMessage());
            }
        }
    }

    private void hookListenerInstance(Object listener) {
        if (listener == null) return;
        Class<?> listenerClass = listener.getClass();
        if (!hookedListenerClasses.add(listenerClass)) return;

        try {
            for (Method m : listenerClass.getDeclaredMethods()) {
                if ("onMsgRecall".equals(m.getName())) {
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                            if (!isEnabledRuntime()) return;
                            if (param.args == null || param.args.length < 3) return;
                            long msgSeq = 0L;
                            if (param.args[2] instanceof Number) {
                                msgSeq = ((Number) param.args[2]).longValue();
                            } else if (param.args[2] != null) {
                                try {
                                    msgSeq = Long.parseLong(param.args[2].toString().trim());
                                } catch (Exception e) {
                                    AppLogger.d(TAG, "parse msgSeq 失败: " + e.getMessage());
                                }
                            }
                            if (msgSeq > 1) {
                                int chatType = 0;
                                String peerUid = "";
                                if (param.args[0] instanceof Number) {
                                    chatType = ((Number) param.args[0]).intValue();
                                }
                                if (param.args[1] != null) {
                                    peerUid = param.args[1].toString().trim();
                                }
                                markRecalled(chatType, peerUid, msgSeq);
                                // [P0-01, P0-03] 坚决不执行 param.setResult(null) 盲目吞噬！
                                // 放行内核派发的正常事件流程，使原生 RevokeGrayTipsComponent 正常渲染撤回提示
                                AppLogger.i(TAG, "【监听器切面感知】放行 onMsgRecall 原生灰条派发，chatType=" + chatType + ", peerUid=" + peerUid + ", msgSeq=" + msgSeq);

                                final long targetSeq = msgSeq;
                                final int finalChatType = chatType;
                                final String finalPeerUid = peerUid;
                                getMainHandler().post(() -> BubbleBadgeHelper.notifyMessageRecalledRealtime(finalChatType, finalPeerUid, targetSeq));
                            }
                        }
                    });
                }
            }
        } catch (Exception e) {
            AppLogger.d(TAG, "hookListenerInstance 安全跳过: " + e.getMessage());
        }
    }

    /**
     * 防线 3A (核心 UI 切面)：Hook AIOBubbleMsgItemVB.P 与 handleUIState (MVI)
     */
    private void hookBubbleMsgItemVB(ClassLoader cl) {
        try {
            Class<?> bubbleVbClass = XposedHelpers.findClassIfExists(
                    "com.tencent.mobileqq.aio.msglist.holder.AIOBubbleMsgItemVB", cl);
            Class<?> aioMsgItemClass = XposedHelpers.findClassIfExists(
                    "com.tencent.mobileqq.aio.msg.AIOMsgItem", cl);

            if (bubbleVbClass != null) {
                if (aioMsgItemClass != null) {
                    Method pMethod = XposedHelpers.findMethodExactIfExists(bubbleVbClass, "P", aioMsgItemClass);
                    if (pMethod != null) {
                        XposedBridge.hookMethod(pMethod, new XC_MethodHook() {
                            @Override
                            protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                                if (param.args == null || param.args.length == 0 || param.args[0] == null) return;
                                try {
                                    View rootView = (View) XposedHelpers.getObjectField(param.thisObject, "e");
                                    if (rootView instanceof ViewGroup) {
                                        boolean moduleOn = RemoteConfigHelper.isModuleEnabled();
                                        boolean anyBadgeOn = moduleOn && (AntiRecallFeature.isEnabledRuntime() || FlashPicFeature.isEnabledRuntime());
                                        if (!anyBadgeOn) {
                                            BubbleBadgeHelper.hideBadges((ViewGroup) rootView);
                                            return;
                                        }
                                        Object aioMsgItem = param.args[0];
                                        Object msgRecord = XposedHelpers.callMethod(aioMsgItem, "getMsgRecord");
                                        if (msgRecord != null) {
                                            BubbleBadgeHelper.onBindMessageView((ViewGroup) rootView, msgRecord);
                                        }
                                    }
                                } catch (Throwable t) {
                                    AppLogger.d(TAG, "BubbleMsgItemVB.P hook 执行异常: " + t.getMessage());
                                }
                            }
                        });
                        AppLogger.i(TAG, "已成功挂载 AIOBubbleMsgItemVB.P 气泡胶囊徽标渲染探针！");
                    }
                }

                // 挂载 handleUIState MVI 状态刷新回调 (TCQT 业界标准)
                for (Method m : bubbleVbClass.getDeclaredMethods()) {
                    if ("handleUIState".equals(m.getName()) && m.getParameterTypes().length == 1) {
                        XposedBridge.hookMethod(m, new XC_MethodHook() {
                            @Override
                            protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                                Object state = param.args[0];
                                if (state == null) return;
                                if (state.getClass().getName().contains("AIOMsgItemState")) {
                                    try {
                                        View rootView = (View) XposedHelpers.getObjectField(param.thisObject, "e");
                                        if (rootView instanceof ViewGroup) {
                                            boolean moduleOn = RemoteConfigHelper.isModuleEnabled();
                                            boolean anyBadgeOn = moduleOn && (AntiRecallFeature.isEnabledRuntime() || FlashPicFeature.isEnabledRuntime());
                                            if (!anyBadgeOn) {
                                                BubbleBadgeHelper.hideBadges((ViewGroup) rootView);
                                                return;
                                            }
                                            Object aioMsgItem = null;
                                            try {
                                                aioMsgItem = XposedHelpers.getObjectField(param.thisObject, "m");
                                            } catch (Exception e) {
                                                AppLogger.d(TAG, "获取字段m安全跳过: " + e.getMessage());
                                            }
                                            if (aioMsgItem == null) {
                                                for (Field f : state.getClass().getDeclaredFields()) {
                                                    f.setAccessible(true);
                                                    Object val = f.get(state);
                                                    if (val != null && val.getClass().getName().contains("AIOMsgItem")) {
                                                        aioMsgItem = val;
                                                        break;
                                                    }
                                                }
                                            }
                                            if (aioMsgItem != null) {
                                                Object msgRecord = XposedHelpers.callMethod(aioMsgItem, "getMsgRecord");
                                                if (msgRecord != null) {
                                                    BubbleBadgeHelper.onBindMessageView((ViewGroup) rootView, msgRecord);
                                                }
                                            }
                                        }
                                    } catch (Exception e) {
                                        AppLogger.d(TAG, "handleUIState 刷新徽标安全跳过: " + e.getMessage());
                                    }
                                }
                            }
                        });
                        AppLogger.i(TAG, "已成功挂载 AIOBubbleMsgItemVB#handleUIState 动态徽标刷新探针！");
                        break;
                    }
                }
            }
        } catch (Throwable t) {
            AppLogger.e(TAG, "hookBubbleMsgItemVB 异常", t);
        }
    }

    /**
     * 防线 3B：BaseContentComponent (A1/R0/V0) 真实内容组件高精度挂载
     */
    private void hookAioMsgItem(ClassLoader cl) {
        try {
            Class<?> baseHolderClass = XposedHelpers.findClassIfExists(
                    "com.tencent.mobileqq.aio.msglist.holder.component.BaseContentComponent", cl);

            if (baseHolderClass != null) {
                int hookedCount = 0;
                for (Method m : baseHolderClass.getDeclaredMethods()) {
                    String mName = m.getName();
                    if ("A1".equals(mName) || "R0".equals(mName) || "V0".equals(mName)) {
                        XposedBridge.hookMethod(m, new XC_MethodHook() {
                            @Override
                            protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                                try {
                                    boolean moduleOn = RemoteConfigHelper.isModuleEnabled();
                                boolean anyBadgeOn = moduleOn && (AntiRecallFeature.isEnabledRuntime() || FlashPicFeature.isEnabledRuntime());
                                if (!anyBadgeOn) return;
                                if (param.args == null || param.args.length == 0) return;

                                Object aioMsgItem = null;
                                for (Object arg : param.args) {
                                    if (arg != null && (arg.getClass().getName().contains("AIOMsgItem") || arg.getClass().getName().contains("msglist.a"))) {
                                        aioMsgItem = arg;
                                        break;
                                    }
                                }
                                if (aioMsgItem == null) return;

                                Object msgRecord = null;
                                try {
                                    msgRecord = XposedHelpers.callMethod(aioMsgItem, "getMsgRecord");
                                } catch (Exception e) {
                                    AppLogger.d(TAG, "call getMsgRecord 安全跳过: " + e.getMessage());
                                }
                                if (msgRecord == null) return;

                                Object compObj = param.thisObject;
                                View compView = null;
                                try {
                                    compView = (View) XposedHelpers.callMethod(compObj, "B1");
                                } catch (Exception e) {
                                    AppLogger.d(TAG, "call B1 安全跳过: " + e.getMessage());
                                }
                                if (compView == null) {
                                    try {
                                        compView = (View) XposedHelpers.callMethod(compObj, "getHostView");
                                    } catch (Exception e) {
                                        AppLogger.d(TAG, "call getHostView 安全跳过: " + e.getMessage());
                                    }
                                }

                                if (compView != null) {
                                    Context compCtx = compView.getContext();
                                    int opvId = 0;
                                    try {
                                        opvId = compCtx.getResources().getIdentifier("opv", "id", "com.tencent.mobileqq");
                                    } catch (Exception e) {
                                        AppLogger.d(TAG, "get opv id 安全跳过: " + e.getMessage());
                                    }

                                    android.view.ViewParent cur = compView.getParent();
                                    View bubbleDirectChild = compView;
                                    ViewGroup targetRoot = null;
                                    View opvView = null;

                                    while (cur != null) {
                                        if (opvId != 0 && cur instanceof View && ((View) cur).getId() == opvId) {
                                            opvView = (View) cur;
                                        }
                                        if (cur.getParent() != null && cur.getParent().getClass().getName().contains("RecyclerView")) {
                                            if (cur instanceof ViewGroup) {
                                                targetRoot = (ViewGroup) cur;
                                            }
                                            break;
                                        }
                                        if (cur instanceof View) {
                                            bubbleDirectChild = (View) cur;
                                        }
                                        cur = cur.getParent();
                                    }

                                    View finalBubble = (opvView != null) ? opvView : bubbleDirectChild;
                                    if (targetRoot != null && finalBubble != null) {
                                        BubbleBadgeHelper.onBindComponentView(targetRoot, finalBubble, compView, msgRecord);
                                    }
                                }
                                } catch (Throwable t) {
                                    AppLogger.d(TAG, "hookAioMsgItem 执行异常: " + t.getMessage());
                                }
                            }
                        });
                        hookedCount++;
                    }
                }
                AppLogger.i(TAG, "已成功挂载 BaseContentComponent 消息内容组件探针 (方法数: " + hookedCount + ")！");
            }
        } catch (Throwable t) {
            AppLogger.e(TAG, "hookAioMsgItem 异常", t);
        }
    }

    public static class RewriteResult {
        public final byte[] newBytes;
        public final int chatType;
        public final String peerUid;
        public final List<Long> realSeqs;
        public final long realSeq; // 兼容单序号旧接口
        public final String desc;

        public RewriteResult(byte[] newBytes, int chatType, String peerUid, List<Long> realSeqs, String desc) {
            this.newBytes = newBytes;
            this.chatType = chatType;
            this.peerUid = peerUid != null ? peerUid : "";
            this.realSeqs = realSeqs != null ? Collections.unmodifiableList(new ArrayList<>(realSeqs)) : Collections.emptyList();
            this.realSeq = !this.realSeqs.isEmpty() ? this.realSeqs.get(0) : 0L;
            this.desc = desc;
        }

        public RewriteResult(byte[] newBytes, long realSeq, String desc) {
            this(newBytes, 0, "", realSeq > 0 ? Collections.singletonList(realSeq) : Collections.emptyList(), desc);
        }
    }

    /**
     * 行业公认标杆算法：精准重构 QQMessage 二进制 Protobuf 流，将撤回目标序号篡改为 1
     */
    public static RewriteResult rewriteQQMessage(byte[] qqMsgBytes) {
        try {
            List<ProtoHelper.ProtoField> qqMsgFields = ProtoHelper.parseFields(qqMsgBytes);
            if (qqMsgFields == null || qqMsgFields.isEmpty()) return null;

            int msgType = 0, msgSubType = 0, subSeq = 0;
            byte[] opInfo = null;
            int bodyFieldIndex = -1;

            ProtoHelper.ProtoField headField = null;
            ProtoHelper.ProtoField contentInfoField = null;

            for (int i = 0; i < qqMsgFields.size(); i++) {
                ProtoHelper.ProtoField f = qqMsgFields.get(i);
                if (f.fieldNumber == 1) { // messageHead
                    headField = f;
                } else if (f.fieldNumber == 2) { // messageContentInfo
                    contentInfoField = f;
                    List<ProtoHelper.ProtoField> cfList = ProtoHelper.parseFields(f.payload);
                    if (cfList != null) {
                        for (ProtoHelper.ProtoField cf : cfList) {
                            ProtoHelper.ProtoVarInt vi = ProtoHelper.readVarInt(cf.payload, 0);
                            if (vi != null) {
                                if (cf.fieldNumber == 1) msgType = (int) vi.value;
                                if (cf.fieldNumber == 2) msgSubType = (int) vi.value;
                                if (cf.fieldNumber == 3) subSeq = (int) vi.value;
                            }
                        }
                    }
                } else if (f.fieldNumber == 3) { // messageBody
                    bodyFieldIndex = i;
                    List<ProtoHelper.ProtoField> bfList = ProtoHelper.parseFields(f.payload);
                    if (bfList != null) {
                        for (ProtoHelper.ProtoField bf : bfList) {
                            if (bf.fieldNumber == 2) { // field 2: operationInfo
                                opInfo = bf.payload;
                                break;
                            }
                        }
                    }
                }
            }

            if (opInfo == null || bodyFieldIndex == -1) return null;

            boolean isGroupRecall = (msgType == com.emoji.reactor.util.QQMsgConstants.MSG_TYPE_GROUP_RECALL)
                    && (subSeq == com.emoji.reactor.util.QQMsgConstants.SUB_TYPE_GROUP_RECALL || msgSubType == com.emoji.reactor.util.QQMsgConstants.SUB_TYPE_GROUP_RECALL);
            boolean isC2CRecall = (msgType == com.emoji.reactor.util.QQMsgConstants.MSG_TYPE_C2C_RECALL)
                    && (subSeq == com.emoji.reactor.util.QQMsgConstants.SUB_TYPE_C2C_RECALL || msgSubType == com.emoji.reactor.util.QQMsgConstants.SUB_TYPE_C2C_RECALL);

            if (!isGroupRecall && !isC2CRecall) return null;

            byte[] newOpInfo = null;
            List<Long> realSeqs = new ArrayList<>(8);
            String desc = "";
            int chatType = 0;
            String peerUid = "";

            // 1. 群聊撤回: 自适应探测 QQ 路由头偏移（消除硬编码魔数 7 字节风险）
            if (isGroupRecall) {
                chatType = 2; // 群聊
                int groupOffset = findGroupRecallProtoOffset(opInfo);
                if (groupOffset >= 0 && groupOffset < opInfo.length) {
                    byte[] rawSec = new byte[opInfo.length - groupOffset];
                    System.arraycopy(opInfo, groupOffset, rawSec, 0, rawSec.length);
                    List<ProtoHelper.ProtoField> grFields = ProtoHelper.parseFields(rawSec);
                    if (grFields != null) {
                        boolean hasOriginalField37 = false;
                        List<ProtoHelper.ProtoField> newGrFields = new ArrayList<>(grFields.size());
                        for (ProtoHelper.ProtoField gf : grFields) {
                            if (gf.fieldNumber == 4 && gf.wireType == 0) { // group_code (uint32 / uint64)
                                ProtoHelper.ProtoVarInt gvi = ProtoHelper.readVarInt(gf.payload, 0);
                                if (gvi != null && gvi.value > 0) {
                                    peerUid = String.valueOf(gvi.value);
                                }
                                newGrFields.add(gf);
                            } else if (gf.fieldNumber == 37 && gf.wireType == 0) { // GroupRecallOperationInfo.msg_seq
                                hasOriginalField37 = true;
                                // field 37 仅将数值篡改为 1，严禁将其作为 realSeq！
                                newGrFields.add(new ProtoHelper.ProtoField(37, 0, ProtoHelper.encodeVarInt(1)));
                            } else if (gf.fieldNumber == 11 && gf.wireType == 2) { // msg_recall (info)
                                List<ProtoHelper.ProtoField> infoFields = ProtoHelper.parseFields(gf.payload);
                                if (infoFields != null) {
                                    List<ProtoHelper.ProtoField> newInfoFields = new ArrayList<>(infoFields.size());
                                    String operatorUid = "";
                                    for (ProtoHelper.ProtoField inf : infoFields) {
                                        if (inf.fieldNumber == 1 && inf.wireType == 2 && inf.payload != null) {
                                            operatorUid = new String(inf.payload).trim();
                                        }
                                    }
                                    if (isSelfAccountIdentifier(operatorUid)) {
                                        AppLogger.d(TAG, "检测到本人操作群撤回，放行不拦截: operatorUid=" + operatorUid);
                                        return null;
                                    }
                                    for (ProtoHelper.ProtoField inf : infoFields) {
                                        if (inf.fieldNumber == 3 && inf.wireType == 2) { // msg_info (repeated)
                                            List<ProtoHelper.ProtoField> miFields = ProtoHelper.parseFields(inf.payload);
                                            if (miFields != null) {
                                                List<ProtoHelper.ProtoField> newMiFields = new ArrayList<>(miFields.size());
                                                for (ProtoHelper.ProtoField mif : miFields) {
                                                    if (mif.fieldNumber == 1 && mif.wireType == 0) { // 真实的被撤回消息序列号 msg_seq!
                                                        ProtoHelper.ProtoVarInt mvi = ProtoHelper.readVarInt(mif.payload, 0);
                                                        if (mvi != null) {
                                                            if (mvi.value > 1L && mvi.value < 999999999999L) {
                                                                realSeqs.add(mvi.value);
                                                            }
                                                            newMiFields.add(new ProtoHelper.ProtoField(1, 0, ProtoHelper.encodeVarInt(1))); // 篡改为 1
                                                        } else {
                                                            newMiFields.add(mif);
                                                        }
                                                    } else {
                                                        newMiFields.add(mif);
                                                    }
                                                }
                                                newInfoFields.add(new ProtoHelper.ProtoField(3, 2, ProtoHelper.serializeFields(newMiFields)));
                                            } else {
                                                newInfoFields.add(inf);
                                            }
                                        } else {
                                            newInfoFields.add(inf);
                                        }
                                    }
                                    newGrFields.add(new ProtoHelper.ProtoField(11, 2, ProtoHelper.serializeFields(newInfoFields)));
                                } else {
                                    newGrFields.add(gf);
                                }
                            } else {
                                newGrFields.add(gf);
                            }
                        }
                        byte[] newSec = ProtoHelper.serializeFields(newGrFields);
                        newOpInfo = new byte[groupOffset + newSec.length];
                        System.arraycopy(opInfo, 0, newOpInfo, 0, groupOffset);
                        System.arraycopy(newSec, 0, newOpInfo, groupOffset, newSec.length);
                        // 同步更新 7 字节路由头末尾 2 字节大端序 Protobuf 长度，防止 C++ 内核越界读丢包吞灰条
                        if (groupOffset >= 2 && newSec.length <= 0xFFFF) {
                            int origHeaderLen = ((opInfo[groupOffset - 2] & 0xFF) << 8) | (opInfo[groupOffset - 1] & 0xFF);
                            if (origHeaderLen == rawSec.length) {
                                newOpInfo[groupOffset - 2] = (byte) ((newSec.length >>> 8) & 0xFF);
                                newOpInfo[groupOffset - 1] = (byte) (newSec.length & 0xFF);
                            }
                        }
                        desc = "群聊";

                        // 群撤回重写后深度自校验：field 11->3->1 必须全部改写为 1 且 !realSeqs.isEmpty()；若原包存在 field 37 则必须为 1
                        boolean verified = !realSeqs.isEmpty() && verifyGroupRecallSection(newSec, hasOriginalField37);
                        if (!verified) {
                            AppLogger.w(TAG, "群撤回重写自校验失败，放弃重写原样放行 (groupOffset=" + groupOffset + ")");
                            newOpInfo = null;
                            realSeqs.clear();
                        } else if (!peerUid.isEmpty()) {
                            boolean peerOk = peerUid.matches("\\d+") && Long.parseLong(peerUid) > 10000L;
                            if (!peerOk) {
                                AppLogger.w(TAG, "群撤回 group_code 不合法，清除 peerUid 防错标: " + peerUid);
                                peerUid = "";
                            }
                        }
                    }
                }
            }

            // 2. 私聊撤回: msgType == 528, subSeq == 138 或 msgSubType == 138
            if (isC2CRecall && opInfo.length > 0) {
                chatType = 1; // 私聊
                peerUid = extractC2CPeerUid(headField, contentInfoField, opInfo);
                List<ProtoHelper.ProtoField> c2cFields = ProtoHelper.parseFields(opInfo);
                if (c2cFields != null) {
                    List<ProtoHelper.ProtoField> newC2cFields = new ArrayList<>(c2cFields.size());
                    for (ProtoHelper.ProtoField cf : c2cFields) {
                        if (cf.fieldNumber == 1) { // info
                            List<ProtoHelper.ProtoField> infFields = ProtoHelper.parseFields(cf.payload);
                            if (infFields != null) {
                                List<ProtoHelper.ProtoField> newInfFields = new ArrayList<>(infFields.size());
                                for (ProtoHelper.ProtoField inf : infFields) {
                                    if (inf.fieldNumber == 20) { // msg_seq
                                        ProtoHelper.ProtoVarInt vi = ProtoHelper.readVarInt(inf.payload, 0);
                                        if (vi != null) {
                                            if (vi.value > 1) {
                                                realSeqs.add(vi.value);
                                            }
                                            newInfFields.add(new ProtoHelper.ProtoField(20, 0, ProtoHelper.encodeVarInt(1))); // 篡改为 1
                                        } else {
                                            newInfFields.add(inf);
                                        }
                                    } else {
                                        newInfFields.add(inf);
                                    }
                                }
                                newC2cFields.add(new ProtoHelper.ProtoField(1, 2, ProtoHelper.serializeFields(newInfFields)));
                            } else {
                                newC2cFields.add(cf);
                            }
                        } else {
                            newC2cFields.add(cf);
                        }
                    }
                    newOpInfo = ProtoHelper.serializeFields(newC2cFields);
                    desc = "私聊";
                }
            }

            if (newOpInfo != null && !realSeqs.isEmpty()) {
                ProtoHelper.ProtoField oldBodyField = qqMsgFields.get(bodyFieldIndex);
                List<ProtoHelper.ProtoField> oldBodyFields = ProtoHelper.parseFields(oldBodyField.payload);
                List<ProtoHelper.ProtoField> newBodyFields = new ArrayList<>(oldBodyFields != null ? oldBodyFields.size() : 1);
                if (oldBodyFields != null) {
                    for (ProtoHelper.ProtoField bf : oldBodyFields) {
                        if (bf.fieldNumber == 2) {
                            newBodyFields.add(new ProtoHelper.ProtoField(2, 2, newOpInfo));
                        } else {
                            newBodyFields.add(bf);
                        }
                    }
                }
                qqMsgFields.set(bodyFieldIndex, new ProtoHelper.ProtoField(3, 2, ProtoHelper.serializeFields(newBodyFields)));
                byte[] newQQMsg = ProtoHelper.serializeFields(qqMsgFields);
                return new RewriteResult(newQQMsg, chatType, peerUid, realSeqs, desc);
            }
        } catch (Throwable t) {
            AppLogger.e(TAG, "rewriteQQMessage 异常", t);
        }
        return null;
    }

    private static boolean verifyGroupRecallSection(byte[] newSec, boolean requireField37One) {
        List<ProtoHelper.ProtoField> vFields = ProtoHelper.parseFields(newSec);
        if (vFields == null) return false;
        boolean hasValidF11Rewrite = false;
        boolean vF37IsOne = false;
        for (ProtoHelper.ProtoField vf : vFields) {
            if (vf.fieldNumber == 11 && vf.wireType == 2) {
                List<ProtoHelper.ProtoField> infoFields = ProtoHelper.parseFields(vf.payload);
                if (infoFields == null) return false;
                for (ProtoHelper.ProtoField inf : infoFields) {
                    if (inf.fieldNumber == 3 && inf.wireType == 2) {
                        List<ProtoHelper.ProtoField> miFields = ProtoHelper.parseFields(inf.payload);
                        if (miFields == null) return false;
                        for (ProtoHelper.ProtoField mif : miFields) {
                            if (mif.fieldNumber == 1 && mif.wireType == 0) {
                                ProtoHelper.ProtoVarInt mvi = ProtoHelper.readVarInt(mif.payload, 0);
                                if (mvi == null || mvi.value > 1L) return false;
                                if (mvi.value == 1L) hasValidF11Rewrite = true;
                            }
                        }
                    }
                }
            } else if (vf.fieldNumber == 37 && vf.wireType == 0) {
                ProtoHelper.ProtoVarInt vvi = ProtoHelper.readVarInt(vf.payload, 0);
                if (vvi != null && vvi.value == 1L) vF37IsOne = true;
            }
        }
        return hasValidF11Rewrite && (!requireField37One || vF37IsOne);
    }

    private static long extractMaxValidSeqFromField11(byte[] f11Payload) {
        List<ProtoHelper.ProtoField> infoFields = ProtoHelper.parseFields(f11Payload);
        if (infoFields == null) return -1L;
        long maxSeq = -1L;
        for (ProtoHelper.ProtoField inf : infoFields) {
            if (inf.fieldNumber == 3 && inf.wireType == 2) {
                List<ProtoHelper.ProtoField> miFields = ProtoHelper.parseFields(inf.payload);
                if (miFields == null) continue;
                for (ProtoHelper.ProtoField mif : miFields) {
                    if (mif.fieldNumber == 1 && mif.wireType == 0) {
                        ProtoHelper.ProtoVarInt mvi = ProtoHelper.readVarInt(mif.payload, 0);
                        if (mvi != null && mvi.value > 1L && mvi.value < 999999999999L) {
                            if (mvi.value > maxSeq) maxSeq = mvi.value;
                        }
                    }
                }
            }
        }
        return maxSeq;
    }

    /**
     * 群撤回路由头偏移自适应探测（深度校验版）
     * 以 field 11 (wireType=2) -> field 3 (wireType=2) -> field 1 (wireType=0, 1 < msg_seq < 1e12) 为决定性判据，
     * 兼容不含 field 37 的群撤回包；优先匹配 2 字节大端序长度头与剩余长度一致的候选偏移。
     */
    private static int findGroupRecallProtoOffset(byte[] opInfo) {
        if (opInfo == null || opInfo.length < 4) return -1;
        int[] candidates = {7, 0, 8, 6, 9, 10, 12};
        int bestOffset = -1;
        boolean bestHeaderMatched = false;
        long bestSeq = -1L;
        for (int cand : candidates) {
            if (cand < 0 || cand >= opInfo.length) continue;
            byte[] sub = new byte[opInfo.length - cand];
            System.arraycopy(opInfo, cand, sub, 0, sub.length);
            List<ProtoHelper.ProtoField> fields = ProtoHelper.parseFields(sub);
            if (fields == null) continue;

            long f11MaxSeq = -1L;
            boolean hasF37 = false;
            long f37Val = 0L;
            long f4Val = 0L;
            for (ProtoHelper.ProtoField f : fields) {
                if (f.fieldNumber == 11 && f.wireType == 2) {
                    long seq = extractMaxValidSeqFromField11(f.payload);
                    if (seq > f11MaxSeq) f11MaxSeq = seq;
                } else if (f.fieldNumber == 37 && f.wireType == 0) {
                    ProtoHelper.ProtoVarInt vi = ProtoHelper.readVarInt(f.payload, 0);
                    if (vi != null) {
                        f37Val = vi.value;
                        hasF37 = true;
                    }
                } else if (f.fieldNumber == 4 && f.wireType == 0) {
                    ProtoHelper.ProtoVarInt vi = ProtoHelper.readVarInt(f.payload, 0);
                    if (vi != null) f4Val = vi.value;
                }
            }
            if (f11MaxSeq <= 1L) continue;
            if (hasF37 && (f37Val <= 1L || f37Val >= 999999999999L)) continue;
            if (f4Val > 0 && f4Val <= 10000L) continue;

            boolean headerMatched = false;
            if (cand >= 2) {
                int headerLen = ((opInfo[cand - 2] & 0xFF) << 8) | (opInfo[cand - 1] & 0xFF);
                headerMatched = (headerLen == sub.length);
            }
            if (bestOffset < 0
                    || (headerMatched && !bestHeaderMatched)
                    || (headerMatched == bestHeaderMatched && f11MaxSeq > bestSeq)) {
                bestOffset = cand;
                bestHeaderMatched = headerMatched;
                bestSeq = f11MaxSeq;
            }
        }
        if (bestOffset >= 0) {
            AppLogger.d(TAG, "findGroupRecallProtoOffset 深度探测命中 offset=" + bestOffset
                    + ", headerMatched=" + bestHeaderMatched + ", seq=" + bestSeq);
        } else {
            AppLogger.d(TAG, "findGroupRecallProtoOffset 深度探测未命中合法偏移，放弃重写原样放行");
        }
        return bestOffset;
    }

    /**
     * 深入 QQ 报文 Protobuf 协议流提取私聊对端账号 UID / UIN，保障私聊会话三元组绝对隔离
     */
    private static String extractC2CPeerUid(ProtoHelper.ProtoField headField,
                                            ProtoHelper.ProtoField contentInfoField,
                                            byte[] opInfo) {
        String currentAccountUin = UidUinHelper.getCurrentAccountUin();
        long currentUin = 0L;
        if (!currentAccountUin.isEmpty()) {
            try {
                currentUin = Long.parseLong(currentAccountUin);
            } catch (Exception e) {
                AppLogger.d(TAG, "解析 currentAccountUin 失败: " + e.getMessage());
            }
        }

        long fromUin = 0L;
        long toUin = 0L;
        String explicitUid = "";
        String peerUidField14 = "";
        String fromUid = "";
        String toUid = "";

        // 1. 深入 qqMsgFields 的 field 1 (messageHead) 提取对端账号 UIN/UID
        if (headField != null && headField.payload != null && headField.payload.length > 0) {
            List<ProtoHelper.ProtoField> hList = ProtoHelper.parseFields(headField.payload);
            if (hList != null) {
                for (ProtoHelper.ProtoField hf : hList) {
                    if (hf.wireType == 0) { // Varint: field 1 = from_uin, field 2 = to_uin
                        ProtoHelper.ProtoVarInt vi = ProtoHelper.readVarInt(hf.payload, 0);
                        if (vi != null && vi.value > 0) {
                            if (hf.fieldNumber == 1 && fromUin == 0) {
                                fromUin = vi.value;
                            } else if (hf.fieldNumber == 2 && toUin == 0) {
                                toUin = vi.value;
                            }
                        }
                    } else if (hf.wireType == 2) { // Length-delimited string
                        // field 14: peer_uid, field 11: from_uid, field 12: to_uid
                        String s = new String(hf.payload).trim();
                        if (!s.isEmpty()) {
                            if (hf.fieldNumber == 14) {
                                peerUidField14 = s;
                            } else if (hf.fieldNumber == 11) {
                                fromUid = s;
                            } else if (hf.fieldNumber == 12) {
                                toUid = s;
                            }
                        }
                    }
                }
            }
        }

        // 2. 深入 messageContentInfo (field 2) 提取账号 UIN
        if (contentInfoField != null && contentInfoField.payload != null && contentInfoField.payload.length > 0) {
            List<ProtoHelper.ProtoField> cList = ProtoHelper.parseFields(contentInfoField.payload);
            if (cList != null) {
                for (ProtoHelper.ProtoField cf : cList) {
                    if (cf.wireType == 0) {
                        ProtoHelper.ProtoVarInt vi = ProtoHelper.readVarInt(cf.payload, 0);
                        if (vi != null && vi.value > 0) {
                            if (cf.fieldNumber == 4 && fromUin == 0) {
                                fromUin = vi.value;
                            } else if (cf.fieldNumber == 5 && toUin == 0) {
                                toUin = vi.value;
                            }
                        }
                    }
                }
            }
        }

        // 3. 深入 opInfo (SubMsgType0x8a: info=1 -> from_uin=1, to_uin=2)
        if (opInfo != null && opInfo.length > 0) {
            List<ProtoHelper.ProtoField> c2cFields = ProtoHelper.parseFields(opInfo);
            if (c2cFields != null) {
                for (ProtoHelper.ProtoField cf : c2cFields) {
                    if (cf.fieldNumber == 1) { // info
                        List<ProtoHelper.ProtoField> infFields = ProtoHelper.parseFields(cf.payload);
                        if (infFields != null) {
                            for (ProtoHelper.ProtoField inf : infFields) {
                                if (inf.wireType == 0) {
                                    ProtoHelper.ProtoVarInt vi = ProtoHelper.readVarInt(inf.payload, 0);
                                    if (vi != null && vi.value > 0) {
                                        if (inf.fieldNumber == 1 && fromUin == 0) {
                                            fromUin = vi.value;
                                        } else if (inf.fieldNumber == 2 && toUin == 0) {
                                            toUin = vi.value;
                                        }
                                    }
                                } else if (inf.wireType == 2) {
                                    String s = new String(inf.payload).trim();
                                    if (!s.isEmpty()) {
                                        if (inf.fieldNumber == 14 && peerUidField14.isEmpty()) {
                                            peerUidField14 = s;
                                        } else if (inf.fieldNumber == 11 && fromUid.isEmpty()) {
                                            fromUid = s;
                                        } else if (inf.fieldNumber == 12 && toUid.isEmpty()) {
                                            toUid = s;
                                        }
                                        // [根因A修复] 移除"任意字符串字段兜底为 explicitUid"的缺陷分支：
                                        // opInfo 里的撤回提示文案/操作者昵称等任意 length-delimited 字段会被误当成对端 UID，
                                        // 导致私聊撤回标记到错误对象（症状②）。仅接受 field 14/11/12 作为合法 UID 候选。
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // 确定 explicitUid
        if (!peerUidField14.isEmpty()) {
            explicitUid = peerUidField14;
        } else if (currentUin > 0) {
            if (fromUin == currentUin && !toUid.isEmpty()) {
                explicitUid = toUid;
            } else if (fromUin != currentUin && !fromUid.isEmpty()) {
                explicitUid = fromUid;
            } else if (!toUid.isEmpty() && !toUid.equals(fromUid)) {
                explicitUid = toUid;
            }
        } else {
            if (!fromUid.isEmpty()) {
                explicitUid = fromUid;
            } else if (!toUid.isEmpty()) {
                explicitUid = toUid;
            }
        }

        // 3. 若 explicitUid 不为空且包含 "u_"，直接作为 peerUid
        if (!explicitUid.isEmpty() && explicitUid.contains("u_")) {
            long pUin = 0L;
            if (currentUin > 0) {
                pUin = (fromUin == currentUin) ? toUin : fromUin;
            } else {
                pUin = (fromUin > 0) ? fromUin : toUin;
            }
            if (pUin > 0) {
                UidUinHelper.bindUinAndUid(String.valueOf(pUin), explicitUid);
            }
            return explicitUid;
        }

        // 4. 区分方向：若 fromUin == currentUin，对端 peerUin = toUin；
        // 若 fromUin != currentUin 且 fromUin > 0，对端 peerUin = fromUin；
        // 若 currentUin 未知，优先以非 0 且不等于已知的 peerUin 为准
        long peerUin = 0L;
        if (currentUin > 0) {
            if (fromUin == currentUin) {
                peerUin = toUin;
            } else if (fromUin > 0) {
                peerUin = fromUin;
            } else {
                peerUin = toUin;
            }
        } else {
            // currentUin 未知
            if (fromUin > 0) {
                peerUin = fromUin;
            } else if (toUin > 0) {
                peerUin = toUin;
            }
        }

        // 5. 调用 UidUinHelper.getUidFromUin(String.valueOf(peerUin)) 尝试换算为 UID
        if (peerUin > 0) {
            String peerUinStr = String.valueOf(peerUin);
            String mappedUid = UidUinHelper.getUidFromUin(peerUinStr);
            if (mappedUid != null && !mappedUid.isEmpty()) {
                return mappedUid;
            }
            return peerUinStr;
        }

        if (!explicitUid.isEmpty()) {
            return explicitUid;
        }

        return "";
    }

    private static byte[] rewriteMsgPush(byte[] buffer, List<RewriteResult> outResults) {
        try {
            List<ProtoHelper.ProtoField> pushFields = ProtoHelper.parseFields(buffer);
            if (pushFields == null || pushFields.isEmpty()) return null;

            boolean modifiedAny = false;
            for (int i = 0; i < pushFields.size(); i++) {
                ProtoHelper.ProtoField pf = pushFields.get(i);
                if (pf.fieldNumber == 1) { // repeated qqMessage
                    RewriteResult res = rewriteQQMessage(pf.payload);
                    if (res != null) {
                        pushFields.set(i, new ProtoHelper.ProtoField(1, 2, res.newBytes));
                        outResults.add(res);
                        modifiedAny = true;
                    }
                }
            }
            if (modifiedAny) {
                return ProtoHelper.serializeFields(pushFields);
            }
        } catch (Throwable t) {
            AppLogger.e(TAG, "rewriteMsgPush 异常", t);
        }
        return null;
    }

    public static byte[] rewriteMsgPush(byte[] buffer, long[] outRealSeq, String[] outDesc) {
        List<RewriteResult> results = new ArrayList<>(4);
        byte[] rewritten = rewriteMsgPush(buffer, results);
        if (rewritten != null && !results.isEmpty()) {
            RewriteResult first = results.get(0);
            if (outRealSeq != null && outRealSeq.length > 0) {
                outRealSeq[0] = first.realSeq;
            }
            if (outDesc != null && outDesc.length > 0) {
                outDesc[0] = first.desc;
            }
            return rewritten;
        }
        return null;
    }

    private static byte[] rewriteInfoSyncPush(byte[] buffer, List<RewriteResult> outResults) {
        try {
            List<ProtoHelper.ProtoField> pushFields = ProtoHelper.parseFields(buffer);
            if (pushFields == null || pushFields.isEmpty()) return null;

            boolean modifiedAny = false;
            // [P0-02 核心根治] 彻底拔除 push_flag == 2 门禁校验！
            // 遍历所有 Field 8 (sync_msg_recall) 进行深入解包拦截（不提前 break，兼容同批多条 sync_msg_recall）
            for (int i = 0; i < pushFields.size(); i++) {
                ProtoHelper.ProtoField f = pushFields.get(i);
                if (f.fieldNumber != 8 || f.wireType != 2) continue;

                List<ProtoHelper.ProtoField> sRecallFields = ProtoHelper.parseFields(f.payload);
                if (sRecallFields == null) continue;

                boolean modifiedThisField = false;
                List<ProtoHelper.ProtoField> newSRecallFields = new ArrayList<>(sRecallFields.size());

                // 遍历 sync_msg_recall 下的 repeated sync_info_body (Field 4)
                for (ProtoHelper.ProtoField rf : sRecallFields) {
                    if (rf.fieldNumber == 4 && rf.wireType == 2) { // sync_info_body (repeated)
                        List<ProtoHelper.ProtoField> bodyFields = ProtoHelper.parseFields(rf.payload);
                        if (bodyFields != null) {
                            List<ProtoHelper.ProtoField> newBodyFields = new ArrayList<>(bodyFields.size());
                            for (ProtoHelper.ProtoField bf : bodyFields) {
                                if (bf.fieldNumber == 8 && bf.wireType == 2) { // msg (repeated QQMessage)
                                    RewriteResult res = rewriteQQMessage(bf.payload);
                                    if (res != null) {
                                        // [P0-02 核心动作：物理剔除 (Drop)]
                                        outResults.add(res);
                                        modifiedThisField = true;
                                    } else {
                                        newBodyFields.add(bf);
                                    }
                                } else {
                                    newBodyFields.add(bf);
                                }
                            }
                            newSRecallFields.add(new ProtoHelper.ProtoField(4, 2, ProtoHelper.serializeFields(newBodyFields)));
                        } else {
                            newSRecallFields.add(rf);
                        }
                    } else {
                        newSRecallFields.add(rf);
                    }
                }

                if (modifiedThisField) {
                    pushFields.set(i, new ProtoHelper.ProtoField(8, 2, ProtoHelper.serializeFields(newSRecallFields)));
                    modifiedAny = true;
                }
            }

            if (modifiedAny) {
                return ProtoHelper.serializeFields(pushFields);
            }
        } catch (Throwable t) {
            AppLogger.e(TAG, "rewriteInfoSyncPush 异常", t);
        }
        return null;
    }

    /**
     * [P0-02, P1-02] 后台同步撤回灰条精准补偿落盘接口
     * 针对同步批次中被模块 Drop 掉的撤回记录，调用规范 Djinni 接口 addLocalJsonGrayTipMsg 写入一条标准灰条
     * 规范参数：(Contact, JsonGrayElement, boolean, boolean, IOperateCallback)
     */
    public static void injectLocalRecallGrayTip(Object session, int chatType, String peerUid, long msgSeq) {
        if (session == null || peerUid == null || peerUid.trim().isEmpty() || msgSeq <= 1) return;
        final String safePeerUid = peerUid.trim();
        if (isGrayTipAlreadyInjected(chatType, safePeerUid, msgSeq)) {
            AppLogger.d(TAG, "灰条已注入过，跳过重复写入: chatType=" + chatType + ", peerUid=" + safePeerUid + ", seq=" + msgSeq);
            return;
        }
        try {
            ClassLoader cl = session.getClass().getClassLoader();
            if (cl == null) cl = MainHook.getClassLoader();
            if (cl == null) cl = Thread.currentThread().getContextClassLoader();
            if (cl == null) return;

            Object msgService = null;
            try {
                Method mGetMsgService = XposedHelpers.findMethodExactIfExists(session.getClass(), "getMsgService");
                if (mGetMsgService != null) {
                    mGetMsgService.setAccessible(true);
                    msgService = mGetMsgService.invoke(session);
                }
            } catch (Throwable t) {
                AppLogger.d(TAG, "从 session 获取 msgService 安全跳过: " + t.getMessage());
            }
            if (msgService == null) {
                try {
                    Class<?> utilCls = XposedHelpers.findClassIfExists("com.tencent.qqnt.msg.KernelServiceUtil", cl);
                    if (utilCls != null) {
                        Class<?> msgSvcCls = XposedHelpers.findClassIfExists("com.tencent.qqnt.kernel.nativeinterface.IKernelMsgService", cl);
                        if (msgSvcCls != null) {
                            msgService = XposedHelpers.callStaticMethod(utilCls, "getKernelService", msgSvcCls);
                        }
                    }
                } catch (Throwable t) {
                    AppLogger.d(TAG, "从 KernelServiceUtil 获取 msgService 安全跳过: " + t.getMessage());
                }
            }
            if (msgService == null) return;

            // 寻找 addLocalJsonGrayTipMsg 方法 (5 个参数)
            Method targetMethod = null;
            for (Method m : msgService.getClass().getMethods()) {
                if ("addLocalJsonGrayTipMsg".equals(m.getName()) && m.getParameterTypes().length == 5) {
                    targetMethod = m;
                    break;
                }
            }
            if (targetMethod == null) {
                for (Method m : msgService.getClass().getDeclaredMethods()) {
                    if ("addLocalJsonGrayTipMsg".equals(m.getName()) && m.getParameterTypes().length == 5) {
                        targetMethod = m;
                        break;
                    }
                }
            }
            if (targetMethod == null) return;
            targetMethod.setAccessible(true);

            Class<?>[] paramTypes = targetMethod.getParameterTypes();
            Class<?> contactClass = paramTypes[0];
            final Class<?> jsonGrayElementClass = paramTypes[1];
            Class<?> callbackClass = paramTypes[4];

            // 构造 Contact(chatType, peerUid, guildId)
            Object contact = null;
            for (Constructor<?> ctor : contactClass.getConstructors()) {
                Class<?>[] pts = ctor.getParameterTypes();
                if (pts.length == 3 && pts[0] == int.class && pts[1] == String.class && pts[2] == String.class) {
                    contact = ctor.newInstance(chatType, safePeerUid, "");
                    break;
                } else if (pts.length == 2 && pts[0] == int.class && pts[1] == String.class) {
                    contact = ctor.newInstance(chatType, safePeerUid);
                    break;
                }
            }
            if (contact == null) return;

            // 动态代理 Callback 适配真实 Djinni IAddJsonGrayTipMsgCallback / IOperateCallback
            final Object fMsgService = msgService;
            final Method fAddMethod = targetMethod;
            final Object fContact = contact;
            final Object addCallbackProxy = Proxy.newProxyInstance(
                    cl,
                    new Class<?>[]{callbackClass},
                    (proxy, method, args) -> handleProxyObjectMethod(proxy, method, args)
            );

            // 先查询本地数据库确认原消息是否存在；若查不到则 200ms 复查一次，仍无原消息时注入无跳转降级灰条，绝不吞掉撤回提示
            final Method getMsgsMethod = findGetMsgsBySeqAndCountMethod(msgService.getClass(), contact.getClass());
            if (getMsgsMethod != null) {
                final Class<?> msgOpCbClass = getMsgsMethod.getParameterTypes()[5];
                final ClassLoader fCl = cl;
                final Runnable injectFallbackOrRef = () -> {
                    if (markGrayTipInjectedIfNew(chatType, safePeerUid, msgSeq)) {
                        try {
                            Object el = buildRecallGrayElement(jsonGrayElementClass, chatType, msgSeq, false);
                            if (el != null) {
                                fAddMethod.invoke(fMsgService, fContact, el, true, true, addCallbackProxy);
                                AppLogger.i(TAG, "【后台同步降级灰条注入成功】chatType=" + chatType + ", peerUid=" + safePeerUid + ", seq=" + msgSeq);
                            }
                        } catch (Exception e) {
                            AppLogger.d(TAG, "降级注入灰条异常: " + e.getMessage());
                        }
                    }
                };
                final Runnable injectWithRef = () -> {
                    if (markGrayTipInjectedIfNew(chatType, safePeerUid, msgSeq)) {
                        try {
                            Object el = buildRecallGrayElement(jsonGrayElementClass, chatType, msgSeq, true);
                            if (el != null) {
                                fAddMethod.invoke(fMsgService, fContact, el, true, true, addCallbackProxy);
                                AppLogger.i(TAG, "【后台同步灰条注入成功】chatType=" + chatType + ", peerUid=" + safePeerUid + ", seq=" + msgSeq);
                            }
                        } catch (Exception e) {
                            AppLogger.d(TAG, "回调中注入灰条异常: " + e.getMessage());
                        }
                    }
                };

                Object recheckCallbackProxy = Proxy.newProxyInstance(
                        fCl,
                        new Class<?>[]{msgOpCbClass},
                        (proxy, method, args) -> {
                            if (method.getDeclaringClass() == Object.class) {
                                return handleProxyObjectMethod(proxy, method, args);
                            }
                            boolean hasLocal = args != null && args.length >= 3 && args[2] instanceof List
                                    && hasLocalTargetMsg((List<?>) args[2], msgSeq);
                            if (hasLocal) {
                                injectWithRef.run();
                            } else {
                                injectFallbackOrRef.run();
                            }
                            return null;
                        }
                );

                Object queryCallbackProxy = Proxy.newProxyInstance(
                        fCl,
                        new Class<?>[]{msgOpCbClass},
                        (proxy, method, args) -> {
                            if (method.getDeclaringClass() == Object.class) {
                                return handleProxyObjectMethod(proxy, method, args);
                            }
                            boolean hasLocal = args != null && args.length >= 3 && args[2] instanceof List
                                    && hasLocalTargetMsg((List<?>) args[2], msgSeq);
                            if (hasLocal) {
                                injectWithRef.run();
                            } else {
                                getMainHandler().postDelayed(() -> {
                                    if (isGrayTipAlreadyInjected(chatType, safePeerUid, msgSeq)) return;
                                    try {
                                        getMsgsMethod.invoke(fMsgService, fContact, msgSeq, 8, true, false, recheckCallbackProxy);
                                    } catch (Exception e) {
                                        AppLogger.d(TAG, "延迟复查本地原消息异常，转降级灰条: " + e.getMessage());
                                        injectFallbackOrRef.run();
                                    }
                                }, INFO_SYNC_RECHECK_DELAY_MS);
                            }
                            return null;
                        }
                );
                getMsgsMethod.invoke(msgService, contact, msgSeq, 8, true, false, queryCallbackProxy);
            } else if (markGrayTipInjectedIfNew(chatType, safePeerUid, msgSeq)) {
                Object el = buildRecallGrayElement(jsonGrayElementClass, chatType, msgSeq, false);
                if (el != null) {
                    targetMethod.invoke(msgService, contact, el, true, true, addCallbackProxy);
                    AppLogger.i(TAG, "【后台同步灰条注入成功】chatType=" + chatType + ", peerUid=" + safePeerUid + ", seq=" + msgSeq);
                }
            }
        } catch (Throwable t) {
            AppLogger.d(TAG, "injectLocalRecallGrayTip 异常安全兜底: " + t.getMessage());
        }
    }

    private static Object handleProxyObjectMethod(Object proxy, Method method, Object[] args) {
        if (method == null || method.getDeclaringClass() != Object.class) return null;
        String name = method.getName();
        if ("equals".equals(name)) {
            return args != null && args.length == 1 && proxy == args[0];
        }
        if ("hashCode".equals(name)) {
            return System.identityHashCode(proxy);
        }
        if ("toString".equals(name)) {
            return proxy.getClass().getName() + "@" + Integer.toHexString(System.identityHashCode(proxy));
        }
        return null;
    }

    private static Object buildRecallGrayElement(Class<?> jsonGrayElementClass, int chatType, long msgSeq, boolean hasLocalMsg) {
        if (jsonGrayElementClass == null) return null;
        long busiId = resolveRecallGrayTipBusiId(chatType);
        String recentAbstract = hasLocalMsg ? "一条消息被撤回 (菜々華已拦截)" : "一条消息被撤回 (原消息未同步到本地)";
        String jsonPayload = hasLocalMsg ? buildRecallGrayTipJsonWithRef(msgSeq) : buildRecallGrayTipJson(recentAbstract);
        try {
            for (Constructor<?> ctor : jsonGrayElementClass.getConstructors()) {
                Class<?>[] pts = ctor.getParameterTypes();
                if (pts.length == 5 && (pts[0] == long.class || pts[0] == Long.class)) {
                    return ctor.newInstance(busiId, jsonPayload, recentAbstract, false, null);
                } else if (pts.length == 4 && (pts[0] == long.class || pts[0] == Long.class)) {
                    return ctor.newInstance(busiId, jsonPayload, recentAbstract, false);
                } else if (pts.length == 3 && (pts[0] == long.class || pts[0] == Long.class)) {
                    return ctor.newInstance(busiId, jsonPayload, recentAbstract);
                }
            }
        } catch (Exception e) {
            AppLogger.d(TAG, "构造 JsonGrayElement 失败: " + e.getMessage());
        }
        return null;
    }

    private static boolean isSelfAccountIdentifier(String uidOrUin) {
        if (uidOrUin == null || uidOrUin.trim().isEmpty()) return false;
        String candidate = uidOrUin.trim();
        String currentUin = UidUinHelper.getCurrentAccountUin();
        if (currentUin != null && !currentUin.isEmpty()) {
            if (candidate.equals(currentUin)) return true;
            String currentUid = UidUinHelper.getUidFromUin(currentUin);
            if (currentUid != null && !currentUid.isEmpty() && candidate.equals(currentUid)) {
                return true;
            }
        }
        return false;
    }

    private static Method findGetMsgsBySeqAndCountMethod(Class<?> svcClass, Class<?> contactClass) {
        for (Method m : svcClass.getMethods()) {
            if (!"getMsgsBySeqAndCount".equals(m.getName())) continue;
            Class<?>[] pts = m.getParameterTypes();
            if (pts.length == 6
                    && pts[0].isAssignableFrom(contactClass)
                    && pts[1] == long.class
                    && pts[2] == int.class
                    && pts[3] == boolean.class
                    && pts[4] == boolean.class) {
                m.setAccessible(true);
                return m;
            }
        }
        return null;
    }

    private static boolean hasLocalTargetMsg(List<?> records, long targetSeq) {
        if (records == null || records.isEmpty()) return false;
        for (Object record : records) {
            if (record == null) continue;
            try {
                long seq = XposedHelpers.getLongField(record, "msgSeq");
                if (seq != targetSeq) continue;
                int msgType = XposedHelpers.getIntField(record, "msgType");
                // 排除空消息(0)与系统灰条(5)，确认存在真实消息体
                if (msgType != 0 && msgType != 5) {
                    return true;
                }
            } catch (Exception e) {
                AppLogger.d(TAG, "检查本地 MsgRecord 字段跳过: " + e.getMessage());
            }
        }
        return false;
    }

    /**
     * 构造带点击定位（msgRef）的 QQ NT 标准撤回灰条 JSON 载荷
     */
    public static String buildRecallGrayTipJsonWithRef(long msgSeq) {
        if (msgSeq <= 1) {
            return buildRecallGrayTipJson("一条消息被撤回 (菜々華已拦截)");
        }
        return "{\"align\":\"center\",\"items\":["
                + "{\"type\":\"nor\",\"txt\":\"一条\"},"
                + "{\"type\":\"url\",\"txt\":\"消息\",\"col\":\"3\",\"local_jp\":58,\"param\":{\"seq\":" + msgSeq + "}},"
                + "{\"type\":\"nor\",\"txt\":\"被撤回 (菜々華已拦截)\"}"
                + "]}";
    }

    /**
     * 解析 QQ NT 本地灰条标准 BusiId：私聊 2021 (AIO_AV_C2C_NOTICE)，群聊 2022 (AIO_AV_GROUP_NOTICE)
     */
    public static long resolveRecallGrayTipBusiId(int chatType) {
        return chatType == 1 ? 2021L : 2022L;
    }

    /**
     * 构造 QQ NT JsonGrayElement 标准居中纯文本 JSON 载荷（type=nor, txt=...）
     */
    public static String buildRecallGrayTipJson(String text) {
        String safe = text == null ? "" : text
                .replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\r", "\\r")
                .replace("\n", "\\n");
        return "{\"align\":\"center\",\"items\":[{\"type\":\"nor\",\"txt\":\"" + safe + "\"}]}";
    }

    public static byte[] rewriteInfoSyncPush(byte[] buffer, List<Long> outRealSeqs, List<String> outDescs) {
        List<RewriteResult> results = new ArrayList<>(4);
        byte[] rewritten = rewriteInfoSyncPush(buffer, results);
        if (rewritten != null && !results.isEmpty()) {
            for (RewriteResult res : results) {
                for (Long seq : res.realSeqs) {
                    if (outRealSeqs != null) outRealSeqs.add(seq);
                    if (outDescs != null) outDescs.add(res.desc);
                }
            }
            return rewritten;
        }
        return null;
    }
}
