package io.github.maomaoyexi.videodownloader.prototype;

import android.content.Context;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

final class TwitterMediaInspection {
    private static final int MAX_URLS = 20;
    private static final int MAX_INPUT = MAX_URLS * 2049;
    private static final int DEADLINE_SECONDS = 35;
    private static final ScheduledThreadPoolExecutor DEADLINES = new ScheduledThreadPoolExecutor(1);
    private static final Set<File> WORK = new LinkedHashSet<>();

    static {
        DEADLINES.setRemoveOnCancelPolicy(true);
    }

    private Request active;
    private String token = "";
    private boolean hasGif;
    private boolean hasPhoto;
    private boolean cacheable;

    synchronized void inspect(Context context, String token, String input, boolean proxyEnabled, String address,
                              String port, String scheme) {
        if (token == null || token.length() > 64 || input == null) return;
        if (input.isEmpty() && !token.equals(this.token)) return;
        cancel();
        this.token = token;
        hasGif = false;
        hasPhoto = false;
        cacheable = false;
        if (input.isEmpty() || input.length() > MAX_INPUT) return;
        String proxy;
        try {
            proxy = proxyEnabled ? DownloadService.normalizeProxy(scheme, address, port) : "";
        } catch (IllegalArgumentException invalid) {
            return;
        }
        Set<String> urls = new LinkedHashSet<>();
        for (String line : input.split("\\R")) {
            if (urls.size() == MAX_URLS) break;
            try {
                String url = DownloadService.normalizeUrl(line.trim());
                if (url.toLowerCase(Locale.ROOT).startsWith("https://x.com/")) urls.add(url);
            } catch (IllegalArgumentException ignored) {
                // A malformed link does not prevent valid links from being inspected.
            }
        }
        if (urls.isEmpty()) return;
        Request request = new Request();
        request.worker = new FutureTask<>(() -> {
            inspectUrls(context, request, urls, proxy);
            return null;
        });
        active = request;
        request.deadline = DEADLINES.schedule(() -> expire(request), DEADLINE_SECONDS, TimeUnit.SECONDS);
        new Thread(request.worker, "twitter-media-inspection").start();
    }

    synchronized String snapshot() {
        try {
            return new JSONObject().put("token", token).put("status", active == null ? "ready" : "loading")
                    .put("hasGif", hasGif).put("hasPhoto", hasPhoto).put("cacheable", cacheable).toString();
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    synchronized void cancel() {
        if (active == null) return;
        active.worker.cancel(true);
        active.deadline.cancel(false);
        active = null;
    }

    private synchronized void expire(Request request) {
        if (active == request) cancel();
    }

    static boolean usesDirectory(File directory) {
        synchronized (WORK) {
            return WORK.contains(directory);
        }
    }

    private void inspectUrls(Context context, Request request, Set<String> urls, String proxy) {
        File work = new File(context.getCacheDir(), "job-" + UUID.randomUUID());
        synchronized (WORK) { WORK.add(work); }
        File cookies = null;
        boolean complete = false;
        try {
            if (Thread.currentThread().isInterrupted() || !work.mkdir()) return;
            cookies = DownloadService.copyTwitterCookies(context, work);
            DownloadEngine engine = new DownloadEngine(context, work);
            boolean failed = false;
            for (String url : urls) {
                if (Thread.currentThread().isInterrupted()) return;
                try {
                    JSONObject types = new JSONObject(engine.inspectTwitterMedia(url, proxy, cookies).getOut().trim());
                    boolean gif = types.getBoolean("hasGif");
                    boolean photo = types.getBoolean("hasPhoto");
                    synchronized (this) {
                        if (active != request) return;
                        hasGif |= gif;
                        hasPhoto |= photo;
                        if (hasGif && hasPhoto) break;
                    }
                } catch (IOException | JSONException ignored) {
                    // Other valid links in the batch may still identify an available media type.
                    failed = true;
                }
            }
            complete = !failed;
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } catch (Exception ignored) {
            // Metadata is optional and the download entry stays usable.
        } finally {
            if (cookies != null) cookies.delete();
            work.delete();
            synchronized (WORK) { WORK.remove(work); }
            synchronized (this) {
                request.deadline.cancel(false);
                if (active == request) {
                    cacheable = complete;
                    active = null;
                }
            }
        }
    }

    private static final class Request {
        FutureTask<Void> worker;
        ScheduledFuture<?> deadline;
    }
}
