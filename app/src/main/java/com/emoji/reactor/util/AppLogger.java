package com.emoji.reactor.util;

import android.util.Log;

/**
 * 统一防御性日志工具
 * 在 Android 运行时输出到 Logcat，在脱机测试或异常环境中安全回退，杜绝日志调用本身的崩溃
 */
public class AppLogger {

    // [V-2 修复] 每个唯一 (tag|context|异常类|消息) 仅记录一次，专为消除空 catch 黑洞设计：
    // 既让探针失败可诊断，又避免在热路径（每帧反射探针）里刷屏与拖累性能。
    private static final int MAX_LOG_ONCE_ENTRIES = 512;
    private static final java.util.Set<String> sLoggedOnce =
            java.util.Collections.synchronizedSet(new java.util.HashSet<>());

    public static void d(String tag, String msg) {
        try {
            Log.d(tag, msg);
        } catch (Throwable t) {
            System.out.println("[" + tag + "] [DEBUG] " + msg);
        }
    }

    public static void i(String tag, String msg) {
        try {
            Log.i(tag, msg);
        } catch (Throwable t) {
            System.out.println("[" + tag + "] [INFO] " + msg);
        }
    }

    public static void w(String tag, String msg) {
        try {
            Log.w(tag, msg);
        } catch (Throwable t) {
            System.out.println("[" + tag + "] [WARN] " + msg);
        }
    }

    public static void e(String tag, String msg) {
        e(tag, msg, null);
    }

    public static void e(String tag, String msg, Throwable t) {
        try {
            Log.e(tag, msg, t);
        } catch (Throwable ex) {
            System.err.println("[" + tag + "] [ERROR] " + msg + (t != null ? ": " + t.getMessage() : ""));
        }
    }

    /**
     * 每个唯一 (tag + context + 异常类名 + 消息) 仅记录一次。
     * 专为消除空 catch 黑洞设计：既让探针失败可诊断，又避免在热路径（每帧反射探针）里刷屏与拖累性能。
     */
    public static void logOnce(String tag, String context, Throwable t) {
        if (t == null) return;
        String msg = t.getMessage();
        String key = tag + "|" + context + "|" + t.getClass().getName() + "|" + (msg == null ? "" : msg);
        if (recordOnceKey(key)) {
            w(tag, "[" + context + "] " + t.getClass().getSimpleName() + ": " + msg);
        }
    }

    /**
     * 轻量级去重日志（不构造 Throwable，避免热路径 fillInStackTrace 栈抓取开销）。
     */
    public static void logOnce(String tag, String context, String msg) {
        String safeMsg = msg == null ? "" : msg;
        String key = tag + "|" + context + "|" + safeMsg;
        if (recordOnceKey(key)) {
            d(tag, "[" + context + "] " + safeMsg);
        }
    }

    private static boolean recordOnceKey(String key) {
        synchronized (sLoggedOnce) {
            if (sLoggedOnce.size() >= MAX_LOG_ONCE_ENTRIES) {
                return false;
            }
            return sLoggedOnce.add(key);
        }
    }
}
