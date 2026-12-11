package com.emoji.reactor.model;

import android.content.Context;

import com.emoji.reactor.util.AppLogger;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 官方正版超清表情字典
 * 1. 294 款 QQ 官方全量超清小黄脸 (已彻底剔除所有早年废弃的 <=32px 低清小图，全量采用 128x128 / 240x240 超清正版位图)
 * 2. 1354 款 手机 QQ 原生全部支持的 Emoji 字符全集
 */
public class DefaultPresets {

    private static final String TAG = "QQEmojiReactor_Presets";

    // QQ 官方 416 款全量正版超清小黄脸 ID (0 ~ 507，严格按 QQ 官方内部 ID 排序)
    public static final int[] ALL_OFFICIAL_FACE_IDS = new int[]{
            0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 18, 19, 20,
            21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31, 32, 33, 34, 35, 36, 37, 38, 39, 41,
            42, 43, 46, 49, 50, 53, 54, 55, 56, 57, 59, 60, 61, 63, 64, 66, 67, 69, 74, 75,
            76, 77, 78, 79, 81, 85, 86, 89, 96, 97, 98, 99, 100, 101, 102, 103, 104, 105, 106, 107,
            108, 109, 110, 111, 112, 113, 114, 115, 116, 117, 118, 119, 120, 121, 122, 123, 124, 125, 126, 127,
            128, 129, 130, 131, 132, 133, 134, 135, 136, 137, 138, 139, 140, 141, 142, 143, 144, 145, 146, 147,
            148, 149, 150, 151, 152, 153, 154, 155, 156, 157, 158, 159, 160, 161, 162, 163, 164, 165, 166, 167,
            168, 169, 170, 171, 172, 173, 174, 175, 176, 177, 178, 179, 180, 181, 182, 183, 184, 185, 187, 188,
            190, 192, 193, 194, 197, 198, 199, 200, 201, 202, 203, 204, 205, 206, 207, 208, 210, 211, 212, 214,
            215, 216, 217, 218, 219, 220, 221, 222, 223, 224, 225, 226, 227, 228, 229, 230, 231, 232, 233, 234,
            235, 236, 237, 238, 239, 240, 241, 242, 243, 244, 245, 246, 247, 262, 263, 264, 265, 266, 267, 268,
            269, 270, 271, 272, 273, 277, 281, 282, 283, 284, 285, 286, 287, 289, 293, 294, 295, 297, 298, 299,
            300, 302, 303, 305, 306, 307, 311, 312, 314, 317, 318, 319, 320, 323, 324, 325, 326, 332, 333, 334,
            336, 337, 338, 339, 341, 342, 343, 344, 345, 346, 347, 349, 350, 351, 352, 353, 354, 355, 356, 357,
            358, 359, 360, 361, 362, 363, 364, 365, 366, 367, 368, 369, 370, 371, 372, 373, 374, 375, 376, 377,
            378, 379, 380, 381, 382, 383, 384, 385, 386, 387, 388, 389, 390, 391, 392, 393, 394, 395, 396, 397,
            398, 399, 400, 401, 402, 403, 404, 405, 406, 407, 408, 409, 410, 411, 412, 413, 415, 416, 417, 418,
            419, 420, 421, 422, 423, 424, 425, 426, 427, 428, 429, 430, 431, 432, 443, 444, 445, 446, 447, 448,
            450, 451, 452, 453, 454, 455, 456, 457, 458, 459, 460, 461, 462, 463, 464, 465, 466, 467, 468, 469,
            470, 472, 474, 475, 476, 477, 478, 479, 480, 481, 482, 483, 484, 485, 486, 487, 488, 489, 490, 491,
            492, 493, 494, 495, 496, 497, 498, 499, 500, 501, 502, 503, 504, 505, 506, 507,
    };

    private static volatile List<EmojiItem> cachedSysfaces;
    private static volatile List<EmojiItem> cachedEmojis;
    private static volatile Map<Integer, String> emojiCharMap;

    /**
     * [名称修复] QQ 经典小黄脸 ID → 官方名称通用对照表（0~104 段，腾讯官方 DEFAULT2 资源配套命名，多源交叉一致）。
     * 其中部分经典表情在 QQNT 新版面板已下架（如 17/40/44/45/47/48/51/52/58/62/65/68/70-73/80/82-84/87/88/90-95），
     * 不在底库 drawable 与面板清单 sys_emoji_config.json 中，但仍是合法 QQ 表情（旧端可发送，QQ 会落盘资源）。
     * 文件驱动同步时用于给这类"底库外经典表情"补全真实名称。此为协议层公开常识数据（与底库图片资产同性质），非动态业务数据。
     */
    public static final Map<Integer, String> CLASSIC_FACE_NAME_MAP;
    static {
        Map<Integer, String> m = new java.util.LinkedHashMap<>();
        m.put(0, "微笑"); m.put(1, "撇嘴"); m.put(2, "色"); m.put(3, "发呆"); m.put(4, "得意");
        m.put(5, "流泪"); m.put(6, "害羞"); m.put(7, "闭嘴"); m.put(8, "睡"); m.put(9, "大哭");
        m.put(10, "尴尬"); m.put(11, "发怒"); m.put(12, "调皮"); m.put(13, "呲牙"); m.put(14, "惊讶");
        m.put(15, "难过"); m.put(16, "酷"); m.put(17, "冷汗"); m.put(18, "抓狂"); m.put(19, "吐");
        m.put(20, "偷笑"); m.put(21, "可爱"); m.put(22, "白眼"); m.put(23, "傲慢"); m.put(24, "饥饿");
        m.put(25, "困"); m.put(26, "惊恐"); m.put(27, "流汗"); m.put(28, "憨笑"); m.put(29, "大兵");
        m.put(30, "奋斗"); m.put(31, "咒骂"); m.put(32, "疑问"); m.put(33, "嘘"); m.put(34, "晕");
        m.put(35, "折磨"); m.put(36, "衰"); m.put(37, "骷髅"); m.put(38, "敲打"); m.put(39, "再见");
        m.put(40, "擦汗"); m.put(41, "抠鼻"); m.put(42, "鼓掌"); m.put(43, "糗大了"); m.put(44, "坏笑");
        m.put(45, "左哼哼"); m.put(46, "右哼哼"); m.put(47, "哈欠"); m.put(48, "鄙视"); m.put(49, "委屈");
        m.put(50, "快哭了"); m.put(51, "阴险"); m.put(52, "亲亲"); m.put(53, "吓"); m.put(54, "可怜");
        m.put(55, "菜刀"); m.put(56, "西瓜"); m.put(57, "啤酒"); m.put(58, "篮球"); m.put(59, "乒乓");
        m.put(60, "咖啡"); m.put(61, "饭"); m.put(62, "猪头"); m.put(63, "玫瑰"); m.put(64, "凋谢");
        m.put(65, "示爱"); m.put(66, "爱心"); m.put(67, "心碎"); m.put(68, "蛋糕"); m.put(69, "闪电");
        m.put(70, "炸弹"); m.put(71, "刀"); m.put(72, "足球"); m.put(73, "瓢虫"); m.put(74, "便便");
        m.put(75, "月亮"); m.put(76, "太阳"); m.put(77, "礼物"); m.put(78, "拥抱"); m.put(79, "强");
        m.put(80, "弱"); m.put(81, "握手"); m.put(82, "胜利"); m.put(83, "抱拳"); m.put(84, "勾引");
        m.put(85, "拳头"); m.put(86, "差劲"); m.put(87, "爱你"); m.put(88, "NO"); m.put(89, "OK");
        m.put(90, "爱情"); m.put(91, "飞吻"); m.put(92, "跳跳"); m.put(93, "发抖"); m.put(94, "怄火");
        m.put(95, "转圈"); m.put(96, "磕头"); m.put(97, "回头"); m.put(98, "跳绳"); m.put(99, "挥手");
        m.put(100, "激动"); m.put(101, "街舞"); m.put(102, "献吻"); m.put(103, "左太极"); m.put(104, "右太极");
        CLASSIC_FACE_NAME_MAP = java.util.Collections.unmodifiableMap(m);
    }

    public static int getEmojiDrawableRes(Context context, int faceId) {
        if (context == null || isEmoji(faceId)) return 0;
        try {
            return context.getResources().getIdentifier("face_" + faceId, "drawable", context.getPackageName());
        } catch (Exception e) {
            return 0;
        }
    }

    public static boolean isEmoji(int id) {
        return id >= 1000;
    }

    public static String getEmojiChar(int id) {
        if (emojiCharMap != null && emojiCharMap.containsKey(id)) {
            return emojiCharMap.get(id);
        }
        try {
            return new String(Character.toChars(id));
        } catch (IllegalArgumentException e) {
            return "";
        }
    }

    public static List<EmojiItem> getAllSupportedSysfaces() {
        return getAllSupportedSysfaces(null);
    }

    public static synchronized List<EmojiItem> getAllSupportedSysfaces(Context context) {
        if (cachedSysfaces != null) {
            if (context == null || (!cachedSysfaces.isEmpty() && !cachedSysfaces.get(0).getName().isEmpty())) {
                return cachedSysfaces;
            }
        }
        List<EmojiItem> list = new ArrayList<>(ALL_OFFICIAL_FACE_IDS.length);

        if (context != null) {
            try (InputStream is = context.getAssets().open("qq_official_sysfaces.json")) {
                String jsonStr = readStreamToString(is);
                JSONArray array = new JSONArray(jsonStr);
                for (int i = 0; i < array.length(); i++) {
                    JSONObject obj = array.getJSONObject(i);
                    int id = obj.getInt("id");
                    String name = obj.optString("name", "");
                    list.add(new EmojiItem(id, name, EmojiItem.TYPE_SYSFACE, null));
                }
            } catch (Throwable t) {
                AppLogger.e(TAG, "从 assets 加载官方小黄脸异常", t);
            }
        }

        if (list.isEmpty()) {
            for (int id : ALL_OFFICIAL_FACE_IDS) {
                list.add(new EmojiItem(id, "", EmojiItem.TYPE_SYSFACE, null));
            }
        }

        cachedSysfaces = Collections.unmodifiableList(list);
        return cachedSysfaces;
    }

    public static List<EmojiItem> getAllSupportedEmojis() {
        return getAllSupportedEmojis(null);
    }

    public static synchronized List<EmojiItem> getAllSupportedEmojis(Context context) {
        if (cachedEmojis != null) {
            if (context == null || cachedEmojis.size() > 10) {
                return cachedEmojis;
            }
        }
        List<EmojiItem> list = new ArrayList<>();
        Map<Integer, String> map = new HashMap<>();

        if (context != null) {
            try (InputStream is = context.getAssets().open("all_phone_emojis.json")) {
                String jsonStr = readStreamToString(is);
                JSONArray array = new JSONArray(jsonStr);
                for (int i = 0; i < array.length(); i++) {
                    JSONObject obj = array.getJSONObject(i);
                    int id = obj.getInt("id");
                    String ch = obj.getString("char");
                    map.put(id, ch);
                    list.add(new EmojiItem(id, "", EmojiItem.TYPE_EMOJI, ch));
                }
            } catch (Throwable t) {
                AppLogger.e(TAG, "从 assets 加载全量 Emoji 异常", t);
            }
        }

        if (list.isEmpty()) {
            int[] fallback = new int[]{128077, 128293, 127881, 128175, 127817, 128514, 128522, 128540, 128557, 129315};
            for (int id : fallback) {
                String ch = new String(Character.toChars(id));
                map.put(id, ch);
                list.add(new EmojiItem(id, "", EmojiItem.TYPE_EMOJI, ch));
            }
        }

        emojiCharMap = Collections.unmodifiableMap(map);
        cachedEmojis = Collections.unmodifiableList(list);
        return cachedEmojis;
    }

    public static List<EmojiGroup> getDefaultGroups() {
        List<EmojiGroup> groups = new ArrayList<>();
        // 方案 1：点赞大队 (赞 76, 胜利 79, 爱心 66, 微笑 14, 握手 78)
        groups.add(new EmojiGroup(
                "preset_thumbs_up",
                "点赞大队",
                Arrays.asList(76, 79, 66, 14, 78),
                100
        ));
        // 方案 2：整蛊搞笑 (滑稽 178, 笑哭 12, 给你一拳 474, 不是吧 476, 拜谢 297)
        groups.add(new EmojiGroup(
                "preset_funny",
                "整蛊搞笑",
                Arrays.asList(178, 12, 474, 476, 297),
                100
        ));
        // 方案 3：精选 Emoji (👍, 🔥, 🎉, 💯, 🍉)
        groups.add(new EmojiGroup(
                "preset_emoji_mix",
                "精选Emoji",
                Arrays.asList(128077, 128293, 127881, 128175, 127817),
                100
        ));
        return groups;
    }

    private static String readStreamToString(InputStream is) throws Exception {
        if (is == null) return "";
        java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int len;
        while ((len = is.read(buffer)) != -1) {
            baos.write(buffer, 0, len);
        }
        return baos.toString(StandardCharsets.UTF_8.name());
    }
}
