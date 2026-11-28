package io.github.maomaoyexi.videodownloader.prototype;

import java.io.ByteArrayInputStream;
import java.security.MessageDigest;

public final class DownloadHistoryIdentityTest {
    public static void main(String[] args) throws Exception {
        byte[] original = {1, 2, 3};
        byte[] replacement = {1, 2, 4};
        long savedAt = 1700000000000L;
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(original);
        DownloadHistory.Identity saved = new DownloadHistory.Identity(original.length, savedAt, digest);
        DownloadHistory.Identity stored = DownloadHistory.Identity.fromJson(saved.toJson());

        check(stored != null && stored.matchesMetadata(original.length, savedAt), "未恢复原文件元数据");
        check(stored.matchesContents(new ByteArrayInputStream(original)), "原文件未通过内容核验");
        check(!stored.matchesContents(new ByteArrayInputStream(replacement)), "同大小、同时间的替换文件通过核验");
        check(!stored.matchesMetadata(original.length, savedAt + 1), "修改时间变化后通过元数据核验");
        check(!stored.matchesContents(new ByteArrayInputStream(new byte[]{1, 2})), "截断文件通过核验");
        check(!stored.matchesContents(null), "不可读取的文件通过核验");
        check(DownloadHistory.Identity.fromJson(saved.toJson().put("modifiedAt", 0)) == null,
                "缺失可靠的修改时间仍被识别为有效身份");
        check(DownloadHistory.Identity.fromJson(null) == null, "旧记录被识别为有效身份");
        System.out.println("下载文件身份核验通过，涵盖同大小替换、元数据变化、截断和旧记录。");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
