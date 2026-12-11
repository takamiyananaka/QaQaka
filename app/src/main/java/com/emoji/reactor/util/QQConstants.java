package com.emoji.reactor.util;

/**
 * QQ 平台核心常量与魔数配置中心 (QQConstants)
 * 集中收敛进程名、Protobuf 关键 Tag、AIO 视图 ID 及资源数组，杜绝硬编码与魔数分散
 */
public final class QQConstants {

    private QQConstants() {
        // 工具类禁止外部直接实例化
    }

    // ==================== 1. 进程名称常量 ====================
    /** QQ 聊天界面主进程 */
    public static final String PROCESS_MAIN = "com.tencent.mobileqq";
    /** QQ 空间独立进程 */
    public static final String PROCESS_QZONE = "com.tencent.mobileqq:qzone";
    /** QQ 内置浏览器独立子进程 */
    public static final String PROCESS_TOOL = "com.tencent.mobileqq:tool";
    /** QQ 媒体/图片处理子进程 */
    public static final String PROCESS_PEAK = "com.tencent.mobileqq:peak";
    /** QQ iLink 服务子进程 */
    public static final String PROCESS_ILINK_SERVICE = "com.tencent.ilink.ServiceProcess";
    /** QQ 小程序子进程前缀 */
    public static final String PROCESS_MINI_PREFIX = "com.tencent.mobileqq:mini";
    /** QQ 微信小程序容器子进程前缀 */
    public static final String PROCESS_QQMINI_PREFIX = "com.tencent.mobileqq:qqmini";
    /** QQ OpenSDK 独立子进程 */
    public static final String PROCESS_OPENSDK = "com.tencent.mobileqq:openSdk";
    /** 微信宿主包名 */
    public static final String PACKAGE_WECHAT = "com.tencent.mm";

    // ==================== 2. 聊天会话类型 (ChatType) ====================
    /** C2C 私聊 */
    public static final int CHAT_TYPE_C2C = 1;
    /** 群聊 */
    public static final int CHAT_TYPE_GROUP = 2;

    // ==================== 3. Protobuf 关键 Tag 与字段号 (Field Number) ====================
    /** Push 消息列表中的 repeated QQMessage 字段号 */
    public static final int PB_FIELD_PUSH_MSG_REPEATED = 1;
    /** QQMessage 内部 MessageContentInfo 字段号 */
    public static final int PB_FIELD_QQ_MSG_CONTENT_INFO = 2;
    /** QQMessage 内部 MessageBody 字段号 */
    public static final int PB_FIELD_QQ_MSG_BODY = 3;
    /** MessageBody 内部 OperationInfo 字段号 */
    public static final int PB_FIELD_BODY_OPERATION_INFO = 2;
    /** 群聊撤回包 group_code 字段号 */
    public static final int PB_FIELD_GROUP_CODE = 4;
    /** 群聊撤回包 msg_recall 字段号 */
    public static final int PB_FIELD_GROUP_RECALL_INFO = 11;
    /** 群聊撤回包 GroupRecallOperationInfo.msg_seq 字段号 */
    public static final int PB_FIELD_GROUP_RECALL_SEQ = 37;
    /** 私聊撤回包 info 字段号 */
    public static final int PB_FIELD_C2C_INFO = 1;
    /** 私聊撤回包 msg_seq 字段号 */
    public static final int PB_FIELD_C2C_MSG_SEQ = 20;

    // ==================== 4. 协议撤回偏移候选数组 ====================
    /** 群撤回 Protobuf 路由头偏移候选偏移量数组 */
    public static final int[] GROUP_RECALL_OFFSET_CANDIDATES = new int[]{7, 0, 8, 6, 9, 10, 12};

    // ==================== 5. 菜单项核心常量 ====================
    /** 注入菜单项标题 */
    public static final String MENU_ITEM_TEXT = "贴表情";
    /** 注入菜单项 ID */
    public static final int MENU_ITEM_ID = 0x7E110001;

    // ==================== 6. 模块统一 View Tag 常量 (0x7E11xxxx) ====================
    /** 自定义菜单图标打标 Tag */
    public static final int TAG_KEY_CUSTOM_ICON = 0x7E110002;
    /** 气泡绑定令牌 Tag */
    public static final int TAG_KEY_BIND_TOKEN = 0x7E110034;
    /** 气泡子视图 Tag */
    public static final int TAG_KEY_BUBBLE_CHILD = 0x7E110035;
    /** 菜单动作执行器绑定 Tag */
    public static final int TAG_KEY_MENU_ACTION_HOLDER = 0x7E110036;
    /** 气泡已应用 ID 绑定 Tag */
    public static final int TAG_KEY_APPLIED_BUBBLE_ID = 0x7E110037;

    // ==================== 7. AIO 视图与徽标控件 ID 常量 ====================
    /** 气泡徽标容器 View ID */
    public static final int ID_BADGE_CONTAINER = 0x7E110030;
    /** 撤回徽标 View ID */
    public static final int ID_RECALL_BADGE = 0x7E110031;
    /** 闪照徽标 View ID */
    public static final int ID_FLASH_BADGE = 0x7E110032;
    /** 撤回气泡边框 View ID */
    public static final int ID_RECALL_BORDER = 0x7E110033;
    /** 自定义头像打标 ID */
    public static final int ID_CUSTOM_AVATAR_TAG = 0x7E110041;
    /** 自定义头像覆盖 View 字符串 Tag */
    public static final String TAG_OVERLAY_VIEW = "reactor_avatar_overlay";

    // ==================== 8. 宿主候选 Drawable 资源名称 ====================
    /** 宿主菜单项复制图标候选名称 */
    public static final String[] HOST_DRAWABLE_CANDIDATES = new String[]{
            "aio_menu_item_copy",
            "skin_icon_aio_menu_copy",
            "chat_item_menu_copy",
            "aio_menu_copy",
            "skin_aio_menu_item_copy",
            "mini_sdk_about_icon"
    };
}
