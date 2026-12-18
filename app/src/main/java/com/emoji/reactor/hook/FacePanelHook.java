package com.emoji.reactor.hook;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.text.Spannable;
import android.text.SpannableString;
import android.text.style.ImageSpan;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.emoji.reactor.R;
import com.emoji.reactor.util.AppLogger;
import com.emoji.reactor.util.QQConstants;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * "发表情"功能钩子 (FacePanelHook) — 悬浮窗交互版
 *
 * 交互设计 (用户要求): 与"贴表情"(长按消息菜单) 完全分离,
 * 在私聊/群聊界面注入可拖动悬浮球 (纯图片半透明), 点击弹出表情网格浮窗,
 * 点击表情把 [表情名] 标记插入聊天输入框 — 可单独发送或与文字混排,
 * 发送时由 FaceSendInterceptor 在内核 sendMsg 入口把标记转换为官方
 * FaceElement (与原生 QQ 表情同协议, 效果完全一致)。
 *
 * 作用域契约 (用户要求, 覆盖 reverse-specs.md 中"贴表情仅群聊"的旧约束):
 *   - 私聊 (chatType == 1) 与群聊 (chatType == 2) 均注入与转换; 频道/临时会话不注入;
 *   - 悬浮球仅存在于宿主 Activity 的 DecorView, 随页面关闭自动销毁, 无系统窗口权限需求。
 */
public class FacePanelHook {

    private static final String TAG = "QQEmojiReactor_FacePanel";
    public static final String KEY = "feature_send_face";

    /** 悬浮球视图 tag (防重注入) */
    private static final String FLOAT_BALL_TAG = "qq_emoji_reactor_send_face_ball";

    private static final android.os.Handler MAIN = new android.os.Handler(android.os.Looper.getMainLooper());

    /** 图标解码有界线程池（避免滑动 GridView 时无界 new Thread 引发线程风暴） */
    private static final java.util.concurrent.ThreadPoolExecutor ICON_EXECUTOR =
            new java.util.concurrent.ThreadPoolExecutor(
                    2, 3, 30L, java.util.concurrent.TimeUnit.SECONDS,
                    new java.util.concurrent.ArrayBlockingQueue<>(128),
                    new java.util.concurrent.ThreadFactory() {
                        private final java.util.concurrent.atomic.AtomicInteger seq = new java.util.concurrent.atomic.AtomicInteger(1);
                        @Override
                        public Thread newThread(Runnable r) {
                            Thread t = new Thread(r, "FacePanel-Icon-" + seq.getAndIncrement());
                            t.setDaemon(true);
                            return t;
                        }
                    },
                    new java.util.concurrent.ThreadPoolExecutor.DiscardOldestPolicy());

    /** 已加载的表情图标内存缓存，命中时零异步切换 */
    private static final android.util.LruCache<Integer, Bitmap> sFaceBitmapCache =
            new android.util.LruCache<>(128);

    public static void init(ClassLoader cl) {
        if (cl == null) return;
        hookTopActivityTracker();
        hookMsgComponent(cl);
    }

    // ==================== 会话探测通道 (贴表情同源已验证链路) ====================
    //
    // QQ 9.2.80 的 AIO Activity 类名随版本动态演进, Intent 亦无稳定 aio_param 结构,
    // 猜类名方案不可靠。改用贴表情功能 (MessageMenuHook) 同源且已被长期验证的链路:
    //   BaseContentComponent (每条消息气泡渲染必经) → AIOMsgItem → MsgRecord.chatType/peerUid
    // 该通道版本无关, 进入聊天界面渲染消息列表时必然触发, 会话信息精确无歧义。

    /** 前台 Activity 跟踪 (悬浮球宿主解析) */
    private static volatile java.lang.ref.WeakReference<Activity> sTopActivity = new java.lang.ref.WeakReference<>(null);

    /** 当前悬浮球挂载状态 (会话级去重) */
    private static volatile java.lang.ref.WeakReference<Activity> sBallActivity = new java.lang.ref.WeakReference<>(null);
    private static volatile String sBallPeerUid = "";

    /** 上一次处理的消息项 (滚动风暴 O(1) 去重) */
    private static volatile java.lang.ref.WeakReference<Object> sLastMsgItem = new java.lang.ref.WeakReference<>(null);

    /** 悬浮球存活守护: 离开聊天页 (AIO 输入框消失) 后自动移除, 避免残留到消息/联系人页 */
    private static volatile Runnable sGuardRunnable = null;
    private static volatile java.lang.ref.WeakReference<Activity> sGuardActivity = new java.lang.ref.WeakReference<>(null);
    private static volatile int sGuardMissCount = 0;
    private static volatile String sAioEditorClassName = null;
    private static final long GUARD_INTERVAL_MS = 500L;
    private static final int GUARD_MISS_THRESHOLD = 2;

    /** MsgRecord 会话字段缓存 */
    private static volatile Field sChatTypeField;
    private static volatile Field sPeerUidField;

    /** 宿主 Activity 类名诊断开关 (仅首次命中时打印一次) */
    private static volatile boolean sHostClassLogged = false;

    private static void hookTopActivityTracker() {
        try {
            XposedBridge.hookAllMethods(android.app.Activity.class, "onResume", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (param.thisObject instanceof Activity) {
                        sTopActivity = new java.lang.ref.WeakReference<>((Activity) param.thisObject);
                    }
                }
            });
            // 切到其它页面/应用/锁屏: 立即移除球。回到聊天页时 Q1 消息轮询会重新挂球。
            XposedBridge.hookAllMethods(android.app.Activity.class, "onPause", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (param.thisObject == sBallActivity.get()) {
                        sBallActivity = new java.lang.ref.WeakReference<>(null);
                        sBallPeerUid = "";
                        final Activity act = (Activity) param.thisObject;
                        MAIN.post(() -> removeFloatingBall(act));
                    }
                }
            });
            AppLogger.i(TAG, "已部署前台 Activity 跟踪器 (含 onPause 离场清理)");
        } catch (Throwable t) {
            AppLogger.e(TAG, "hookTopActivityTracker 部署失败", t);
        }
    }

    private static void hookMsgComponent(ClassLoader cl) {
        try {
            Class<?> baseCompClass = XposedHelpers.findClassIfExists(
                    "com.tencent.mobileqq.aio.msglist.holder.component.BaseContentComponent", cl);
            Class<?> msgItemClass = XposedHelpers.findClassIfExists(
                    "com.tencent.mobileqq.aio.msg.AIOMsgItem", cl);
            if (baseCompClass == null || msgItemClass == null) {
                AppLogger.e(TAG, "BaseContentComponent/AIOMsgItem 未找到, 悬浮球会话探测不可用");
                return;
            }
            // 与 MessageMenuHook 同源签名发现: 返回 AIOMsgItem 的无参方法 (每条消息渲染必经)
            for (Method m : baseCompClass.getDeclaredMethods()) {
                if (m.getReturnType().equals(msgItemClass) && m.getParameterTypes().length == 0) {
                    XposedBridge.hookAllMethods(baseCompClass, m.getName(), new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                handleMsgPolled(param.thisObject, param.getResult());
                            } catch (Throwable t) {
                                AppLogger.d(TAG, "handleMsgPolled 安全跳过: " + t.getMessage());
                            }
                        }
                    });
                    AppLogger.i(TAG, "已部署消息组件会话探测通道: BaseContentComponent." + m.getName() + "()");
                    return;
                }
            }
            AppLogger.e(TAG, "未发现 AIOMsgItem 取值方法, 悬浮球会话探测不可用");
        } catch (Throwable t) {
            AppLogger.e(TAG, "hookMsgComponent 部署失败", t);
        }
    }

    /**
     * 消息组件轮询处理: 提取会话 → 更新/移除悬浮球。
     * 高频路径已做三重去重 (同消息项短路 / 同会话短路 / 字段缓存), 开销可忽略。
     */
    private static void handleMsgPolled(Object component, Object aioMsgItem) {
        if (aioMsgItem == null) return;
        // 去重 1: 同一消息项的重复轮询直接跳过 (滚动风暴)
        if (sLastMsgItem.get() == aioMsgItem) return;

        Object msgRecord = extractMsgRecordCached(aioMsgItem);
        if (msgRecord == null) return;
        sLastMsgItem = new java.lang.ref.WeakReference<>(aioMsgItem);

        int chatType = readChatType(msgRecord);
        String peerUid = readPeerUid(msgRecord);
        if (peerUid == null) peerUid = "";

        // 宿主 Activity 解析: 优先前台跟踪器, 兜底组件 Context 字段链
        Activity activity = sTopActivity.get();
        if (activity == null || activity.isFinishing()) {
            activity = resolveActivity(resolveActivityFromComponent(component));
        }
        if (activity == null || activity.isFinishing()) return;

        if (!sHostClassLogged) {
            sHostClassLogged = true;
            AppLogger.i(TAG, "聊天宿主 Activity: " + activity.getClass().getName()
                    + " | chatType=" + chatType + ", peerUid=" + peerUid);
        }

        // 去重 2: 受支持会话(私聊/群聊)且会话未变且球已挂且配置未变 → 短路 (最高频路径)
        if (isSupportedChat(chatType)
                && activity == sBallActivity.get()
                && peerUid.equals(sBallPeerUid)
                && RemoteConfigHelper.isModuleEnabled(activity)
                && RemoteConfigHelper.isFeatureEnabled(activity, KEY, true)
                && !filterVerified(RemoteConfigHelper.getFacePanelIds(activity)).isEmpty()) {
            return;
        }

        // 非受支持会话 (频道/临时会话/未知类型): 移除球并复位状态
        if (!isSupportedChat(chatType)) {
            if (sBallActivity.get() != null) {
                sBallActivity = new java.lang.ref.WeakReference<>(null);
                sBallPeerUid = "";
                final Activity act = activity;
                MAIN.post(() -> removeFloatingBall(act));
            }
            return;
        }

        // 会话变化或新宿主: 记录状态并异步挂球 (含开关与白名单守卫)
        sBallActivity = new java.lang.ref.WeakReference<>(activity);
        sBallPeerUid = peerUid;
        final Activity act = activity;
        final SessionInfo session = new SessionInfo(chatType, peerUid);
        MAIN.post(() -> ensureFloatingBall(act, session));
    }

    /**
     * 支持"发表情"的会话类型: 私聊 (C2C=1) 与群聊 (GROUP=2)。
     * 频道/临时会话等不注入; chatType 读取失败时返回 -1, 由调用方短路/移除。
     */
    private static boolean isSupportedChat(int chatType) {
        return chatType == QQConstants.CHAT_TYPE_C2C
                || chatType == QQConstants.CHAT_TYPE_GROUP;
    }

    /** 挂球守卫 + 注入 (主线程执行): 开关/白名单检查与视图注入 */
    private static void ensureFloatingBall(Activity activity, SessionInfo session) {
        try {
            if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;

            // 1. 开关守卫: 模块总开关 + 本功能子开关
            if (!RemoteConfigHelper.isModuleEnabled(activity)
                    || !RemoteConfigHelper.isFeatureEnabled(activity, KEY, true)) {
                removeFloatingBall(activity);
                return;
            }

            // 2. 面板白名单 (QQ 已验证集合) 为空时不注入
            if (filterVerified(RemoteConfigHelper.getFacePanelIds(activity)).isEmpty()) {
                removeFloatingBall(activity);
                return;
            }

            // 3. 注入悬浮球 (防重: 已存在则仅刷新会话信息)
            attachFloatingBall(activity, session);
            // 4. 启动存活守护: 聊天页内 AIO 输入框消失即自动移除, 杜绝残留到消息/联系人页
            startBallGuard(activity);
        } catch (Throwable t) {
            AppLogger.e(TAG, "ensureFloatingBall 异常", t);
        }
    }

    // ==================== 悬浮球存活守护 ====================

    /**
     * QQ 9.2.80 的聊天页与消息/联系人页同属 SplashActivity (Fragment 切换),
     * 退出聊天页既不触发 Activity 生命周期, 也不再产生 AIO 消息组件轮询,
     * 因此原有"按 chatType 移除"的路径永远不会被调用 → 球残留。
     * 这里用"AIO 输入框是否还在视图树中"作为在聊天页的唯一判据:
     * 类名首次由 findInputEditor 实测记录, 未记录时按 "aio" 启发式匹配。
     */
    private static void startBallGuard(Activity activity) {
        if (activity == null) return;
        if (sGuardRunnable != null && sGuardActivity.get() == activity) return;
        stopBallGuard();
        sGuardActivity = new java.lang.ref.WeakReference<>(activity);
        final java.lang.ref.WeakReference<Activity> ref = new java.lang.ref.WeakReference<>(activity);
        Runnable guard = new Runnable() {
            @Override
            public void run() {
                Activity act = ref.get();
                if (act == null || act.isFinishing() || act.isDestroyed()
                        || sBallActivity.get() == null) {
                    stopBallGuard();
                    return;
                }
                if (isAioChatVisible(act)) {
                    sGuardMissCount = 0;
                } else {
                    sGuardMissCount++;
                    if (sGuardMissCount >= GUARD_MISS_THRESHOLD) {
                        AppLogger.i(TAG, "已离开聊天页 (AIO 输入框消失), 自动移除悬浮球");
                        sBallActivity = new java.lang.ref.WeakReference<>(null);
                        sBallPeerUid = "";
                        removeFloatingBall(act);
                        stopBallGuard();
                        return;
                    }
                }
                MAIN.postDelayed(this, GUARD_INTERVAL_MS);
            }
        };
        sGuardRunnable = guard;
        sGuardMissCount = 0;
        MAIN.postDelayed(guard, GUARD_INTERVAL_MS);
    }

    private static void stopBallGuard() {
        Runnable r = sGuardRunnable;
        if (r != null) {
            MAIN.removeCallbacks(r);
            sGuardRunnable = null;
        }
        sGuardActivity = new java.lang.ref.WeakReference<>(null);
        sGuardMissCount = 0;
    }

    /** 当前视图树里是否仍存在 AIO 聊天输入框 (无日志, 供高频守护调用) */
    private static boolean isAioChatVisible(Activity activity) {
        try {
            ViewGroup decor = (ViewGroup) activity.getWindow().getDecorView();
            return findAioEditor(decor, 0);
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean findAioEditor(View v, int depth) {
        if (v == null || depth > 40) return false;
        if (v instanceof android.widget.EditText && v.isShown() && v.getWidth() > 0) {
            String cn = v.getClass().getName();
            if (sAioEditorClassName != null) {
                if (cn.equals(sAioEditorClassName)) return true;
            } else if (cn.toLowerCase().contains("aio")) {
                return true;
            }
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                if (findAioEditor(g.getChildAt(i), depth + 1)) return true;
            }
        }
        return false;
    }

    // ==================== 反射提取 (缓存化) ====================

    /** 当前聊天会话信息 (chatType + peerUid) */
    static final class SessionInfo {
        final int chatType;
        final String peerUid;

        SessionInfo(int chatType, String peerUid) {
            this.chatType = chatType;
            this.peerUid = peerUid;
        }
    }

    /** AIOMsgItem → MsgRecord 通道缓存: Method (方法通道) / Field (字段通道) / NEGATIVE (无通道) */
    private static final java.util.concurrent.ConcurrentHashMap<Class<?>, Object> sMsgRecordCache =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final Object NEGATIVE = new Object();

    /** AIOMsgItem → MsgRecord (getMsgRecord() 方法优先, msgRecord 公有字段兜底, 结果按类缓存) */
    private static Object extractMsgRecordCached(Object aioMsgItem) {
        Class<?> cls = aioMsgItem.getClass();
        Object channel = sMsgRecordCache.get(cls);
        if (channel == NEGATIVE) return null;
        try {
            if (channel instanceof Method) {
                return ((Method) channel).invoke(aioMsgItem);
            }
            if (channel instanceof Field) {
                return ((Field) channel).get(aioMsgItem);
            }
            // 首次解析: getMsgRecord() → getRecord() → msgRecord 字段 → 自身即 MsgRecord → 负缓存
            Method m = null;
            try {
                m = cls.getMethod("getMsgRecord");
            } catch (Throwable ignored) {
                AppLogger.logOnce(TAG, "probe", ignored);
            }
            if (m == null) {
                try {
                    m = cls.getMethod("getRecord");
                } catch (Throwable ignored) {
                    AppLogger.logOnce(TAG, "probe", ignored);
                }
            }
            if (m != null) {
                sMsgRecordCache.put(cls, m);
                return m.invoke(aioMsgItem);
            }
            try {
                Field f = cls.getField("msgRecord");
                sMsgRecordCache.put(cls, f);
                return f.get(aioMsgItem);
            } catch (Throwable ignored) {
                AppLogger.logOnce(TAG, "probe", ignored);
            }
            if (cls.getName().contains("MsgRecord")) {
                return aioMsgItem;
            }
            sMsgRecordCache.put(cls, NEGATIVE);
            return null;
        } catch (Throwable t) {
            AppLogger.d(TAG, "extractMsgRecordCached 安全跳过: " + t.getMessage());
            return null;
        }
    }

    /** MsgRecord.chatType (字段缓存, FlashPicFeature 同源已验证字段名) */
    private static int readChatType(Object msgRecord) {
        try {
            Field f = sChatTypeField;
            if (f == null) {
                f = findFieldInHierarchy(msgRecord.getClass(), "chatType");
                if (f == null) return -1;
                sChatTypeField = f;
            }
            Object v = f.get(msgRecord);
            return v instanceof Number ? ((Number) v).intValue() : -1;
        } catch (Throwable t) {
            return -1;
        }
    }

    /** MsgRecord.peerUid (字段缓存) */
    private static String readPeerUid(Object msgRecord) {
        try {
            Field f = sPeerUidField;
            if (f == null) {
                f = findFieldInHierarchy(msgRecord.getClass(), "peerUid");
                if (f == null) return null;
                sPeerUidField = f;
            }
            Object v = f.get(msgRecord);
            return v != null ? v.toString() : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static Field findFieldInHierarchy(Class<?> cls, String name) {
        Class<?> cur = cls;
        while (cur != null && cur != Object.class) {
            try {
                Field f = cur.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {
            }
            cur = cur.getSuperclass();
        }
        return null;
    }

    /** 从消息组件实例解析 Context (遍历组件字段链, MessageMenuHook 同源模式) */
    private static Context resolveActivityFromComponent(Object comp) {
        try {
            Class<?> c = comp.getClass();
            while (c != null && c != Object.class) {
                for (Field f : c.getDeclaredFields()) {
                    if (Context.class.isAssignableFrom(f.getType())) {
                        f.setAccessible(true);
                        Object val = f.get(comp);
                        if (val instanceof Context) return (Context) val;
                    }
                }
                c = c.getSuperclass();
            }
        } catch (Throwable ignored) {
            AppLogger.logOnce(TAG, "probe", ignored);
        }
        return null;
    }

    // ==================== 可拖动悬浮球 ====================

    /** 悬浮球常态透明度 (半透屏) */
    private static final float BALL_ALPHA_IDLE = 0.65f;
    /** 拖动中透明度 (提升可见性) */
    private static final float BALL_ALPHA_DRAG = 0.95f;

    private static void attachFloatingBall(Activity activity, SessionInfo session) {
        ViewGroup decor = (ViewGroup) activity.getWindow().getDecorView();
        View existing = decor.findViewWithTag(FLOAT_BALL_TAG);
        if (existing != null) {
            // 已存在: 仅刷新会话信息
            existing.setTag(R.id.tag_face_session, session);
            return;
        }

        int size = dp(activity, 46);
        android.util.DisplayMetrics dm = activity.getResources().getDisplayMetrics();

        // 悬浮球内容: 自定义图片 → 默认模块 App 图标 (QQ media 镜像文件) → "😊" 文字兜底
        // (QQ 进程内无法引用模块 R 资源, 图标统一走文件直读)
        File customIcon = com.emoji.reactor.util.StoragePaths.getQqMediaBallIconFile();
        File defaultIcon = com.emoji.reactor.util.StoragePaths.getQqMediaBallDefaultIconFile();
        View contentView;
        if (customIcon.exists() && customIcon.length() > 0) {
            contentView = createIconBall(activity, customIcon);
            AppLogger.i(TAG, "悬浮球使用自定义图片");
        } else if (defaultIcon.exists() && defaultIcon.length() > 0) {
            contentView = createIconBall(activity, defaultIcon);
        } else {
            contentView = createEmojiFallbackBall(activity);
        }

        contentView.setTag(FLOAT_BALL_TAG);
        contentView.setTag(R.id.tag_face_session, session);
        contentView.setAlpha(BALL_ALPHA_IDLE);

        // 位置: 右上角"三个横线"聊天设置按钮的下方 (标题栏高度 + 状态栏 ≈ 92dp), 可拖动微调
        android.widget.FrameLayout.LayoutParams lp = new android.widget.FrameLayout.LayoutParams(size, size);
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.leftMargin = Math.max(dp(activity, 8), dm.widthPixels - size - dp(activity, 12));
        lp.topMargin = dp(activity, 92);

        contentView.setOnTouchListener(new DragClickListener(activity, contentView, lp, dp(activity, 8)));
        decor.addView(contentView, lp);
        AppLogger.i(TAG, "悬浮球已注入聊天界面 (chatType=" + session.chatType
                + ", peerUid=" + session.peerUid + ", 位置: 右上角设置按钮下方)");
    }

    /** 图标型悬浮球: 纯图片无背景底 (图片异步解码, 先建壳) */
    private static View createIconBall(Activity activity, File iconFile) {
        android.widget.FrameLayout container = new android.widget.FrameLayout(activity);

        ImageView iv = new ImageView(activity);
        iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        container.addView(iv, new android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 异步解码图标文件 (避免主线程 IO)
        final ImageView ivRef = iv;
        ICON_EXECUTOR.execute(() -> {
            Bitmap bm = android.graphics.BitmapFactory.decodeFile(iconFile.getAbsolutePath());
            if (bm == null) return;
            MAIN.post(() -> {
                try {
                    ivRef.setImageBitmap(bm);
                } catch (Exception ignored) {
                    AppLogger.logOnce(TAG, "probe", ignored);
                }
            });
        });

        return container;
    }

    /** 文字兜底悬浮球: 😊 */
    private static View createEmojiFallbackBall(Activity activity) {
        TextView ball = new TextView(activity);
        ball.setText("😊");
        ball.setTextSize(22);
        ball.setGravity(Gravity.CENTER);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(0x66000000);
        ball.setBackground(bg);
        return ball;
    }

    private static void removeFloatingBall(Activity activity) {
        stopBallGuard();
        try {
            ViewGroup decor = (ViewGroup) activity.getWindow().getDecorView();
            View existing = decor.findViewWithTag(FLOAT_BALL_TAG);
            if (existing != null) {
                decor.removeView(existing);
            }
        } catch (Throwable ignored) {
            AppLogger.logOnce(TAG, "probe", ignored);
        }
    }

    /**
     * 拖动 + 点击复合手势监听: 位移 ≤ 阈值判定为点击, 否则为拖动并实时跟随
     */
    private static final class DragClickListener implements View.OnTouchListener {
        private final Activity activity;
        private final View ball;
        private final android.widget.FrameLayout.LayoutParams lp;
        private final float touchSlopPx;
        private float downRawX, downRawY;
        private boolean dragging = false;

        DragClickListener(Activity activity, View ball, android.widget.FrameLayout.LayoutParams lp, int touchSlopPx) {
            this.activity = activity;
            this.ball = ball;
            this.lp = lp;
            this.touchSlopPx = touchSlopPx;
        }

        @Override
        public boolean onTouch(View v, MotionEvent event) {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downRawX = event.getRawX();
                    downRawY = event.getRawY();
                    dragging = false;
                    ball.setAlpha(BALL_ALPHA_DRAG);
                    return true;
                case MotionEvent.ACTION_MOVE:
                    float dx = event.getRawX() - downRawX;
                    float dy = event.getRawY() - downRawY;
                    if (!dragging && (Math.abs(dx) > touchSlopPx || Math.abs(dy) > touchSlopPx)) {
                        dragging = true;
                    }
                    if (dragging) {
                        lp.leftMargin += (int) dx;
                        lp.topMargin += (int) dy;
                        downRawX = event.getRawX();
                        downRawY = event.getRawY();
                        try {
                            ball.setLayoutParams(lp);
                        } catch (Throwable ignored) {
                            AppLogger.logOnce(TAG, "probe", ignored);
                        }
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    ball.setAlpha(BALL_ALPHA_IDLE);
                    if (!dragging && event.getActionMasked() == MotionEvent.ACTION_UP) {
                        Object s = v.getTag(R.id.tag_face_session);
                        if (s instanceof SessionInfo) {
                            showFacePanel(activity, (SessionInfo) s);
                        }
                    }
                    return true;
                default:
                    return false;
            }
        }
    }

    // ==================== 表情网格浮窗 ====================

    private static void showFacePanel(Activity activity, SessionInfo session) {
        try {
            if (activity.isFinishing()) return;
            List<Integer> panelIds = filterVerified(RemoteConfigHelper.getFacePanelIds(activity));
            if (panelIds.isEmpty()) {
                toast(activity, "面板白名单为空或均无效, 请在模块设置中配置");
                return;
            }
            // 打开面板即确保发送拦截器就绪 (用户点击发送前完成部署)
            FaceSendInterceptor.ensureHooked();
            showFacePanelDialog(activity, session, panelIds);
        } catch (Throwable t) {
            AppLogger.e(TAG, "showFacePanel 异常", t);
        }
    }

    /** 规整白名单: 仅过滤 null/非法 ID, 保留全部官方表情 (不再收窄到落盘子集) */
    private static List<Integer> filterVerified(List<Integer> panelIds) {
        List<Integer> result = new ArrayList<>();
        if (panelIds == null) return result;
        for (Integer id : panelIds) {
            if (id != null && id >= 0) result.add(id);
        }
        return result;
    }

    /**
     * 弹出用户自定义表情面板浮窗 (GridView 网格)
     * 图标优先从 Dumper 落盘 PNG 直读 (FaceMetaStore), 失败降级为名称文字
     * 点击表情: 插入 [表情名] 标记到聊天输入框 (可单独发送/与文字混排, 发送时自动转换为官方表情)
     */
    public static void showFacePanelDialog(Context context, SessionInfo session, List<Integer> panelIds) {
        try {
            if (context == null || session == null || panelIds == null || panelIds.isEmpty()) return;
            android.app.Activity activity = resolveActivity(context);
            if (activity == null || activity.isFinishing()) {
                AppLogger.e(TAG, "当前 Context 并非有效运行中的 Activity，取消弹窗", null);
                return;
            }

            LinearLayout root = new LinearLayout(activity);
            root.setOrientation(LinearLayout.VERTICAL);
            int pad = dp(activity, 12);
            root.setPadding(pad, pad, pad, pad);

            TextView title = new TextView(activity);
            title.setText("🚀 发表情 (点击插入输入框)");
            title.setTextSize(16);
            title.setTextColor(Color.WHITE);
            title.setGravity(Gravity.CENTER);
            root.addView(title, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            TextView tip = new TextView(activity);
            tip.setText("插入后可单独发送, 也可与文字一起发送");
            tip.setTextSize(11);
            tip.setTextColor(Color.GRAY);
            tip.setGravity(Gravity.CENTER);
            root.addView(tip, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            GridView grid = new GridView(activity);
            grid.setNumColumns(5);
            grid.setHorizontalSpacing(dp(activity, 4));
            grid.setVerticalSpacing(dp(activity, 8));
            grid.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
            LinearLayout.LayoutParams gridLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(activity, 250));
            gridLp.topMargin = dp(activity, 10);
            root.addView(grid, gridLp);

            List<Integer> ids = new ArrayList<>(panelIds);
            List<String> names = new ArrayList<>();
            for (Integer id : ids) {
                names.add(FaceMetaStore.resolveName(id));
            }

            FaceGridAdapter adapter = new FaceGridAdapter(activity, ids, names);
            grid.setAdapter(adapter);
            final AlertDialog[] dialogRef = new AlertDialog[1];
            grid.setOnItemClickListener((parent, view, position, rowId) -> {
                if (position < 0 || position >= ids.size()) return;
                int faceId = ids.get(position);
                String faceName = names.get(position);
                try {
                    if (dialogRef[0] != null) {
                        dialogRef[0].dismiss();
                    }
                } catch (Throwable ignored) {
                    AppLogger.logOnce(TAG, "probe", ignored);
                }
                // 插入 [表情名] 标记到输入框 (发送时由 FaceSendInterceptor 转换为官方表情元素)
                insertTokenToInput(activity, session, faceId, faceName);
            });

            AlertDialog dialog = new AlertDialog.Builder(activity)
                    .setView(root)
                    .setNegativeButton("取消", null)
                    .create();
            dialogRef[0] = dialog;
            dialog.show();
        } catch (Throwable t) {
            AppLogger.e(TAG, "showFacePanelDialog 异常", t);
        }
    }

    // ==================== 输入框插入 ====================

    /**
     * 把 [表情名] 标记插入聊天输入框光标处 (选中文字将被替换)
     * 找不到输入框时兜底直接发送 (内核 sendMsg, 与官方同路径)
     */
    private static void insertTokenToInput(Activity activity, SessionInfo session, int faceId, String faceName) {
        try {
            FaceSendInterceptor.ensureHooked();
            android.widget.EditText editor = findInputEditor(activity);
            String token = "[" + faceName + "]";
            // 登记该标记, 发送时优先据此转换 (不依赖落盘名称表)
            FaceSendInterceptor.notePendingToken(faceId, faceName);
            if (editor != null) {
                editor.requestFocus();
                int start = Math.max(editor.getSelectionStart(), 0);
                int end = Math.max(editor.getSelectionEnd(), start);
                // 视觉上显示真实表情图标 (ImageSpan), 但底层字符仍是 [表情名] 标记:
                // QQ 发送时读取的文本不变, FaceSendInterceptor 照常转换为 FaceElement。
                CharSequence insert = buildTokenWithIcon(activity, faceId, token);
                editor.getText().replace(start, end, insert);
                int newPos = start + insert.length();
                editor.setSelection(newPos);
                AppLogger.i(TAG, "已插入输入框: " + token + " (faceId=" + faceId
                        + (insert instanceof SpannableString ? ", 带表情图标" : ", 无图标降级文字") + ")");
                return;
            }
            AppLogger.e(TAG, "未找到聊天输入框, 兜底直接发送", null);
            toast(activity, "未找到输入框, 已直接发送: " + faceName);
            QQMsgSender.sendFaceMessage(activity, session.chatType, session.peerUid,
                    faceId, 1, faceName, null);
        } catch (Throwable t) {
            AppLogger.e(TAG, "insertTokenToInput 异常", t);
            toast(activity, "插入失败: " + t.getMessage());
        }
    }

    /**
     * 构造带表情图标的输入文本: ImageSpan 只是视觉替换, 底层字符仍是 [表情名]。
     * QQ 发送时读取的文本不变, FaceSendInterceptor 仍可照常解析标记并转换为 FaceElement,
     * 因此"输入框显示真表情图 + 发出真 QQ 表情"两者可以同时成立。
     * 图标取不到时安全降级为纯文字标记 (不影响发送功能)。
     */
    private static CharSequence buildTokenWithIcon(Context ctx, int faceId, String token) {
        try {
            Drawable d = null;
            Bitmap bm = FaceMetaStore.loadFaceBitmap(faceId);
            if (bm != null) {
                d = new BitmapDrawable(ctx.getResources(), bm);
            } else {
                d = QQFaceIconLoader.loadFaceDrawable(faceId);
            }
            if (d == null) return token;
            int size = dp(ctx, 20);
            d.setBounds(0, 0, size, size);
            SpannableString ss = new SpannableString(token);
            ss.setSpan(new ImageSpan(d, ImageSpan.ALIGN_BOTTOM), 0, token.length(),
                    Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
            return ss;
        } catch (Throwable t) {
            AppLogger.d(TAG, "buildTokenWithIcon 降级为文字: " + t.getMessage());
            return token;
        }
    }

    /**
     * 定位聊天输入框: DFS 收集可见可编辑 EditText, 按启发式评分取最优
     * (焦点 > 祖先含 input/editor 语义 > 有提示文本)
     */
    private static android.widget.EditText findInputEditor(Activity activity) {
        try {
            ViewGroup decor = (ViewGroup) activity.getWindow().getDecorView();
            List<android.widget.EditText> candidates = new ArrayList<>();
            collectEditableViews(decor, candidates, 0);
            if (candidates.isEmpty()) return null;

            android.widget.EditText best = null;
            int bestScore = Integer.MIN_VALUE;
            for (android.widget.EditText et : candidates) {
                int score = 0;
                if (et.hasFocus() && et.isFocused()) score += 4;
                if (et.isEnabled() && et.getVisibility() == View.VISIBLE && et.getWidth() > 0) score += 1;
                String chain = buildAncestorChain(et);
                String lower = chain.toLowerCase();
                if (lower.contains("input") || lower.contains("editor") || lower.contains("edit")) score += 2;
                if (score > bestScore) {
                    bestScore = score;
                    best = et;
                }
            }
            if (best != null) {
                // 记录实测 AIO 输入框类名, 供存活守护做精确判据 (版本无关, 不误伤搜索框)
                sAioEditorClassName = best.getClass().getName();
                AppLogger.i(TAG, "输入框定位成功: " + best.getClass().getName() + " (score=" + bestScore + ")");
            }
            return best;
        } catch (Throwable t) {
            AppLogger.d(TAG, "findInputEditor 安全跳过: " + t.getMessage());
            return null;
        }
    }

    /** DFS 收集可见 EditText (深度限制 40 层, 防御异常 View 树) */
    private static void collectEditableViews(View view, List<android.widget.EditText> out, int depth) {
        if (view == null || depth > 40) return;
        if (view instanceof android.widget.EditText) {
            android.widget.EditText et = (android.widget.EditText) view;
            if (et.getVisibility() == View.VISIBLE && et.isEnabled()) out.add(et);
        }
        if (view instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) view;
            for (int i = 0; i < vg.getChildCount(); i++) {
                collectEditableViews(vg.getChildAt(i), out, depth + 1);
            }
        }
    }

    /** 祖先链类名拼接 (最多 12 层, 用于输入框语义评分) */
    private static String buildAncestorChain(View view) {
        StringBuilder sb = new StringBuilder();
        android.view.ViewParent p = view.getParent();
        int n = 0;
        while (p != null && n < 12) {
            sb.append(p.getClass().getName()).append('|');
            p = p.getParent();
            n++;
        }
        return sb.toString();
    }

    // ==================== 网格适配器 (纯代码构建, 无 XML 依赖) ====================

    private static final class FaceGridAdapter extends android.widget.BaseAdapter {
        private final Context ctx;
        private final List<Integer> ids;
        private final List<String> names;

        FaceGridAdapter(Context ctx, List<Integer> ids, List<String> names) {
            this.ctx = ctx;
            this.ids = ids;
            this.names = names;
        }

        @Override
        public int getCount() {
            return ids != null ? ids.size() : 0;
        }

        @Override
        public Object getItem(int position) {
            return ids != null && position < ids.size() ? ids.get(position) : null;
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            LinearLayout cell;
            ImageView iv;
            TextView tv;
            if (convertView instanceof LinearLayout) {
                cell = (LinearLayout) convertView;
                iv = (ImageView) cell.getChildAt(0);
                tv = (TextView) cell.getChildAt(1);
            } else {
                cell = new LinearLayout(ctx);
                cell.setOrientation(LinearLayout.VERTICAL);
                cell.setGravity(Gravity.CENTER);
                int pad = dp(ctx, 2);
                cell.setPadding(pad, pad, pad, pad);

                iv = new ImageView(ctx);
                iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
                LinearLayout.LayoutParams ivLp = new LinearLayout.LayoutParams(dp(ctx, 40), dp(ctx, 40));
                cell.addView(iv, ivLp);

                tv = new TextView(ctx);
                tv.setTextSize(9);
                tv.setTextColor(Color.GRAY);
                tv.setGravity(Gravity.CENTER);
                tv.setSingleLine(true);
                tv.setEllipsize(android.text.TextUtils.TruncateAt.END);
                LinearLayout.LayoutParams tvLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                tvLp.topMargin = dp(ctx, 2);
                cell.addView(tv, tvLp);
            }

            int faceId = ids.get(position);
            String name = position < names.size() ? names.get(position) : FaceMetaStore.resolveName(faceId);
            tv.setText(name);
            iv.setImageDrawable(null);
            iv.setTag(faceId);

            // 优先命中内存缓存，零线程切换
            Bitmap cachedBm = sFaceBitmapCache.get(faceId);
            if (cachedBm != null && !cachedBm.isRecycled()) {
                iv.setImageDrawable(new BitmapDrawable(ctx.getResources(), cachedBm));
                tv.setText("");
                return cell;
            }

            // 异步加载表情图标: 通道1 落盘 PNG 直读 → 通道2 QQ 进程内官方资源反射
            final ImageView ivRef = iv;
            final TextView tvRef = tv;
            ICON_EXECUTOR.execute(() -> {
                Drawable d = null;
                Bitmap bm = FaceMetaStore.loadFaceBitmap(faceId);
                if (bm != null) {
                    sFaceBitmapCache.put(faceId, bm);
                    d = new BitmapDrawable(ctx.getResources(), bm);
                } else {
                    d = QQFaceIconLoader.loadFaceDrawable(faceId);
                }
                final Drawable result = d;
                if (result == null) return;
                MAIN.post(() -> {
                    try {
                        if (ivRef.getTag() instanceof Integer && (Integer) ivRef.getTag() == faceId) {
                            ivRef.setImageDrawable(result);
                            tvRef.setText("");
                        }
                    } catch (Exception ignored) {
                        AppLogger.logOnce(TAG, "probe", ignored);
                    }
                });
            });

            return cell;
        }
    }

    /**
     * QQ 进程内官方表情图标加载器 (通道 2 兜底)
     * 复用 QQDynamicEmojiDumper 同源反射通道 (getFaceDrawableFromLocal / getFaceDrawable)
     */
    static final class QQFaceIconLoader {

        static Drawable loadFaceDrawable(int faceId) {
            try {
                ClassLoader cl = MainHook.getClassLoader();
                if (cl == null) return null;

                String[] mgrClassNames = {
                        "com.tencent.mobileqq.emoticon.QQSysAndEmojiResMgr",
                        "com.tencent.qqnt.emotion.utils.QQSysAndEmojiResMgr"
                };
                for (String cn : mgrClassNames) {
                    try {
                        Class<?> mgrCls = XposedHelpers.findClassIfExists(cn, cl);
                        if (mgrCls == null) continue;
                        Object companion = null;
                        try {
                            Field f = mgrCls.getDeclaredField("Companion");
                            f.setAccessible(true);
                            companion = f.get(null);
                        } catch (Throwable ignored) {
                            AppLogger.logOnce(TAG, "probe", ignored);
                        }
                        if (companion != null) {
                            for (String mn : new String[]{"getFaceDrawableFromLocal", "getFaceDrawable"}) {
                                try {
                                    Method m = XposedHelpers.findMethodExactIfExists(companion.getClass(), mn, int.class);
                                    if (m != null) {
                                        Object d = m.invoke(companion, faceId);
                                        if (d instanceof Drawable) return (Drawable) d;
                                    }
                                } catch (Throwable ignored) {
                                    AppLogger.logOnce(TAG, "probe", ignored);
                                }
                            }
                        }
                        for (String mn : new String[]{"getFaceDrawableFromLocal", "getFaceDrawable"}) {
                            try {
                                Method m = XposedHelpers.findMethodExactIfExists(mgrCls, mn, int.class);
                                if (m != null && Modifier.isStatic(m.getModifiers())) {
                                    Object d = m.invoke(null, faceId);
                                    if (d instanceof Drawable) return (Drawable) d;
                                }
                            } catch (Throwable ignored) {
                                AppLogger.logOnce(TAG, "probe", ignored);
                            }
                        }
                    } catch (Throwable ignored) {
                        AppLogger.logOnce(TAG, "probe", ignored);
                    }
                }
            } catch (Throwable t) {
                AppLogger.d(TAG, "loadFaceDrawable 安全跳过: " + t.getMessage());
            }
            return null;
        }
    }

    // ==================== 反射工具 ====================

    private static Activity resolveActivity(Context context) {
        Context cur = context;
        int depth = 0;
        while (cur != null && depth < 12) {
            if (cur instanceof Activity) return (Activity) cur;
            if (!(cur instanceof android.content.ContextWrapper)) break;
            cur = ((android.content.ContextWrapper) cur).getBaseContext();
            depth++;
        }
        return null;
    }

    private static int dp(Context ctx, int v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }

    private static void toast(Context ctx, String text) {
        try {
            android.widget.Toast.makeText(ctx, text, android.widget.Toast.LENGTH_SHORT).show();
        } catch (Throwable ignored) {
            AppLogger.logOnce(TAG, "probe", ignored);
        }
    }
}
