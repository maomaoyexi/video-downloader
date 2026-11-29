package io.github.maomaoyexi.videodownloader.prototype;

import io.github.maomaoyexi.videodownloader.prototype.PlatformCookies.Platform;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

public final class TwitterPostLinkTest {
    public static void main(String[] args) throws Exception {
        expect("https://x.com/example/status/123", TwitterPostLink.normalize("x.com", "/example/status/123/"));
        expect("https://x.com/i/web/status/123/video/2",
                TwitterPostLink.normalize("mobile.twitter.com", "/i/web/status/123/video/2"));
        expect("https://x.com/statuses/123", TwitterPostLink.normalize("www.twitter.com", "/statuses/123"));
        expect("https://x.com/i/status/123/photo/2",
                TwitterPostLink.normalize("x.com", "/i/status/123/photo/2"));
        expect(null, TwitterPostLink.normalize("x.com", "/i/status/123/photo/0"));
        expect(null, TwitterPostLink.normalize("x.com.example.org", "/i/status/123"));
        expect(null, TwitterPostLink.normalize("t.co", "/abc"));
        expect(null, TwitterPostLink.normalize("x.com", "/i/spaces/123"));
        expect(null, TwitterPostLink.normalize("x.com", "/example"));
        expect(null, TwitterPostLink.normalize("x.com", "/i/status/123/video/0"));

        String header = "# Netscape HTTP Cookie File\n";
        String xCookie = "#HttpOnly_.x.com\tTRUE\t/\tTRUE\t0\tauth_token\tsynthetic\n";
        String legacy = ".twitter.com\tTRUE\t/\tTRUE\t0\tct0\tsynthetic\n";
        String other = ".youtube.com\tTRUE\t/\tTRUE\t0\tSID\tsynthetic\n"
                + ".x.com.example.org\tTRUE\t/\tTRUE\t0\tauth_token\tsynthetic\n";
        try (ByteArrayInputStream file = new ByteArrayInputStream(
                (header + xCookie + other + legacy).getBytes(StandardCharsets.UTF_8))) {
            expect(header + xCookie + legacy, PlatformCookies.readRecords(file, Platform.TWITTER));
        }
    }

    private static void expect(String expected, String actual) {
        if (!Objects.equals(expected, actual)) {
            throw new AssertionError("预期 " + expected + "，实际为 " + actual);
        }
    }
}
