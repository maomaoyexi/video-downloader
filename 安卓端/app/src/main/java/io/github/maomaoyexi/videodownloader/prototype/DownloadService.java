package io.github.maomaoyexi.videodownloader.prototype;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ContentProviderOperation;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.OperationApplicationException;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.RemoteException;
import android.provider.MediaStore;

import com.yausername.ffmpeg.FFmpeg;
import com.yausername.youtubedl_android.YoutubeDLRequest;
import io.github.maomaoyexi.videodownloader.prototype.DownloadHistory.Status;
import io.github.maomaoyexi.videodownloader.prototype.MediaTracks.AudioFormat;
import io.github.maomaoyexi.videodownloader.prototype.MediaTracks.GifQuality;
import io.github.maomaoyexi.videodownloader.prototype.PlatformCookies.Platform;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

public final class DownloadService extends Service {
    private static final String CHANNEL = "video_downloads";
    private static final String CANCEL = "cancel_download";
    private static final String COOKIE_SETTINGS = "cookie_settings";
    private static final String LEGACY_COOKIES_ENABLED = "enabled";
    private static final int NOTIFICATION_ID = 1;
    private static final int MAX_LINKS = 20;
    private static final String VOD_LINK_PROMPT = "请输入 YouTube、哔哩哔哩或 Twitter/X 点播链接。";
    static final int MAX_RATE_LIMIT_KIB = 102400;
    private static final List<String> VIDEO_CODECS = Arrays.asList("auto", "h264", "av1", "vp9");
    private static final int COLLECTION_TIMEOUT_SECONDS = 40;
    private static final int SUBTITLE_TIMEOUT_SECONDS = 40;
    private static final int HIGHEST_RESOLUTION = -1;
    private static final int FULL_HD_60 = -2;
    private static final List<Integer> RESOLUTION_OPTIONS =
            Arrays.asList(HIGHEST_RESOLUTION, 0, 4320, 2160, 1440, 1080, FULL_HD_60, 720, 480);
    private static final String VIDEO = "video";
    private static final String AUDIO = "audio";
    private static final String VIDEO_AND_AUDIO = "video-and-audio";
    private static final String SILENT_VIDEO_AND_AUDIO = "silent-video-and-audio";
    private static final String COVER_ONLY = "cover";
    private static final String SUBTITLE_ONLY = "subtitle";
    private static final List<String> OUTPUT_MODES = Arrays.asList(VIDEO, AUDIO, VIDEO_AND_AUDIO, SILENT_VIDEO_AND_AUDIO);
    private static final Object LOCK = new Object();
    private static final List<String> YOUTUBE = Arrays.asList("youtube.com", "www.youtube.com", "m.youtube.com");
    private static final List<String> BILIBILI = Arrays.asList("bilibili.com", "www.bilibili.com", "m.bilibili.com");
    private static final List<String> BILIBILI_SHORT_HOSTS = Arrays.asList("b23.tv", "bili2233.cn");
    private static final String COLLECTION_IDLE = DownloadCollections.status("idle", "");
    private static final ScheduledExecutorService REQUEST_DEADLINE =
            Executors.newSingleThreadScheduledExecutor(task -> new Thread(task, "request-deadline"));
    private static final String SUBTITLE_STEM = "subtitle";
    private static final String STREAM_PREFIX = "stream-";
    private static final String VOD_FILTER = "live_status!=?is_live & live_status!=?is_upcoming & live_status!=?post_live";
    private static final String INTERRUPTED_SETTINGS = "interrupted_download_settings";
    private static final String INTERRUPTED_LIMIT = "limit_gib";
    private static final Pattern WORK_DIRECTORY = Pattern.compile("job-[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}");
    private static final Pattern SUBTITLE_FILE = Pattern.compile("subtitle[0-9]+\\.[A-Za-z0-9][A-Za-z0-9._-]{0,63}\\.srt");
    private static final Pattern BILIBILI_RESTRICTED_FORMATS = Pattern.compile(
            "(?im)^\\[BiliBili[^\\r\\n]*?Format\\(s\\) ([^\\r\\n]+?) are missing; you have to become a premium member");
    private static State state = new State("等待添加任务", "粘贴链接后，任务进度会显示在这里。", -1, false);
    private static Batch batch;
    private static Job active;
    private static CollectionProbe collectionProbe;
    private static String collectionResult = COLLECTION_IDLE;
    private static boolean changingCookies;
    private static boolean checkedInterruptedCache;
    private static boolean recoveringOutputs;
    private Batch serviceBatch;
    private static int interruptedRevision;
    private static String cookiePickerToken;
    private static final EnumMap<Platform, String> cookieMessages = new EnumMap<>(Platform.class);

    private static final class State {
        final String phase;
        final String detail;
        final float percent;
        final boolean busy;
        final Uri savedVideo;
        final Uri savedAudio;
        Uri savedDirectory;
        final String speed;
        final boolean audioOnly;
        boolean imageOnly;
        final int etaSeconds;

        State(String phase, String detail, float percent, boolean busy) {
            this(phase, detail, percent, busy, null, null, false, "", -1);
        }

        State(String phase, String detail, float percent, boolean busy, Uri savedVideo, Uri savedAudio, boolean audioOnly) {
            this(phase, detail, percent, busy, savedVideo, savedAudio, audioOnly, "", -1);
        }

        State(String phase, String detail, float percent, boolean busy, Uri savedVideo, Uri savedAudio, boolean audioOnly,
              String speed, int etaSeconds) {
            this.phase = phase;
            this.detail = detail;
            this.percent = percent;
            this.busy = busy;
            this.savedVideo = savedVideo;
            this.savedAudio = savedAudio;
            this.speed = speed;
            this.audioOnly = audioOnly;
            this.etaSeconds = etaSeconds;
        }

        State withDetail(String detail) {
            State copy = new State(phase, detail, percent, busy, savedVideo, savedAudio, audioOnly, speed, etaSeconds);
            copy.savedDirectory = savedDirectory;
            copy.imageOnly = imageOnly;
            return copy;
        }
    }

    private enum MediaStep {
        VIDEO("视频"), AUDIO("音频"), COMPANION_AUDIO("独立音频"), SUBTITLES("字幕"), COVER("封面"), IMAGES("图片");

        final String label;

        MediaStep(String label) {
            this.label = label;
        }
    }

    private static final class Job {
        final String id = UUID.randomUUID().toString();
        final String url;
        String mediaUrl;
        final Platform platform;
        final int resolutionOption;
        final String proxyUrl;
        final boolean cookiesEnabled;
        final boolean audioOnly;
        final int rateLimitKiB;
        final String outputMode;
        final AudioFormat audioFormat;
        final GifQuality gifQuality;
        final TwitterImages.Quality imageQuality;
        final boolean cover;
        final Uri destinationTree;
        final String classification;
        List<String> folders;
        final String videoCodec;
        final int fragments;
        Status result;
        String resultNote = "";
        String downloadNotice = "";
        JSONObject qualityPrompt;
        volatile boolean canceled;
        boolean skipped;
        boolean finalizing;
        boolean extrasPending;
        final DownloadSubtitles subtitles;
        String subtitleSelection;
        InterruptedDownloads.Lease resume;
        DownloadDestination.Saved savedDocuments;
        MediaOutputJournal savedMediaStore;
        Thread worker;
        Thread attachmentWorker;
        final List<MediaStep> mediaSteps = new ArrayList<>();
        int mediaStepIndex;

        Job(String url, int resolutionOption, String proxyUrl, SharedPreferences settings, DownloadSubtitles subtitles,
            int rateLimitKiB, String outputMode, String videoCodec, int fragments, AudioFormat audioFormat,
            boolean cover, GifQuality gifQuality, TwitterImages.Quality imageQuality,
            Uri destinationTree, String classification) {
            this.url = url;
            this.mediaUrl = url;
            this.platform = platformForUrl(url);
            this.resolutionOption = resolutionOption;
            this.proxyUrl = proxyUrl;
            this.cookiesEnabled = settings.getBoolean(cookieEnabledKey(platform), false);
            this.rateLimitKiB = rateLimitKiB;
            this.outputMode = outputMode;
            this.audioFormat = audioFormat;
            this.gifQuality = gifQuality;
            this.imageQuality = imageQuality;
            this.cover = cover;
            this.destinationTree = destinationTree;
            this.classification = classification;
            this.videoCodec = videoCodec;
            this.fragments = fragments;
            audioOnly = AUDIO.equals(outputMode);
            this.subtitles = platform == Platform.TWITTER ? null : subtitles;
            if (COVER_ONLY.equals(outputMode) || SUBTITLE_ONLY.equals(outputMode)) {
                mediaSteps.add(COVER_ONLY.equals(outputMode) ? MediaStep.COVER : MediaStep.SUBTITLES);
                return;
            }
            extrasPending = this.subtitles != null || cover;
            mediaSteps.add(audioOnly ? MediaStep.AUDIO : MediaStep.VIDEO);
            if (VIDEO_AND_AUDIO.equals(outputMode) || SILENT_VIDEO_AND_AUDIO.equals(outputMode)) {
                mediaSteps.add(MediaStep.COMPANION_AUDIO);
            }
            if (this.subtitles != null) mediaSteps.add(MediaStep.SUBTITLES);
            if (cover) mediaSteps.add(MediaStep.COVER);
        }

        void checkCanceled() {
            if (canceled || Thread.currentThread().isInterrupted()) throw new CancellationException();
        }

        String fileFormat() {
            return audioOnly ? audioFormat.extension : "mp4";
        }

        String mimeType() {
            return audioOnly ? audioFormat.mimeType : "video/mp4";
        }
    }

    private static final class Batch {
        final List<Job> jobs = new ArrayList<>();
        final boolean skipQualityFallback;
        int index = 1;
        int completed;
        int failed;
        int skipped;
        boolean stopped;
        boolean workerStarted;
        Uri latestVideo;
        Uri latestAudio;
        Uri latestDirectory;
        String latestCompletedId;
        boolean latestAudioOnly;
        boolean latestImageOnly;

        Batch(List<String> urls, int resolutionOption, String proxyUrl, SharedPreferences settings, DownloadSubtitles subtitles,
              int rateLimitKiB, String outputMode, String videoCodec, int fragments, AudioFormat audioFormat,
              boolean cover, GifQuality gifQuality, TwitterImages.Quality imageQuality,
              Uri destinationTree, String classification, boolean skipQualityFallback) {
            this.skipQualityFallback = skipQualityFallback;
            for (String url : urls) {
                jobs.add(new Job(url, resolutionOption, proxyUrl, settings, subtitles, rateLimitKiB,
                        outputMode, videoCodec, fragments, audioFormat, cover, gifQuality, imageQuality, destinationTree, classification));
            }
        }

        String id() {
            return jobs.get(0).id;
        }
    }

    private static final class CollectionProbe {
        final String id = UUID.randomUUID().toString();
        final String url;
        final Platform platform;
        final String proxyUrl;
        final boolean cookiesEnabled;
        final boolean subtitles;
        final Thread worker;
        ScheduledFuture<?> deadline;
        volatile boolean stopped;

        CollectionProbe(Context context, String url, String proxyUrl, boolean subtitles) {
            this.url = url;
            this.platform = platformForUrl(url);
            this.proxyUrl = proxyUrl;
            this.cookiesEnabled = cookieSettings(context).getBoolean(cookieEnabledKey(platform), false);
            this.subtitles = subtitles;
            worker = new Thread(() -> resolveCollection(context, this), "collection-probe");
        }

        void checkStopped() {
            if (stopped) throw new CancellationException();
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    static boolean validResolution(int resolution) {
        return RESOLUTION_OPTIONS.contains(resolution);
    }

    static boolean validOutputMode(String outputMode) {
        return OUTPUT_MODES.contains(outputMode);
    }

    static boolean validVideoCodec(String codec) {
        return VIDEO_CODECS.contains(codec);
    }

    static boolean validFragments(int fragments) {
        return fragments >= 1 && fragments <= 16;
    }

    static boolean validProxyScheme(String scheme) {
        return "http".equals(scheme) || "socks5".equals(scheme);
    }

    static String enqueue(Context context, String value, int resolutionOption, boolean proxyEnabled,
                          String proxyAddress, String proxyPort, boolean subtitles, int rateLimitKiB,
                          String outputMode, String videoCodec, String proxyScheme, int fragments,
                          String audioFormatId, boolean cover, String selectedSubtitles, boolean skipQualityFallback,
                          String gifQualityId, String imageQualityId) {
        if (!validOutputMode(outputMode)) return "请选择有效的音画输出模式。";
        return enqueueJob(context, value, resolutionOption, proxyEnabled, proxyAddress, proxyPort, subtitles,
                rateLimitKiB, outputMode, videoCodec, proxyScheme, fragments, audioFormatId, cover,
                selectedSubtitles, skipQualityFallback, gifQualityId, imageQualityId);
    }

    static String enqueueAttachment(Context context, String value, String mode, boolean proxyEnabled,
                                    String proxyAddress, String proxyPort, String proxyScheme,
                                    int rateLimitKiB, String selection) {
        if (SUBTITLE_ONLY.equals(mode)) {
            if (selection == null || selection.isEmpty()) return "请选择有效的字幕轨道。";
        } else if (COVER_ONLY.equals(mode)) {
            selection = null;
        } else {
            return "请选择下载封面或字幕。";
        }
        return enqueueJob(context, value, 0, proxyEnabled, proxyAddress, proxyPort, SUBTITLE_ONLY.equals(mode),
                rateLimitKiB, mode, "auto", proxyScheme, 1, AudioFormat.M4A.extension, false, selection, false,
                GifQuality.STANDARD.id, TwitterImages.Quality.ORIGINAL.id);
    }

    private static String enqueueJob(Context context, String value, int resolutionOption, boolean proxyEnabled,
                                     String proxyAddress, String proxyPort, boolean subtitles, int rateLimitKiB,
                                     String outputMode, String videoCodec, String proxyScheme, int fragments,
                                     String audioFormatId, boolean cover, String selectedSubtitles, boolean skipQualityFallback,
                                     String gifQualityId, String imageQualityId) {
        if (value == null) return VOD_LINK_PROMPT;
        String[] lines = value.split("\\r\\n|[\\r\\n]", -1);
        List<String> urls = new ArrayList<>();
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.isEmpty()) continue;
            if (urls.size() >= MAX_LINKS) return "一次最多提交 20 条链接。";
            try {
                urls.add(normalizeUrl(line));
            } catch (IllegalArgumentException invalid) {
                return "第 " + (i + 1) + " 行：" + invalid.getMessage();
            }
        }
        if (urls.isEmpty()) return VOD_LINK_PROMPT;
        DownloadSubtitles subtitleSelection = subtitles ? DownloadSubtitles.ALL_MANUAL : null;
        if (selectedSubtitles != null) {
            if (!subtitles || urls.size() != 1) return "请为单个视频选择字幕。";
            if (platformForUrl(urls.get(0)) == Platform.TWITTER) return "Twitter/X 暂不支持下载字幕。";
            try {
                subtitleSelection = DownloadSubtitles.parse(selectedSubtitles);
            } catch (IllegalArgumentException invalid) {
                return "请选择有效的字幕轨道。";
            }
        }
        if (!validResolution(resolutionOption)) {
            return "请选择一个有效的画质上限。";
        }
        if (rateLimitKiB < 0 || rateLimitKiB > MAX_RATE_LIMIT_KIB) {
            return "请输入 0–102400 KiB/s 的下载限速。";
        }
        AudioFormat audioFormat = AudioFormat.fromId(audioFormatId);
        if (audioFormat == null) return "请选择有效的音频格式。";
        GifQuality gifQuality = GifQuality.fromId(gifQualityId);
        if (gifQuality == null) return "请选择有效的 GIF 画质。";
        TwitterImages.Quality imageQuality = TwitterImages.Quality.fromId(imageQualityId);
        if (imageQuality == null) return "请选择有效的图片画质。";
        if (!validVideoCodec(videoCodec)) return "请选择有效的视频编码。";
        if (!validFragments(fragments)) return "分片并发数需在 1–16 之间。";
        String proxyUrl = "";
        if (proxyEnabled) {
            try {
                proxyUrl = normalizeProxy(proxyScheme, proxyAddress, proxyPort);
            } catch (IllegalArgumentException invalid) {
                return "请输入有效的代理地址和端口（1–65535）。";
            }
        }
        synchronized (LOCK) {
            if (active != null) return "请先完成或取消当前任务。";
            if (collectionProbe != null) return "请等待列表解析结束。";
            if (changingCookies || cookiePickerToken != null) return "请等待 Cookie 操作完成。";
            DownloadDestination.Snapshot destination = DownloadDestination.snapshot(context);
            if (destination.pending) return DownloadDestination.SELECTION_PENDING;
            if (destination.tree != null && !DownloadDestination.hasWriteAccess(context, destination.tree)) {
                return "自选下载目录的授权已失效，请在设置中重新选择目录。";
            }
            batch = new Batch(urls, resolutionOption, proxyUrl, cookieSettings(context), subtitleSelection, rateLimitKiB,
                    outputMode, videoCodec, fragments, audioFormat, cover, gifQuality, imageQuality,
                    destination.tree, destination.classification,
                    skipQualityFallback);
            batch.jobs.get(0).subtitleSelection = selectedSubtitles;
            return startBatch(context);
        }
    }

    private static InterruptedDownloads interrupted(Context context) {
        return new InterruptedDownloads(context.getNoBackupFilesDir());
    }

    static int interruptedCacheLimit(Context context) {
        return context.getSharedPreferences(INTERRUPTED_SETTINGS, MODE_PRIVATE).getInt(INTERRUPTED_LIMIT, 0);
    }

    static boolean saveInterruptedCacheLimit(Context context, int gib) {
        return context.getSharedPreferences(INTERRUPTED_SETTINGS, MODE_PRIVATE).edit()
                .putInt(INTERRUPTED_LIMIT, gib).commit();
    }

    static void runStartupMaintenance(Context context) {
        synchronized (LOCK) {
            if (checkedInterruptedCache) return;
            checkedInterruptedCache = true;
            recoveringOutputs = true;
        }
        new Thread(() -> {
            try {
                cleanStaleCookieFiles(context);
                cleanAbandonedWork(context);
                DownloadDestination.recover(context);
                MediaOutputJournal.recover(context);
                interrupted(context).cleanupCompleted();
                int limit = interruptedCacheLimit(context);
                interrupted(context).prune(limit * InterruptedDownloads.BYTES_PER_GIB);
                DownloadDestination.pruneUnusedGrants(context);
            } finally {
                synchronized (LOCK) {
                    recoveringOutputs = false;
                    interruptedRevision++;
                }
            }
        }, "download-startup-maintenance").start();
    }

    static boolean finishRecoveredResume(Context context, String id) {
        if (id == null) return true;
        boolean finished = interrupted(context).finishRecovered(id);
        if (finished) interruptedChanged();
        return finished;
    }

    static boolean isRecoveringOutputs() {
        synchronized (LOCK) {
            return recoveringOutputs;
        }
    }

    private static void cleanAbandonedWork(Context context) {
        File[] directories = context.getCacheDir().listFiles(file -> WORK_DIRECTORY.matcher(file.getName()).matches()
                && Files.isDirectory(file.toPath(), LinkOption.NOFOLLOW_LINKS));
        if (directories == null) return;
        for (File directory : directories) {
            String id = directory.getName().substring(4);
            synchronized (LOCK) {
                if ((active != null && id.equals(active.id))
                        || (collectionProbe != null && id.equals(collectionProbe.id))) continue;
            }
            if (!InterruptedDownloads.hasVisibleWriter(directory)) cleanWorkDirectory(directory);
        }
    }

    private static void interruptedChanged() {
        synchronized (LOCK) {
            interruptedRevision++;
        }
    }

    static String interruptedDownloads(Context context) {
        return interrupted(context).items().toString();
    }

    static String deleteInterruptedDownload(Context context, String id) {
        if (!interrupted(context).delete(id)) return "未完成缓存不存在、正在使用或无法删除。";
        interruptedChanged();
        return "";
    }

    static String resumeInterruptedDownload(Context context, String id, boolean proxyEnabled, String proxyAddress,
                                            String proxyPort, String proxyScheme, int rateLimitKiB, int fragments) {
        if (rateLimitKiB < 0 || rateLimitKiB > MAX_RATE_LIMIT_KIB || !validFragments(fragments)) {
            return "请先检查网络与代理中的限速和分片并发设置。";
        }
        String proxyUrl;
        try {
            proxyUrl = proxyEnabled ? normalizeProxy(proxyScheme, proxyAddress, proxyPort) : "";
        } catch (IllegalArgumentException invalid) {
            return "请输入有效的代理地址和端口（1–65535）。";
        }
        synchronized (LOCK) {
            if (recoveringOutputs) return "正在恢复下载记录，请稍后继续下载。";
            if (active != null) return "请先完成或取消当前任务。";
            if (collectionProbe != null) return "请等待列表解析结束。";
            if (changingCookies || cookiePickerToken != null) return "请等待 Cookie 操作完成。";
            DownloadDestination.Snapshot destination = DownloadDestination.snapshot(context);
            if (destination.pending) return DownloadDestination.SELECTION_PENDING;
            if (destination.tree != null && !DownloadDestination.hasWriteAccess(context, destination.tree)) {
                return "自选下载目录的授权已失效，请在设置中重新选择目录。";
            }
            InterruptedDownloads.Lease lease;
            try {
                lease = interrupted(context).claim(id);
            } catch (IOException unavailable) {
                return "未完成缓存不存在、正在使用或无法读取。";
            }
            try {
                JSONObject options = lease.options;
                String selected = options.optString("subtitleSelection", null);
                DownloadSubtitles subtitles = selected != null ? DownloadSubtitles.parse(selected)
                        : options.getBoolean("subtitles") ? DownloadSubtitles.ALL_MANUAL : null;
                batch = new Batch(Collections.singletonList(lease.url), options.getInt("height"), proxyUrl,
                        cookieSettings(context), subtitles, rateLimitKiB, options.getString("outputMode"),
                        options.getString("videoCodec"), fragments, AudioFormat.fromId(options.getString("audioFormat")),
                        options.getBoolean("cover"), GifQuality.STANDARD, TwitterImages.Quality.ORIGINAL,
                        destination.tree, destination.classification,
                        options.getBoolean("skipQualityFallback"));
                Job job = batch.jobs.get(0);
                job.subtitleSelection = selected;
                job.resume = lease;
                interruptedChanged();
                return startBatch(context);
            } catch (JSONException | IllegalArgumentException invalid) {
                lease.close();
                return "未完成下载的配置无法读取。";
            }
        }
    }

    // Caller holds LOCK.
    private static String startBatch(Context context) {
        active = batch.jobs.get(0);
        state = new State("正在准备", "正在启动下载引擎。", -1, true);
        try {
            context.startForegroundService(new Intent(context, DownloadService.class).setIdentifier(batch.id()));
            collectionResult = COLLECTION_IDLE;
            return "";
        } catch (RuntimeException error) {
            failToStart(context);
            return "无法启动下载服务。";
        }
    }

    static String inspectCollection(Context context, String value, boolean proxyEnabled, String proxyAddress,
                                    String proxyPort) {
        return inspectCollection(context, value, proxyEnabled, proxyAddress, proxyPort, "http");
    }

    static String inspectCollection(Context context, String value, boolean proxyEnabled, String proxyAddress,
                                    String proxyPort, String proxyScheme) {
        return inspectMetadata(context, value, proxyEnabled, proxyAddress, proxyPort, proxyScheme, false);
    }

    static String inspectSubtitles(Context context, String value, boolean proxyEnabled, String proxyAddress,
                                   String proxyPort, String proxyScheme) {
        return inspectMetadata(context, value, proxyEnabled, proxyAddress, proxyPort, proxyScheme, true);
    }

    private static String inspectMetadata(Context context, String value, boolean proxyEnabled, String proxyAddress,
                                          String proxyPort, String proxyScheme, boolean subtitles) {
        String url;
        try {
            url = subtitles ? normalizeUrl(value) : normalizeCollectionUrl(value);
        } catch (IllegalArgumentException invalid) {
            return subtitles ? "请输入有效的单个视频链接。"
                    : "请输入有效的 B 站视频、YouTube 播放列表或 Twitter/X 帖子链接。";
        }
        if (subtitles && platformForUrl(url) == Platform.TWITTER) return "Twitter/X 暂不支持下载字幕。";
        String proxyUrl;
        try {
            proxyUrl = proxyEnabled ? normalizeProxy(proxyScheme, proxyAddress, proxyPort) : "";
        } catch (IllegalArgumentException invalid) {
            return "请输入有效的代理地址和端口（1–65535）。";
        }
        synchronized (LOCK) {
            if (active != null) return "请先完成或取消当前任务。";
            if (collectionProbe != null) return "请等待列表解析结束。";
            if (changingCookies || cookiePickerToken != null) return "请等待 Cookie 操作完成。";
            CollectionProbe probe = new CollectionProbe(context, url, proxyUrl, subtitles);
            collectionProbe = probe;
            collectionResult = DownloadCollections.status("loading", "正在读取" + collectionSubject(probe) + "…");
            probe.deadline = REQUEST_DEADLINE.schedule(() -> expireCollection(probe),
                    COLLECTION_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            probe.worker.start();
        }
        return "";
    }

    static String collectionState() {
        synchronized (LOCK) {
            return collectionResult;
        }
    }

    static void cancelCollection() {
        synchronized (LOCK) {
            collectionResult = COLLECTION_IDLE;
            if (collectionProbe != null) stopCollection(collectionProbe);
        }
    }

    private static void expireCollection(CollectionProbe probe) {
        synchronized (LOCK) {
            if (probe != collectionProbe || probe.stopped) return;
            collectionResult = DownloadCollections.status("error",
                    "读取 " + probe.platform.label + " " + collectionSubject(probe) + "超时，请检查网络后重试。");
            stopCollection(probe);
        }
    }

    private static String collectionSubject(CollectionProbe probe) {
        if (probe.subtitles) return "字幕列表";
        return probe.platform == Platform.TWITTER ? "帖子附件" : "视频列表";
    }

    private static void stopCollection(CollectionProbe probe) {
        probe.stopped = true;
        probe.deadline.cancel(false);
        // The wrapper destroys its child process when its execute thread is interrupted.
        probe.worker.interrupt();
    }

    private static void resolveCollection(Context context, CollectionProbe probe) {
        File work = new File(context.getCacheDir(), "job-" + probe.id);
        File installed = probe.platform.cookieFile(context.getNoBackupFilesDir());
        boolean cookieConfigured = installed.isFile();
        File cookieCopy = null;
        String subject = collectionSubject(probe);
        String next = DownloadCollections.status("error", "无法读取" + subject + "，请重试。");
        try {
            probe.checkStopped();
            if (!work.mkdir()) throw new IOException();
            DownloadEngine engine = new DownloadEngine(context, work);
            if (probe.platform == Platform.TWITTER) {
                if (probe.cookiesEnabled && cookieConfigured) cookieCopy = copyCookies(installed, work);
                probe.checkStopped();
                JSONObject media = new JSONObject(engine.inspectTwitterMedia(probe.url, probe.proxyUrl, cookieCopy)
                        .getOut().trim());
                next = DownloadCollections.twitterAttachments(media).toString();
                return;
            }
            YoutubeDLRequest request = probe.subtitles ? singleVideoRequest(probe.url, probe.proxyUrl)
                    : collectionRequest(probe.url, probe.proxyUrl);
            if (probe.subtitles) {
                request.addOption("--socket-timeout", "15");
                request.addOption("--retries", "1");
                request.addOption("--extractor-retries", "1");
                request.addOption("--simulate");
                request.addOption("--write-subs");
                request.addOption("--write-auto-subs");
                request.addOption("--sub-langs", "^$");
                request.addOption("--print", "%(.{subtitles,automatic_captions})j");
            }
            if (probe.cookiesEnabled && cookieConfigured) cookieCopy = copyCookiesForRequest(request, installed, work);
            probe.checkStopped();
            DownloadEngine.Response response = engine.execute(request);
            JSONObject result = new JSONObject(response.getOut());
            if (probe.subtitles) {
                next = DownloadSubtitles.catalog(result, probe.platform, response.getErr(),
                        cookieConfigured, cookieCopy != null);
                return;
            }
            String fullVideo = bilibiliShareCollectionUrl(probe.url, result);
            if (fullVideo != null) {
                // A short link may select a part in its redirect even when the input had no part parameter.
                YoutubeDLRequest allParts = collectionRequest(fullVideo, probe.proxyUrl);
                if (cookieCopy != null) allParts.addOption("--cookies", cookieCopy.getAbsolutePath());
                probe.checkStopped();
                result = new JSONObject(engine.execute(allParts).getOut());
            }
            JSONObject parsed = DownloadCollections.parse(result, probe.platform);
            next = parsed.toString();
            if (probe.platform == Platform.BILIBILI && !probe.stopped
                    && probe.deadline.getDelay(TimeUnit.MILLISECONDS) > DownloadCollections.PART_TITLES_BUDGET_MS) {
                DownloadCollections.loadBilibiliPartTitles(result.optString("id"), parsed.optJSONArray("entries"),
                        probe.proxyUrl);
                next = parsed.toString();
            }
        } catch (JSONException malformed) {
            next = DownloadCollections.status("error", "平台返回的" + subject + "无法读取，请重试。");
        } catch (Exception error) {
            if (!probe.stopped) {
                next = DownloadCollections.status("error", CookieDownloadFailure.describe(
                        error.getMessage(), probe.platform, "读取" + subject, cookieConfigured, cookieCopy != null));
            }
        } finally {
            cleanWorkDirectory(work);
            synchronized (LOCK) {
                probe.deadline.cancel(false);
                if (collectionProbe == probe) {
                    if (!probe.stopped) collectionResult = next;
                    collectionProbe = null;
                }
            }
        }
    }

    private static YoutubeDLRequest collectionRequest(String url, String proxyUrl) {
        YoutubeDLRequest request = new YoutubeDLRequest(url);
        request.addOption("--ignore-config");
        request.addOption("--proxy=" + proxyUrl);
        request.addOption("--no-cache-dir");
        request.addOption("--socket-timeout", "8");
        request.addOption("--retries", "0");
        request.addOption("--extractor-retries", "0");
        request.addOption("--skip-download");
        request.addOption("--flat-playlist");
        request.addOption("--yes-playlist");
        request.addOption("--playlist-end", DownloadCollections.PROBE_LIMIT);
        request.addOption("--dump-single-json");
        return request;
    }

    private static String bilibiliShareCollectionUrl(String input, JSONObject result) {
        if (!BILIBILI_SHORT_HOSTS.contains(Uri.parse(input).getHost())
                || !"video".equals(result.optString("_type", "video"))) return null;
        try {
            Uri video = validatedWebUrl(result.optString("webpage_url"));
            String part = video.getQueryParameter("p");
            if (!BILIBILI.contains(video.getHost().toLowerCase(Locale.ROOT))
                    || part == null || !part.matches("[1-9][0-9]{0,8}")) return null;
            return normalizeCollectionUrl(video.buildUpon().clearQuery().fragment(null).build().toString());
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    private static void failToStart(Context context) {
        Job job = active;
        if (job.resume != null) {
            job.resume.close();
            interruptedChanged();
        }
        job.result = job.canceled ? Status.CANCELED : Status.FAILED;
        DownloadHistory.record(context, job.id, "", job.platform.id, job.result, null, null, job.outputMode);
        if (!job.canceled) batch.failed++;
        state = job.canceled ? new State("已取消", "当前任务已停止。", -1, false)
                : new State("启动失败", "请在下载页重新提交任务。", -1, false);
        active = null;
    }

    static String normalizeProxy(String scheme, String address, String port) {
        String host = address == null ? "" : address.trim();
        String portText = port == null ? "" : port.trim();
        if (!validProxyScheme(scheme) || host.length() > 253
                || !host.matches("(?i)([a-z0-9][a-z0-9.-]*|\\[[0-9a-f:]+\\])")
                || !portText.matches("[0-9]{1,5}")) {
            throw new IllegalArgumentException();
        }
        int value = Integer.parseInt(portText);
        if (value < 1 || value > 65535) throw new IllegalArgumentException();
        try {
            return new URI(scheme, null, host, value, null, null, null).toASCIIString();
        } catch (URISyntaxException invalid) {
            throw new IllegalArgumentException(invalid);
        }
    }

    private static Uri validatedWebUrl(String value) {
        if (value == null || value.length() > 2048 || value.chars().anyMatch(Character::isWhitespace)) {
            throw new IllegalArgumentException();
        }
        Uri url = Uri.parse(value);
        String scheme = url.getScheme();
        String host = url.getHost();
        if (host == null || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))
                || url.getUserInfo() != null || url.getPort() != -1) {
            throw new IllegalArgumentException();
        }
        return url;
    }

    static String normalizeUrl(String value) {
        Uri url;
        try {
            url = validatedWebUrl(value);
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException(VOD_LINK_PROMPT);
        }
        String host = url.getHost().toLowerCase(Locale.ROOT);
        String path = url.getPath() == null ? "" : url.getPath();
        if (TwitterPostLink.isHost(host)) {
            String canonical = TwitterPostLink.normalize(host, path);
            if (canonical != null) return canonical;
            throw new IllegalArgumentException("请粘贴 Twitter/X 的帖子链接。Spaces 和直播链接暂未支持。");
        } else if ("t.co".equals(host)) {
            throw new IllegalArgumentException("请在浏览器打开 t.co 短链，再复制 Twitter/X 帖子链接。");
        } else if (YOUTUBE.contains(host)) {
            if (path.matches("/(live|shorts)/[A-Za-z0-9_-]{11}/?")) {
                return "https://www.youtube.com/watch?v=" + path.split("/")[2];
            }
            String id = url.getQueryParameter("v");
            if ("/watch".equals(path) && id != null && id.matches("[A-Za-z0-9_-]{11}")) {
                return "https://www.youtube.com/watch?v=" + id;
            }
        } else {
            boolean shortLink = (BILIBILI_SHORT_HOSTS.contains(host) || "youtu.be".equals(host))
                    && path.matches("/[A-Za-z0-9_-]+/?");
            boolean biliVideo = BILIBILI.contains(host) && path.matches("(?i)/video/(BV[A-Za-z0-9]+|av[0-9]+)/?");
            if (shortLink || biliVideo) return url.buildUpon().scheme("https").fragment(null).build().toString();
        }
        throw new IllegalArgumentException(VOD_LINK_PROMPT);
    }

    private static String normalizeCollectionUrl(String value) {
        Uri url = validatedWebUrl(value);
        String host = url.getHost().toLowerCase(Locale.ROOT);
        String path = url.getPath() == null ? "" : url.getPath();
        if (TwitterPostLink.isHost(host) && TwitterPostLink.isPostWithoutAttachment(path)) {
            return TwitterPostLink.normalize(host, path);
        }
        if (YOUTUBE.contains(host) || "youtu.be".equals(host)) {
            String playlist = url.getQueryParameter("list");
            if (playlist == null || !playlist.matches("[A-Za-z0-9_-]{2,128}")) {
                throw new IllegalArgumentException();
            }
            if (YOUTUBE.contains(host) && path.matches("/playlist/?")) {
                return "https://www.youtube.com/playlist?list=" + playlist;
            }
            String video = null;
            if ("youtu.be".equals(host) && path.matches("/[A-Za-z0-9_-]{11}/?")) {
                video = path.substring(1, 12);
            } else if (YOUTUBE.contains(host) && "/watch".equals(path)) {
                video = url.getQueryParameter("v");
            }
            if (video != null && video.matches("[A-Za-z0-9_-]{11}")) {
                return "https://www.youtube.com/watch?v=" + video + "&list=" + playlist;
            }
        } else if (url.getQueryParameter("p") == null) {
            if (BILIBILI.contains(host) && path.matches("(?i)/video/(BV[A-Za-z0-9]+|av[0-9]+)/?")) {
                return "https://www.bilibili.com" + path;
            }
            if (BILIBILI_SHORT_HOSTS.contains(host) && path.matches("/[A-Za-z0-9_-]+/?")) {
                return "https://" + host + path;
            }
        }
        throw new IllegalArgumentException();
    }

    static String snapshot() {
        synchronized (LOCK) {
            JSONObject object = new JSONObject();
            try {
                object.put("phase", state.phase).put("detail", state.detail)
                        .put("percent", state.percent).put("busy", state.busy)
                        .put("speed", state.speed)
                        .put("etaSeconds", state.etaSeconds)
                        .put("interruptedRevision", interruptedRevision)
                        .put("hasMainFile", state.savedVideo != null)
                        .put("canPlay", state.savedVideo != null
                                && (batch == null || !SUBTITLE_ONLY.equals(batch.jobs.get(0).outputMode)))
                        .put("hasAudioFile", state.savedAudio != null)
                        .put("outputMode", batch == null ? VIDEO : batch.jobs.get(0).outputMode)
                        .put("audioOnly", state.audioOnly)
                        .put("imageOnly", state.imageOnly)
                        .put("batchTotal", batch == null ? 0 : batch.jobs.size())
                        .put("batchIndex", batch == null ? 0 : batch.index)
                        .put("batchCompleted", batch == null ? 0 : batch.completed)
                        .put("batchFailed", batch == null ? 0 : batch.failed)
                        .put("batchSkipped", batch == null ? 0 : batch.skipped)
                        .put("canSkip", canSkipCurrent())
                        .put("batchStopped", batch != null && batch.stopped)
                        .put("batchItems", batchItems());
                if (state.busy && active != null) {
                    int step = active.mediaStepIndex;
                    object.put("mediaStep", step + 1)
                            .put("mediaStepTotal", active.mediaSteps.size())
                            .put("mediaStepLabel", active.mediaSteps.get(step).label)
                            .put("downloadNotice", active.downloadNotice)
                            .put("qualityPrompt", active.qualityPrompt);
                }
            } catch (JSONException error) {
                throw new IllegalStateException(error);
            }
            return object.toString();
        }
    }

    // Caller holds LOCK so the link details and batch counters reflect the same transition.
    private static JSONArray batchItems() throws JSONException {
        JSONArray items = new JSONArray();
        if (batch != null) {
            for (Job job : batch.jobs) {
                String status;
                if (job.result != null) status = job.skipped ? "skipped" : job.result.id;
                else if (job == active) status = "downloading";
                else status = active == null ? "canceled" : "waiting";
                items.put(new JSONObject().put("url", job.url).put("status", status)
                        .put("outputMode", job.outputMode).put("note", job.resultNote));
            }
        }
        return items;
    }

    static String cookieState(Context context, Platform platform) {
        synchronized (LOCK) {
            try {
                File installed = platform == null ? null : platform.cookieFile(context.getNoBackupFilesDir());
                return new JSONObject().put("configured",
                                installed != null && installed.isFile())
                        .put("revision", installed == null ? 0L : installed.lastModified())
                        .put("enabled", platform != null && cookieSettings(context)
                                .getBoolean(cookieEnabledKey(platform), false))
                        .put("busy", active != null || cookiePickerToken != null || changingCookies || collectionProbe != null)
                        .put("message", platform == null ? "不支持此平台的 Cookie。" :
                                cookieMessages.getOrDefault(platform, "")).toString();
            } catch (JSONException error) {
                throw new IllegalStateException(error);
            }
        }
    }

    private static String cookieEnabledKey(Platform platform) {
        return platform.id + "_enabled";
    }

    // Call under LOCK before reading a toggle or changing any imported file.
    private static SharedPreferences cookieSettings(Context context) {
        SharedPreferences settings = context.getSharedPreferences(COOKIE_SETTINGS, Context.MODE_PRIVATE);
        SharedPreferences.Editor migration = null;
        boolean hadGlobalSwitch = settings.contains(LEGACY_COOKIES_ENABLED);
        for (Platform platform : Platform.values()) {
            String key = cookieEnabledKey(platform);
            if (settings.contains(key)) continue;
            if (migration == null) migration = settings.edit();
            boolean enabled = hadGlobalSwitch && platform != Platform.TWITTER
                    ? settings.getBoolean(LEGACY_COOKIES_ENABLED, false)
                    : platform.cookieFile(context.getNoBackupFilesDir()).isFile();
            migration.putBoolean(key, enabled);
        }
        if (migration != null) migration.apply();
        return settings;
    }

    static String setPlatformCookiesEnabled(Context context, Platform platform, boolean enabled) {
        synchronized (LOCK) {
            if (platform == null) return "不支持此平台的 Cookie。";
            if (active != null) return "请先完成或取消当前任务。";
            if (collectionProbe != null) return "请等待列表解析结束。";
            if (changingCookies || cookiePickerToken != null) return "请等待 Cookie 操作完成。";
            SharedPreferences settings = cookieSettings(context);
            String key = cookieEnabledKey(platform);
            boolean previous = settings.getBoolean(key, false);
            if (previous == enabled) return "";
            if (settings.edit().putBoolean(key, enabled).commit()) {
                cookieMessages.remove(platform);
                return "";
            }
            // SharedPreferences also changes its in-memory value on a failed disk write.
            settings.edit().putBoolean(key, previous).apply();
            return "无法保存 Cookie 开关设置，请重试。";
        }
    }

    static boolean beginCookiePicker(Platform platform, String token) {
        synchronized (LOCK) {
            if (token.equals(cookiePickerToken)) return true;
            if (!canChangeCookies(platform)) return false;
            cookiePickerToken = token;
            return true;
        }
    }

    static void closeCookiePicker(Platform platform, String token, String message) {
        synchronized (LOCK) {
            if (!token.equals(cookiePickerToken)) return;
            cookiePickerToken = null;
            cookieMessages.put(platform, message);
        }
    }

    static void cleanStaleCookieFiles(Context context) {
        synchronized (LOCK) {
            if (active == null && collectionProbe == null && !changingCookies) {
                for (Platform platform : Platform.values()) {
                    PlatformCookies.cleanStaleCopies(platform.cookieFile(context.getNoBackupFilesDir()),
                            context.getCacheDir());
                }
            }
        }
    }

    private static boolean canChangeCookies(Platform platform) {
        if (active != null) {
            cookieMessages.put(platform, "请先完成或取消当前任务。");
            return false;
        }
        if (collectionProbe != null) {
            cookieMessages.put(platform, "请等待列表解析结束。");
            return false;
        }
        if (changingCookies || cookiePickerToken != null) return false;
        cookieMessages.put(platform, "");
        return true;
    }

    // A null document removes the previously imported file.
    static void changeCookies(Context context, Platform platform, Uri document, String token) {
        if (!beginCookieChange(context, platform, token)) return;
        CookieInput source = document == null ? null : () -> context.getContentResolver().openInputStream(document);
        new Thread(() -> writeCookies(context, platform, source), "platform-cookies").start();
    }

    // Runs on the receiver's client thread and returns only after the file has been committed.
    static boolean installBrowserCookies(Context context, Platform platform, byte[] data, String token) {
        return beginCookieChange(context, platform, token)
                && writeCookies(context, platform, () -> new ByteArrayInputStream(data));
    }

    private interface CookieInput {
        InputStream open() throws IOException;
    }

    private static boolean beginCookieChange(Context context, Platform platform, String token) {
        synchronized (LOCK) {
            if (token != null) {
                if (!token.equals(cookiePickerToken)) return false;
                cookiePickerToken = null;
            }
            if (!canChangeCookies(platform)) return false;
            // Freeze migrated switches before an import or removal can change their defaults.
            cookieSettings(context);
            changingCookies = true;
            return true;
        }
    }

    private static boolean writeCookies(Context context, Platform platform, CookieInput source) {
        String platformCookie = platform.label + " Cookie";
        String message = source == null ? "无法移除 " + platformCookie + "，请重试。"
                : "无法读取或保存 " + platformCookie + " 文件，请重试。";
        try {
            File installed = platform.cookieFile(context.getNoBackupFilesDir());
            if (source == null) {
                PlatformCookies.cleanStaleCopies(installed, context.getCacheDir());
                message = PlatformCookies.remove(installed) ? "已移除 " + platformCookie + "。" : "";
            } else {
                String records;
                try (InputStream input = source.open()) {
                    records = PlatformCookies.readRecords(input, platform);
                }
                PlatformCookies.install(records, installed);
                message = "已导入 " + platformCookie + "。";
            }
            return true;
        } catch (PlatformCookies.InvalidFile invalid) {
            message = invalid.getMessage();
        } catch (IOException | RuntimeException error) {
            // Provider and engine messages may contain credentials.
        } finally {
            synchronized (LOCK) {
                cookieMessages.put(platform, message);
                changingCookies = false;
            }
        }
        return false;
    }

    private static Platform platformForUrl(String url) {
        String host = Uri.parse(url).getHost().toLowerCase(Locale.ROOT);
        if (YOUTUBE.contains(host) || "youtu.be".equals(host)) return Platform.YOUTUBE;
        if (BILIBILI.contains(host) || BILIBILI_SHORT_HOSTS.contains(host)) return Platform.BILIBILI;
        if (TwitterPostLink.isHost(host)) return Platform.TWITTER;
        return null;
    }

    static Uri completedVideo() {
        synchronized (LOCK) {
            return state.savedVideo;
        }
    }

    static Uri completedAudio() {
        synchronized (LOCK) {
            return state.savedAudio;
        }
    }

    static Uri completedDirectory() {
        synchronized (LOCK) {
            return state.savedDirectory;
        }
    }

    static boolean isActiveJob(String id) {
        synchronized (LOCK) {
            return active != null && active.id.equals(id);
        }
    }

    static Set<Uri> referencedDestinationTrees() {
        synchronized (LOCK) {
            Set<Uri> trees = new HashSet<>();
            if (active != null) for (Job job : batch.jobs) {
                if (job.destinationTree != null) trees.add(job.destinationTree);
            }
            return trees;
        }
    }

    static void refreshDeletedMedia(String id, boolean mainRemoved, boolean audioRemoved) {
        synchronized (LOCK) {
            if (batch == null || !id.equals(batch.latestCompletedId)) return;
            if (mainRemoved) batch.latestVideo = null;
            if (audioRemoved) batch.latestAudio = null;
            if (active == null) {
                Uri directory = state.savedDirectory;
                state = new State(state.phase, state.detail, state.percent, false, batch.latestVideo, batch.latestAudio, state.audioOnly);
                state.imageOnly = batch.latestImageOnly;
                state.savedDirectory = directory;
            }
        }
    }

    static void cancel() {
        cancel(null);
    }

    static String resolveQualityPrompt(boolean proceed) {
        synchronized (LOCK) {
            if (active == null || active.qualityPrompt == null || active.canceled) return "此画质确认已结束。";
            active.qualityPrompt = null;
            if (!proceed) {
                active.canceled = true;
                batch.stopped = true;
                state = new State("正在取消", "正在结束当前任务。", -1, true);
            } else {
                state = new State("正在准备", "正在准备传输媒体。", -1, true);
            }
            LOCK.notifyAll();
            return "";
        }
    }

    // The caller holds LOCK while reading the current batch and job.
    private static boolean canSkipCurrent() {
        return active != null && batch.workerStarted && !batch.stopped && batch.index < batch.jobs.size()
                && !active.canceled && !active.finalizing;
    }

    static void skipCurrent() {
        synchronized (LOCK) {
            if (!canSkipCurrent()) return;
            Job job = active;
            job.skipped = true;
            job.canceled = true;
            state = new State("正在跳过", "正在结束当前条目。", -1, true);
            if (job.worker != null) job.worker.interrupt();
        }
    }

    private static void cancel(String batchId) {
        synchronized (LOCK) {
            Job job = active;
            if (job == null || batch.stopped || (batchId != null && !batchId.equals(batch.id()))) return;
            if (job.finalizing && batch.index == batch.jobs.size() && !job.extrasPending) return;
            batch.stopped = true;
            state = new State("正在取消", "正在结束当前任务。", -1, true);
            if (job.finalizing) {
                if (job.attachmentWorker != null) job.attachmentWorker.interrupt();
                return;
            }
            if (job.canceled) return;
            job.canceled = true;
            job.qualityPrompt = null;
            if (job.worker != null) job.worker.interrupt();
            LOCK.notifyAll();
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && CANCEL.equals(intent.getAction())) {
            synchronized (LOCK) {
                if (active == null) stopSelf(startId);
            }
            if (intent.getIdentifier() != null) cancel(intent.getIdentifier());
            return START_NOT_STICKY;
        }
        Batch running;
        Job firstJob;
        synchronized (LOCK) {
            if (active == null) {
                stopSelf(startId);
                return START_NOT_STICKY;
            }
            running = batch;
            if (intent == null || !running.id().equals(intent.getIdentifier()) || running.workerStarted) {
                return START_NOT_STICKY;
            }
            running.workerStarted = true;
            serviceBatch = running;
            firstJob = active;
            try {
                NotificationManager notifications = getSystemService(NotificationManager.class);
                notifications.createNotificationChannel(new NotificationChannel(
                        CHANNEL, "视频下载", NotificationManager.IMPORTANCE_LOW));
                startForeground(NOTIFICATION_ID, notification(running, "正在启动下载引擎"));
            } catch (RuntimeException error) {
                failToStart(this);
                stopSelf(startId);
                return START_NOT_STICKY;
            }
        }
        new Thread(() -> {
            PowerManager.WakeLock wakeLock = getSystemService(PowerManager.class)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "VideoDownloader:Download");
            try {
                for (Job job = firstJob; job != null; ) {
                    synchronized (LOCK) { job.worker = Thread.currentThread(); }
                    job = download(running, job, wakeLock);
                    Thread.interrupted();
                }
            } finally {
                if (wakeLock.isHeld()) wakeLock.release();
            }
        }, "video-download").start();
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        synchronized (LOCK) {
            if (active != null && batch == serviceBatch) cancel(batch.id());
        }
        super.onDestroy();
    }

    private Notification notification(Batch running, String detail) {
        int flags = PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT;
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), flags);
        PendingIntent stop = PendingIntent.getService(this, 1,
                new Intent(this, DownloadService.class).setAction(CANCEL).setIdentifier(running.id()), flags);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle("多平台下载")
                .setContentText(detail)
                .setContentIntent(open)
                .addAction(new Notification.Action.Builder(null, "取消", stop).build())
                .setOngoing(true)
                .build();
    }

    private Job download(Batch running, Job job, PowerManager.WakeLock wakeLock) {
        File work = new File(getCacheDir(), "job-" + job.id);
        State terminal;
        Status result;
        File installed = job.platform.cookieFile(getNoBackupFilesDir());
        boolean cookieConfigured = installed.isFile();
        File cookieCopy = null;
        boolean resumable = false;
        String localFailure = "无法准备下载临时目录，请检查手机剩余空间。";
        try {
            job.checkCanceled();
            if (!wakeLock.isHeld()) wakeLock.acquire();
            if (!work.mkdir()) throw new IOException("无法创建临时下载目录。");
            localFailure = "无法初始化下载引擎，请退出并重新打开应用后重试。";
            DownloadEngine engine = new DownloadEngine(this, work);
            FFmpeg.getInstance().init(this);

            if (job.cookiesEnabled && cookieConfigured) {
                localFailure = "无法准备 " + job.platform.label + " Cookie 副本，请检查手机剩余空间后重试。";
                cookieCopy = copyCookies(installed, work);
            }
            localFailure = null;
            if (COVER_ONLY.equals(job.outputMode) || SUBTITLE_ONLY.equals(job.outputMode)) {
                terminal = downloadAttachments(running, job, engine, work, cookieCopy);
            } else {
                terminal = downloadMedia(running, job, wakeLock, engine, work, cookieConfigured, cookieCopy);
            }
            result = Status.COMPLETED;
        } catch (Exception error) {
            boolean canceled;
            synchronized (LOCK) {
                job.finalizing = true;
                canceled = job.canceled || error instanceof CancellationException || error instanceof InterruptedException;
            }
            terminal = canceled
                    ? new State("已取消", job.skipped && !job.resultNote.isEmpty() ? job.resultNote
                            : job.skipped ? "当前条目已跳过。" : "当前任务已停止。", -1, false)
                    : new State("下载失败", error instanceof MissingTracks || error instanceof DownloadDestination.SaveError
                            ? error.getMessage() : localFailure != null ? localFailure
                            : describeEngineFailure(error, job, cookieConfigured, cookieCopy != null), -1, false);
            result = canceled ? Status.CANCELED : Status.FAILED;
        } finally {
            Thread.interrupted();
            if (job.savedMediaStore != null) job.savedMediaStore.close();
            if (job.resume != null) {
                resumable = job.resume.hasPayload();
                job.resume.close();
                interruptedChanged();
            }
            cleanWorkDirectory(work);
        }
        if (resumable && result != Status.COMPLETED) {
            terminal = terminal.withDetail(terminal.detail + " 可在「未完成下载」中继续。");
        }
        if (result != Status.COMPLETED) {
            DownloadHistory.record(this, job.id, "", job.platform.id, result, null, null, job.outputMode,
                    null, DownloadDestination.authorFolder(null), null, null);
        }
        return finishJob(running, job, terminal, result);
    }

    private State downloadMedia(Batch running, Job job, PowerManager.WakeLock wakeLock, DownloadEngine engine,
                                File work, boolean cookieConfigured, File cookieCopy) throws Exception {
        TwitterImages images = null;
        if (job.platform == Platform.TWITTER) {
            update(job, new State("正在解析", "正在读取 Twitter/X 帖子的图片和视频。", -1, true));
            images = new TwitterImages(engine.twitterMedia(job.url, job.proxyUrl, cookieCopy,
                    job.rateLimitKiB).getOut(), job.url, work);
            job.checkCanceled();
            job.mediaUrl = images.videoUrl;
            if (images.videoUrl == null && images.files.isEmpty()) {
                throw new MissingTracks(images.skipped > 0 ? "未能取得这条 Twitter/X 帖子的图片或 GIF。"
                        : "链接指向的 Twitter/X 内容没有可下载的图片、GIF 或视频。");
            }
            synchronized (LOCK) {
                if (images.videoUrl == null) {
                    job.mediaSteps.clear();
                    job.mediaSteps.add(MediaStep.IMAGES);
                } else if (!images.files.isEmpty()) {
                    job.mediaSteps.add(MediaStep.IMAGES);
                }
                job.extrasPending |= !images.files.isEmpty();
            }
            prepareTwitterImages(job, images);
            synchronized (LOCK) {
                if (images.videoUrl != null) job.mediaStepIndex = 0;
            }
        }
        if (images != null && images.videoUrl == null) return saveTwitterImages(running, job, images);
        try {
            return downloadVideo(running, job, wakeLock, engine, work, images, cookieConfigured, cookieCopy);
        } catch (Exception videoFailure) {
            job.checkCanceled();
            if (images == null || images.files.isEmpty() || job.finalizing
                    || videoFailure instanceof InterruptedException || videoFailure instanceof CancellationException) {
                throw videoFailure;
            }
            String reason = videoFailure instanceof MissingTracks ? videoFailure.getMessage()
                    : describeEngineFailure(videoFailure, job, cookieConfigured, cookieCopy != null);
            job.resultNote = "视频未保存。" + reason;
            State saved = saveTwitterImages(running, job, images);
            return saved.withDetail(saved.detail + job.resultNote);
        }
    }

    private State downloadAttachments(Batch running, Job job, DownloadEngine engine, File work, File cookieCopy)
            throws Exception {
        boolean cover = COVER_ONLY.equals(job.outputMode);
        String label = cover ? "封面" : "字幕";
        update(job, new State("正在下载" + label, "正在获取视频" + label + "。", -1, true));
        File metadata = new File(work, "attachment-info.jsonl");
        List<DownloadDestination.Output> outputs = new ArrayList<>();
        boolean incomplete = false;
        if (cover) {
            if (job.platform == Platform.TWITTER) {
                JSONObject catalog = new JSONObject(engine.inspectTwitterMedia(job.url, job.proxyUrl, cookieCopy)
                        .getOut().trim());
                String video = catalog.optString("coverVideoUrl");
                if (video.isEmpty()) throw new MissingTracks("未找到可下载的视频封面。");
                job.mediaUrl = normalizeUrl(video);
            }
            engine.execute(coverRequest(job, work, cookieCopy, metadata));
            job.checkCanceled();
            DownloadCover.Image image = DownloadCover.find(work, attachmentName(metadata, job.platform) + ".jpg");
            if (image == null) throw new MissingTracks("未找到可下载的视频封面。");
            outputs.add(new DownloadDestination.Output(image.file, image.displayName, image.mimeType));
        } else {
            int index = 0;
            IOException lastFailure = null;
            for (DownloadSubtitles.Request selection : job.subtitles.requests(job.platform)) {
                String stem = SUBTITLE_STEM + ++index;
                YoutubeDLRequest request = subtitleRequest(job, work, cookieCopy, selection, stem, metadata);
                try {
                    downloadSubtitleFiles(engine, request, job);
                } catch (IOException failure) {
                    lastFailure = failure;
                    incomplete = true;
                }
                job.checkCanceled();
                File[] files = subtitleFiles(work, stem);
                Arrays.sort(files);
                incomplete |= files.length < selection.expectedCount;
                String name = attachmentName(metadata, job.platform);
                for (File file : files) {
                    outputs.add(new DownloadDestination.Output(file,
                            name + selection.suffix + file.getName().substring(stem.length()), DownloadHistory.SUBTITLE_MIME));
                }
            }
            if (outputs.isEmpty()) {
                if (lastFailure != null) throw lastFailure;
                throw new MissingTracks("未能下载所选字幕，请确认字幕仍然可用。");
            }
        }
        return saveStandaloneAttachments(running, job, metadata, outputs, incomplete);
    }

    private State saveStandaloneAttachments(Batch running, Job job, File metadata,
                                            List<DownloadDestination.Output> outputs, boolean incomplete)
            throws IOException {
        String author = readAuthor(metadata, job.platform);
        String authorFolder = DownloadDestination.authorFolder(author);
        job.folders = DownloadDestination.folders(job.classification, job.platform, job.outputMode, author);
        DownloadDestination.Output first = outputs.get(0);
        synchronized (LOCK) { job.extrasPending = outputs.size() > 1; }
        update(job, new State("正在保存", "正在写入下载目录。", -1, true));
        Uri[] saved;
        try {
            saved = saveMedia(job, first.source, first.displayName, first.mimeType, null, authorFolder, job.outputMode);
        } catch (DownloadDestination.SaveError | CancellationException error) {
            throw error;
        } catch (IOException | RuntimeException error) {
            job.checkCanceled();
            throw new MissingTracks("无法写入下载目录，请检查授权和剩余空间。");
        }
        String name = readDisplayName(saved[0]);
        DownloadDestination.Saved documents = job.savedDocuments;
        boolean recorded = DownloadHistory.record(this, job.id, attachmentName(metadata, job.platform), job.platform.id,
                Status.COMPLETED, saved[0], null, job.outputMode, saved[2], authorFolder,
                name == null ? first.displayName : name, null, Collections.emptyList(),
                documents == null ? null : documents.identities.get(0), null);
        int savedCount = 1;
        if (recorded) {
            if (documents != null) documents.complete(this);
            if (job.savedMediaStore != null) job.savedMediaStore.complete();
            synchronized (LOCK) {
                job.attachmentWorker = Thread.currentThread();
            }
            try {
                for (DownloadDestination.Output extra : outputs.subList(1, outputs.size())) {
                    synchronized (LOCK) {
                        if (running.stopped) break;
                    }
                    try {
                        saveExtra(job, extra.source, extra.displayName, extra.mimeType);
                        savedCount++;
                    } catch (CancellationException stopped) {
                        break;
                    } catch (IOException | RuntimeException failure) {
                        incomplete = true;
                    }
                }
            } finally {
                synchronized (LOCK) { job.attachmentWorker = null; }
            }
        }
        String detail = savedLocation(job) + (COVER_ONLY.equals(job.outputMode)
                ? "。已保存视频封面。" : "。已保存 " + savedCount + " 个 SRT 字幕。");
        if (incomplete || savedCount < outputs.size()) detail += "部分字幕未能保存。";
        if (!recorded) detail += "下载历史暂时无法写入。";
        State terminal = new State("下载完成", detail, 100, false, saved[0], null, false);
        terminal.imageOnly = COVER_ONLY.equals(job.outputMode);
        terminal.savedDirectory = saved[2];
        return terminal;
    }

    private static String attachmentName(File metadata, Platform platform) {
        String platformName = DownloadDestination.authorFolder(platform.label);
        if (nonEmptyFile(metadata) && metadata.length() <= 64 * 1024) {
            try {
                for (String line : Files.readAllLines(metadata.toPath())) {
                    JSONObject info = new JSONObject(line);
                    String title = DownloadDestination.authorFolder(info.optString("title", ""));
                    if ("未知作者".equals(title)) title = platformName;
                    int end = title.offsetByCodePoints(0, Math.min(title.codePointCount(0, title.length()), 34));
                    String id = info.optString("id", "");
                    return title.substring(0, end) + (id.matches("[A-Za-z0-9_-]{1,32}") ? " [" + id + "]" : "");
                }
            } catch (IOException | JSONException ignored) {
                // The attachment may already be usable when optional metadata is missing.
            }
        }
        return platformName + " 视频";
    }

    private State downloadVideo(Batch running, Job job, PowerManager.WakeLock wakeLock, DownloadEngine engine,
                                File work, TwitterImages images, boolean cookieConfigured, File cookieCopy) throws Exception {
        String extension = "." + job.fileFormat();
        String formatLabel = job.fileFormat().toUpperCase(Locale.ROOT);
        String audioLabel = job.audioFormat.extension.toUpperCase(Locale.ROOT);
        String audioExtension = "." + job.audioFormat.extension;
        String localFailure = null;
        try {
            YoutubeDLRequest request = singleVideoRequest(job.mediaUrl, job.proxyUrl, false);
            if (cookieCopy != null) request.addOption("--cookies", cookieCopy.getAbsolutePath());
            addTransferProgress(request);
            request.addOption("--socket-timeout", "20");
            request.addOption("--retries", "2");
            if (job.rateLimitKiB > 0) request.addOption("--limit-rate", job.rateLimitKiB + "K");
            if (job.fragments > 1) request.addOption("--concurrent-fragments", job.fragments);
            update(job, new State("正在解析", "正在获取可用的点播格式。", -1, true));
            job.checkCanceled();
            localFailure = null;
            boolean silent = SILENT_VIDEO_AND_AUDIO.equals(job.outputMode);
            boolean separate = selectOutputFormat(engine, request, running, job, cookieCopy, cookieConfigured, wakeLock);
            File media = job.resume == null ? work : job.resume.media;
            if (job.resume != null) {
                request.addOption("--continue");
                request.addOption("--part");
                request.addOption("--match-filter", VOD_FILTER + " & id=" + job.resume.plan.getString("identity"));
            } else {
                request.addOption("--match-filter", VOD_FILTER);
            }
            String nameTemplate = "%(title).100B [%(id)s]";
            String template = (silent || job.audioOnly ? STREAM_PREFIX : "") + nameTemplate
                    + (silent ? ".%(format_id)s" : "") + ".%(ext)s";
            if (job.resume != null) template = silent ? "source.%(format_id)s.%(ext)s" : "source.%(ext)s";
            request.addOption("-o", new File(media, template).getAbsolutePath());
            File authorMetadata = new File(work, "author.jsonl");
            request.addCommands(Arrays.asList("--print-to-file", "after_move:%(.{channel,uploader,creator,filepath})j",
                    authorMetadata.getAbsolutePath().replace("%", "%%")));
            job.checkCanceled();
            DownloadEngine.Response downloaded = engine.execute(request, line -> {
                if (line.startsWith("[Merger]") || line.startsWith("[VideoRemuxer]")) {
                    update(job, new State("正在处理视频", "正在封装为 " + formatLabel + "。", -1, true));
                } else if (line.startsWith("[download]")) {
                    TransferProgress transfer = TransferProgress.parse(line);
                    if (transfer != null) update(job, new State("正在下载", "当前音频或视频流进度",
                            transfer.percent, true, null, null, false, transfer.speed, transfer.etaSeconds));
                }
            });
            job.checkCanceled();
            String author = readAuthor(authorMetadata, job.platform);
            String authorFolder = DownloadDestination.authorFolder(author);
            job.folders = DownloadDestination.folders(job.classification, job.platform, job.outputMode, author);
            File mainFile;
            File audioFile = null;
            localFailure = "下载结束后未取得可保存的 " + formatLabel + " 文件。";
            File[] files = completedOutputs(authorMetadata, media);
            if (files == null || files.length != (separate ? 2 : 1)) throw new IOException();
            localFailure = "无法读取媒体轨道，请尝试其他画质或编码。";
            update(job, new State("正在检查轨道", "正在核对下载文件的画面和声音。", -1, true));
            mainFile = files[0];
            String resumeStem = job.resume == null ? null : DownloadResumePlan.outputStem(job.resume.plan);
            MediaTracks.Tracks tracks;
            if (silent) {
                update(job, new State("正在分离轨道", "正在生成无声 MP4 和独立 " + audioLabel + "。", -1, true));
                File videoSource = findTrack(files, true, job);
                File audioSource = findTrack(files, false, job);
                String name = videoSource.getName();
                int stemEnd = name.lastIndexOf("].") + 1;
                if (resumeStem == null && stemEnd <= STREAM_PREFIX.length()) throw new IOException();
                String stem = resumeStem == null ? name.substring(STREAM_PREFIX.length(), stemEnd) : resumeStem;
                mainFile = new File(work, stem + ".mp4");
                audioFile = new File(work, stem + audioExtension);
                localFailure = "无法生成无声 MP4 或独立 " + audioLabel + "，请尝试其他画质或编码。";
                tracks = MediaTracks.silentVideo(this, videoSource, mainFile, job::checkCanceled);
                update(job, new State("正在处理音频", "正在生成独立 " + audioLabel + " 文件。", -1, true),
                        MediaStep.COMPANION_AUDIO);
                MediaTracks.audio(this, audioSource, audioFile, job.audioFormat, job::checkCanceled);
            } else {
                tracks = MediaTracks.inspect(this, mainFile, job::checkCanceled);
                if (!job.audioOnly && !tracks.hasVideo) throw new MissingTracks("源素材缺少视频轨，无法输出视频。");
                if (!tracks.hasAudio) throw new MissingTracks("源素材缺少音频轨，无法输出声音。");
                if (job.audioOnly) {
                    update(job, new State("正在处理音频", "正在准备 " + audioLabel + " 文件。", -1, true));
                    String sourceName = mainFile.getName();
                    String stem = resumeStem == null
                            ? sourceName.substring(STREAM_PREFIX.length(), sourceName.lastIndexOf('.')) : resumeStem;
                    mainFile = new File(work, stem + audioExtension);
                    localFailure = "无法生成 " + audioLabel + " 音频。";
                    MediaTracks.audio(this, files[0], mainFile, job.audioFormat, job::checkCanceled);
                } else if (VIDEO_AND_AUDIO.equals(job.outputMode)) {
                    update(job, new State("正在提取音频", "正在从已下载的 MP4 生成独立 " + audioLabel + "。", -1, true),
                            MediaStep.COMPANION_AUDIO);
                    String stem = resumeStem == null
                            ? mainFile.getName().substring(0, mainFile.getName().length() - extension.length()) : resumeStem;
                    audioFile = new File(work, stem + audioExtension);
                    localFailure = "无法从已下载的视频提取 " + audioLabel + "。";
                    MediaTracks.audio(this, mainFile, audioFile, job.audioFormat, job::checkCanceled);
                }
            }
            update(job, new State("正在保存", "正在写入手机的下载目录。", -1, true));
            localFailure = job.destinationTree == null ? "文件已下载，写入手机的下载目录失败，请检查剩余空间后重试。"
                    : "无法写入自选下载目录，请在设置中重新授权或检查剩余空间。";
            String displayName = resumeStem == null ? mainFile.getName() : resumeStem + extension;
            Uri[] saved = saveMedia(job, mainFile, displayName, job.mimeType(), audioFile, authorFolder, job.outputMode);
            Uri savedVideo = saved[0];
            Uri savedAudio = saved[1];
            String mainName = readDisplayName(savedVideo);
            Uri savedDirectory = saved[2];
            String detail = savedLocation(job);
            String title = mainName == null || mainName.isEmpty() ? displayName : mainName;
            String companionName = null;
            detail += "：" + title;
            if (savedAudio != null) {
                companionName = readDisplayName(savedAudio);
                detail += " 和 " + (companionName == null ? audioFile.getName() : companionName);
            }
            if (title.toLowerCase(Locale.ROOT).endsWith(extension)) title = title.substring(0, title.length() - extension.length());
            DownloadDestination.Saved documents = job.savedDocuments;
            boolean recorded = DownloadHistory.record(this, job.id, title, job.platform.id, Status.COMPLETED,
                    savedVideo, savedAudio, job.outputMode, savedDirectory, authorFolder, mainName, companionName,
                    Collections.emptyList(), documents == null ? null : documents.identities.get(0),
                    documents == null || savedAudio == null ? null : documents.identities.get(1));
            if (recorded) {
                boolean resumeRetired = true;
                if (job.resume != null) {
                    try {
                        job.resume.complete();
                    } catch (IOException ignored) {
                        resumeRetired = false;
                    }
                }
                if (documents != null && resumeRetired) documents.complete(this);
                if (job.savedMediaStore != null && resumeRetired) job.savedMediaStore.complete();
            } else {
                detail += "。媒体已保存，但下载历史暂时无法写入。";
            }
            if (recorded && job.subtitles != null) detail += "。" + finishSubtitles(running, job, engine, work, cookieCopy, title);
            if (recorded && job.cover) detail += "。" + finishCover(running, job, engine, work, cookieCopy,
                    mainName == null || mainName.isEmpty() ? displayName : mainName);
            if (recorded && images != null && (images.skipped > 0 || !images.files.isEmpty())) {
                String imageDetail = saveTwitterAttachments(running, job, images, 0);
                if (!imageDetail.isEmpty()) detail += "。" + imageDetail;
            } else if (!recorded && images != null && !images.files.isEmpty()) {
                detail += "。帖子图片未保存。";
            }
            String expired = CookieDownloadFailure.expiredCookieHint(downloaded.getErr(), job.platform, cookieCopy != null);
            String quality = DownloadQuality.belowTarget(job.resolutionOption, tracks.width, tracks.height, Double.NaN)
                    ? "实际下载 " + tracks.width + "×" + tracks.height + "。" : "";
            job.resultNote = quality + (expired.isEmpty() ? job.downloadNotice : expired);
            if (!job.resultNote.isEmpty()) detail += "。" + job.resultNote;
            State terminal = new State("下载完成", detail, 100, false, savedVideo, savedAudio, job.audioOnly);
            terminal.savedDirectory = savedDirectory;
            return terminal;
        } catch (Exception error) {
            if (localFailure == null || error instanceof MissingTracks || error instanceof DownloadDestination.SaveError
                    || error instanceof InterruptedException || error instanceof CancellationException) {
                throw error;
            }
            throw new MissingTracks(localFailure);
        }
    }

    private Job finishJob(Batch running, Job job, State terminal, Status result) {
        synchronized (LOCK) {
            job.result = result;
            if (result == Status.FAILED || job.skipped) job.resultNote = terminal.detail;
            job.extrasPending = false;
            if (result == Status.COMPLETED) {
                running.completed++;
                running.latestVideo = terminal.savedVideo;
                running.latestAudio = terminal.savedAudio;
                running.latestDirectory = terminal.savedDirectory;
                running.latestCompletedId = job.id;
                running.latestImageOnly = terminal.imageOnly;
                running.latestAudioOnly = terminal.audioOnly;
            } else if (result == Status.FAILED) {
                running.failed++;
            } else if (job.skipped) {
                running.skipped++;
            }

            if (!running.stopped && running.index < running.jobs.size()) {
                active = running.jobs.get(running.index);
                running.index++;
                state = new State("正在准备", "正在启动下载引擎。", -1, true);
                return active;
            }

            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            boolean playableAudio = running.latestVideo != null && running.latestAudioOnly;
            state = running.stopped && result != Status.CANCELED && running.index < running.jobs.size()
                    ? new State("已取消", "未开始的链接已取消。", -1, false, running.latestVideo, running.latestAudio, playableAudio)
                    : new State(terminal.phase, terminal.detail, terminal.percent, false, running.latestVideo, running.latestAudio, playableAudio);
            state.savedDirectory = running.latestDirectory;
            state.imageOnly = running.latestImageOnly;
            active = null;
            Context context = getApplicationContext();
            new Thread(() -> DownloadDestination.pruneUnusedGrants(context), "prune-directory-grants").start();
            return null;
        }
    }

    private void prepareTwitterImages(Job job, TwitterImages images) throws InterruptedException {
        for (int index = 0; index < images.files.size(); ) {
            job.checkCanceled();
            TwitterImages.Image image = images.files.get(index);
            if (!"video/mp4".equals(image.mime) && !"image/gif".equals(image.mime)) {
                if (job.imageQuality != TwitterImages.Quality.ORIGINAL) {
                    update(job, new State("正在处理图片", "正在调整 Twitter/X 图片尺寸。", -1, true), MediaStep.IMAGES);
                    try {
                        images.files.set(index, image.resize(job.imageQuality));
                    } catch (IOException | IllegalArgumentException failure) {
                        images.skipped++;
                        images.files.remove(index);
                        continue;
                    }
                }
                index++;
                continue;
            }
            File gif = new File(image.source.getParentFile(), "converted-" + image.source.getName().replaceFirst("\\.mp4$", ".gif"));
            try {
                update(job, new State("正在生成 GIF", "正在转换 Twitter/X 动图。", -1, true), MediaStep.IMAGES);
                MediaTracks.animatedGif(this, image.source, gif, job.gifQuality, job::checkCanceled);
                images.files.set(index, new TwitterImages.Image(gif, image.name.replaceFirst("\\.mp4$", ".gif"), "image/gif"));
                index++;
            } catch (IOException failure) {
                images.skipped++;
                images.files.remove(index);
            } finally {
                image.source.delete();
            }
        }
    }

    private State saveTwitterImages(Batch running, Job job, TwitterImages images) throws IOException {
        if (images.files.isEmpty()) throw new MissingTracks("未能下载图片或转换 Twitter/X GIF。");
        update(job, new State("正在保存", "正在写入 Twitter/X 帖子图片。", -1, true), MediaStep.IMAGES);
        TwitterImages.Image first = images.files.get(0);
        String mode = TwitterImages.OUTPUT_MODE;
        String authorFolder = DownloadDestination.authorFolder(images.author);
        job.folders = DownloadDestination.folders(job.classification, job.platform, mode, images.author);
        Uri[] saved;
        try {
            saved = saveMedia(job, first.source, first.name, first.mime, null, authorFolder, mode);
        } catch (DownloadDestination.SaveError error) {
            throw error;
        } catch (IOException error) {
            throw new MissingTracks("无法将 Twitter/X 图片保存到下载目录，请检查权限和剩余空间。");
        }
        String name = readDisplayName(saved[0]);
        DownloadDestination.Saved documents = job.savedDocuments;
        boolean recorded = DownloadHistory.record(this, job.id, images.title, job.platform.id, Status.COMPLETED,
                saved[0], null, mode, saved[2], authorFolder, name == null ? first.name : name, null,
                Collections.emptyList(), documents == null ? null : documents.identities.get(0), null);
        String detail = savedLocation(job);
        if (recorded) {
            if (documents != null) documents.complete(this);
            if (job.savedMediaStore != null) job.savedMediaStore.complete();
            detail += "。" + saveTwitterAttachments(running, job, images, 1);
        } else {
            detail += "。首张图片已保存，下载历史暂时无法写入。";
        }
        State terminal = new State("下载完成", detail, 100, false, saved[0], null, false);
        terminal.savedDirectory = saved[2];
        terminal.imageOnly = true;
        return terminal;
    }

    private String saveTwitterAttachments(Batch running, Job job, TwitterImages images, int start) {
        int saved = start;
        int failed = images.skipped;
        Thread worker = Thread.currentThread();
        synchronized (LOCK) {
            if (start < images.files.size()) {
                if (running.stopped) return "已停止保存其余帖子图片。";
                job.attachmentWorker = worker;
            }
        }
        try {
            for (int index = start; index < images.files.size(); index++) {
                synchronized (LOCK) {
                    if (running.stopped) return "已保存 " + saved + " 个图片或 GIF，其余已停止保存。";
                }
                TwitterImages.Image image = images.files.get(index);
                update(job, new State("正在保存", "正在写入 Twitter/X 帖子图片。", -1, true), MediaStep.IMAGES);
                try {
                    saveExtra(job, image.source, image.name, image.mime);
                    saved++;
                } catch (CancellationException stopped) {
                    return "已保存 " + saved + " 个图片或 GIF，其余已停止保存。";
                } catch (IOException | RuntimeException failure) {
                    failed++;
                }
            }
            return "已保存 " + saved + " 个图片或 GIF。" + (failed == 0 ? "" : "有 " + failed + " 个未能保存。");
        } finally {
            synchronized (LOCK) {
                if (job.attachmentWorker == worker) job.attachmentWorker = null;
            }
            Thread.interrupted();
        }
    }

    private static String savedLocation(Job job) {
        String destination = job.destinationTree == null ? "下载 / 多平台下载" : "自选目录";
        if (!job.folders.isEmpty()) destination += " / " + String.join(" / ", job.folders);
        return "已保存到「" + destination + "」";
    }

    private static String readAuthor(File metadata, Platform platform) {
        if (metadata == null || !nonEmptyFile(metadata) || metadata.length() > 64 * 1024) return null;
        String[] fields = platform == Platform.YOUTUBE
                ? new String[] {"channel", "uploader", "creator"} : new String[] {"uploader", "channel", "creator"};
        try {
            for (String line : Files.readAllLines(metadata.toPath())) {
                JSONObject values;
                try {
                    values = new JSONObject(line);
                } catch (JSONException malformed) {
                    continue;
                }
                for (String field : fields) {
                    Object value = values.opt(field);
                    if (value instanceof String) {
                        String name = ((String) value).trim();
                        if (!name.isEmpty() && !"NA".equals(name)) return name;
                    }
                }
            }
        } catch (IOException ignored) {
            // Metadata is optional and must not discard a completed download.
        }
        return null;
    }

    private static File[] completedOutputs(File metadata, File directory) throws IOException, JSONException {
        if (!nonEmptyFile(metadata) || metadata.length() > 64 * 1024) return new File[0];
        List<File> files = new ArrayList<>();
        for (String line : Files.readAllLines(metadata.toPath())) {
            File file = new File(new JSONObject(line).getString("filepath"));
            if (!directory.equals(file.getParentFile()) || !nonEmptyFile(file)) throw new IOException();
            if (!files.contains(file)) files.add(file);
        }
        return files.toArray(new File[0]);
    }

    private static final class MissingTracks extends IOException {
        MissingTracks(String message) {
            super(message);
        }
    }

    private File findTrack(File[] files, boolean video, Job job) throws IOException, InterruptedException {
        for (File file : files) {
            MediaTracks.Tracks tracks = MediaTracks.inspect(this, file, job::checkCanceled);
            if (video ? tracks.hasVideo : tracks.hasAudio) return file;
        }
        throw new MissingTracks(video ? "源素材缺少视频轨，无法输出无声视频。" : "源素材缺少音频轨，无法输出独立音频。");
    }

    private static YoutubeDLRequest singleVideoRequest(Job job) {
        return singleVideoRequest(job.mediaUrl, job.proxyUrl);
    }

    private static YoutubeDLRequest singleVideoRequest(String url, String proxyUrl) {
        return singleVideoRequest(url, proxyUrl, true);
    }

    private static YoutubeDLRequest singleVideoRequest(String url, String proxyUrl, boolean filter) {
        YoutubeDLRequest request = new YoutubeDLRequest(url);
        request.addOption("--ignore-config");
        // The Android wrapper drops empty option values passed separately.
        request.addOption("--proxy=" + proxyUrl);
        request.addOption("--no-cache-dir");
        request.addOption("--no-playlist");
        request.addOption("--no-live-from-start");
        if (platformForUrl(url) == Platform.TWITTER) {
            request.addOption("--use-extractors", "^Twitter$");
            // A post without /video/N can still return a playlist under --no-playlist.
            request.addOption("--playlist-items", "1");
        }
        if (filter) request.addOption("--match-filter", VOD_FILTER);
        return request;
    }

    private boolean selectOutputFormat(DownloadEngine engine, YoutubeDLRequest request, Batch running, Job job,
                                       File cookieCopy, boolean cookieConfigured, PowerManager.WakeLock wakeLock)
            throws Exception {
        boolean silent = SILENT_VIDEO_AND_AUDIO.equals(job.outputMode);
        boolean manual = !job.audioOnly && DownloadQuality.manualTarget(job.resolutionOption);
        boolean fullHd60 = job.resolutionOption == FULL_HD_60;
        int height = fullHd60 ? 1080 : job.resolutionOption;
        String limit = DownloadQuality.frameRateFilter(job.resolutionOption);
        String video = "bv" + limit;
        String combined = "b" + limit;
        String audio = "ba[ext=m4a]/ba";
        String selection;
        if (job.audioOnly) {
            selection = audio + "/b/bv*";
        } else if (silent) {
            selection = video + "+(" + audio + ")/" + combined + "/" + video + "/(" + audio + ")";
        } else {
            selection = height > 0 ? "bv*" + limit + "+ba/" + combined + "/" + video : null;
        }

        if (!job.audioOnly) addVideoSort(request, job, height, fullHd60);
        if (!job.audioOnly && !silent) {
            request.addOption("--merge-output-format", "mp4");
            request.addOption("--remux-video", "mp4");
        }
        boolean mayResume = InterruptedDownloads.eligibleLink(job.url)
                || BILIBILI_SHORT_HOSTS.contains(Uri.parse(job.url).getHost().toLowerCase(Locale.ROOT));
        if (!mayResume && !silent && !manual && cookieCopy == null) {
            if (selection != null) request.addOption("-f", selection);
            return false;
        }

        YoutubeDLRequest probe = singleVideoRequest(job);
        if (cookieCopy != null) probe.addOption("--cookies", cookieCopy.getAbsolutePath());
        probe.addOption("--socket-timeout", "15");
        probe.addOption("--retries", "1");
        probe.addOption("--extractor-retries", "1");
        if (!job.audioOnly) addVideoSort(probe, job, height, fullHd60);
        if (job.resume != null) probe.addOption("-f", job.resume.plan.getString("selector").replace(',', '+'));
        else if (selection != null) probe.addOption("-f", selection);
        probe.addOption("--skip-download");
        probe.addOption(job.platform == Platform.TWITTER ? "--dump-json" : "--dump-single-json");
        if (manual && job.platform == Platform.BILIBILI) probe.addOption("--no-quiet");
        DownloadEngine.Response response;
        JSONObject formats;
        try {
            response = engine.execute(probe);
            job.checkCanceled();
            formats = readFormatProbe(response.getOut());
        } catch (Exception failure) {
            job.checkCanceled();
            if (job.resume != null || silent || manual || cookieCopy != null || failure instanceof InterruptedException) {
                throw failure;
            }
            if (selection != null) request.addOption("-f", selection);
            return false;
        }
        String expired = CookieDownloadFailure.expiredCookieHint(response.getErr(), job.platform, cookieCopy != null);
        synchronized (LOCK) {
            job.downloadNotice = expired;
        }
        if (job.resume != null) {
            JSONObject saved = job.resume.plan;
            JSONObject current = DownloadResumePlan.fromProbe(formats, job.platform == Platform.BILIBILI, silent);
            if (current == null || !DownloadResumePlan.matches(saved, current)) {
                throw new MissingTracks("当前视频或可用音画流与缓存不一致。请检查画质权限或重新提交链接。");
            }
            request.addOption("-f", saved.getString("selector"));
            return saved.getBoolean("separate");
        }
        JSONArray streams = silent ? formats.optJSONArray("requested_formats") : null;
        boolean separate = streams != null && streams.length() == 2;
        if (silent && !separate) {
            if ("none".equals(formats.optString("vcodec"))) {
                throw new MissingTracks("源素材缺少符合当前画质的视频轨。");
            }
            if ("none".equals(formats.optString("acodec"))) {
                throw new MissingTracks("源素材缺少音频轨，无法输出独立音频。");
            }
        }
        if (silent) selection = separate ? video + ",(" + audio + ")" : combined;

        if (manual) {
            DownloadQuality.Format lower = DownloadQuality.belowTarget(formats, job.resolutionOption);
            if (lower != null) {
                String hint = qualityRestrictionHint(job, response.getOut(), cookieConfigured, cookieCopy != null);
                checkQualityDecision(running, job, lower, expired + hint, wakeLock);
            }
            String[] ids = DownloadQuality.selectedFormatIds(formats);
            if (ids.length != 0) {
                // Reuse the formats that were checked so a later extraction cannot silently change the tier.
                List<String> filters = new ArrayList<>();
                for (String id : ids) filters.add("b*[format_id='" + id + "']");
                selection = String.join(separate ? "," : "+", filters);
            }
        }
        if (mayResume) {
            JSONObject plan = DownloadResumePlan.fromProbe(formats, job.platform == Platform.BILIBILI, silent);
            if (plan != null && openResumeCache(running, job, plan)) {
                selection = plan.getString("selector");
            }
        }
        if (selection != null) request.addOption("-f", selection);
        return separate;
    }

    private boolean openResumeCache(Batch running, Job job, JSONObject plan) throws JSONException {
        String url = DownloadResumePlan.resumeLink(plan);
        JSONObject options = new JSONObject().put("height", job.resolutionOption).put("outputMode", job.outputMode)
                .put("videoCodec", job.videoCodec).put("audioFormat", job.audioFormat.extension)
                .put("subtitles", job.subtitles != null).put("subtitleSelection", job.subtitleSelection)
                .put("cover", job.cover).put("skipQualityFallback", running.skipQualityFallback);
        InterruptedDownloads.Lease lease = null;
        try {
            lease = interrupted(this).create(job.id, url, options);
            lease.savePlan(plan);
            job.resume = lease;
            return true;
        } catch (IOException unavailable) {
            if (lease != null) lease.close();
            return false;
        }
    }

    private static JSONObject readFormatProbe(String output) throws MissingTracks {
        String[] lines = output.split("\\r?\\n");
        for (int index = lines.length - 1; index >= 0; index--) {
            String line = lines[index].trim();
            if (!line.startsWith("{")) continue;
            try {
                return new JSONObject(line);
            } catch (JSONException ignored) {
                break;
            }
        }
        throw new MissingTracks("平台返回的画质信息无法读取，请重试。");
    }

    private void checkQualityDecision(Batch running, Job job, DownloadQuality.Format lower, String hint,
                                             PowerManager.WakeLock wakeLock)
            throws JSONException, InterruptedException {
        synchronized (LOCK) {
            job.checkCanceled();
            if (running.jobs.size() > 1) {
                if (!running.skipQualityFallback) return;
                job.skipped = true;
                job.resultNote = "可下载画质 " + lower.label() + " 低于所选 "
                        + DownloadQuality.targetLabel(job.resolutionOption) + "，已跳过。" + hint;
                throw new CancellationException();
            }
            JSONObject prompt = new JSONObject().put("height", job.resolutionOption)
                    .put("width", lower.width).put("actualHeight", lower.height).put("detail", hint);
            if (Double.isFinite(lower.fps) && lower.fps > 0) prompt.put("fps", lower.fps);
            job.qualityPrompt = prompt;
            state = new State("等待确认画质", "请确认是否使用当前可下载的画质。", -1, true);
            notifyProgress(running, "等待确认画质 · 点此返回应用");
            if (wakeLock.isHeld()) wakeLock.release();
            try {
                while (job.qualityPrompt != null && !job.canceled) LOCK.wait();
                job.checkCanceled();
            } finally {
                job.qualityPrompt = null;
            }
        }
        wakeLock.acquire();
        notifyProgress(running, "正在处理下载任务");
    }

    private void notifyProgress(Batch running, String detail) {
        try {
            getSystemService(NotificationManager.class).notify(NOTIFICATION_ID, notification(running, detail));
        } catch (RuntimeException unavailable) {
            // Download state is still available in the activity.
        }
    }

    private static void addVideoSort(YoutubeDLRequest request, Job job, int height, boolean fullHd60) {
        String preferredCodec = "auto".equals(job.videoCodec) ? "h264" : job.videoCodec;
        String formatSort = "vcodec:" + preferredCodec + ",acodec:aac";
        if (height == HIGHEST_RESOLUTION || height > 0) {
            request.addOption("--format-sort-force");
            formatSort = (height > 0 ? "res:" + height + "," : "res,")
                    + (fullHd60 ? "fps," : "") + formatSort;
        }
        request.addOption("-S", formatSort);
    }

    private static void addAttachmentMetadata(YoutubeDLRequest request, File metadata) {
        if (metadata == null) return;
        request.addCommands(Arrays.asList("--print-to-file", "video:%(.{title,id,channel,uploader,creator})j",
                metadata.getAbsolutePath().replace("%", "%%")));
    }

    private static YoutubeDLRequest coverRequest(Job job, File work, File cookieCopy, File metadata) {
        YoutubeDLRequest request = singleVideoRequest(job);
        if (cookieCopy != null) request.addOption("--cookies", cookieCopy.getAbsolutePath());
        DownloadCover.configure(request, work);
        addAttachmentMetadata(request, metadata);
        if (job.rateLimitKiB > 0) request.addOption("--limit-rate", job.rateLimitKiB + "K");
        return request;
    }

    private static YoutubeDLRequest subtitleRequest(Job job, File work, File cookieCopy,
                                                    DownloadSubtitles.Request selection, String stem, File metadata) {
        YoutubeDLRequest request = singleVideoRequest(job);
        if (cookieCopy != null) request.addOption("--cookies", cookieCopy.getAbsolutePath());
        request.addOption("--socket-timeout", "8");
        request.addOption("--retries", "0");
        request.addOption("--extractor-retries", "0");
        request.addOption("--skip-download");
        if (metadata != null) request.addOption("--ignore-no-formats-error");
        addTransferProgress(request);
        request.addOption(selection.automatic ? "--write-auto-subs" : "--write-subs");
        request.addOption("--sub-langs", selection.languages);
        request.addOption("--sub-format", "srt/vtt/ass/best");
        request.addOption("--convert-subs", "srt");
        request.addOption("-o", new File(work, stem).getAbsolutePath().replace("%", "%%") + ".%(ext)s");
        addAttachmentMetadata(request, metadata);
        if (job.rateLimitKiB > 0) request.addOption("--limit-rate", job.rateLimitKiB + "K");
        return request;
    }

    private void downloadSubtitleFiles(DownloadEngine engine, YoutubeDLRequest request, Job job)
            throws IOException, InterruptedException {
        engine.execute(request, line -> {
            if (!line.startsWith("[download]")) return;
            TransferProgress transfer = TransferProgress.parse(line);
            if (transfer != null) update(job, new State("正在下载字幕", "当前字幕文件进度",
                    transfer.percent, true, null, null, false, transfer.speed, transfer.etaSeconds));
        });
    }

    private static File[] subtitleFiles(File work, String stem) throws IOException {
        File[] files = work.listFiles(file -> file.getName().startsWith(stem + ".")
                && SUBTITLE_FILE.matcher(file.getName()).matches() && nonEmptyFile(file));
        if (files == null) throw new IOException("无法读取字幕文件。");
        return files;
    }

    private String finishSubtitles(Batch running, Job job, DownloadEngine engine, File work, File cookieCopy, String savedStem) {
        Thread worker = Thread.currentThread();
        ScheduledFuture<?> deadline = null;
        int savedCount = 0;
        try {
            synchronized (LOCK) {
                if (running.stopped) return "已停止下载字幕。";
                job.attachmentWorker = worker;
                job.mediaStepIndex = job.mediaSteps.indexOf(MediaStep.SUBTITLES);
                String detail = job.audioOnly ? "音频已保存，正在获取字幕。" : "视频已保存，正在获取字幕。";
                state = new State("正在下载字幕", detail, -1, true);
            }
            deadline = REQUEST_DEADLINE.schedule(() -> {
                synchronized (LOCK) {
                    if (job.attachmentWorker == worker) worker.interrupt();
                }
            }, SUBTITLE_TIMEOUT_SECONDS, TimeUnit.SECONDS);

            boolean incomplete = false;
            int requestIndex = 0;
            for (DownloadSubtitles.Request selection : job.subtitles.requests(job.platform)) {
                String stem = SUBTITLE_STEM + ++requestIndex;
                YoutubeDLRequest request = subtitleRequest(job, work, cookieCopy, selection, stem, null);
                job.checkCanceled();
                try {
                    downloadSubtitleFiles(engine, request, job);
                } catch (Exception error) {
                    incomplete = true;
                }
                job.checkCanceled();

                File[] subtitles = subtitleFiles(work, stem);
                incomplete |= subtitles.length < selection.expectedCount;
                for (File subtitle : subtitles) {
                    String name = savedStem + selection.suffix + subtitle.getName().substring(stem.length());
                    try {
                        saveExtra(job, subtitle, name, DownloadHistory.SUBTITLE_MIME);
                        savedCount++;
                    } catch (IOException | RuntimeException error) {
                        job.checkCanceled();
                        incomplete = true;
                    }
                }
            }
            if (savedCount == 0) {
                if (job.subtitles != DownloadSubtitles.ALL_MANUAL || incomplete) return "所选字幕未能下载或保存。";
                return "未找到可下载的人工字幕。";
            }
            return !incomplete ? "已保存 " + savedCount + " 个 SRT 字幕。"
                    : "已保存 " + savedCount + " 个 SRT 字幕，部分字幕未能保存。";
        } catch (Exception error) {
            synchronized (LOCK) {
                if (running.stopped) return "已停止下载字幕。";
            }
            return savedCount == 0 ? "字幕未能下载或保存。" : "已保存 " + savedCount + " 个 SRT 字幕，部分字幕未能保存。";
        } finally {
            synchronized (LOCK) {
                job.attachmentWorker = null;
                if (deadline != null) deadline.cancel(false);
            }
            // Both the deadline and the user's stop action interrupt this worker.
            Thread.interrupted();
        }
    }

    private String finishCover(Batch running, Job job, DownloadEngine engine, File work, File cookieCopy, String savedName) {
        Thread worker = Thread.currentThread();
        ScheduledFuture<?> deadline = null;
        try {
            synchronized (LOCK) {
                if (running.stopped) return "已停止下载封面。";
                job.attachmentWorker = worker;
                job.mediaStepIndex = job.mediaSteps.indexOf(MediaStep.COVER);
                state = new State("正在下载封面", "媒体已保存，正在获取视频封面。", -1, true);
            }
            deadline = REQUEST_DEADLINE.schedule(() -> {
                synchronized (LOCK) {
                    if (job.attachmentWorker == worker) worker.interrupt();
                }
            }, SUBTITLE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            YoutubeDLRequest request = coverRequest(job, work, cookieCopy, null);
            job.checkCanceled();
            engine.execute(request);
            job.checkCanceled();
            DownloadCover.Image image = DownloadCover.find(work, savedName);
            if (image == null) return "未取得可保存的封面。";
            saveExtra(job, image.file, image.displayName, image.mimeType);
            return "已保存封面。";
        } catch (Exception error) {
            synchronized (LOCK) {
                return running.stopped ? "已停止下载封面。" : "封面未能下载或保存。";
            }
        } finally {
            synchronized (LOCK) {
                job.attachmentWorker = null;
                if (deadline != null) deadline.cancel(false);
            }
            Thread.interrupted();
        }
    }

    private static File copyCookiesForRequest(YoutubeDLRequest request, File source, File work) throws IOException {
        File copy = copyCookies(source, work);
        request.addOption("--cookies", copy.getAbsolutePath());
        return copy;
    }

    private static File copyCookies(File source, File work) throws IOException {
        // yt-dlp may save its cookie jar when the process ends.
        File copy = new File(work, source.getName());
        Files.copy(source.toPath(), copy.toPath());
        return copy;
    }

    private static boolean nonEmptyFile(File file) {
        return Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS) && file.length() > 0;
    }

    private static void cleanWorkDirectory(File work) {
        if (Files.isDirectory(work.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            File[] items = work.listFiles();
            if (items != null) {
                for (File item : items) cleanWorkDirectory(item);
            }
        }
        work.delete();
    }

    private static void addTransferProgress(YoutubeDLRequest request) {
        request.addOption("--newline");
        request.addOption("--progress");
        request.addOption("--progress-template", TransferProgress.TEMPLATE);
    }

    private Uri stageOutput(Job job, File file, String displayName, String mimeType) throws IOException {
        job.checkCanceled();
        ContentValues values = new ContentValues();
        values.put(MediaStore.Downloads.DISPLAY_NAME, displayName);
        values.put(MediaStore.Downloads.MIME_TYPE, mimeType);
        values.put(MediaStore.Downloads.RELATIVE_PATH, DownloadDestination.mediaStorePath(job.folders.toArray(new String[0])));
        values.put(MediaStore.Downloads.IS_PENDING, 1);
        Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
        if (uri == null) throw new IOException("手机的下载目录暂不可写。");

        try {
            try (FileInputStream input = new FileInputStream(file);
                 OutputStream output = getContentResolver().openOutputStream(uri, "w")) {
                if (output == null) throw new IOException("无法写入手机的下载目录。");
                byte[] buffer = new byte[64 * 1024];
                for (int count; (count = input.read(buffer)) != -1; ) {
                    job.checkCanceled();
                    output.write(buffer, 0, count);
                }
            }
            return uri;
        } catch (IOException | RuntimeException error) {
            discardOutput(uri);
            throw error;
        }
    }

    private Uri[] saveMedia(Job job, File main, String name, String mime, File audio, String authorFolder,
                            String outputMode) throws IOException {
        int extension = name.lastIndexOf('.');
        String title = extension > 0 ? name.substring(0, extension) : name;
        DownloadDestination.HistoryTarget history = new DownloadDestination.HistoryTarget(job.id,
                title, job.platform.id, outputMode, authorFolder, job.resume == null ? null : job.resume.id);
        if (job.destinationTree != null) {
            List<DownloadDestination.Output> outputs = new ArrayList<>();
            outputs.add(new DownloadDestination.Output(main, name, mime));
            if (audio != null) outputs.add(new DownloadDestination.Output(audio, audio.getName(), job.audioFormat.mimeType));
            DownloadDestination.Saved saved = DownloadDestination.save(this, history, job.destinationTree, job.folders, outputs,
                    job::checkCanceled, () -> markFinalizing(job));
            job.savedDocuments = saved;
            return new Uri[] {saved.files.get(0), audio == null ? null : saved.files.get(1), saved.directory};
        }
        Uri primary = null;
        Uri companion = null;
        try {
            primary = stageOutput(job, main, name, mime);
            if (audio != null) companion = stageOutput(job, audio, audio.getName(), job.audioFormat.mimeType);
            markFinalizing(job);
            job.savedMediaStore = MediaOutputJournal.begin(this, history,
                    new MediaOutputJournal.Output(primary, name, mime, main.length()),
                    audio == null ? null : new MediaOutputJournal.Output(companion, audio.getName(),
                            job.audioFormat.mimeType, audio.length()));
            ContentValues values = new ContentValues();
            values.put(MediaStore.Downloads.IS_PENDING, 0);
            ArrayList<ContentProviderOperation> operations = new ArrayList<>();
            operations.add(ContentProviderOperation.newUpdate(primary).withValues(values).withExpectedCount(1).build());
            if (companion != null) {
                operations.add(ContentProviderOperation.newUpdate(companion).withValues(values).withExpectedCount(1).build());
            }
            try {
                getContentResolver().applyBatch(MediaStore.AUTHORITY, operations);
            } catch (RemoteException | OperationApplicationException error) {
                throw new IOException("无法确认文件已保存。", error);
            }
            return new Uri[] {primary, companion, null};
        } catch (IOException | RuntimeException error) {
            discardOutput(primary);
            discardOutput(companion);
            throw error;
        }
    }

    private static void markFinalizing(Job job) {
        synchronized (LOCK) {
            job.checkCanceled();
            job.finalizing = true;
        }
    }

    private void saveExtra(Job job, File file, String name, String mimeType) throws IOException {
        DownloadDestination.HistoryTarget history = DownloadDestination.HistoryTarget.attachment(job.id);
        Uri uri;
        Uri directory = null;
        DownloadDestination.Saved documents = null;
        DownloadHistory.Identity identity = null;
        if (job.destinationTree != null) {
            documents = DownloadDestination.save(this, history, job.destinationTree, job.folders,
                    Collections.singletonList(new DownloadDestination.Output(file, name, mimeType)),
                    job::checkCanceled, job::checkCanceled);
            uri = documents.files.get(0);
            directory = documents.directory;
            identity = documents.identities.get(0);
        } else {
            saveMediaStoreAttachment(job, history, file, name, mimeType);
            return;
        }
        String actualName = readDisplayName(uri);
        DownloadHistory.Attachment attachment = new DownloadHistory.Attachment(uri, directory,
                actualName == null || actualName.isEmpty() ? name : actualName, mimeType, identity);
        if (!DownloadHistory.appendAttachment(this, job.id, attachment)) {
            throw new IOException("附件已保存，但无法更新下载历史。");
        }
        if (documents != null) documents.complete(this);
    }

    private void saveMediaStoreAttachment(Job job, DownloadDestination.HistoryTarget history,
                                          File file, String name, String mimeType) throws IOException {
        Uri uri = stageOutput(job, file, name, mimeType);
        try (MediaOutputJournal journal = MediaOutputJournal.begin(this, history,
                new MediaOutputJournal.Output(uri, name, mimeType, file.length()), null)) {
            job.checkCanceled();
            ContentValues values = new ContentValues();
            values.put(MediaStore.Downloads.IS_PENDING, 0);
            if (getContentResolver().update(uri, values, null, null) != 1) throw new IOException("附件保存失败。");
            String actualName = readDisplayName(uri);
            DownloadHistory.Attachment attachment = new DownloadHistory.Attachment(uri, null,
                    actualName == null || actualName.isEmpty() ? name : actualName, mimeType);
            if (!DownloadHistory.appendAttachment(this, job.id, attachment)) {
                throw new IOException("附件已保存，但无法更新下载历史。");
            }
            journal.complete();
        } catch (IOException | RuntimeException error) {
            discardOutput(uri);
            throw error;
        }
    }

    private void discardOutput(Uri uri) {
        MediaOutputJournal.discardPending(this, uri);
    }

    private String readDisplayName(Uri uri) {
        // MediaStore may rename a duplicate. A metadata failure cannot undo a published download.
        try (Cursor cursor = getContentResolver().query(uri,
                new String[] {MediaStore.Downloads.DISPLAY_NAME}, null, null, null)) {
            return cursor != null && cursor.moveToFirst() ? cursor.getString(0) : null;
        } catch (RuntimeException error) {
            return null;
        }
    }

    private static void update(Job job, State next) {
        update(job, next, null);
    }

    private static void update(Job job, State next, MediaStep step) {
        synchronized (LOCK) {
            if (active != job || job.canceled) return;
            if (step != null) job.mediaStepIndex = job.mediaSteps.indexOf(step);
            state = next;
        }
    }

    private static String qualityRestrictionHint(Job job, String extractorOutput,
                                                 boolean cookieConfigured, boolean usesCookies) {
        int requested = job.resolutionOption == FULL_HD_60 ? 1080 : job.resolutionOption;
        if (job.platform == Platform.BILIBILI && extractorOutput != null) {
            Matcher restricted = BILIBILI_RESTRICTED_FORMATS.matcher(extractorOutput);
            Pattern selected = Pattern.compile("(?i)(?<![a-z0-9])(?:" + DownloadQuality.targetLabel(job.resolutionOption)
                    + (requested > 1080 ? "|" + requested + "p" : "") + ")(?![a-z0-9+])");
            while (restricted.find()) {
                if (!selected.matcher(restricted.group(1)).find()) continue;
                return "B 站提示该档位需要相应账号权限。" + (usesCookies ? "请在浏览器确认当前账号可选择该画质。"
                        : CookieDownloadFailure.cookieSetupHint(job.platform, cookieConfigured));
            }
        }
        return "";
    }

    private static String describeEngineFailure(Exception error, Job job, boolean cookieConfigured, boolean usesCookies) {
        if (COVER_ONLY.equals(job.outputMode) || SUBTITLE_ONLY.equals(job.outputMode)) {
            String label = COVER_ONLY.equals(job.outputMode) ? "封面" : "字幕";
            return CookieDownloadFailure.describe(error.getMessage(), job.platform, "下载" + label,
                    cookieConfigured, usesCookies, "未能取得视频" + label + "。");
        }
        String phase;
        synchronized (LOCK) {
            phase = state.phase;
        }
        String stage = "正在下载".equals(phase) ? "下载媒体数据"
                : "正在处理视频".equals(phase) ? "封装视频"
                : "正在处理音频".equals(phase) ? "整理 " + job.audioFormat.extension.toUpperCase(Locale.ROOT) : "解析视频";
        String unavailableFormat = job.audioOnly ? "源素材没有可用的音频或音视频流。"
                : "源素材缺少符合当前画质的音轨或视频轨，请尝试切换画质。";
        return CookieDownloadFailure.describe(error.getMessage(), job.platform, stage,
                cookieConfigured, usesCookies, unavailableFormat);
    }
}
