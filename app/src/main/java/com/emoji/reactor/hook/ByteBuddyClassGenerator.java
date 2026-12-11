package com.emoji.reactor.hook;

import android.content.Context;

import com.emoji.reactor.util.AppLogger;
import com.emoji.reactor.util.QQConstants;

import net.bytebuddy.ByteBuddy;
import net.bytebuddy.android.AndroidClassLoadingStrategy;
import net.bytebuddy.dynamic.DynamicType;
import net.bytebuddy.implementation.FixedValue;
import net.bytebuddy.implementation.MethodCall;
import net.bytebuddy.matcher.ElementMatchers;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

/**
 * ByteBuddy 动态菜单项字节码生成与 Dex 注入器
 * 负责在运行时基于 QQ NT 基类动态构造安全子类，杜绝跨 ClassLoader 导致的 ClassNotFoundException
 */
public final class ByteBuddyClassGenerator {

    private static final String TAG = "ByteBuddyClassGenerator";
    private static final String GENERATED_CLASS_NAME = "com.tencent.qqnt.aio.menu.ui.GeneratedEmojiReactorMenuItem";
    private static final String FIELD_ACTION = "action";

    private static volatile Class<?> dynamicMenuItemClass;
    private static volatile Field actionField;

    private ByteBuddyClassGenerator() {
        // 工具类禁止外部直接实例化
    }

    /**
     * 确保动态菜单项子类已通过 ByteBuddy 生成并装载到对应 ClassLoader
     *
     * @param context         上下文
     * @param baseMenuItemCls QQ NT 的 AbstractQQCustomMenuItem 基类
     * @return 生成并装载的 Class<?>，若失败返回 null
     */
    public static synchronized Class<?> ensureClassGenerated(Context context, Class<?> baseMenuItemCls) {
        if (dynamicMenuItemClass != null) {
            return dynamicMenuItemClass;
        }
        if (context == null || baseMenuItemCls == null) {
            return null;
        }

        try {
            int versionCode = 0;
            try {
                android.content.pm.PackageInfo pi = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
                versionCode = pi.versionCode;
            } catch (Exception e) {
                AppLogger.d(TAG, "获取宿主版本号异常: " + e.getMessage());
            }

            String currentDirName = "generated_emoji_v" + versionCode;
            cleanOldGeneratedDirs(context, currentDirName);
            File dir = context.getDir(currentDirName, Context.MODE_PRIVATE);
            Method runMethod = Runnable.class.getMethod("run");

            // 动态解析宿主合法有效 Drawable 资源 ID，杜绝硬编码与跨版本 NotFoundException 崩溃
            int validDrawableId = resolveValidHostDrawableId(context);

            DynamicType.Builder<?> builder = new ByteBuddy()
                    .subclass(baseMenuItemCls)
                    .name(GENERATED_CLASS_NAME)
                    // 定义系统级字段 public Runnable action，所有 ClassLoader 100% 互相可见
                    .defineField(FIELD_ACTION, Runnable.class, Modifier.PUBLIC);

            // 1. 拦截标题、Tag 与图标 Resource ID
            for (Method m : baseMenuItemCls.getDeclaredMethods()) {
                if (m.getReturnType() == String.class && m.getParameterTypes().length == 0) {
                    if ("e".equals(m.getName())) {
                        builder = builder.method(ElementMatchers.is(m)).intercept(FixedValue.value("EmojiReactorMenuItem"));
                    } else {
                        builder = builder.method(ElementMatchers.is(m)).intercept(FixedValue.value(QQConstants.MENU_ITEM_TEXT));
                    }
                } else if (m.getReturnType() == int.class && m.getParameterTypes().length == 0) {
                    if ("b".equals(m.getName())) {
                        // b() 返回安全动态解析的合法图标 ID，杜绝硬编码与资源缺失闪退
                        builder = builder.method(ElementMatchers.is(m)).intercept(FixedValue.value(validDrawableId));
                    } else {
                        builder = builder.method(ElementMatchers.is(m)).intercept(FixedValue.value(QQConstants.MENU_ITEM_ID));
                    }
                }
            }

            // 2. 拦截具体点击处理方法：在实例自身上调用 this.action.run()，完全不引用任何外部第三方模块类
            for (Method m : baseMenuItemCls.getDeclaredMethods()) {
                if (m.getReturnType() == void.class && m.getParameterTypes().length == 0) {
                    String name = m.getName().toLowerCase();
                    if (Modifier.isAbstract(m.getModifiers()) || name.contains("click") || name.contains("perform") || name.equals("h")) {
                        builder = builder.method(ElementMatchers.is(m))
                                .intercept(MethodCall.invoke(runMethod).onField(FIELD_ACTION));
                    }
                }
            }

            dynamicMenuItemClass = builder.make()
                    .load(baseMenuItemCls.getClassLoader(), new AndroidClassLoadingStrategy.Wrapping(dir))
                    .getLoaded();

            actionField = dynamicMenuItemClass.getField(FIELD_ACTION);
            actionField.setAccessible(true);

            AppLogger.i(TAG, "动态菜单项类已成功安全加载（纯系统级接口对接）: " + dynamicMenuItemClass.getName());
            return dynamicMenuItemClass;
        } catch (Throwable t) {
            AppLogger.e(TAG, "动态生成菜单类异常", t);
        }
        return null;
    }

    /**
     * 获取绑定的 action 字段反射引用
     */
    public static Field getActionField() {
        return actionField;
    }

    /**
     * 获取已生成的动态菜单项 Class
     */
    public static Class<?> getDynamicMenuItemClass() {
        return dynamicMenuItemClass;
    }

    /**
     * 自动遍历宿主私有目录，清理非当前版本的旧 Dex 目录，彻底杜绝宿主更新后的 VerifyError 与字节码失效崩溃
     *
     * @param context        宿主上下文
     * @param currentDirName 当前版本目录名称（例如 "generated_emoji_v123"）
     */
    public static void cleanOldGeneratedDirs(Context context, String currentDirName) {
        if (context == null || currentDirName == null || currentDirName.isEmpty()) return;
        try {
            File dataDir = (android.os.Build.VERSION.SDK_INT >= 24)
                    ? context.getDataDir()
                    : (context.getFilesDir() != null ? context.getFilesDir().getParentFile() : null);

            if (dataDir == null || !dataDir.exists() || !dataDir.isDirectory()) {
                return;
            }

            File[] subFiles = dataDir.listFiles();
            if (subFiles == null) return;

            String currentActualDirName = "app_" + currentDirName;

            for (File file : subFiles) {
                if (file == null || !file.isDirectory()) continue;
                String name = file.getName();
                boolean isGeneratedDir = name.startsWith("app_generated_emoji") || name.startsWith("generated_emoji");
                if (isGeneratedDir) {
                    boolean isCurrent = name.equals(currentDirName) || name.equals(currentActualDirName);
                    if (!isCurrent) {
                        AppLogger.i(TAG, "检测到旧版本 Dex 缓存目录，执行安全清理: " + file.getAbsolutePath());
                        deleteRecursively(file);
                    }
                }
            }
        } catch (Throwable t) {
            AppLogger.d(TAG, "cleanOldGeneratedDirs 安全跳过: " + t.getMessage());
        }
    }

    private static void deleteRecursively(File fileOrDir) {
        if (fileOrDir == null || !fileOrDir.exists()) return;
        if (fileOrDir.isDirectory()) {
            File[] children = fileOrDir.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteRecursively(child);
                }
            }
        }
        boolean deleted = fileOrDir.delete();
        if (!deleted) {
            AppLogger.d(TAG, "删除旧 Dex 文件失败: " + fileOrDir.getAbsolutePath());
        }
    }

    /**
     * 动态安全解析宿主合法有效 Drawable 资源 ID
     */
    public static int resolveValidHostDrawableId(Context context) {
        if (context == null) {
            return android.R.drawable.sym_def_app_icon;
        }
        try {
            android.content.res.Resources res = context.getResources();
            String pkg = context.getPackageName();
            for (String name : QQConstants.HOST_DRAWABLE_CANDIDATES) {
                int id = res.getIdentifier(name, "drawable", pkg);
                if (id != 0) {
                    AppLogger.d(TAG, "动态解析到宿主菜单图标资源 ID: " + name + " = 0x" + Integer.toHexString(id));
                    return id;
                }
            }
            int androidId = res.getIdentifier("sym_def_app_icon", "drawable", "android");
            if (androidId != 0) {
                return androidId;
            }
        } catch (Exception e) {
            AppLogger.d(TAG, "动态解析图标资源 ID 异常: " + e.getMessage());
        }
        return android.R.drawable.sym_def_app_icon;
    }
}
