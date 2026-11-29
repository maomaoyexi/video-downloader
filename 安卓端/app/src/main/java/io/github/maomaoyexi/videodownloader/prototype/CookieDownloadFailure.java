package io.github.maomaoyexi.videodownloader.prototype;

import io.github.maomaoyexi.videodownloader.prototype.PlatformCookies.Platform;

import java.util.Locale;

final class CookieDownloadFailure {
    private CookieDownloadFailure() {}

    static String describe(String diagnostic, Platform platform, String stage,
                           boolean cookieConfigured, boolean usesCookies) {
        return describe(diagnostic, platform, stage, cookieConfigured, usesCookies, null);
    }

    static String describe(String diagnostic, Platform platform, String stage,
                           boolean cookieConfigured, boolean usesCookies, String unavailableFormatDetail) {
        // Match diagnostic text in memory. Never include engine output in the UI.
        String text = diagnostic == null ? "" : diagnostic.toLowerCase(Locale.ROOT);
        if (text.trim().isEmpty()) {
            return stage + "时，下载引擎异常退出，未返回错误详情。";
        }
        String site = platform.label;
        String expired = expiredCookieHint(text, platform, usesCookies);
        if (!expired.isEmpty()) return expired;
        if (usesCookies && containsAny(text, "does not look like a netscape format",
                "cookies file must be netscape formatted", "skipping cookie entry", "skipping cookie file entry")) {
            return "检测到 Cookie 文件格式问题，请重新导出 Netscape 格式的 cookies.txt。";
        }
        if (usesCookies && text.contains("unicodeencodeerror") && text.contains("latin-1")) {
            return "Cookie 含有无法用于网络请求的字符，请重新导出 cookies.txt。";
        }
        if (containsAny(text, "not available in your country", "not available from your location",
                "deleted or geo-restricted")) {
            return "平台限制了此视频的观看权限，请用同一账号在浏览器确认能否播放。";
        }
        if (containsAny(text, "timed out", "connecttimeout", "readtimeout")) {
            return "连接 " + site + " 超时，请检查手机网络或 VPN 后重试。";
        }
        if (containsAny(text, "certificate_verify_failed", "certificate verify failed")) {
            return "连接 " + site + " 时证书校验失败，请检查手机时间和网络设置。";
        }
        if (containsAny(text, "connection refused", "connection reset", "network is unreachable",
                "getaddrinfo failed", "failure in name resolution", "failed to resolve")) {
            return "无法连接 " + site + "，请检查手机网络或代理设置。";
        }
        if (containsAny(text, "http error 407", "http status 407", "proxy authentication required")) {
            return "代理要求身份验证，请检查代理设置（HTTP 407）。";
        }
        if (containsAny(text, "http error 403", "http status 403")) {
            return site + " 拒绝了下载请求（HTTP 403），请用同一网络试一条公开视频对照。";
        }
        if (containsAny(text, "http error 429", "http status 429")) {
            return site + " 暂时限制了请求频率（HTTP 429），请稍后再试。";
        }
        if (containsAny(text, "http error 412", "http status 412", "blocked by server (412)")) {
            return site + " 拒绝了这次请求（HTTP 412），请稍后重试。";
        }
        if (text.contains("you have exceeded the rate limit")) {
            return site + " 暂时限制了请求频率，请稍后再试。";
        }
        if (platform == Platform.TWITTER) {
            if (containsAny(text, "no video could be found in this tweet", "no suitable extractor")) {
                return "这条 Twitter/X 帖子没有可下载的站内视频。";
            }
            if (text.contains("requested tweet is unavailable")) {
                return "这条 Twitter/X 帖子无法访问，请在浏览器中确认是否还能打开。";
            }
            if ((text.contains("video #") && text.contains("is unavailable"))
                    || (text.contains("media #") && text.contains("is not a video"))) {
                return "链接指定的 Twitter/X 附件没有可下载的视频。请复制对应视频的链接。";
            }
            if (text.contains("could not retrieve guest token")) {
                return "Twitter/X 暂时无法建立访客会话，请稍后重试。"
                        + (usesCookies ? "" : cookieSetupHint(platform, cookieConfigured));
            }
        }
        if (containsAny(text, "private video", "members-only", "members only",
                "join this channel", "supporter-only video")) {
            String permission = "此视频需要有观看权限的账号。";
            return permission + cookieAdvice(platform, cookieConfigured, usesCookies, false);
        }
        if (containsAny(text, "captcha challenge before playback", "sign in to confirm",
                "sign in to watch", "log in to watch", "only available for registered users",
                "login details are needed to download this content", "requires authentication",
                "authentication required", "login required", "you need to log in", "you need to login",
                "not authorized to view this protected tweet",
                "请先登录", "请登录后", "账号未登录", "当前未登录")) {
            return site + " 要求登录或进行账号验证。"
                    + cookieAdvice(platform, cookieConfigured, usesCookies, true);
        }
        if (platform == Platform.YOUTUBE && containsAny(text, "no supported javascript runtime", "signature solving failed",
                "n challenge solving failed")) {
            return "YouTube 解析校验失败，可能未取得可下载的格式。请换一条公开视频对照。";
        }
        boolean requestedFormatUnavailable = text.contains("requested format is not available");
        if (requestedFormatUnavailable || containsAny(text, "no video formats found", "only images are available")) {
            if (platform == Platform.BILIBILI
                    && text.contains("are missing; you have to become a premium member to download them")) {
                return "当前画质不可用。B 站的部分画质需要登录或大会员权限。"
                        + cookieAdvice(platform, cookieConfigured, usesCookies, false);
            }
            if (requestedFormatUnavailable && unavailableFormatDetail != null) return unavailableFormatDetail;
            return "当前画质不可用。可试「自动」，或换一条能正常播放的视频。";
        }
        if (containsAny(text, "unable to extract initial state", "unable to extract video data")) {
            return "下载引擎无法解析 " + site + " 视频信息，请用另一条公开视频对照。";
        }
        return stage + "时，下载引擎返回了未识别的错误。";
    }

    static String expiredCookieHint(String diagnostic, Platform platform, boolean usesCookies) {
        if (!usesCookies || platform != Platform.YOUTUBE || diagnostic == null
                || !diagnostic.toLowerCase(Locale.ROOT).contains("the provided youtube account cookies are no longer valid")) {
            return "";
        }
        return "YouTube 登录 Cookie 已失效。请在浏览器重新登录，再重新获取或导入 YouTube Cookie。";
    }

    static String cookieSetupHint(Platform platform, boolean cookieConfigured) {
        String cookie = platform.label + " Cookie";
        if (cookieConfigured) {
            return "请在「设置 → 平台 Cookie」开启已导入的 " + cookie + " 后重试。";
        }
        return "请在浏览器登录，再在「设置 → 平台 Cookie」导入并开启 " + cookie + "。";
    }

    private static String cookieAdvice(Platform platform, boolean cookieConfigured, boolean usesCookies,
                                       boolean loginRejected) {
        if (!usesCookies) return cookieSetupHint(platform, cookieConfigured);
        String cookie = platform.label + " Cookie";
        String prefix = loginRejected ? "已使用 " + cookie + "，可能已失效或仍需账号验证。" : "";
        return prefix + "请确认账号能播放，再重新获取或导入 " + cookie + "。";
    }

    private static boolean containsAny(String text, String... phrases) {
        for (String phrase : phrases) {
            if (text.contains(phrase)) return true;
        }
        return false;
    }
}
