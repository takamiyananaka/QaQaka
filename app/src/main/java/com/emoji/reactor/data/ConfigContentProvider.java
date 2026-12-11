package com.emoji.reactor.data;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;

/**
 * 官方标准跨进程配置 Provider
 * 为注入在 QQ 进程中的 Hook 模块提供免沙盒阻碍的配置读取通道
 */
public class ConfigContentProvider extends ContentProvider {

    public static final String AUTHORITY = "com.emoji.reactor.provider";
    public static final Uri CONTENT_URI = Uri.parse("content://" + AUTHORITY);

    public static final String METHOD_GET_CONFIG = "get_config";
    public static final String METHOD_GET_AVATAR_BYTES = "get_avatar_bytes";
    public static final String METHOD_SAVE_DYNAMIC_FACES = "save_dynamic_faces";
    public static final String METHOD_SAVE_DYNAMIC_FACE_IMAGE = "save_dynamic_face_image";
    public static final String METHOD_DYNAMIC_SYNC_COMPLETE = "dynamic_sync_complete";
    public static final String METHOD_REGISTER_SYNC_BINDER = "register_sync_binder";
    public static final String METHOD_GET_SYNC_BINDER = "get_sync_binder";
    public static final String KEY_SYNC_BINDER = "sync_binder";
    public static final Uri URI_DYNAMIC_FACES = Uri.parse("content://" + AUTHORITY + "/dynamic_faces");
    public static final String KEY_FACE_BYTES = "face_bytes";
    public static final String KEY_MISSING_FACE_IDS = "missing_face_ids";
    public static final String DYNAMIC_PREF_NAME = "dynamic_faces_cache";
    public static final String KEY_DYNAMIC_FACES = "faces_json";
    public static final String KEY_GROUPS_JSON = "groups_json";
    public static final String KEY_IS_ENABLED = "is_enabled";
    public static final String KEY_CUSTOM_ICON_BASE64 = "custom_icon_base64";
    public static final String KEY_CUSTOM_AVATARS_JSON = "custom_avatars_json";
    public static final String KEY_FACE_PANEL_IDS_JSON = "face_panel_ids_json";
    public static final String KEY_AVATAR_BYTES = "avatar_bytes";

    private static volatile android.os.IBinder sLiveQqSyncBinder = null;

    public static android.os.IBinder getLiveQqSyncBinder() {
        return (sLiveQqSyncBinder != null && sLiveQqSyncBinder.isBinderAlive()) ? sLiveQqSyncBinder : null;
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Nullable
    @Override
    public Bundle call(@NonNull String method, @Nullable String arg, @Nullable Bundle extras) {
        Context ctx = getContext();
        String caller = getCallingPackage();
        String selfPkg = (ctx != null) ? ctx.getPackageName() : "com.emoji.reactor";

        // [P1-03] 强制执行 UID 物理校验：若 callingUid != Process.myUid() && callingUid != 1000
        int callingUid = android.os.Binder.getCallingUid();
        if (callingUid != android.os.Process.myUid() && callingUid != 1000) {
            boolean authorized = false;
            if (ctx != null) {
                String[] pkgs = ctx.getPackageManager().getPackagesForUid(callingUid);
                if (pkgs != null) {
                    for (String p : pkgs) {
                        if (p.equals(selfPkg) || "com.tencent.mobileqq".equals(p) || "com.tencent.tim".equals(p)) {
                            authorized = true;
                            break;
                        }
                    }
                }
            }
            if (!authorized) {
                com.emoji.reactor.util.AppLogger.e("ConfigContentProvider", "拦截未经授权的 UID 跨进程访问: " + callingUid, null);
                throw new SecurityException("Unauthorized IPC access from UID: " + callingUid);
            }
        }

        // 调用方包名防伪校验
        if (caller != null) {
            if (!caller.equals(selfPkg) && !caller.equals("com.tencent.mobileqq") && !caller.equals("com.tencent.tim")) {
                com.emoji.reactor.util.AppLogger.e("ConfigContentProvider", "拦截未经授权的第三方应用跨进程访问: " + caller, null);
                throw new SecurityException("Unauthorized access from package: " + caller);
            }
        }

        if (METHOD_GET_CONFIG.equals(method)) {
            Bundle bundle = new Bundle();
            if (ctx != null) {
                SharedPreferences sp = ctx.getSharedPreferences(ConfigManager.PREF_NAME, Context.MODE_PRIVATE);
                bundle.putString(KEY_GROUPS_JSON, sp.getString(ConfigManager.KEY_GROUPS, ""));
                bundle.putBoolean(KEY_IS_ENABLED, sp.getBoolean(ConfigManager.KEY_ENABLED, true));
                bundle.putString(KEY_CUSTOM_ICON_BASE64, sp.getString(ConfigManager.KEY_CUSTOM_ICON, ""));
                String avatarsJson = sp.getString(ConfigManager.KEY_CUSTOM_AVATARS, "[]");
                bundle.putString(KEY_CUSTOM_AVATARS_JSON, avatarsJson);
                bundle.putString(KEY_FACE_PANEL_IDS_JSON, sp.getString(ConfigManager.KEY_FACE_PANEL_IDS, "[]"));

                // [P0-2 安全/稳定性修复] 移除 get_config 单 Bundle 打包全部头像 PNG 二进制！
                // 原实现把每个 enabled 头像的 PNG (~100~300KB) 以 avatar_bytes_<uin> 全量塞入同一 Bundle，
                // 头像数量 ≥4 即逼近/超过 Binder 1MB 事务上限 → TransactionTooLargeException → 配置通道整体失败，
                // QQ 进程拉不到配置 → 自定义头像功能整体失效（症状①）。
                // 头像二进制改为由 QQ 进程按需经 METHOD_GET_AVATAR_BYTES 单条拉取（已具 UID 鉴权 + 路径校验）。

                // 自动将所有 Feature 布尔配置同步穿透至 QQ 进程
                for (java.util.Map.Entry<String, ?> entry : sp.getAll().entrySet()) {
                    if (entry.getValue() instanceof Boolean) {
                        bundle.putBoolean(entry.getKey(), (Boolean) entry.getValue());
                    }
                }
            }
            return bundle;
        } else if (METHOD_GET_AVATAR_BYTES.equals(method) && arg != null) {
            if (arg.contains("..") || arg.contains("/") || arg.contains("\\")) {
                com.emoji.reactor.util.AppLogger.e("ConfigContentProvider", "拦截非法头像参数路径遍历: " + arg, null);
                return null;
            }
            String uin = arg.trim();
            byte[] bytes = readAvatarBytes(uin);
            if (bytes != null && bytes.length > 0) {
                Bundle bundle = new Bundle();
                bundle.putByteArray(KEY_AVATAR_BYTES, bytes);
                return bundle;
            }
            return null;
        } else if (METHOD_SAVE_DYNAMIC_FACES.equals(method) && arg != null) {
            Bundle bundle = new Bundle();
            ArrayList<String> missingIds = new ArrayList<>();
            if (ctx != null) {
                try {
                    SharedPreferences sp = ctx.getSharedPreferences(DYNAMIC_PREF_NAME, Context.MODE_PRIVATE);
                    sp.edit().putString(KEY_DYNAMIC_FACES, arg).apply();

                    File liveDir = new File(ctx.getFilesDir(), "live_faces");
                    if (!liveDir.exists()) {
                        liveDir.mkdirs();
                    }

                    JSONArray array = new JSONArray(arg);
                    for (int i = 0; i < array.length(); i++) {
                        JSONObject obj = array.getJSONObject(i);
                        String emojiId = obj.optString("emojiId", String.valueOf(obj.optInt("id", -1))).trim();
                        if (emojiId.isEmpty() || "-1".equals(emojiId) || !emojiId.matches("^[0-9]+$")) {
                            continue;
                        }
                        File faceFile = new File(liveDir, "face_" + emojiId + ".png");
                        if (!faceFile.exists() || faceFile.length() <= 0) {
                            missingIds.add(emojiId);
                        }
                    }

                    if (missingIds.isEmpty()) {
                        ctx.getContentResolver().notifyChange(URI_DYNAMIC_FACES, null);
                    }
                } catch (Exception e) {
                    com.emoji.reactor.util.AppLogger.d("ConfigContentProvider", "METHOD_SAVE_DYNAMIC_FACES 解析安全兜底: " + e.getMessage());
                }
            }
            bundle.putBoolean("success", true);
            bundle.putStringArrayList(KEY_MISSING_FACE_IDS, missingIds);
            return bundle;
        } else if (METHOD_SAVE_DYNAMIC_FACE_IMAGE.equals(method) && arg != null) {
            Bundle bundle = new Bundle();
            boolean success = false;
            String emojiId = arg.trim();
            // [P1-03] 严格校验 emojiId 仅由纯数字组成，彻底过滤所有非法字符与路径穿越
            if (ctx != null && emojiId.matches("^[0-9]+$")) {
                byte[] bytes = extras != null ? extras.getByteArray(KEY_FACE_BYTES) : null;
                if (bytes != null && bytes.length > 0) {
                    File liveDir = new File(ctx.getFilesDir(), "live_faces");
                    if (!liveDir.exists()) {
                        liveDir.mkdirs();
                    }
                    File tempFile = new File(liveDir, "face_" + emojiId + ".png.tmp");
                    File finalFile = new File(liveDir, "face_" + emojiId + ".png");
                    try {
                        // 规范路径白名单校验：必须严格位于 liveDir 之下
                        String liveCanonical = liveDir.getCanonicalPath();
                        String finalCanonical = finalFile.getCanonicalPath();
                        if (!finalCanonical.startsWith(liveCanonical)) {
                            throw new SecurityException("Path traversal attempt: " + finalCanonical);
                        }

                        // 写入采用 .tmp + sync() + renameTo 原子安全落盘
                        try (FileOutputStream fos = new FileOutputStream(tempFile)) {
                            fos.write(bytes);
                            fos.flush();
                            fos.getFD().sync();
                        }
                        if (finalFile.exists()) {
                            finalFile.delete();
                        }
                        success = tempFile.renameTo(finalFile);
                    } catch (Exception e) {
                        com.emoji.reactor.util.AppLogger.d("ConfigContentProvider", "写入动态表情图片异常: " + emojiId + ", " + e.getMessage());
                        if (tempFile.exists()) {
                            tempFile.delete();
                        }
                    }
                }
            }
            bundle.putBoolean("success", success);
            return bundle;
        } else if (METHOD_DYNAMIC_SYNC_COMPLETE.equals(method)) {
            Bundle bundle = new Bundle();
            if (ctx != null) {
                try {
                    ctx.getContentResolver().notifyChange(URI_DYNAMIC_FACES, null);
                } catch (Exception e) {
                    com.emoji.reactor.util.AppLogger.d("ConfigContentProvider", "METHOD_DYNAMIC_SYNC_COMPLETE 通知异常: " + e.getMessage());
                }
            }
            bundle.putBoolean("success", true);
            return bundle;
        } else if (METHOD_REGISTER_SYNC_BINDER.equals(method)) {
            Bundle bundle = new Bundle();
            if (extras != null) {
                android.os.IBinder b = extras.getBinder(KEY_SYNC_BINDER);
                if (b != null) {
                    sLiveQqSyncBinder = b;
                    com.emoji.reactor.util.AppLogger.i("ConfigContentProvider", "成功注册 QQ 宿主表情同步 Binder 句柄！");
                }
            }
            bundle.putBoolean("success", true);
            return bundle;
        } else if (METHOD_GET_SYNC_BINDER.equals(method)) {
            Bundle bundle = new Bundle();
            if (sLiveQqSyncBinder != null && sLiveQqSyncBinder.isBinderAlive()) {
                bundle.putBinder(KEY_SYNC_BINDER, sLiveQqSyncBinder);
                bundle.putBoolean("success", true);
            } else {
                bundle.putBoolean("success", false);
            }
            return bundle;
        }
        return super.call(method, arg, extras);
    }

    private static byte[] readAvatarBytes(String uin) {
        if (uin == null || uin.isEmpty()) return null;
        // [P0-1/P0-2 安全修复] uin 必须是合法 UIN/UID，杜绝路径穿越
        if (!com.emoji.reactor.hook.RemoteConfigHelper.isNumericUin(uin)
                && !com.emoji.reactor.hook.RemoteConfigHelper.isNtUid(uin)) {
            com.emoji.reactor.util.AppLogger.w("ConfigContentProvider", "readAvatarBytes 拒绝非合法 uin: " + uin);
            return null;
        }
        try {
            java.io.File f = com.emoji.reactor.util.StoragePaths.getAvatarFile(uin);
            if (!f.exists() || f.length() == 0) {
                f = new java.io.File(com.emoji.reactor.util.StoragePaths.getSharedAvatarsDir(), uin + ".png");
            }
            if (f.exists() && f.length() > 0) {
                try (java.io.FileInputStream fis = new java.io.FileInputStream(f)) {
                    // [P2-3 修复] 循环读至 EOF，杜绝单次 read 未读满导致的截断
                    byte[] data = new byte[(int) f.length()];
                    int offset = 0;
                    int remaining = data.length;
                    while (remaining > 0) {
                        int read = fis.read(data, offset, remaining);
                        if (read < 0) break;
                        offset += read;
                        remaining -= read;
                    }
                    if (offset > 0) {
                        if (offset < data.length) {
                            byte[] trimmed = new byte[offset];
                            System.arraycopy(data, 0, trimmed, 0, offset);
                            return trimmed;
                        }
                        return data;
                    }
                }
            }
        } catch (Exception e) {
            com.emoji.reactor.util.AppLogger.d("ConfigContentProvider", "readAvatarBytes 安全跳过: " + e.getMessage());
        }
        return null;
    }

    @Nullable
    @Override
    public Cursor query(@NonNull Uri uri, @Nullable String[] projection, @Nullable String selection, @Nullable String[] selectionArgs, @Nullable String sortOrder) {
        return null;
    }

    @Nullable
    @Override
    public String getType(@NonNull Uri uri) {
        return null;
    }

    @Nullable
    @Override
    public Uri insert(@NonNull Uri uri, @Nullable ContentValues values) {
        return null;
    }

    @Override
    public int delete(@NonNull Uri uri, @Nullable String selection, @Nullable String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(@NonNull Uri uri, @Nullable ContentValues values, @Nullable String selection, @Nullable String[] selectionArgs) {
        return 0;
    }
}
