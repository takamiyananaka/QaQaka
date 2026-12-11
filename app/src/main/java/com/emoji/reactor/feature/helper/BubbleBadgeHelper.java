package com.emoji.reactor.feature.helper;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import com.emoji.reactor.feature.impl.AntiRecallFeature;
import com.emoji.reactor.feature.impl.FlashPicFeature;
import com.emoji.reactor.hook.RemoteConfigHelper;
import com.emoji.reactor.hook.UidUinHelper;
import com.emoji.reactor.util.AppLogger;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * 气泡与图片视觉徽标管理器 (BubbleBadgeHelper)
 * 严格遵循用户界面设计与工业级自适应规范：
 * 1. 闪照标注：在图片右上角位置，透明底红色小字，纯文字【闪照】（无 Emoji，不遮挡画面主体）
 * 2. 撤回标注：在消息最后、气泡正右上方，透明底红色小字，纯文字【已撤回】（随文本长短/图片尺寸动态自适应，告别误锁昵称的太高问题）
 * 3. 动态弱引用池管理，开关变更毫秒级响应，零排版污染、零内存泄漏
 */
public class BubbleBadgeHelper {

    private static final String TAG = "BubbleBadgeHelper";

    public static final int ID_BADGE_CONTAINER = 0x7E110030;
    public static final int ID_RECALL_BADGE = 0x7E110031;
    public static final int ID_FLASH_BADGE = 0x7E110032;
    public static final int ID_RECALL_BORDER = 0x7E110033;
    public static final int TAG_KEY_BIND_TOKEN = 0x7E110034;
    public static final int TAG_KEY_BUBBLE_CHILD = 0x7E110035;
    public static final int TAG_KEY_APPLIED_BUBBLE_ID = com.emoji.reactor.util.QQConstants.TAG_KEY_APPLIED_BUBBLE_ID;

    // 弱引用视图池：记录当前屏幕上活跃绑定的根视图与对应的消息上下文令牌
    private static final Map<ViewGroup, BubbleBindingInfo> activeBubbleViews =
            Collections.synchronizedMap(new WeakHashMap<>());

    // 真实内容宿主映射表：通过 WeakReference 解除强引用闭环，彻底杜绝 View 树内存泄漏
    private static final Map<ViewGroup, java.lang.ref.WeakReference<View>> rootToBubbleChild =
            Collections.synchronizedMap(new WeakHashMap<>());

    // 缓存 ConstraintLayout$LayoutParams 反射构造器与关键字段，彻底避免滑动路径重复反射与 ConstraintSet 昂贵开销
    private static volatile boolean sLpInitialized = false;
    private static Class<?> sLpClass;
    private static Constructor<?> sLpCtor;
    private static Field sFieldTopToTop;
    private static Field sFieldEndToEnd;
    private static Field sFieldBottomToBottom;
    private static Field sFieldStartToStart;
    private static Field sFieldEndToStart;
    private static Field sFieldTopMargin;
    private static Field sFieldRightMargin;

    // 静态多层安全反射字段缓存，消除高频滑动路径中的重复 JNI 查表与父类继承盲区
    private static final Map<String, Field> FIELD_CACHE = new java.util.concurrent.ConcurrentHashMap<>();
    private static final Field NO_SUCH_FIELD;
    static {
        Field f = null;
        try {
            f = BubbleBadgeHelper.class.getDeclaredField("TAG");
        } catch (Exception e) {
            AppLogger.d(TAG, "初始化 NO_SUCH_FIELD 失败: " + e.getMessage());
        }
        NO_SUCH_FIELD = f;
    }

    /**
     * 向上递归遍历类继承体系直至 Object.class，安全解析并缓存 Field
     */
    public static Field findFieldInHierarchy(Class<?> clazz, String fieldName) {
        if (clazz == null || fieldName == null || fieldName.isEmpty()) return null;
        String cacheKey = clazz.getName() + "#" + fieldName;
        Field cached = FIELD_CACHE.get(cacheKey);
        if (cached != null) {
            return (cached == NO_SUCH_FIELD) ? null : cached;
        }
        Class<?> curr = clazz;
        while (curr != null && curr != Object.class) {
            try {
                Field f = curr.getDeclaredField(fieldName);
                f.setAccessible(true);
                FIELD_CACHE.put(cacheKey, f);
                return f;
            } catch (NoSuchFieldException ignored) {
                // 当前层级无此字段，继续向上查找父类
            } catch (Exception e) {
                AppLogger.d(TAG, "findFieldInHierarchy 反射获取字段异常: " + e.getMessage());
                break;
            }
            curr = curr.getSuperclass();
        }
        if (NO_SUCH_FIELD != null) {
            FIELD_CACHE.put(cacheKey, NO_SUCH_FIELD);
        }
        return null;
    }

    private static class BubbleBindingInfo {
        final int chatType;
        final String peerUid;
        final String peerUin;
        final long msgSeq;
        final boolean isGroup;
        final boolean isSelf;

        BubbleBindingInfo(int chatType, String peerUid, String peerUin, long msgSeq, boolean isGroup, boolean isSelf) {
            this.chatType = chatType;
            this.peerUid = peerUid != null ? peerUid : "";
            this.peerUin = peerUin != null ? peerUin : "";
            this.msgSeq = msgSeq;
            this.isGroup = isGroup;
            this.isSelf = isSelf;
        }

        boolean matches(int matchChatType, String matchPeerUid, long matchSeq) {
            if (this.msgSeq != matchSeq) return false;
            if (matchChatType != 0 && this.chatType != 0 && this.chatType != matchChatType) {
                return false;
            }
            if (matchPeerUid != null && !matchPeerUid.isEmpty()) {
                boolean matchUid = !this.peerUid.isEmpty() && this.peerUid.equals(matchPeerUid);
                boolean matchUin = !this.peerUin.isEmpty() && this.peerUin.equals(matchPeerUid);
                if (!this.peerUid.isEmpty() || !this.peerUin.isEmpty()) {
                    if (!matchUid && !matchUin) {
                        return false;
                    }
                }
            } else if (!this.peerUid.isEmpty() || !this.peerUin.isEmpty()) {
                return false;
            }
            return true;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof BubbleBindingInfo)) return false;
            BubbleBindingInfo other = (BubbleBindingInfo) o;
            return chatType == other.chatType &&
                    msgSeq == other.msgSeq &&
                    isGroup == other.isGroup &&
                    isSelf == other.isSelf &&
                    peerUid.equals(other.peerUid) &&
                    peerUin.equals(other.peerUin);
        }

        @Override
        public int hashCode() {
            int result = chatType;
            result = 31 * result + peerUid.hashCode();
            result = 31 * result + peerUin.hashCode();
            result = 31 * result + (int) (msgSeq ^ (msgSeq >>> 32));
            return result;
        }
    }

    public static void hideBadges(ViewGroup rootView) {
        if (rootView == null) return;
        View flash = rootView.findViewById(ID_FLASH_BADGE);
        if (flash != null) flash.setVisibility(View.GONE);
        View recall = rootView.findViewById(ID_RECALL_BADGE);
        if (recall != null) recall.setVisibility(View.GONE);
        View border = rootView.findViewById(ID_RECALL_BORDER);
        if (border != null) border.setVisibility(View.GONE);
        View oldContainer = rootView.findViewById(ID_BADGE_CONTAINER);
        if (oldContainer != null) oldContainer.setVisibility(View.GONE);

        View bubbleChild = null;
        Object tagVal = rootView.getTag(TAG_KEY_BUBBLE_CHILD);
        if (tagVal instanceof View) {
            bubbleChild = (View) tagVal;
        }
        if (bubbleChild == null) {
            java.lang.ref.WeakReference<View> ref = rootToBubbleChild.get(rootView);
            bubbleChild = ref != null ? ref.get() : null;
        }
        if (bubbleChild != null) {
            removeRedBorder(bubbleChild);
        } else {
            for (int i = 0; i < rootView.getChildCount(); i++) {
                removeRedBorder(rootView.getChildAt(i));
            }
        }
    }

    private static void applyRedBorder(Context ctx, View bubbleChild) {
        if (bubbleChild == null) return;
        try {
            android.graphics.drawable.GradientDrawable border = new android.graphics.drawable.GradientDrawable();
            border.setShape(android.graphics.drawable.GradientDrawable.RECTANGLE);
            border.setColor(Color.TRANSPARENT);
            border.setStroke(dp2px(ctx, 1.5f), Color.parseColor("#E53935"));
            border.setCornerRadius(dp2px(ctx, 12f));
            bubbleChild.setForeground(border);
        } catch (Throwable t) {
            AppLogger.d(TAG, "applyRedBorder 异常: " + t.getMessage());
        }
    }

    private static void removeRedBorder(View bubbleChild) {
        if (bubbleChild == null) return;
        try {
            bubbleChild.setForeground(null);
        } catch (Exception e) {
            AppLogger.d(TAG, "removeRedBorder 安全跳过: " + e.getMessage());
        }
    }

    /**
     * 来自 BaseContentComponent#a2 的高精度绑定入口：传递真正的宿主组件与直接子容器
     */
    public static void onBindComponentView(ViewGroup rootView, View bubbleChild, View compView, Object msgRecord) {
        if (rootView == null || msgRecord == null) return;
        if (bubbleChild != null) {
            rootToBubbleChild.put(rootView, new java.lang.ref.WeakReference<>(bubbleChild));
            rootView.setTag(TAG_KEY_BUBBLE_CHILD, bubbleChild);
        }
        onBindMessageView(rootView, msgRecord);
    }

    /**
     * 绑定气泡视图时渲染徽标 (在 AIOBubbleMsgItemVB.P 或 handleUIState 中调用)
     */
    public static void onBindMessageView(ViewGroup rootView, Object msgRecord) {
        if (rootView == null || msgRecord == null) return;

        try {
            Context ctx = rootView.getContext();
            boolean moduleOn = RemoteConfigHelper.isModuleEnabled(ctx);
            boolean recallOn = moduleOn && RemoteConfigHelper.isFeatureEnabled(ctx, AntiRecallFeature.KEY, true);
            boolean flashOn = moduleOn && RemoteConfigHelper.isFeatureEnabled(ctx, FlashPicFeature.KEY, true);

            if (!recallOn && !flashOn) {
                hideBadges(rootView);
                return;
            }

            long msgSeq = 0L;
            try {
                Field fSeq = findFieldInHierarchy(msgRecord.getClass(), "msgSeq");
                if (fSeq != null) {
                    msgSeq = fSeq.getLong(msgRecord);
                }
            } catch (Exception e) {
                AppLogger.d(TAG, "反射读取msgSeq安全跳过: " + e.getMessage());
            }

            if (msgSeq <= 0) {
                hideBadges(rootView);
                rootView.setTag(TAG_KEY_BIND_TOKEN, null);
                activeBubbleViews.remove(rootView);
                return;
            }

            // 1. 提取会话与消息方向属性
            int chatType = 0;
            boolean isGroup = false;
            boolean isSelf = false;
            String peerUid = "";
            String peerUin = "";
            int sendStatus = 2; // 默认已成功

            try {
                Field fChatType = findFieldInHierarchy(msgRecord.getClass(), "chatType");
                if (fChatType != null) {
                    chatType = fChatType.getInt(msgRecord);
                    isGroup = (chatType == 2);
                }
            } catch (Exception e) {
                AppLogger.d(TAG, "反射读取chatType安全跳过: " + e.getMessage());
            }

            try {
                Field fPeer = findFieldInHierarchy(msgRecord.getClass(), "peerUid");
                if (fPeer != null) {
                    Object val = fPeer.get(msgRecord);
                    if (val != null) peerUid = val.toString().trim();
                }
            } catch (Exception e) {
                AppLogger.d(TAG, "反射读取peerUid安全跳过: " + e.getMessage());
            }

            try {
                Field fPeerUin = findFieldInHierarchy(msgRecord.getClass(), "peerUin");
                if (fPeerUin != null) {
                    Object val = fPeerUin.get(msgRecord);
                    if (val != null) {
                        if (val instanceof Number) {
                            long uinVal = ((Number) val).longValue();
                            if (uinVal > 0) peerUin = String.valueOf(uinVal);
                        } else {
                            String s = val.toString().trim();
                            if (!s.isEmpty() && !"0".equals(s)) peerUin = s;
                        }
                    }
                }
            } catch (Exception e) {
                AppLogger.d(TAG, "反射读取peerUin安全跳过: " + e.getMessage());
            }

            // 若 peerUin 未直接解析到，由 UidUinHelper.getUinFromUid 辅助兜底；双向学习绑定
            if (peerUin.isEmpty() && !peerUid.isEmpty()) {
                String mapped = UidUinHelper.getUinFromUid(peerUid);
                if (mapped != null && !mapped.isEmpty()) {
                    peerUin = mapped;
                }
            } else if (!peerUin.isEmpty() && !peerUid.isEmpty()) {
                UidUinHelper.bindUinAndUid(peerUin, peerUid);
            }

            try {
                Field fStatus = findFieldInHierarchy(msgRecord.getClass(), "sendStatus");
                if (fStatus != null) {
                    sendStatus = fStatus.getInt(msgRecord);
                }
            } catch (Exception e) {
                AppLogger.d(TAG, "反射读取sendStatus安全跳过: " + e.getMessage());
            }

            try {
                Field fSendType = findFieldInHierarchy(msgRecord.getClass(), "sendType");
                if (fSendType != null) {
                    isSelf = (fSendType.getInt(msgRecord) == 1);
                }
            } catch (Exception e) {
                AppLogger.d(TAG, "反射读取sendType安全跳过: " + e.getMessage());
            }

            // 2. 挂载本轮 View 绑定的版本令牌与三元组，阻断后续异步 post 竞态
            BubbleBindingInfo bindingInfo = new BubbleBindingInfo(chatType, peerUid, peerUin, msgSeq, isGroup, isSelf);
            rootView.setTag(TAG_KEY_BIND_TOKEN, bindingInfo);

            // 3. 检查本地撤回时间戳 (MsgRecord.recallTime > 0)
            long recallTime = 0L;
            try {
                Field fRecall = findFieldInHierarchy(msgRecord.getClass(), "recallTime");
                if (fRecall != null) {
                    recallTime = fRecall.getLong(msgRecord);
                }
            } catch (Exception e) {
                try {
                    Method mRecall = msgRecord.getClass().getMethod("getRecallTime");
                    Object val = mRecall.invoke(msgRecord);
                    if (val instanceof Number) {
                        recallTime = ((Number) val).longValue();
                    }
                } catch (Exception e2) {
                    AppLogger.d(TAG, "反射调用getRecallTime安全跳过: " + e2.getMessage());
                }
            }

            // 4. 复合主键判定：结合会话域判定是否真正被撤回（支持 peerUid 与 peerUin 其一命中即点亮）
            boolean recalledByKey = AntiRecallFeature.isRecalled(chatType, peerUid, msgSeq);
            if (!recalledByKey && !peerUin.isEmpty() && !peerUin.equals(peerUid)) {
                recalledByKey = AntiRecallFeature.isRecalled(chatType, peerUin, msgSeq);
            }
            boolean isRecalled = recallOn && ((recallTime > 0) || recalledByKey);

            // 5. 发送态物理熔断：正在发送中的消息在客观物理上绝不可能处于撤回状态，坚决熔断假阳性标记！
            if (sendStatus == 1) { // 1 = SENDING
                isRecalled = false;
            }

            // 6. 彻底切断弱序号单向回写污染，杜绝永久感染

            boolean isFlash = flashOn && FlashPicFeature.isFlashPic(msgRecord, msgSeq);

            activeBubbleViews.put(rootView, bindingInfo);

            renderBadges(rootView, isRecalled, isFlash, isGroup, isSelf);

        } catch (Throwable t) {
            AppLogger.e(TAG, "onBindMessageView 异常", t);
        }
    }

    /**
     * 当收到网络撤回推送时，实时秒级点亮当前屏幕上可见的对应气泡红标（带三元组与 ViewHolder 复用令牌拦截）
     */
    public static void notifyMessageRecalledRealtime(int chatType, String peerUid, long targetSeq) {
        boolean moduleOn = RemoteConfigHelper.isModuleEnabled();
        boolean recallOn = moduleOn && RemoteConfigHelper.isFeatureEnabled(AntiRecallFeature.KEY, true);
        if (!recallOn || targetSeq <= 1) return;

        synchronized (activeBubbleViews) {
            for (Map.Entry<ViewGroup, BubbleBindingInfo> entry : activeBubbleViews.entrySet()) {
                BubbleBindingInfo info = entry.getValue();
                if (info != null && info.matches(chatType, peerUid, targetSeq)) {
                    ViewGroup rootView = entry.getKey();
                    if (rootView != null) {
                        final BubbleBindingInfo targetInfo = info;
                        rootView.post(() -> {
                            try {
                                // 核心时序防御：校验 View 当前绑定的序号令牌是否仍然完全一致
                                Object bindToken = rootView.getTag(TAG_KEY_BIND_TOKEN);
                                if (bindToken == null) {
                                    AppLogger.d(TAG, "检测到 ViewHolder 已复用，安全跳过过期撤回渲染！targetSeq=" + targetSeq);
                                    return;
                                }
                                if (bindToken instanceof BubbleBindingInfo) {
                                    if (!((BubbleBindingInfo) bindToken).matches(chatType, peerUid, targetSeq)) {
                                        AppLogger.d(TAG, "检测到 ViewHolder 令牌不匹配，安全跳过过期撤回渲染！targetSeq=" + targetSeq);
                                        return;
                                    }
                                } else if (bindToken instanceof Long && !bindToken.equals(targetSeq)) {
                                    return;
                                }

                                boolean isGroup = targetInfo.isGroup;
                                boolean isSelf = targetInfo.isSelf;
                                boolean isFlash = FlashPicFeature.isFlashPic(targetInfo.chatType, targetInfo.peerUid, targetSeq);
                                renderBadges(rootView, true, isFlash, isGroup, isSelf);
                            } catch (Exception e) {
                                AppLogger.d(TAG, "notifyMessageRecalledRealtime 渲染异常安全跳过: " + e.getMessage());
                            }
                        });
                    }
                }
            }
        }
    }

    public static void notifyMessageRecalledRealtime(long targetSeq) {
        notifyMessageRecalledRealtime(0, "", targetSeq);
    }

    /**
     * 收到配置广播变更时，秒级刷新当前屏幕所有已绑定的气泡徽标（开关关闭即刻隐形，开关开启即刻点亮）
     */
    public static void refreshAllVisibleBadges() {
        android.os.Handler handler = new android.os.Handler(android.os.Looper.getMainLooper());
        handler.post(() -> {
            boolean moduleOn = RemoteConfigHelper.isModuleEnabled();
            boolean recallOn = moduleOn && RemoteConfigHelper.isFeatureEnabled(AntiRecallFeature.KEY, true);
            boolean flashOn = moduleOn && RemoteConfigHelper.isFeatureEnabled(FlashPicFeature.KEY, true);

            synchronized (activeBubbleViews) {
                for (Map.Entry<ViewGroup, BubbleBindingInfo> entry : activeBubbleViews.entrySet()) {
                    ViewGroup rootView = entry.getKey();
                    BubbleBindingInfo info = entry.getValue();
                    if (rootView != null) {
                        if (!recallOn && !flashOn) {
                            hideBadges(rootView);
                        } else if (info != null && info.msgSeq > 0) {
                            boolean isGroup = info.isGroup;
                            boolean isSelf = info.isSelf;
                            boolean isRecalled = recallOn && (AntiRecallFeature.isRecalled(info.chatType, info.peerUid, info.msgSeq)
                                    || (!info.peerUin.isEmpty() && AntiRecallFeature.isRecalled(info.chatType, info.peerUin, info.msgSeq)));
                            boolean isFlash = flashOn && FlashPicFeature.isFlashPic(info.chatType, info.peerUid, info.msgSeq);
                            renderBadges(rootView, isRecalled, isFlash, isGroup, isSelf);
                        }
                    }
                }
            }
        });
    }

    private static void renderBadges(ViewGroup rootView, boolean isRecalled, boolean isFlash,
                                     boolean isGroup, boolean isSelf) {
        if (rootView == null) return;

        View bubbleChild = findBubbleChild(rootView);
        if (bubbleChild == null) {
            hideBadges(rootView);
            return;
        }

        if (!isRecalled && !isFlash) {
            hideBadges(rootView);
            return;
        }

        // 防裁切防御：确保气泡外部正上方的红色小字不被父容器截断
        try {
            rootView.setClipChildren(false);
            rootView.setClipToPadding(false);
        } catch (Exception e) {
            AppLogger.d(TAG, "setClipChildren 安全跳过: " + e.getMessage());
        }

        Context ctx = rootView.getContext();

        // 1. [闪照] 透明底红色小字（严格贴在图片右上角位置）
        TextView tvFlash = rootView.findViewById(ID_FLASH_BADGE);
        if (isFlash) {
            if (tvFlash == null) {
                tvFlash = createBadgeTextView(ctx, ID_FLASH_BADGE, "闪照");
                rootView.addView(tvFlash);
            }
            tvFlash.setVisibility(View.VISIBLE);
        } else if (tvFlash != null) {
            tvFlash.setVisibility(View.GONE);
        }

        // 2. [已撤回] 透明底红色小字（该条消息最后，气泡正右上方）
        TextView tvRecall = rootView.findViewById(ID_RECALL_BADGE);
        View borderOverlay = rootView.findViewById(ID_RECALL_BORDER);
        if (isRecalled) {
            if (tvRecall == null) {
                tvRecall = createBadgeTextView(ctx, ID_RECALL_BADGE, "已撤回");
                rootView.addView(tvRecall);
            }
            tvRecall.setVisibility(View.VISIBLE);

            if (borderOverlay == null) {
                borderOverlay = new View(ctx);
                borderOverlay.setId(ID_RECALL_BORDER);
                borderOverlay.setClickable(false);
                borderOverlay.setFocusable(false);
                android.graphics.drawable.GradientDrawable border = new android.graphics.drawable.GradientDrawable();
                border.setShape(android.graphics.drawable.GradientDrawable.RECTANGLE);
                border.setColor(Color.TRANSPARENT);
                border.setStroke(dp2px(ctx, 1.5f), Color.parseColor("#E53935"));
                border.setCornerRadius(dp2px(ctx, 12f));
                borderOverlay.setBackground(border);
                rootView.addView(borderOverlay);
            }
            borderOverlay.setVisibility(View.VISIBLE);

            applyRedBorder(ctx, bubbleChild);
        } else {
            if (tvRecall != null) {
                tvRecall.setVisibility(View.GONE);
            }
            if (borderOverlay != null) {
                borderOverlay.setVisibility(View.GONE);
            }
            removeRedBorder(bubbleChild);
        }

        applyConstraints(rootView, bubbleChild, tvFlash, isFlash, tvRecall, borderOverlay, isRecalled);
    }

    private static TextView createBadgeTextView(Context ctx, int id, String text) {
        TextView tv = new TextView(ctx);
        tv.setId(id);
        tv.setText(text);
        tv.setTextColor(Color.parseColor("#E53935")); // 醒目官方警示红
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setIncludeFontPadding(false);
        tv.setBackground(null); // 100% 透明底
        return tv;
    }

    /**
     * 运用 ConstraintLayout$LayoutParams 纯布局参数直接挂载分别精准定位【闪照】与【已撤回】
     * 废除 ConstraintSet.clone/applyTo，锚点严格绑定在真实气泡直接子容器 (bubbleChild) 上，杜绝全局重新排版
     * 关键性能优化：优先复用已存在的 LayoutParams 对象，仅当首次初始化或 bubbleId 发生变化时才定点更新反射字段，严禁逐帧重新 createLayoutParams 构造短命对象
     */
    private static void applyConstraints(ViewGroup rootView, View bubbleChild,
                                         View tvFlash, boolean isFlash,
                                         View tvRecall, View borderOverlay, boolean isRecalled) {
        if (bubbleChild == null || rootView == null) return;

        if (bubbleChild.getId() == View.NO_ID) {
            bubbleChild.setId(View.generateViewId());
        }

        int bubbleId = bubbleChild.getId();
        Context ctx = rootView.getContext();

        ensureLayoutParamsReflection(ctx.getClassLoader());
        if (!sLpInitialized || sLpClass == null) {
            return;
        }

        try {
            // 1. [已撤回] 徽标：复用已有 LayoutParams，仅当首次初始化或 bubbleId 变动时反射更新约束
            if (isRecalled && tvRecall != null) {
                Object tagRecall = tvRecall.getTag(TAG_KEY_APPLIED_BUBBLE_ID);
                Integer appliedBubbleId = (tagRecall instanceof Integer) ? (Integer) tagRecall : null;
                ViewGroup.LayoutParams lp = tvRecall.getLayoutParams();
                boolean needUpdate = (appliedBubbleId == null || appliedBubbleId != bubbleId || lp == null || !sLpClass.isInstance(lp));
                if (needUpdate) {
                    if (lp == null || !sLpClass.isInstance(lp)) {
                        lp = createLayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                    }
                    if (lp != null) {
                        sFieldTopToTop.set(lp, bubbleId);
                        sFieldEndToEnd.set(lp, bubbleId);
                        int topMargin = dp2px(ctx, 3f);
                        int rightMargin = dp2px(ctx, 6f);
                        sFieldTopMargin.setInt(lp, topMargin);
                        sFieldRightMargin.setInt(lp, rightMargin);
                        if (lp instanceof ViewGroup.MarginLayoutParams) {
                            ((ViewGroup.MarginLayoutParams) lp).setMarginEnd(rightMargin);
                        }
                        tvRecall.setLayoutParams(lp);
                        tvRecall.setTag(TAG_KEY_APPLIED_BUBBLE_ID, bubbleId);
                    }
                }
            }

            // 2. [闪照] 徽标：复用已有 LayoutParams，仅当锚点或 bubbleId 变动时反射更新约束
            if (isFlash && tvFlash != null) {
                boolean hasRecall = (isRecalled && tvRecall != null);
                int flashState = hasRecall ? (-bubbleId) : bubbleId;
                Object tagFlash = tvFlash.getTag(TAG_KEY_APPLIED_BUBBLE_ID);
                Integer appliedState = (tagFlash instanceof Integer) ? (Integer) tagFlash : null;
                ViewGroup.LayoutParams lp = tvFlash.getLayoutParams();
                boolean needUpdate = (appliedState == null || appliedState != flashState || lp == null || !sLpClass.isInstance(lp));
                if (needUpdate) {
                    if (lp == null || !sLpClass.isInstance(lp)) {
                        lp = createLayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                    }
                    if (lp != null) {
                        sFieldTopToTop.set(lp, bubbleId);
                        int topMargin = dp2px(ctx, 3f);
                        sFieldTopMargin.setInt(lp, topMargin);
                        if (hasRecall) {
                            sFieldEndToStart.set(lp, ID_RECALL_BADGE);
                            sFieldEndToEnd.set(lp, -1);
                            int rightMargin = dp2px(ctx, 4f);
                            sFieldRightMargin.setInt(lp, rightMargin);
                            if (lp instanceof ViewGroup.MarginLayoutParams) {
                                ((ViewGroup.MarginLayoutParams) lp).setMarginEnd(rightMargin);
                            }
                        } else {
                            sFieldEndToEnd.set(lp, bubbleId);
                            sFieldEndToStart.set(lp, -1);
                            int rightMargin = dp2px(ctx, 6f);
                            sFieldRightMargin.setInt(lp, rightMargin);
                            if (lp instanceof ViewGroup.MarginLayoutParams) {
                                ((ViewGroup.MarginLayoutParams) lp).setMarginEnd(rightMargin);
                            }
                        }
                        tvFlash.setLayoutParams(lp);
                        tvFlash.setTag(TAG_KEY_APPLIED_BUBBLE_ID, flashState);
                    }
                }
            }

            // 3. [撤回红框] 覆盖层：复用已有 LayoutParams，仅当首次初始化或 bubbleId 变动时反射更新约束
            if (isRecalled && borderOverlay != null) {
                Object tagBorder = borderOverlay.getTag(TAG_KEY_APPLIED_BUBBLE_ID);
                Integer appliedBubbleId = (tagBorder instanceof Integer) ? (Integer) tagBorder : null;
                ViewGroup.LayoutParams lp = borderOverlay.getLayoutParams();
                boolean needUpdate = (appliedBubbleId == null || appliedBubbleId != bubbleId || lp == null || !sLpClass.isInstance(lp));
                if (needUpdate) {
                    if (lp == null || !sLpClass.isInstance(lp)) {
                        lp = createLayoutParams(0, 0);
                    }
                    if (lp != null) {
                        sFieldTopToTop.set(lp, bubbleId);
                        sFieldBottomToBottom.set(lp, bubbleId);
                        sFieldStartToStart.set(lp, bubbleId);
                        sFieldEndToEnd.set(lp, bubbleId);
                        borderOverlay.setLayoutParams(lp);
                        borderOverlay.setTag(TAG_KEY_APPLIED_BUBBLE_ID, bubbleId);
                    }
                }
            }
        } catch (Exception e) {
            AppLogger.d(TAG, "设置 LayoutParams 异常: " + e.getMessage());
        }
    }

    private static synchronized void ensureLayoutParamsReflection(ClassLoader cl) {
        if (sLpInitialized) return;
        try {
            Class<?> lpClz = null;
            if (cl != null) {
                try {
                    lpClz = cl.loadClass("androidx.constraintlayout.widget.ConstraintLayout$LayoutParams");
                } catch (ClassNotFoundException ignored) {
                }
            }
            if (lpClz == null) {
                try {
                    lpClz = Class.forName("androidx.constraintlayout.widget.ConstraintLayout$LayoutParams", false, BubbleBadgeHelper.class.getClassLoader());
                } catch (ClassNotFoundException ignored) {
                }
            }
            if (lpClz != null) {
                sLpClass = lpClz;
                sLpCtor = lpClz.getConstructor(int.class, int.class);
                sLpCtor.setAccessible(true);
                sFieldTopToTop = lpClz.getField("topToTop");
                sFieldTopToTop.setAccessible(true);
                sFieldEndToEnd = lpClz.getField("endToEnd");
                sFieldEndToEnd.setAccessible(true);
                sFieldBottomToBottom = lpClz.getField("bottomToBottom");
                sFieldBottomToBottom.setAccessible(true);
                sFieldStartToStart = lpClz.getField("startToStart");
                sFieldStartToStart.setAccessible(true);
                sFieldEndToStart = lpClz.getField("endToStart");
                sFieldEndToStart.setAccessible(true);

                try {
                    sFieldTopMargin = lpClz.getField("topMargin");
                } catch (NoSuchFieldException e) {
                    sFieldTopMargin = ViewGroup.MarginLayoutParams.class.getField("topMargin");
                }
                sFieldTopMargin.setAccessible(true);

                try {
                    sFieldRightMargin = lpClz.getField("rightMargin");
                } catch (NoSuchFieldException e) {
                    sFieldRightMargin = ViewGroup.MarginLayoutParams.class.getField("rightMargin");
                }
                sFieldRightMargin.setAccessible(true);

                sLpInitialized = true;
                AppLogger.d(TAG, "ConstraintLayout$LayoutParams 反射缓存初始化成功");
            }
        } catch (Exception e) {
            AppLogger.d(TAG, "ConstraintLayout$LayoutParams 反射缓存初始化安全跳过: " + e.getMessage());
        }
    }

    private static ViewGroup.LayoutParams createLayoutParams(int width, int height) {
        if (sLpCtor == null) return null;
        try {
            return (ViewGroup.LayoutParams) sLpCtor.newInstance(width, height);
        } catch (Exception e) {
            AppLogger.d(TAG, "实例化 ConstraintLayout$LayoutParams 失败: " + e.getMessage());
            return null;
        }
    }

    /**
     * 精确获取当前消息气泡/图片在 rootView 下的直接子 View
     * 优先从 View Tag 缓存中读取已识别的目标 View，消除滑动路径中的递归与深度扫描
     */
    private static View findBubbleChild(ViewGroup root) {
        if (root == null) return null;

        // 策略 1: 优先从 View Tag 缓存读取已缓存的目标 View，若命中且 parent == root 直接返回
        Object tagVal = root.getTag(TAG_KEY_BUBBLE_CHILD);
        if (tagVal instanceof View) {
            View cached = (View) tagVal;
            if (cached.getParent() == root) {
                return cached;
            }
        }

        // 策略 2: 优先使用来自 BaseContentComponent (A1/R0/V0) 动态回溯锁定的 100% 精确映射
        java.lang.ref.WeakReference<View> ref = rootToBubbleChild.get(root);
        View compChild = ref != null ? ref.get() : null;
        if (compChild != null && compChild.getParent() == root) {
            root.setTag(TAG_KEY_BUBBLE_CHILD, compChild);
            return compChild;
        }

        // 策略 3: 首次通过 BubbleLayoutCompatPress / bubble.BubbleLayout 识别后立即存入 root.setTag
        for (int i = 0; i < root.getChildCount(); i++) {
            View child = root.getChildAt(i);
            if (child == null) continue;
            String clsName = child.getClass().getName();
            if (clsName.contains("BubbleLayoutCompatPress") || clsName.contains("bubble.BubbleLayout")) {
                root.setTag(TAG_KEY_BUBBLE_CHILD, child);
                return child;
            }
        }

        return null;
    }

    private static int dp2px(Context context, float dp) {
        if (context == null) return (int) dp;
        return (int) (dp * context.getResources().getDisplayMetrics().density + 0.5f);
    }
}
