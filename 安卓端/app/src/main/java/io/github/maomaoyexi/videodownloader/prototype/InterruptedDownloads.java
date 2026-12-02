package io.github.maomaoyexi.videodownloader.prototype;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.UnsupportedEncodingException;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Owns private, unfinished yt-dlp output and its restart metadata. */
final class InterruptedDownloads {
    static final int MAX_LIMIT_GIB = 10240;
    static final long BYTES_PER_GIB = 1L << 30;
    private static final int RECORD_VERSION = 1;
    private static final int MAX_RECORD_BYTES = 16384;
    private static final String RECORD_NAME = "task.json";
    private static final String COMPLETED_RECORD = "task.complete";
    private static final String TEMP_RECORD_NAME = "task.json.new";
    private static final String MEDIA_NAME = "media";
    private static final Pattern ID = Pattern.compile("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}");
    private static final Pattern YOUTUBE_ID = Pattern.compile("[A-Za-z0-9_-]{11}");
    private static final Pattern BILIBILI_PATH = Pattern.compile("(?i)/video/(?:BV[A-Za-z0-9]+|av[0-9]+)/?");
    private static final Pattern MEDIA_FILE = Pattern.compile(
            ".+\\.(?:part(?:-frag[0-9]+)?|mp4|m4a|webm|mkv|mp3|opus|ogg|wav|flac|mov|flv|3gp|ts|aac)",
            Pattern.CASE_INSENSITIVE);
    private static final String FORMAT = "b\\*\\[format_id='[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}'\\]";
    private static final Pattern SINGLE_FORMAT = Pattern.compile(FORMAT + "(?:\\+" + FORMAT + ")?");
    private static final Pattern SEPARATE_FORMATS = Pattern.compile(FORMAT + "," + FORMAT);
    private static final Object LOCK = new Object();
    private static final Set<Path> ACTIVE = new HashSet<>();

    private final Path root;

    InterruptedDownloads(File noBackupDirectory) {
        root = noBackupDirectory.toPath().toAbsolutePath().normalize().resolve("interrupted-downloads");
    }

    static boolean eligibleLink(String url) {
        return canonicalLink(url) != null;
    }

    static String canonicalLink(String url) {
        try {
            if (url == null || url.length() > 2048) return null;
            URI link = URI.create(url);
            String host = link.getHost();
            if (host == null || !link.getRawAuthority().equalsIgnoreCase(host)
                    || !("https".equalsIgnoreCase(link.getScheme()) || "http".equalsIgnoreCase(link.getScheme()))) {
                return null;
            }
            host = host.toLowerCase(Locale.ROOT);
            String path = link.getRawPath();
            String query = link.getRawQuery();
            if ("youtu.be".equals(host)) {
                String id = path.replaceFirst("^/", "").replaceFirst("/$", "");
                return youtubeLink(id);
            }
            if (Arrays.asList("youtube.com", "www.youtube.com", "m.youtube.com").contains(host)) {
                if ("/watch".equals(path)) return youtubeLink(queryParam(query, "v"));
                if (path.matches("/shorts/[A-Za-z0-9_-]{11}/?")) return youtubeLink(path.substring(8, 19));
                return null;
            }
            if (!Arrays.asList("bilibili.com", "www.bilibili.com", "m.bilibili.com").contains(host)
                    || !BILIBILI_PATH.matcher(path).matches()) return null;
            String part = queryParam(query, "p");
            if (part != null && !part.matches("[1-9][0-9]{0,8}")) return null;
            return "https://www.bilibili.com" + path.replaceFirst("/$", "") + (part == null ? "" : "?p=" + part);
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    private static String youtubeLink(String id) {
        return id != null && YOUTUBE_ID.matcher(id).matches() ? "https://www.youtube.com/watch?v=" + id : null;
    }

    private static String queryParam(String query, String key) {
        if (query == null) return null;
        String value = null;
        for (String item : query.split("&")) {
            String[] field = item.split("=", 2);
            if (!key.equals(decodeQuery(field[0]))) continue;
            if (value != null || field.length != 2) throw new IllegalArgumentException();
            value = decodeQuery(field[1]);
        }
        return value;
    }

    private static String decodeQuery(String input) {
        try {
            return URLDecoder.decode(input, StandardCharsets.UTF_8.name());
        } catch (UnsupportedEncodingException impossible) {
            throw new AssertionError(impossible);
        }
    }

    Lease create(String id, String url, JSONObject options) throws IOException {
        String canonical = canonicalLink(url);
        if (canonical == null) throw new IOException("该链接不支持续传缓存。");
        JSONObject safeOptions = validatedOptions(options);
        synchronized (LOCK) {
            Path directory = pathFor(id);
            requireDirectory(root.getParent());
            try {
                Files.createDirectory(root);
            } catch (FileAlreadyExistsException exists) {
                requireDirectory(root);
            }
            Files.createDirectory(directory);
            try {
                Files.createDirectory(directory.resolve(MEDIA_NAME));
                writeRecord(directory, canonical, safeOptions, null);
            } catch (IOException failure) {
                try {
                    remove(directory);
                } catch (IOException cleanup) {
                    failure.addSuppressed(cleanup);
                }
                throw failure;
            }
            ACTIVE.add(directory);
            return new Lease(directory, canonical, safeOptions, null);
        }
    }

    Lease claim(String id) throws IOException {
        synchronized (LOCK) {
            Path directory = pathFor(id);
            if (ACTIVE.contains(directory) || hasVisibleWriter(directory)) {
                throw new IOException("未完成下载仍在使用。");
            }
            CacheEntry entry = readEntry(directory);
            if (entry == null) throw new IOException("没有可继续下载的缓存。");
            ACTIVE.add(directory);
            return new Lease(directory, entry.url, entry.options, entry.plan);
        }
    }

    JSONArray items() {
        synchronized (LOCK) {
            JSONArray result = new JSONArray();
            for (CacheEntry entry : idleEntries()) {
                String title = entry.plan.optString("title", "");
                try {
                    result.put(new JSONObject().put("id", entry.directory.getFileName().toString()).put("url", entry.url)
                            .put("title", title.isEmpty() ? entry.url : title)
                            .put("bytes", entry.bytes).put("updatedAt", entry.updatedAt));
                } catch (JSONException impossible) {
                    throw new IllegalStateException(impossible);
                }
            }
            return result;
        }
    }

    boolean delete(String id) {
        synchronized (LOCK) {
            try {
                Path directory = pathFor(id);
                if (ACTIVE.contains(directory) || hasVisibleWriter(directory) || readEntry(directory) == null) {
                    return false;
                }
                remove(directory);
                return true;
            } catch (IOException failure) {
                return false;
            }
        }
    }

    int prune(long limitBytes) {
        if (limitBytes <= 0) return 0;
        synchronized (LOCK) {
            List<CacheEntry> entries = idleEntries();
            long remaining = 0;
            for (CacheEntry entry : entries) remaining += entry.bytes;
            int removed = 0;
            for (int i = entries.size() - 1; i > 0 && remaining > limitBytes; i--) {
                CacheEntry entry = entries.get(i);
                if (!delete(entry.directory.getFileName().toString())) continue;
                remaining -= entry.bytes;
                removed++;
            }
            return removed;
        }
    }

    void cleanupCompleted() {
        synchronized (LOCK) {
            if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) return;
            try (DirectoryStream<Path> children = Files.newDirectoryStream(root)) {
                for (Path child : children) {
                    if (ACTIVE.contains(child) || !ID.matcher(child.getFileName().toString()).matches()
                            || !Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)
                            || !Files.isRegularFile(child.resolve(COMPLETED_RECORD), LinkOption.NOFOLLOW_LINKS)
                            || hasVisibleWriter(child)) continue;
                    try {
                        remove(child);
                    } catch (IOException ignored) {
                        // Keep the marker so a later startup can retry.
                    }
                }
            } catch (IOException ignored) {
                // An inaccessible cache is left alone.
            }
        }
    }

    boolean finishRecovered(String id) {
        synchronized (LOCK) {
            try {
                Path directory = pathFor(id);
                if (Files.notExists(directory, LinkOption.NOFOLLOW_LINKS)) return true;
                if (ACTIVE.contains(directory)) return false;
                markCompleted(directory);
                if (!hasVisibleWriter(directory)) {
                    try {
                        remove(directory);
                    } catch (IOException ignored) {
                        // Startup maintenance can retry cleanup.
                    }
                }
                return true;
            } catch (IOException failure) {
                return false;
            }
        }
    }

    private static void markCompleted(Path directory) throws IOException {
        requireDirectory(directory.getParent());
        requireDirectory(directory);
        Path record = directory.resolve(RECORD_NAME);
        if (Files.notExists(record, LinkOption.NOFOLLOW_LINKS)) return;
        requireFile(record);
        Files.move(record, directory.resolve(COMPLETED_RECORD), StandardCopyOption.ATOMIC_MOVE);
    }

    private List<CacheEntry> idleEntries() {
        List<CacheEntry> entries = new ArrayList<>();
        try {
            requireDirectory(root);
            try (DirectoryStream<Path> children = Files.newDirectoryStream(root)) {
                for (Path child : children) {
                    if (ACTIVE.contains(child) || !ID.matcher(child.getFileName().toString()).matches()) continue;
                    try {
                        CacheEntry entry = readEntry(child);
                        if (entry != null && !hasVisibleWriter(child)) entries.add(entry);
                    } catch (IOException ignored) {
                        // Unknown or unreadable caches are left alone.
                    }
                }
            }
        } catch (IOException ignored) {
            // No private cache yet, or its directory cannot be read safely.
        }
        entries.sort(Comparator.comparingLong((CacheEntry entry) -> entry.updatedAt).reversed()
                .thenComparing(entry -> entry.directory.getFileName().toString()));
        return entries;
    }

    private Path pathFor(String id) throws IOException {
        if (id == null || !ID.matcher(id).matches()) throw new IOException("未完成下载编号无效。");
        return root.resolve(id);
    }

    static boolean hasVisibleWriter(File directory) {
        return hasVisibleWriterAt(directory.toPath());
    }

    private static boolean hasVisibleWriter(Path directory) {
        return hasVisibleWriterAt(directory.resolve(MEDIA_NAME));
    }

    private static boolean hasVisibleWriterAt(Path directory) {
        if (!"Dalvik".equals(System.getProperty("java.vm.name"))) return false;
        // Native tools can outlive the Java worker. Android limits visibility of other UIDs.
        try (DirectoryStream<Path> processes = Files.newDirectoryStream(new File("/proc").toPath(),
                process -> process.getFileName().toString().matches("[0-9]+"))) {
            String prefix = directory + File.separator;
            for (Path process : processes) {
                try {
                    String args = new String(Files.readAllBytes(process.resolve("cmdline")), StandardCharsets.UTF_8);
                    if (args.contains(prefix)) return true;
                } catch (IOException ignored) {
                    // The process may have exited, or Android may hide it from this UID.
                }
            }
            return false;
        } catch (IOException inaccessible) {
            return true;
        }
    }

    private static final class CacheEntry {
        final Path directory;
        final String url;
        final JSONObject options;
        final JSONObject plan;
        final long bytes;
        final long updatedAt;

        CacheEntry(Path directory, String url, JSONObject options, JSONObject plan, long bytes, long updatedAt) {
            this.directory = directory;
            this.url = url;
            this.options = options;
            this.plan = plan;
            this.bytes = bytes;
            this.updatedAt = updatedAt;
        }
    }

    static final class Lease implements AutoCloseable {
        final String id;
        final File media;
        final String url;
        final JSONObject options;
        JSONObject plan;
        private final Path directory;
        private boolean completed;
        private boolean closed;

        private Lease(Path directory, String url, JSONObject options, JSONObject plan) {
            this.directory = directory;
            id = directory.getFileName().toString();
            media = directory.resolve(MEDIA_NAME).toFile();
            this.url = url;
            this.options = options;
            this.plan = plan;
        }

        void savePlan(JSONObject value) throws IOException {
            synchronized (LOCK) {
                if (closed || completed) throw new IOException("续传缓存已关闭。");
                JSONObject safePlan = validatedPlan(value);
                writeRecord(directory, url, options, safePlan);
                plan = safePlan;
            }
        }

        void complete() throws IOException {
            synchronized (LOCK) {
                if (closed || completed) return;
                markCompleted(directory);
                completed = true;
            }
        }

        boolean hasPayload() {
            synchronized (LOCK) {
                if (closed || completed || plan == null) return false;
                try {
                    return InterruptedDownloads.hasPayload(mediaFiles(directory));
                } catch (IOException failure) {
                    return false;
                }
            }
        }

        @Override
        public void close() {
            synchronized (LOCK) {
                if (closed) return;
                closed = true;
                try {
                    if (Files.exists(directory, LinkOption.NOFOLLOW_LINKS) && !hasVisibleWriter(directory)
                            && (completed || plan == null || !InterruptedDownloads.hasPayload(mediaFiles(directory)))) {
                        remove(directory);
                    }
                } catch (IOException ignored) {
                    // Preserve contents when we cannot safely decide what to remove.
                } finally {
                    ACTIVE.remove(directory);
                }
            }
        }
    }

    private static CacheEntry readEntry(Path directory) throws IOException {
        requireDirectory(directory.getParent());
        requireDirectory(directory);
        Path record = directory.resolve(RECORD_NAME);
        if (Files.isRegularFile(directory.resolve(COMPLETED_RECORD), LinkOption.NOFOLLOW_LINKS)) return null;
        if (requireFile(record).size() > MAX_RECORD_BYTES) throw new IOException("续传记录过大。");
        try {
            JSONObject data = new JSONObject(new String(Files.readAllBytes(record), StandardCharsets.UTF_8));
            String url = data.getString("url");
            if (data.getInt("version") != RECORD_VERSION || !url.equals(canonicalLink(url))) {
                throw new IOException("续传记录无效。");
            }
            JSONObject plan = data.optJSONObject("plan");
            if (plan == null) return null;
            List<Path> files = mediaFiles(directory);
            if (!hasPayload(files)) return null;
            long bytes = 0;
            long updatedAt = 0;
            for (Path file : files) {
                BasicFileAttributes attributes = requireFile(file);
                bytes += attributes.size();
                updatedAt = Math.max(updatedAt, attributes.lastModifiedTime().toMillis());
            }
            return new CacheEntry(directory, url, validatedOptions(data.getJSONObject("options")), validatedPlan(plan),
                    bytes, updatedAt);
        } catch (JSONException invalid) {
            throw new IOException("续传记录无效。", invalid);
        }
    }

    private static void writeRecord(Path directory, String url, JSONObject options, JSONObject plan) throws IOException {
        requireDirectory(directory);
        Path temporary = directory.resolve(TEMP_RECORD_NAME);
        if (Files.exists(temporary, LinkOption.NOFOLLOW_LINKS)) {
            requireFile(temporary);
            Files.delete(temporary);
        }
        try {
            JSONObject record = new JSONObject().put("version", RECORD_VERSION).put("url", url).put("options", options);
            if (plan != null) record.put("plan", plan);
            byte[] bytes = record.toString().getBytes(StandardCharsets.UTF_8);
            if (bytes.length > MAX_RECORD_BYTES) throw new IOException("续传记录过大。");
            Files.createFile(temporary);
            try (FileOutputStream output = new FileOutputStream(temporary.toFile())) {
                output.write(bytes);
                output.getFD().sync();
            }
            Files.move(temporary, directory.resolve(RECORD_NAME), StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (JSONException failure) {
            throw new IOException("无法写入续传记录。", failure);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static JSONObject validatedOptions(JSONObject options) throws IOException {
        try {
            boolean selected = options.has("subtitleSelection");
            if (options.length() != (selected ? 8 : 7)
                    || !(options.get("height") instanceof Integer)
                    || !Arrays.asList(-2, -1, 0, 480, 720, 1080, 1440, 2160, 4320).contains(options.getInt("height"))
                    || !Arrays.asList("video", "audio", "video-and-audio", "silent-video-and-audio")
                            .contains(options.get("outputMode"))
                    || !Arrays.asList("auto", "h264", "av1", "vp9").contains(options.get("videoCodec"))
                    || !Arrays.asList("m4a", "mp3", "opus", "flac", "wav").contains(options.get("audioFormat"))
                    || !(options.get("subtitles") instanceof Boolean) || !(options.get("cover") instanceof Boolean)
                    || !(options.get("skipQualityFallback") instanceof Boolean)) {
                throw new IOException("续传的下载选项无效。");
            }
            if (selected) {
                String selection = requireString(options, "subtitleSelection", 4096);
                if (!options.getBoolean("subtitles")) throw new IOException("续传的字幕设置无效。");
                DownloadSubtitles.parse(selection);
                JSONArray tracks = new JSONArray(selection);
                for (int i = 0; i < tracks.length(); i++) {
                    JSONObject track = tracks.getJSONObject(i);
                    if (track.length() != 2) throw new IOException("续传的字幕设置无效。");
                }
            }
            return new JSONObject(options.toString());
        } catch (JSONException | IllegalArgumentException invalid) {
            throw new IOException("续传的下载选项无效。", invalid);
        }
    }

    private static JSONObject validatedPlan(JSONObject plan) throws IOException {
        try {
            if (plan.length() != 7 || !(plan.get("separate") instanceof Boolean)) {
                throw new IOException("续传的媒体信息无效。");
            }
            String identity = requireString(plan, "identity", 128);
            String extractor = requireString(plan, "extractor", 64);
            String selector = requireString(plan, "selector", 320);
            String fingerprint = requireString(plan, "fingerprint", 64);
            if (!identity.matches("[A-Za-z0-9_-]+") || !extractor.matches("[A-Za-z0-9_:-]+")
                    || !fingerprint.matches("[a-f0-9]{64}")
                    || !(plan.getBoolean("separate") ? SEPARATE_FORMATS : SINGLE_FORMAT).matcher(selector).matches()) {
                throw new IOException("续传的媒体信息无效。");
            }
            requireString(plan, "title", 512);
            requireString(plan, "author", 512);
            return new JSONObject(plan.toString());
        } catch (JSONException invalid) {
            throw new IOException("续传的媒体信息无效。", invalid);
        }
    }

    private static String requireString(JSONObject source, String key, int maximum) throws JSONException {
        Object value = source.get(key);
        if (!(value instanceof String) || ((String) value).length() > maximum) throw new JSONException(key);
        return (String) value;
    }

    private static List<Path> mediaFiles(Path directory) throws IOException {
        requireDirectory(directory);
        Path media = directory.resolve(MEDIA_NAME);
        requireDirectory(media);
        List<Path> files = new ArrayList<>();
        try (DirectoryStream<Path> children = Files.newDirectoryStream(media)) {
            for (Path child : children) {
                requireFile(child);
                files.add(child);
            }
        }
        return files;
    }

    private static boolean hasPayload(List<Path> files) throws IOException {
        for (Path file : files) {
            if (MEDIA_FILE.matcher(file.getFileName().toString()).matches() && requireFile(file).size() > 0) return true;
        }
        return false;
    }

    private static void remove(Path directory) throws IOException {
        requireDirectory(directory.getParent());
        requireDirectory(directory);
        Path record = directory.resolve(RECORD_NAME);
        Path temporary = directory.resolve(TEMP_RECORD_NAME);
        Path completed = directory.resolve(COMPLETED_RECORD);
        Path media = directory.resolve(MEDIA_NAME);
        List<Path> files = Files.exists(media, LinkOption.NOFOLLOW_LINKS) ? mediaFiles(directory) : new ArrayList<>();
        try (DirectoryStream<Path> children = Files.newDirectoryStream(directory)) {
            for (Path child : children) {
                if (child.equals(media)) continue;
                if (!child.equals(record) && !child.equals(temporary) && !child.equals(completed)) {
                    throw new IOException("续传目录有未知文件。");
                }
                requireFile(child);
            }
        }
        for (Path file : files) Files.delete(file);
        Files.deleteIfExists(record);
        Files.deleteIfExists(temporary);
        Files.deleteIfExists(media);
        Files.deleteIfExists(completed);
        Files.delete(directory);
    }

    private static BasicFileAttributes requireFile(Path path) throws IOException {
        BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isRegularFile()) throw new IOException("续传缓存文件无效。");
        return attributes;
    }

    private static void requireDirectory(Path path) throws IOException {
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) throw new IOException("续传缓存目录无效。");
    }
}
