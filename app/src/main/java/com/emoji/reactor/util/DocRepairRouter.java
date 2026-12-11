package com.emoji.reactor.util;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 跨应用与小程序修复纯逻辑路由器 (DocRepairRouter)
 *
 * 职责：
 * 1. 腾讯文档小程序 (wxd45c635d754dbf59) 路径与参数递归还原；
 * 2. 微信独占小程序码 (菊花码) URL 识别与扫一扫降级判定；
 * 3. OpenSDK 指令多态路由决策；
 * 4. 传入签名校验 (SignSpoof) 纯算法与 MD5 摘要工具。
 */
public final class DocRepairRouter {

    private static final String TAG = "DocRepairRouter";

    /** 腾讯官方 MobileQQ 正版发布签名公钥摘要常量 (MD5) */
    public static final String OFFICIAL_SIGNATURE_MD5 = "a6b745bf24a2c277527716f6f36eb68d";

    /** 腾讯文档微信小程序 AppID */
    public static final String TENCENT_DOC_APP_ID = "wxd45c635d754dbf59";
    /** 腾讯文档微信小程序原始 ID */
    public static final String TENCENT_DOC_GH_ID = "gh_a1cfc84dd456";

    /** 微信 OpenSDK 官方指令常量 */
    public static final int COMMAND_UNKNOWN = 0;
    public static final int COMMAND_SENDAUTH = 1;
    public static final int COMMAND_SENDMESSAGE_TO_WX = 2;
    public static final int COMMAND_LAUNCH_MINIPROGRAM = 19;

    /** 微信官方扫一扫公开 DeepLink */
    public static final String WECHAT_SCAN_DEEPLINK = "weixin://dl/scan";

    private static final Pattern URL_PATTERN =
            Pattern.compile("https?://[a-zA-Z0-9\\-\\._~:/?#\\[\\]@!$&'()*+,;=%]+");

    private static final Pattern DOC_DOMAIN_PATTERN =
            Pattern.compile("https?://([a-zA-Z0-9\\-\\.]+\\.)?(docs\\.qq\\.com|doc\\.weixin\\.qq\\.com|form\\.qq\\.com)/[a-zA-Z0-9/_\\-\\.\\?&=%#]+");

    private static final Pattern MODAL_FORM_DOC_ID_PATTERN =
            Pattern.compile("(?:^|/)page/modal/form\\?(?:[^\\s\"']*?&)?docId=([a-zA-Z0-9_\\-=%]+)");

    private static final Pattern GENERIC_DOC_ID_PATTERN =
            Pattern.compile("(?:^|[?&])docId=([a-zA-Z0-9_\\-=%]+)");

    private DocRepairRouter() {
        // 工具类禁止实例化
    }

    /**
     * 微信 OpenSDK 处理动作类型枚举
     */
    public enum OpenSdkAction {
        OPEN_DOC_IN_QQ,
        OPEN_URL_IN_BROWSER,
        LAUNCH_WECHAT_SCAN,
        SWITCH_QQ_SAFE_CHANNEL,
        DOWNGRADE_NATIVE_SHARE,
        INTERCEPT_OTHER
    }

    /**
     * 判定 URL 是否为腾讯文档或腾讯系文档/表单链接
     */
    public static boolean isTencentDocUrl(String url) {
        if (url == null || url.trim().isEmpty()) {
            return false;
        }
        return DOC_DOMAIN_PATTERN.matcher(url.trim()).find();
    }

    /**
     * 判定 URL 是否为纯微信独占小程序码 / 短链 / Scheme（QQ 内置浏览器无法直接打开，需引导微信扫一扫）
     */
    public static boolean isWeChatMiniCodeUrl(String url) {
        if (url == null || url.trim().isEmpty()) {
            return false;
        }
        String lower = url.trim().toLowerCase(Locale.ROOT);
        if (lower.startsWith("weixin://dl/business") || lower.startsWith("weixin://dl/scan")) {
            return true;
        }
        if (lower.contains("://mp.weixin.qq.com/a/") || lower.startsWith("mp.weixin.qq.com/a/")) {
            return true;
        }
        if (lower.contains("://wxaurl.cn/") || lower.startsWith("wxaurl.cn/")) {
            return true;
        }
        return lower.contains("://servicewechat.com/") || lower.startsWith("servicewechat.com/");
    }

    /**
     * 还原腾讯文档小程序 (wxd45c635d754dbf59) 展开路径为标准 H5 文档 URL。
     * 支持：
     * - /page/modal/form?docId=<DOC_ID> -> https://docs.qq.com/form/page/<DOC_ID>
     * - pages/detail/detail[.html]?url=... / qqdocurl=... -> 解码后的文档 URL
     */
    public static String restoreTencentDocMiniProgramUrl(String pathOrInput) {
        return restoreTencentDocMiniProgramUrl(null, pathOrInput, null);
    }

    /**
     * 结合 AppID、Path 与 ExtData 还原腾讯文档小程序 URL
     */
    public static String restoreTencentDocMiniProgramUrl(String appId, String path, String extData) {
        boolean isTencentDocApp = TENCENT_DOC_APP_ID.equals(appId) || TENCENT_DOC_GH_ID.equals(appId);
        String[] candidates = new String[]{path, extData};
        for (String candidate : candidates) {
            if (candidate == null || candidate.trim().isEmpty()) {
                continue;
            }
            String normalized = normalizeRawPayload(candidate);
            String modalFormUrl = tryRestoreModalFormDocUrl(normalized, isTencentDocApp);
            if (modalFormUrl != null) {
                return modalFormUrl;
            }
            String docUrl = extractPreferredDocUrl(normalized);
            if (docUrl != null) {
                return docUrl;
            }
        }
        return null;
    }

    private static String tryRestoreModalFormDocUrl(String text, boolean forceDocAppId) {
        if (text == null || text.isEmpty()) {
            return null;
        }
        Matcher modalMatcher = MODAL_FORM_DOC_ID_PATTERN.matcher(text);
        if (modalMatcher.find()) {
            String docId = decodeSilently(modalMatcher.group(1));
            if (isValidDocId(docId)) {
                return "https://docs.qq.com/form/page/" + docId;
            }
        }
        if (forceDocAppId) {
            Matcher genericMatcher = GENERIC_DOC_ID_PATTERN.matcher(text);
            if (genericMatcher.find()) {
                String docId = decodeSilently(genericMatcher.group(1));
                if (isValidDocId(docId)) {
                    return "https://docs.qq.com/form/page/" + docId;
                }
            }
        }
        return null;
    }

    private static boolean isValidDocId(String docId) {
        if (docId == null || docId.trim().isEmpty()) {
            return false;
        }
        return docId.matches("^[a-zA-Z0-9_\\-]+$");
    }

    private static String normalizeRawPayload(String raw) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim();
        // 处理 JSON 转义斜杠 \/
        if (trimmed.contains("\\/")) {
            trimmed = trimmed.replace("\\/", "/");
        }
        return trimmed;
    }

    private static String decodeSilently(String value) {
        if (value == null) {
            return "";
        }
        String current = value.trim();
        for (int i = 0; i < 2; i++) {
            try {
                String decoded = URLDecoder.decode(current, "UTF-8");
                if (decoded.equals(current)) {
                    break;
                }
                current = decoded;
            } catch (Exception e) {
                AppLogger.d(TAG, "URLDecoder 解码跳过: " + e.getMessage());
                break;
            }
        }
        return current;
    }

    /**
     * 优先提取腾讯文档 URL；若无腾讯文档则返回第一个有效 HTTP/HTTPS URL
     */
    public static String extractPreferredUrl(String... inputs) {
        if (inputs == null || inputs.length == 0) {
            return null;
        }
        String firstAnyUrl = null;
        for (String input : inputs) {
            if (input == null || input.trim().isEmpty()) {
                continue;
            }
            List<String> urls = extractAllUrls(input);
            for (String u : urls) {
                if (isTencentDocUrl(u)) {
                    return u;
                }
                if (firstAnyUrl == null) {
                    firstAnyUrl = u;
                }
            }
        }
        return firstAnyUrl;
    }

    /**
     * 专门提取腾讯文档 URL
     */
    public static String extractPreferredDocUrl(String... inputs) {
        if (inputs == null || inputs.length == 0) {
            return null;
        }
        for (String input : inputs) {
            if (input == null || input.trim().isEmpty()) {
                continue;
            }
            List<String> urls = extractAllUrls(input);
            for (String u : urls) {
                if (isTencentDocUrl(u)) {
                    return u;
                }
            }
        }
        return null;
    }

    /**
     * 通用递归多层 URL 解码与提取器（含 wxd45c635d754dbf59 表单路径还原）
     */
    public static List<String> extractAllUrls(String input) {
        if (input == null || input.trim().isEmpty()) {
            return Collections.emptyList();
        }

        Set<String> resultSet = new LinkedHashSet<>();
        collectUrlsInternal(normalizeRawPayload(input), resultSet, 0);
        return new ArrayList<>(resultSet);
    }

    private static void collectUrlsInternal(String raw, Set<String> results, int depth) {
        if (raw == null || raw.trim().isEmpty() || depth > 5) {
            return;
        }

        String normalized = normalizeRawPayload(raw);

        // 0. 优先探测腾讯文档小程序收集表路径 (/page/modal/form?docId=<DOC_ID>)
        String modalFormUrl = tryRestoreModalFormDocUrl(normalized, false);
        if (modalFormUrl != null) {
            results.add(modalFormUrl);
        }

        // 1. 若当前文本包含 Query 串特征 (如 key=val&key2=val2 或 ?key=val)，优先拆解各参数值递归扫描
        if (normalized.contains("=") && (normalized.contains("&") || normalized.contains("?"))) {
            String queryString = normalized;
            int qIdx = normalized.indexOf('?');
            if (qIdx >= 0 && qIdx + 1 < normalized.length()) {
                queryString = normalized.substring(qIdx + 1);
            }
            String[] pairs = queryString.split("&");
            for (String pair : pairs) {
                int eqIdx = pair.indexOf('=');
                if (eqIdx >= 0 && eqIdx + 1 < pair.length()) {
                    String paramVal = pair.substring(eqIdx + 1);
                    collectUrlsInternal(paramVal, results, depth + 1);
                }
            }
        }

        // 2. 正则直接扫描当前文本中的 URL
        Matcher matcher = URL_PATTERN.matcher(normalized);
        while (matcher.find()) {
            String found = cleanUrlCandidate(matcher.group());
            if (isValidHttpUrl(found)) {
                results.add(found);
                extractNestedUrlFromQuery(found, results, depth + 1);
            }
        }

        // 3. 尝试执行一次 URLDecoder 解码，再递归探测
        try {
            String decoded = URLDecoder.decode(normalized, "UTF-8");
            if (!decoded.equals(normalized)) {
                collectUrlsInternal(decoded, results, depth + 1);
            }
        } catch (Exception e) {
            AppLogger.d(TAG, "collectUrlsInternal URLDecoder 跳过: " + e.getMessage());
        }
    }

    private static void extractNestedUrlFromQuery(String url, Set<String> results, int depth) {
        int qIdx = url.indexOf('?');
        if (qIdx < 0 || qIdx + 1 >= url.length()) {
            return;
        }
        String query = url.substring(qIdx + 1);
        String[] pairs = query.split("&");
        for (String pair : pairs) {
            int eqIdx = pair.indexOf('=');
            if (eqIdx > 0 && eqIdx + 1 < pair.length()) {
                String val = pair.substring(eqIdx + 1);
                collectUrlsInternal(val, results, depth);
            }
        }
    }

    private static String cleanUrlCandidate(String url) {
        if (url == null) {
            return "";
        }
        String cleaned = url.trim();
        if (!cleaned.contains("?") && cleaned.contains("&")) {
            cleaned = cleaned.substring(0, cleaned.indexOf('&'));
        }
        while (cleaned.endsWith("\"") || cleaned.endsWith("'") || cleaned.endsWith("}")
                || cleaned.endsWith("]") || cleaned.endsWith(")") || cleaned.endsWith(">")
                || cleaned.endsWith(",") || cleaned.endsWith(";") || cleaned.endsWith("。")
                || cleaned.endsWith("，")) {
            cleaned = cleaned.substring(0, cleaned.length() - 1);
        }
        return cleaned;
    }

    private static boolean isValidHttpUrl(String url) {
        if (url == null || url.length() < 10) {
            return false;
        }
        return url.startsWith("http://") || url.startsWith("https://");
    }

    /**
     * 纯函数分发裁决（供单元测试与 OpenSDK 网关共用）
     */
    public static OpenSdkAction resolveOpenSdkAction(int reqType, String path, String extData, String lastCapturedUrl) {
        switch (reqType) {
            case COMMAND_LAUNCH_MINIPROGRAM: {
                String preferred = extractPreferredUrl(path, extData);
                if (preferred != null && !preferred.isEmpty()) {
                    if (isTencentDocUrl(preferred)) {
                        return OpenSdkAction.OPEN_DOC_IN_QQ;
                    }
                    if (isWeChatMiniCodeUrl(preferred)) {
                        return OpenSdkAction.LAUNCH_WECHAT_SCAN;
                    }
                    return OpenSdkAction.OPEN_URL_IN_BROWSER;
                }
                return OpenSdkAction.LAUNCH_WECHAT_SCAN;
            }
            case COMMAND_SENDAUTH: {
                if (lastCapturedUrl != null && !lastCapturedUrl.isEmpty()) {
                    return OpenSdkAction.OPEN_DOC_IN_QQ;
                }
                return OpenSdkAction.SWITCH_QQ_SAFE_CHANNEL;
            }
            case COMMAND_SENDMESSAGE_TO_WX:
                return OpenSdkAction.DOWNGRADE_NATIVE_SHARE;
            default:
                return OpenSdkAction.INTERCEPT_OTHER;
        }
    }

    /**
     * 组装原生标准微信分享文案
     */
    public static String buildShareText(String title, String desc, String webpageUrl) {
        StringBuilder sb = new StringBuilder();
        if (title != null && !title.trim().isEmpty()) {
            sb.append(title.trim());
        }
        if (desc != null && !desc.trim().isEmpty()) {
            if (sb.length() > 0) {
                sb.append("\n");
            }
            sb.append(desc.trim());
        }
        if (webpageUrl != null && !webpageUrl.trim().isEmpty()) {
            if (sb.length() > 0) {
                sb.append("\n");
            }
            sb.append(webpageUrl.trim());
        }
        return sb.length() > 0 ? sb.toString() : "来自手机 QQ 的分享";
    }

    // ==================== SignSpoof 纯逻辑 ====================

    /**
     * 计算字节数组的小写 32 位十六进制 MD5
     */
    public static String md5Hex(byte[] data) {
        if (data == null || data.length == 0) {
            return "";
        }
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] digest = md.digest(data);
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16));
                hex.append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (Exception e) {
            AppLogger.d(TAG, "计算 MD5 异常: " + e.getMessage());
            return "";
        }
    }

    /**
     * 计算字符串 UTF-8 小写 32 位十六进制 MD5
     */
    public static String md5Hex(String text) {
        if (text == null) {
            return "";
        }
        return md5Hex(text.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 解析第三方传入签名：若目标为 QQ 本体包名，强制返回官方正版签名 MD5；否则保留原签名
     */
    public static String resolveThirdPartySign(String pkgName, String actualSignMd5) {
        if (QQConstants.PROCESS_MAIN.equals(pkgName)) {
            return OFFICIAL_SIGNATURE_MD5;
        }
        return actualSignMd5 != null ? actualSignMd5.trim() : null;
    }

    /**
     * 构造 OpenSdkVirtualUtil.g(String) 契约数组：[md5, md5(pkg_md5_ts), ts]
     */
    public static String[] buildAuthSignResult(String pkgName, String actualSignMd5, String ts) {
        String safePkg = pkgName != null ? pkgName : "";
        String resolved = resolveThirdPartySign(safePkg, actualSignMd5);
        String effectiveMd5 = resolved != null ? resolved : "";
        String effectiveTs = (ts != null && !ts.trim().isEmpty())
                ? ts.trim()
                : String.valueOf(System.currentTimeMillis() / 1000L);
        String sign = md5Hex(safePkg + "_" + effectiveMd5 + "_" + effectiveTs);
        return new String[]{effectiveMd5, sign, effectiveTs};
    }
}
