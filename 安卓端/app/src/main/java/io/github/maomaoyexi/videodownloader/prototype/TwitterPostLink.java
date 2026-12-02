package io.github.maomaoyexi.videodownloader.prototype;

import java.util.regex.Pattern;

final class TwitterPostLink {
    private static final Pattern HOST = Pattern.compile("(?:www\\.|m\\.|mobile\\.)?(?:twitter|x)\\.com");
    private static final Pattern POST = Pattern.compile(
            "/(?:[A-Za-z0-9_]{1,15}/status|i/web/status|statuses)/[0-9]{1,20}(/(?:video|photo)/[1-9][0-9]{0,2})?/?");

    private TwitterPostLink() {}

    static boolean isHost(String host) {
        return HOST.matcher(host).matches();
    }

    static String normalize(String host, String path) {
        if (!isHost(host) || !POST.matcher(path).matches()) return null;
        return "https://x.com" + (path.endsWith("/") ? path.substring(0, path.length() - 1) : path);
    }

    static boolean isPostWithoutAttachment(String path) {
        var match = POST.matcher(path);
        return match.matches() && match.group(1) == null;
    }
}
