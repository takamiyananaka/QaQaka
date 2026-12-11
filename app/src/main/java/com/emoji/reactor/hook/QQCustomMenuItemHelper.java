package com.emoji.reactor.hook;

import android.content.Context;
import android.graphics.Bitmap;
import android.widget.ImageView;

import com.emoji.reactor.util.AppLogger;
import com.emoji.reactor.util.BitmapCacheManager;
import com.emoji.reactor.util.QQConstants;
import com.emoji.reactor.util.StoragePaths;

import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * QQ NT 消息菜单项动态构建器（系统级 Runnable 隔离版）
 * 彻底消除跨 ClassLoader 导致的 ClassNotFoundException 闪退
 */
public class QQCustomMenuItemHelper {

    private static final String TAG = "QQEmojiReactor_Item";
    public static final String ITEM_TEXT = QQConstants.MENU_ITEM_TEXT;
    public static final int ITEM_ID = QQConstants.MENU_ITEM_ID;
    public static final int TAG_KEY_CUSTOM_ICON = QQConstants.TAG_KEY_CUSTOM_ICON;

    public static boolean isOurMenuItem(Object itemObj) {
        if (itemObj == null) return false;
        if (itemObj instanceof android.view.View) {
            android.view.View view = (android.view.View) itemObj;
            if (Boolean.TRUE.equals(view.getTag(TAG_KEY_CUSTOM_ICON))) {
                return true;
            }
            itemObj = view.getTag();
            if (itemObj == null) return false;
        }
        String cls = itemObj.getClass().getName();
        if (cls.contains("EmojiReactor") || cls.contains("Generated")) return true;
        try {
            Method m = itemObj.getClass().getMethod("f");
            Object title = m.invoke(itemObj);
            if (title != null && title.toString().contains(ITEM_TEXT)) return true;
        } catch (Exception e) {
            AppLogger.d("QQCustomMenuItemHelper", "isOurMenuItem 反射安全跳过: " + e.getMessage());
        }
        return itemObj.toString().contains(ITEM_TEXT);
    }

    /**
     * 将用户自定义或 App 默认粉萌图标注入到菜单项的 ImageView 中并打上标记 Tag
     */
    public static void applyCustomIconToView(ImageView iv) {
        if (iv == null) return;
        if (Boolean.TRUE.equals(iv.getTag(TAG_KEY_CUSTOM_ICON))) {
            return;
        }
        try {
            Context ctx = iv.getContext();
            Bitmap customBm = null;

            // 1. 最高优先级：从 ContentProvider 跨进程传递的 Base64 字符串解析用户自定义图标
            String customBase64 = RemoteConfigHelper.getCustomMenuIconBase64(ctx);
            if (customBase64 != null && !customBase64.trim().isEmpty()) {
                byte[] bytes = android.util.Base64.decode(customBase64, android.util.Base64.DEFAULT);
                if (bytes != null && bytes.length > 0) {
                    customBm = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
                }
            }

            // 2. 次高优先级：尝试从文件读取用户自定义图片 (兜底)
            if (customBm == null) {
                File customFile = StoragePaths.getCustomMenuIconFile();
                if (!customFile.exists() || customFile.length() == 0) {
                    customFile = StoragePaths.getSafeMediaCustomMenuIconFile();
                }
                if (customFile.exists() && customFile.length() > 0) {
                    customBm = BitmapCacheManager.loadBitmap(customFile.getAbsolutePath(), 128, 128);
                }
            }

            // 3. 用户如果设置了自定义图片，立即设置
            if (customBm != null && !customBm.isRecycled()) {
                iv.setImageBitmap(customBm);
                iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
                iv.setTag(TAG_KEY_CUSTOM_ICON, Boolean.TRUE);
                AppLogger.i(TAG, "已成功应用用户相册自定义菜单图标！");
                return;
            }

            // 4. 默认形态：直接通过 Android 官方 PackageManager 读取本模块的超清 App 图标 (杜绝与“复制”图标撞车)
            try {
                android.graphics.drawable.Drawable appIcon = ctx.getPackageManager().getApplicationIcon("com.emoji.reactor");
                if (appIcon != null) {
                    iv.setImageDrawable(appIcon);
                    iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
                    iv.setTag(TAG_KEY_CUSTOM_ICON, Boolean.TRUE);
                    AppLogger.i(TAG, "已成功应用官方 App 默认粉萌菜单图标！");
                    return;
                }
            } catch (Throwable t) {
                AppLogger.e(TAG, "获取 App 默认图标失败", t);
            }
        } catch (Throwable t) {
            AppLogger.e(TAG, "设置自定义菜单图标异常", t);
        }
    }

    /**
     * 创建一个合法的 QQ NT 菜单项实例
     *
     * @param context         当前上下文
     * @param aioMsgItem      当前长按气泡的 AIOMsgItem
     * @param baseMenuItemCls QQ 内部的 AbstractQQCustomMenuItem 类
     * @param onClickAction   属于该特定消息的点击回调
     */
    public static Object createMenuItem(Context context, Object aioMsgItem, Class<?> baseMenuItemCls, Runnable onClickAction) {
        if (aioMsgItem == null || baseMenuItemCls == null) {
            return null;
        }

        try {
            Class<?> dynamicCls = ByteBuddyClassGenerator.ensureClassGenerated(context, baseMenuItemCls);
            if (dynamicCls == null) {
                return null;
            }

            Field actionField = ByteBuddyClassGenerator.getActionField();
            for (Constructor<?> c : dynamicCls.getDeclaredConstructors()) {
                Class<?>[] pts = c.getParameterTypes();
                Object[] args = new Object[pts.length];
                for (int i = 0; i < pts.length; i++) {
                    if (pts[i].isInstance(aioMsgItem) || pts[i].getName().contains("AIOMsgItem") || pts[i] == Object.class) {
                        args[i] = aioMsgItem;
                    } else if (Context.class.isAssignableFrom(pts[i])) {
                        args[i] = context;
                    } else if (pts[i] == int.class) {
                        args[i] = ITEM_ID;
                    } else if (pts[i] == boolean.class) {
                        args[i] = false;
                    } else if (pts[i] == String.class) {
                        args[i] = ITEM_TEXT;
                    } else {
                        args[i] = null;
                    }
                }
                try {
                    c.setAccessible(true);
                    Object itemInstance = c.newInstance(args);
                    if (itemInstance != null && onClickAction != null) {
                        if (actionField != null) {
                            // 将当前长按的消息动作直接绑定在系统级的 action 字段中
                            actionField.set(itemInstance, onClickAction);
                        }
                        return itemInstance;
                    }
                } catch (Throwable t) {
                    AppLogger.e(TAG, "菜单项构造参数尝试失败: " + pts.length, t);
                }
            }
        } catch (Throwable t) {
            AppLogger.e(TAG, "创建动态菜单项失败", t);
        }

        return null;
    }
}
