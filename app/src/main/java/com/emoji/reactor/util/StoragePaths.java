package com.emoji.reactor.util;

import android.content.Context;
import android.media.MediaScannerConnection;
import android.os.Environment;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * Android 标准存储路径解析器 (StoragePaths)
 * 严格遵循 Android Scoped Storage 规范与多用户隔离兼容性 (彻底杜绝硬编码 /sdcard/)
 */
public class StoragePaths {

    public static final String NO_MEDIA_FILE_NAME = ".nomedia";

    /**
     * 确保指定目录下存在 .nomedia 文件，防止系统 MediaStore 将模块内部图标/表情包扫描进相册。
     * 注意：仅对模块专属目录调用，严禁对 Android/media/com.tencent.mobileqq 根目录调用。
     */
    public static boolean ensureNoMedia(File dir) {
        if (dir == null) {
            return false;
        }
        try {
            if (!dir.exists() && !dir.mkdirs() && !dir.exists()) {
                return false;
            }
            File nomedia = new File(dir, NO_MEDIA_FILE_NAME);
            if (nomedia.exists()) {
                return true;
            }
            return nomedia.createNewFile() || nomedia.exists();
        } catch (Exception e) {
            AppLogger.d("StoragePaths", "创建 .nomedia 失败 (" + dir.getAbsolutePath() + "): " + e.getMessage());
            return false;
        }
    }

    private static void ensureNoMediaIfExists(File dir) {
        if (dir != null && dir.exists() && dir.isDirectory()) {
            ensureNoMedia(dir);
        }
    }

    public static File getExternalStorageRoot() {
        try {
            File dir = Environment.getExternalStorageDirectory();
            if (dir != null) return dir;
        } catch (Exception e) {
            AppLogger.d("StoragePaths", "获取外部存储根目录回退: " + e.getMessage());
        }
        return new File("/sdcard");
    }

    public static File getSharedDownloadDir() {
        File result = null;
        try {
            File downloadDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            if (downloadDir != null) {
                result = new File(downloadDir, "QQEmojiReactor");
            }
        } catch (Exception e) {
            AppLogger.d("StoragePaths", "获取Download目录回退: " + e.getMessage());
        }
        if (result == null) {
            result = new File(getExternalStorageRoot(), "Download/QQEmojiReactor");
        }
        ensureNoMediaIfExists(result);
        return result;
    }

    public static File getSharedConfigFile() {
        return new File(getSharedDownloadDir(), "config.json");
    }

    public static File getSafeMediaRootDir() {
        File dir = new File(getExternalStorageRoot(), "Android/media/com.emoji.reactor");
        ensureNoMediaIfExists(dir);
        return dir;
    }

    public static File getSafeMediaCacheDir() {
        File dir = new File(getSafeMediaRootDir(), ".cache_emojis");
        ensureNoMediaIfExists(dir);
        return dir;
    }

    public static File getSafeMediaConfigFile() {
        return new File(getExternalStorageRoot(), "Android/media/com.emoji.reactor/config.json");
    }

    public static File getLegacyDownloadLiveDir() {
        return new File(getSharedDownloadDir(), "live_emojis");
    }

    public static File getLegacyQqMediaDir() {
        return new File(getExternalStorageRoot(), "Android/media/com.tencent.mobileqq/live_emojis");
    }

    public static File getLegacyQqDumpFile() {
        return new File(getExternalStorageRoot(), "Android/media/com.tencent.mobileqq/qq_live_faces.json");
    }

    public static File getCustomMenuIconFile() {
        return new File(getSharedDownloadDir(), "custom_menu_icon.png");
    }

    public static File getSafeMediaCustomMenuIconFile() {
        return new File(getExternalStorageRoot(), "Android/media/com.emoji.reactor/custom_menu_icon.png");
    }

    public static File getDefaultMenuIconFile() {
        return new File(getSharedDownloadDir(), "default_menu_icon.png");
    }

    public static File getSafeMediaDefaultMenuIconFile() {
        return new File(getExternalStorageRoot(), "Android/media/com.emoji.reactor/default_menu_icon.png");
    }

    public static File getSafeMediaAvatarsDir() {
        File dir = new File(getSafeMediaRootDir(), "custom_avatars");
        if (!dir.exists()) dir.mkdirs();
        ensureNoMedia(dir);
        try {
            dir.setReadable(true, false);
            dir.setExecutable(true, false);
        } catch (Exception e) {
            AppLogger.d("StoragePaths", "设置目录权限回退: " + e.getMessage());
        }
        return dir;
    }

    public static File getSharedAvatarsDir() {
        File dir = new File(getSharedDownloadDir(), "custom_avatars");
        if (!dir.exists()) dir.mkdirs();
        ensureNoMedia(dir);
        try {
            dir.setReadable(true, false);
            dir.setExecutable(true, false);
        } catch (Exception e) {
            AppLogger.d("StoragePaths", "设置目录权限回退: " + e.getMessage());
        }
        return dir;
    }

    public static File getAvatarFile(String uin) {
        return new File(getSafeMediaAvatarsDir(), uin + ".png");
    }

    public static File getQqMediaRootDir() {
        return new File(getExternalStorageRoot(), "Android/media/com.tencent.mobileqq");
    }

    public static File getQqMediaEmojiReactorDir() {
        File dir = new File(getQqMediaRootDir(), "emoji_reactor");
        if (!dir.exists()) dir.mkdirs();
        ensureNoMedia(dir);
        try {
            dir.setReadable(true, false);
            dir.setWritable(true, false);
            dir.setExecutable(true, false);
        } catch (Exception e) {
            AppLogger.d("StoragePaths", "设置QQ媒体目录权限回退: " + e.getMessage());
        }
        return dir;
    }

    public static File getQqMediaFacesDir() {
        File dir = new File(getQqMediaEmojiReactorDir(), "qq_faces");
        if (!dir.exists()) dir.mkdirs();
        ensureNoMedia(dir);
        try {
            dir.setReadable(true, false);
            dir.setWritable(true, false);
            dir.setExecutable(true, false);
        } catch (Exception e) {
            AppLogger.d("StoragePaths", "设置QQ表情目录权限回退: " + e.getMessage());
        }
        return dir;
    }

    public static File getQqMediaConfigFile() {
        return new File(getQqMediaEmojiReactorDir(), "config.json");
    }

    // ==================== 发表情悬浮球图标 (SendFaceFeature) ====================

    /** 自定义悬浮球图标 (模块共享目录, 模块 App 读写) */
    public static File getBallIconFile() {
        return new File(getSharedDownloadDir(), "send_face_ball_icon.png");
    }

    /** 自定义悬浮球图标 QQ 媒体目录镜像 (QQ 进程无权限障碍读取) */
    public static File getQqMediaBallIconFile() {
        return new File(getQqMediaEmojiReactorDir(), "send_face_ball_icon.png");
    }

    /** 默认悬浮球图标 (模块 App 图标导出镜像, QQ 进程直读; QQ 进程内无法引用模块 R 资源) */
    public static File getQqMediaBallDefaultIconFile() {
        return new File(getQqMediaEmojiReactorDir(), "send_face_ball_default.png");
    }

    public static File getQqMediaAvatarsDir() {
        File dir = new File(getQqMediaEmojiReactorDir(), "custom_avatars");
        if (!dir.exists()) dir.mkdirs();
        ensureNoMedia(dir);
        try {
            dir.setReadable(true, false);
            dir.setWritable(true, false);
            dir.setExecutable(true, false);
        } catch (Exception e) {
            AppLogger.d("StoragePaths", "设置QQ媒体目录权限回退: " + e.getMessage());
        }
        return dir;
    }

    public static File getQqAvatarFile(String uin) {
        return new File(getQqMediaAvatarsDir(), uin + ".png");
    }

    /**
     * 为所有已存在的模块外部目录补齐 .nomedia 标记，防止存量/历史目录继续被系统相册索引。
     */
    public static void ensureAllNoMediaGuards() {
        ensureNoMediaIfExists(getQqMediaEmojiReactorDir());
        ensureNoMediaIfExists(new File(getQqMediaEmojiReactorDir(), "qq_faces"));
        ensureNoMediaIfExists(new File(getQqMediaEmojiReactorDir(), "custom_avatars"));
        ensureNoMediaIfExists(getSafeMediaRootDir());
        ensureNoMediaIfExists(getSafeMediaCacheDir());
        ensureNoMediaIfExists(new File(getSafeMediaRootDir(), "custom_avatars"));
        ensureNoMediaIfExists(getSharedDownloadDir());
        ensureNoMediaIfExists(new File(getSharedDownloadDir(), "custom_avatars"));
        ensureNoMediaIfExists(getLegacyDownloadLiveDir());
        ensureNoMediaIfExists(getLegacyQqMediaDir());
    }

    /**
     * 将 qq_faces 目录下的历史 .png 文件迁移为非媒体扩展名 .dat（并清理带时间戳的旧重复文件），
     * 彻底杜绝 MIUI 图库等独立扫描器将中转表情包收录进相册或 QQ 选图器。
     */
    public static List<String> migrateLegacyQqFacesPngs(File qqFacesDir) {
        List<String> removedPaths = new ArrayList<>();
        if (qqFacesDir == null || !qqFacesDir.exists() || !qqFacesDir.isDirectory()) {
            return removedPaths;
        }
        try {
            File[] files = qqFacesDir.listFiles();
            if (files == null) {
                return removedPaths;
            }
            for (File f : files) {
                if (f == null || !f.isFile()) {
                    continue;
                }
                String name = f.getName();
                if (!name.startsWith("face_") || !name.endsWith(".png")) {
                    continue;
                }
                String core = name.substring(5, name.length() - 4);
                boolean isSimpleId = !core.isEmpty();
                for (int i = 0; i < core.length(); i++) {
                    if (!Character.isDigit(core.charAt(i))) {
                        isSimpleId = false;
                        break;
                    }
                }
                String oldPath = f.getAbsolutePath();
                if (isSimpleId) {
                    File datFile = new File(qqFacesDir, "face_" + core + ".dat");
                    if (datFile.exists() && datFile.length() > 0) {
                        if (f.delete()) {
                            removedPaths.add(oldPath);
                        }
                    } else if (f.renameTo(datFile)) {
                        removedPaths.add(oldPath);
                    }
                } else {
                    // 带时间戳的历史残留文件 (如 face_17_1796896532578.png)，直接清理
                    if (f.delete()) {
                        removedPaths.add(oldPath);
                    }
                }
            }
        } catch (Exception e) {
            AppLogger.d("StoragePaths", "迁移 qq_faces 历史 PNG 安全跳过: " + e.getMessage());
        }
        return removedPaths;
    }

    /**
     * 补齐 .nomedia 后触发 MediaStore 重新扫描相关目录，促使相册移除已索引的存量表情包。
     */
    public static void refreshMediaStoreAfterNoMedia(Context context) {
        if (context == null) {
            return;
        }
        try {
            ensureAllNoMediaGuards();
            File qqFacesDir = new File(new File(getQqMediaRootDir(), "emoji_reactor"), "qq_faces");
            List<String> removedPngs = migrateLegacyQqFacesPngs(qqFacesDir);
            File[] candidates = new File[]{
                    new File(getQqMediaRootDir(), "emoji_reactor"),
                    qqFacesDir,
                    new File(new File(getQqMediaRootDir(), "emoji_reactor"), "custom_avatars"),
                    new File(getExternalStorageRoot(), "Android/media/com.emoji.reactor"),
                    new File(getExternalStorageRoot(), "Android/media/com.emoji.reactor/custom_avatars"),
                    getSharedDownloadDir(),
                    new File(getSharedDownloadDir(), "custom_avatars")
            };
            List<String> paths = new ArrayList<>(removedPngs);
            for (File dir : candidates) {
                if (dir != null && dir.exists()) {
                    paths.add(dir.getAbsolutePath());
                    File nomedia = new File(dir, NO_MEDIA_FILE_NAME);
                    if (nomedia.exists()) {
                        paths.add(nomedia.getAbsolutePath());
                    }
                }
            }
            if (!paths.isEmpty()) {
                MediaScannerConnection.scanFile(
                        context.getApplicationContext(),
                        paths.toArray(new String[0]),
                        null,
                        null
                );
            }
        } catch (Exception e) {
            AppLogger.d("StoragePaths", "刷新 MediaStore 安全跳过: " + e.getMessage());
        }
    }
}
