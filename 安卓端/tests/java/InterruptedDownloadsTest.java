package io.github.maomaoyexi.videodownloader.prototype;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.UUID;

import org.json.JSONArray;
import org.json.JSONObject;

public final class InterruptedDownloadsTest {
    private static final String URL = "https://www.youtube.com/watch?v=NVC7vYtR8FQ";

    public static void main(String[] args) throws Exception {
        canonicalUrlsDoNotKeepShareOrCredentialParameters();
        Path temporary = Files.createTempDirectory("interrupted-downloads-test-");
        try {
            resumesWithMatchingPlanAndExcludesActiveEntries(temporary);
            hidesCompletedCacheAcrossRestartsAndRetriesCleanup(temporary);
            doesNotRetainOnlyMetadataOrEmptyMedia(temporary);
            keepsNewestIdleCacheAndIgnoresUnknownDirectories(temporary);
        } finally {
            try (java.util.stream.Stream<Path> paths = Files.walk(temporary)) {
                for (Path path : (Iterable<Path>) paths.sorted(java.util.Comparator.reverseOrder())::iterator) {
                    Files.delete(path);
                }
            }
        }
        System.out.println("链接规范化、续传认领、媒体检查和缓存清理通过。");
    }

    private static void hidesCompletedCacheAcrossRestartsAndRetriesCleanup(Path root) throws Exception {
        InterruptedDownloads cache = new InterruptedDownloads(root.toFile());
        String id = cacheMedia(cache, 1000);
        Path directory = root.resolve("interrupted-downloads").resolve(id);
        Path unknown = Files.writeString(directory.resolve("unknown.txt"), "保留");
        check(cache.finishRecovered(id));
        check(cache.items().length() == 0);
        check(Files.isRegularFile(directory.resolve("task.complete")));
        check(Files.isRegularFile(unknown));
        check(new InterruptedDownloads(root.toFile()).items().length() == 0);
        Files.delete(unknown);
        cache.cleanupCompleted();
        check(!Files.exists(directory));
        check(cache.finishRecovered(id));
    }

    private static void canonicalUrlsDoNotKeepShareOrCredentialParameters() {
        check(URL.equals(InterruptedDownloads.canonicalLink("http://youtu.be/NVC7vYtR8FQ?token=discard#fragment")));
        check(URL.equals(InterruptedDownloads.canonicalLink("https://m.youtube.com/watch?si=discard&v=NVC7vYtR8FQ")));
        check(URL.equals(InterruptedDownloads.canonicalLink("https://www.youtube.com/shorts/NVC7vYtR8FQ")));
        check("https://www.bilibili.com/video/BV1abc?p=4".equals(InterruptedDownloads.canonicalLink(
                "https://m.bilibili.com/video/BV1abc/?p=4&spm_id_from=discard")));
        check(InterruptedDownloads.canonicalLink("https://www.bilibili.com/video/BV1abc?p=4&p=5") == null);
        check(InterruptedDownloads.canonicalLink("https://example@www.youtube.com/watch?v=NVC7vYtR8FQ") == null);
        check(InterruptedDownloads.canonicalLink("https://www.youtube.com:443/watch?v=NVC7vYtR8FQ") == null);
        check(InterruptedDownloads.canonicalLink("https://www.youtube.com/live/NVC7vYtR8FQ") == null);
        check(InterruptedDownloads.canonicalLink("https://b23.tv/example") == null);
    }

    private static void resumesWithMatchingPlanAndExcludesActiveEntries(Path root) throws Exception {
        InterruptedDownloads cache = new InterruptedDownloads(root.toFile());
        String id = UUID.randomUUID().toString();
        try (InterruptedDownloads.Lease first = cache.create(id, URL + "&si=discard", options())) {
            expectIOException(() -> first.savePlan(plan().put("fingerprint", "different")));
            expectIOException(() -> first.savePlan(plan().put("cookie", "bad")));
            first.savePlan(plan());
            Files.writeString(first.media.toPath().resolve("media.f251.webm.part"), "abc");
            check(first.hasPayload());
            check(cache.items().length() == 0);
            check(!cache.delete(id));
            expectIOException(() -> cache.claim(id));
        }

        InterruptedDownloads reopened = new InterruptedDownloads(root.toFile());
        JSONArray entries = reopened.items();
        check(entries.length() == 1);
        JSONObject entry = entries.getJSONObject(0);
        check(id.equals(entry.getString("id")));
        check(URL.equals(entry.getString("url")));
        check("样本".equals(entry.getString("title")));
        check(entry.getLong("bytes") == 3);
        check(entry.getLong("updatedAt") > 0);
        check(!entry.has("options"));
        check(!entry.has("plan"));
        try (InterruptedDownloads.Lease resumed = reopened.claim(id)) {
            check("audio".equals(resumed.options.getString("outputMode")));
            check(resumed.plan.getString("fingerprint").equals(plan().getString("fingerprint")));
            check(Files.readString(resumed.media.toPath().resolve("media.f251.webm.part")).equals("abc"));
            resumed.complete();
            check(!resumed.hasPayload());
        }
        check(reopened.items().length() == 0);
        check(!Files.exists(root.resolve("interrupted-downloads").resolve(id)));
    }

    private static void doesNotRetainOnlyMetadataOrEmptyMedia(Path root) throws Exception {
        InterruptedDownloads cache = new InterruptedDownloads(root.toFile());
        String id = UUID.randomUUID().toString();
        try (InterruptedDownloads.Lease lease = cache.create(id, URL, options())) {
            lease.savePlan(plan());
            Files.createFile(lease.media.toPath().resolve("media.webm.part"));
            Files.writeString(lease.media.toPath().resolve("media.webm.ytdl"), "fragment index", StandardCharsets.UTF_8);
            check(!lease.hasPayload());
        }
        check(cache.items().length() == 0);
        check(!Files.exists(root.resolve("interrupted-downloads").resolve(id)));
        expectIOException(() -> cache.create(UUID.randomUUID().toString(), URL, options().put("proxy", "localhost")));
        expectIOException(() -> cache.create("../outside", URL, options()));
    }

    private static void keepsNewestIdleCacheAndIgnoresUnknownDirectories(Path root) throws Exception {
        InterruptedDownloads cache = new InterruptedDownloads(root.toFile());
        String oldest = cacheMedia(cache, 1000);
        String newest = cacheMedia(cache, 2000);
        Path unknown = Files.createDirectory(root.resolve("interrupted-downloads").resolve(UUID.randomUUID().toString()));
        Files.writeString(unknown.resolve("other.txt"), "do not delete");
        check(cache.items().getJSONObject(0).getString("id").equals(newest));
        check(cache.prune(0) == 0);
        try (InterruptedDownloads.Lease newestActive = cache.claim(newest)) {
            check(newestActive.hasPayload());
            check(cache.prune(1) == 0);
        }
        check(cache.prune(1) == 1);
        check(!cache.delete(oldest));
        check(cache.items().getJSONObject(0).getString("id").equals(newest));
        check(cache.delete(newest));
        check(Files.exists(unknown.resolve("other.txt")));
    }

    private static String cacheMedia(InterruptedDownloads cache, long modified) throws Exception {
        String id = UUID.randomUUID().toString();
        try (InterruptedDownloads.Lease lease = cache.create(id, URL, options())) {
            lease.savePlan(plan());
            Path file = Files.write(lease.media.toPath().resolve("media.f251.webm"), new byte[] {1, 2, 3});
            Files.setLastModifiedTime(file, FileTime.fromMillis(modified));
        }
        return id;
    }

    private static JSONObject options() throws Exception {
        return new JSONObject().put("height", 0).put("outputMode", "audio").put("videoCodec", "auto")
                .put("audioFormat", "m4a").put("subtitles", true).put("cover", false).put("skipQualityFallback", false)
                .put("subtitleSelection", "[{\"language\":\"en\",\"source\":\"manual\"}]");
    }

    private static JSONObject plan() throws Exception {
        return new JSONObject().put("selector", "b*[format_id='251']").put("identity", "NVC7vYtR8FQ")
                .put("extractor", "youtube").put("separate", false).put("title", "样本").put("author", "")
                .put("fingerprint", "a".repeat(64));
    }

    private static void expectIOException(Throwing action) throws Exception {
        try {
            action.run();
            throw new AssertionError("预期操作失败");
        } catch (IOException expected) {
            // Expected.
        }
    }

    private static void check(boolean value) {
        if (!value) throw new AssertionError();
    }

    @FunctionalInterface
    private interface Throwing {
        void run() throws Exception;
    }
}
