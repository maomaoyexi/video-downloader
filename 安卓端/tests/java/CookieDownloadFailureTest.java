package io.github.maomaoyexi.videodownloader.prototype;

import io.github.maomaoyexi.videodownloader.prototype.PlatformCookies.Platform;

public final class CookieDownloadFailureTest {
    public static void main(String[] args) {
        String expired = "WARNING: The provided YouTube account cookies are no longer valid.";
        expect(Platform.YOUTUBE, expired + "\nERROR: [youtube] sample: Sign in to confirm you’re not a bot.",
                "登录 Cookie 已失效", true, true);
        if (!CookieDownloadFailure.expiredCookieHint(expired, Platform.YOUTUBE, false).isEmpty()
                || !CookieDownloadFailure.expiredCookieHint(expired, Platform.BILIBILI, true).isEmpty()) {
            throw new AssertionError("未使用 Cookie 或其他平台时不应提示 YouTube Cookie 失效");
        }
        expect(Platform.YOUTUBE, "ERROR: [youtube] sample: Sign in to confirm you’re not a bot.", "账号验证");
        String biliLogin = "ERROR: [BiliBili] sample: This video is only available for registered users."
                + " Use --cookies-from-browser or --cookies for the authentication";
        expect(Platform.BILIBILI, biliLogin, "导入并开启 B 站 Cookie");
        expect(Platform.BILIBILI, biliLogin, "开启已导入的 B 站 Cookie", true, false);
        expect(Platform.BILIBILI, biliLogin, "已使用 B 站 Cookie，可能已失效", true, true);
        expect(Platform.BILIBILI, "ERROR: [BiliBili] sample: 请先登录", "导入并开启 B 站 Cookie");
        expect(Platform.YOUTUBE, "ERROR: [youtube] sample: This is a private video.", "观看权限");
        expect(Platform.YOUTUBE, "ERROR: [youtube] sample: This is a private video.", "开启已导入的 YouTube Cookie", true, false);
        expect(Platform.YOUTUBE, "ERROR: [youtube] sample: Unable to download API page: The read operation timed out", "连接 YouTube 超时");
        expect(Platform.YOUTUBE, "ERROR: unable to download video data: HTTP Error 403: Forbidden", "HTTP 403");
        expect(Platform.YOUTUBE, "ERROR: unable to download video data: HTTP Error 429: Too Many Requests", "HTTP 429");
        expect(Platform.YOUTUBE, "ERROR: HTTP Error 407: Proxy Authentication Required", "代理要求身份验证");
        expect(Platform.YOUTUBE, "WARNING: [youtube] sample: n challenge solving failed: Some formats may be missing.\n"
                + "ERROR: Requested format is not available.", "解析校验失败");
        expect(Platform.BILIBILI, "ERROR: [BiliBili] sample: Requested format is not available.", "画质不可用");
        expect(Platform.BILIBILI, "[BiliBili] Format(s) 4K are missing; you have to become a premium member"
                + " to download them.\nERROR: Requested format is not available.", "部分画质需要登录或大会员权限");
        expect(Platform.YOUTUBE, "WARNING: skipping cookie entry with invalid length", "Cookie 文件格式", true, true);
        expect(Platform.YOUTUBE, "WARNING: skipping cookie file entry due to invalid length", "Cookie 文件格式", true, true);
        expect(Platform.YOUTUBE, "ERROR: Cookies file must be Netscape formatted, not JSON", "Cookie 文件格式", true, true);
        expect(Platform.BILIBILI, "ERROR: [BiliBili] sample: You have exceeded the rate limit. Try again later", "限制了请求频率");
        expect(Platform.BILIBILI, "ERROR: [BiliBili] Request is blocked by server (412)", "HTTP 412");
        expect(Platform.BILIBILI, "UnicodeEncodeError: 'latin-1' codec can't encode characters", "Cookie 含有", true, true);
        expect(Platform.YOUTUBE, "ERROR: extractor returned an unrecognized error", "解析视频时");
        expect(Platform.YOUTUBE, null, "下载引擎异常退出，未返回错误详情");
        expect(Platform.TWITTER, "No video could be found in this tweet", "没有可下载的站内视频");
        expect(Platform.TWITTER, "Media #2 is not a video", "链接指定的 Twitter/X 附件");
        String protectedTweet = "You are not authorized to view this protected tweet";
        expect(Platform.TWITTER, protectedTweet, "导入并开启 Twitter/X Cookie");
        expect(Platform.TWITTER, protectedTweet, "开启已导入的 Twitter/X Cookie", true, false);
        expect(Platform.TWITTER, protectedTweet, "重新获取或导入 Twitter/X Cookie", true, true);
        String formatAdvice = "源素材没有可用的音频或音视频流。";
        String format = CookieDownloadFailure.describe("ERROR: Requested format is not available.",
                Platform.YOUTUBE, "解析视频", true, true, formatAdvice);
        if (!formatAdvice.equals(format)) throw new AssertionError("应保留调用方针对输出模式提供的画质提示");
        for (String unrelated : new String[] {"HTTP Error 403: Forbidden", "HTTP Error 429: Too Many Requests",
                "HTTP Error 407: Proxy Authentication Required", "network is unreachable",
                "not available in your country", "extractor returned an unrecognized error"}) {
            if (CookieDownloadFailure.describe(unrelated, Platform.YOUTUBE, "解析视频", true, true).contains("Cookie")) {
                throw new AssertionError("网络、权限地域和未知错误不应推断为 Cookie 失效");
            }
        }
        System.out.println("Cookie 下载错误安全分类通过");
    }

    private static void expect(Platform platform, String diagnostic, String expected) {
        expect(platform, diagnostic, expected, false, false);
    }

    private static void expect(Platform platform, String diagnostic, String expected,
                               boolean cookieConfigured, boolean usesCookies) {
        String marker = "SYNTHETIC_CREDENTIAL_DO_NOT_DISPLAY";
        String input = diagnostic == null ? null : diagnostic + "\n" + marker;
        String detail = CookieDownloadFailure.describe(input, platform, "解析视频", cookieConfigured, usesCookies);
        if (!detail.contains(expected) || detail.contains(marker)) {
            throw new AssertionError("预期受控提示包含「" + expected + "」，实际为「" + detail + "」");
        }
    }
}
