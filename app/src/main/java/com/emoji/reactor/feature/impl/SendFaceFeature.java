package com.emoji.reactor.feature.impl;

import com.emoji.reactor.R;
import com.emoji.reactor.feature.BaseFeature;
import com.emoji.reactor.hook.FacePanelHook;
import com.emoji.reactor.hook.FaceSendInterceptor;

/**
 * "发表情"核心功能特征 (SendFaceFeature)
 * 在群聊界面注入可拖动悬浮球 (纯图片半透明), 点击弹出用户自定义表情面板,
 * 点击表情把 [表情名] 标记插入聊天输入框 (可单独发送/与文字混排);
 * 发送时由 FaceSendInterceptor 在内核 sendMsg 入口转换为官方 FaceElement。
 *
 * 逆向溯源:
 *   - 发送链路: TimTool QQSendMsgTool (QRoute.api(IMsgService).sendMsg 3 参数, QRoute 包名
 *     com.tencent.mobileqq.qroute.QRoute) + QAuxiliary 指纹匹配模式
 *   - 元素结构: TCQT qqinterface (MsgElement.elementType=6 + FaceElement.faceIndex/faceType/faceText)
 *   - 图标/名称: QQDynamicEmojiDumper 落盘资源 (FaceMetaStore 直读) + 官方全量 ID 名称表
 */
public class SendFaceFeature extends BaseFeature {

    public static final String KEY = FacePanelHook.KEY;

    @Override
    public String getKey() {
        return KEY;
    }

    @Override
    public int getTitleRes() {
        return R.string.feature_send_face_title;
    }

    @Override
    public int getDescRes() {
        return R.string.feature_send_face_desc;
    }

    @Override
    public boolean isDefaultEnabled() {
        return true;
    }

    @Override
    public void onInit(ClassLoader cl) throws Throwable {
        FacePanelHook.init(cl);
        // 发送拦截器懒部署: 初始化时先试一次, 后续在打开面板/插入标记时重试
        FaceSendInterceptor.ensureHooked();
    }
}
