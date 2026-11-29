package io.github.maomaoyexi.videodownloader.prototype;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.IBinder;
import android.os.SystemClock;
import android.text.format.Formatter;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.UUID;

import javax.net.ssl.HttpsURLConnection;

public final class AppUpdateDownload extends Service {
    private static final Object LOCK = new Object();
    private static final String PREFS = "app_update_download";
    private static final String CHANNEL = "app_updates";
    private static final String CANCEL_ACTION = "stop_app_update";
    private static final int PROGRESS_NOTIFICATION = 2;
    private static final int RESULT_NOTIFICATION = 3;
    private static final int MAX_REDIRECTS = 5;
    private static final long MAX_APK_BYTES = 512L * 1024 * 1024;
    private static final String DOWNLOAD_ERROR = "下载更新失败，请检查网络和可用存储后重试。";
    private static final String INTERRUPTED = "更新下载已中断，可以重试。";

    private static AppUpdates.Release release;
    private static String status;
    private static long received;
    private static String message = "";
    private static Transfer active;

    private Transfer running;

    private static final class Transfer {
        final String id = UUID.randomUUID().toString();
        final AppUpdates.Release release;
        volatile HttpURLConnection connection;
        volatile String stopMessage;
        String stopStatus;
        Thread worker;
        long received;

        Transfer(AppUpdates.Release release) {
            this.release = release;
        }
    }

    static String start(Context context, AppUpdates.Release update) {
        if (update == null || AppUpdates.parseVersion(update.versionName) == null
                || !AppUpdates.apkDownloadUrl(update.versionName).equals(update.downloadUrl)
                || update.size <= 0 || update.sha256 == null
                || !update.sha256.isEmpty() && !update.sha256.matches("[0-9a-f]{64}")) {
            return "无法识别更新包，请从发布页手动下载。";
        }
        synchronized (LOCK) {
            restore(context);
            if (active != null) {
                return active.release.versionName.equals(update.versionName) ? "" : "已有更新正在下载。";
            }
            if ("ready".equals(status) && release.versionName.equals(update.versionName)
                    && release.size == update.size && release.sha256.equals(update.sha256)
                    && readyFile(context) != null) return "";

            release = update;
            received = 0;
            if (update.size > MAX_APK_BYTES) {
                status = "error";
                message = "更新包大小超过 512 MiB，请从发布页手动下载。";
                save(context);
                return "";
            }
            Transfer task = new Transfer(update);
            active = task;
            status = "downloading";
            message = "正在连接 GitHub…";
            save(context);
            try {
                context.startForegroundService(new Intent(context, AppUpdateDownload.class).setIdentifier(task.id));
            } catch (RuntimeException error) {
                active = null;
                status = "error";
                message = "无法开始下载更新，请回到应用后重试。";
                save(context);
            }
            return "";
        }
    }

    static String retry(Context context) {
        synchronized (LOCK) {
            restore(context);
            return release == null ? "请先检查更新。" : start(context, release);
        }
    }

    static void cancel(Context context) {
        synchronized (LOCK) {
            stop(active, "canceled", "已停止下载更新。");
        }
    }

    static String snapshot(Context context) {
        synchronized (LOCK) {
            restore(context);
            if ("ready".equals(status) && readyFile(context) == null) {
                status = "error";
                message = "更新包已不可用，请重新下载。";
                save(context);
            }
            try {
                return new JSONObject().put("status", status)
                        .put("version", release == null ? "" : release.versionName)
                        .put("received", received).put("total", release == null ? 0L : release.size)
                        .put("message", message).put("stopping", active != null && active.stopMessage != null)
                        .toString();
            } catch (JSONException impossible) {
                return "{\"status\":\"idle\"}";
            }
        }
    }

    static String targetVersion(Context context) {
        synchronized (LOCK) {
            restore(context);
            return release == null ? null : release.versionName;
        }
    }

    static boolean hasDownload(Context context, String version) {
        synchronized (LOCK) {
            restore(context);
            return release != null && release.versionName.equals(version)
                    && (active != null || readyFile(context) != null);
        }
    }

    static File readyApk(Context context) {
        synchronized (LOCK) {
            restore(context);
            return readyFile(context);
        }
    }

    static String readyVersion(Context context) {
        synchronized (LOCK) {
            restore(context);
            return readyFile(context) == null ? null : release.versionName;
        }
    }

    private static File readyFile(Context context) {
        if (!"ready".equals(status)) return null;
        File apk = new File(readyDirectory(context), AppUpdates.apkFilename(release.versionName));
        return apk.isFile() && apk.length() == release.size ? apk : null;
    }

    private static File readyDirectory(Context context) {
        return new File(context.getFilesDir(), "app-updates");
    }

    private static File workFile(Context context) {
        return new File(new File(context.getFilesDir(), "app-update-work"), "candidate.apk");
    }

    private static void restore(Context context) {
        if (status != null) return;
        status = "idle";
        SharedPreferences saved = context.getSharedPreferences(PREFS, MODE_PRIVATE);
        String version = saved.getString("version", "");
        int[] parsed = AppUpdates.parseVersion(version);
        long size = saved.getLong("total", 0L);
        if (parsed != null && size > 0) {
            AppUpdates.Release previous = new AppUpdates.Release(version, parsed, "", AppUpdates.apkDownloadUrl(version),
                    size, saved.getString("sha256", ""));
            if (isNewerThanInstalled(context, previous)) {
                release = previous;
                String previousStatus = saved.getString("status", "");
                switch (previousStatus) {
                    case "ready":
                        status = "ready";
                        if (readyFile(context) == null) {
                            status = "error";
                            message = "更新包已不可用，请重新下载。";
                        } else {
                            message = saved.getString("message", "");
                        }
                        break;
                    case "canceled":
                    case "error":
                        status = previousStatus;
                        message = saved.getString("message", "");
                        break;
                    default:
                        status = "error";
                        message = INTERRUPTED;
                        break;
                }
                received = Math.max(0, Math.min(size, saved.getLong("received", 0L)));
            }
        }
        workFile(context).delete();
        cleanReadyFiles(context, readyFile(context));
    }

    private static boolean isNewerThanInstalled(Context context, AppUpdates.Release candidate) {
        try {
            String installed = context.getPackageManager().getPackageInfo(context.getPackageName(), 0).versionName;
            int[] parsed = AppUpdates.parseVersion(installed);
            return parsed != null && "available".equals(AppUpdates.resultFor(candidate, parsed).status);
        } catch (PackageManager.NameNotFoundException error) {
            return false;
        }
    }

    private static void cleanReadyFiles(Context context, File kept) {
        File[] files = readyDirectory(context).listFiles();
        if (files == null) return;
        for (File file : files) {
            if (!file.equals(kept) && file.getName().endsWith(".apk")) file.delete();
        }
    }

    private static void save(Context context) {
        context.getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putString("version", release.versionName).putLong("total", release.size)
                .putString("sha256", release.sha256).putString("status", status)
                .putLong("received", received).putString("message", message).apply();
    }

    private static void stop(Transfer task, String finalStatus, String finalMessage) {
        if (task == null || task != active || task.stopMessage != null) return;
        task.stopStatus = finalStatus;
        task.stopMessage = finalMessage;
        message = "canceled".equals(finalStatus) ? "正在停止下载…" : finalMessage;
        if (task.worker != null) task.worker.interrupt();
        HttpURLConnection connection = task.connection;
        if (connection != null) {
            new Thread(() -> {
                try {
                    connection.disconnect();
                } catch (RuntimeException ignored) {
                    // The worker also closes the connection and enforces network timeouts.
                }
            }, "stop-app-update").start();
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        synchronized (LOCK) {
            if (active == null) {
                stopSelf(startId);
                return START_NOT_STICKY;
            }
            if (intent == null || !active.id.equals(intent.getIdentifier())) return START_NOT_STICKY;
            if (CANCEL_ACTION.equals(intent.getAction())) {
                stop(active, "canceled", "已停止下载更新。");
                return START_NOT_STICKY;
            }
            if (running != null) return START_NOT_STICKY;
            Transfer task = active;
            try {
                NotificationManager manager = getSystemService(NotificationManager.class);
                manager.createNotificationChannel(new NotificationChannel(CHANNEL, "应用更新", NotificationManager.IMPORTANCE_LOW));
                startForeground(PROGRESS_NOTIFICATION, progressNotification(task));
                manager.cancel(RESULT_NOTIFICATION);
            } catch (RuntimeException error) {
                finish(task, "error", "无法开始下载更新，请回到应用后重试。");
                return START_NOT_STICKY;
            }
            running = task;
            task.worker = new Thread(() -> download(task), "app-update-download");
            task.worker.start();
            return START_NOT_STICKY;
        }
    }

    @Override
    public void onTimeout(int startId, int fgsType) {
        synchronized (LOCK) {
            stop(running, "error", "更新下载超时，可以重试。");
            stopSelf();
        }
    }

    @Override
    public void onDestroy() {
        synchronized (LOCK) {
            stop(running, "error", INTERRUPTED);
        }
        super.onDestroy();
    }

    private void download(Transfer task) {
        File work = workFile(this);
        String failure = null;
        try {
            checkRunning(task);
            requireDirectory(work.getParentFile());
            if (work.getParentFile().getUsableSpace() < task.release.size) {
                throw new UpdateFailure("存储空间不足，无法下载更新包。");
            }
            transfer(task, work);
            reportProgress(task, true);
            checkRunning(task);
            try {
                AppUpdateInstaller.verify(this, work, task.release.versionName);
            } catch (IOException error) {
                throw new UpdateFailure(error.getMessage());
            }
            requireDirectory(readyDirectory(this));
        } catch (UpdateFailure error) {
            failure = error.getMessage();
        } catch (IOException | RuntimeException error) {
            failure = DOWNLOAD_ERROR;
        }

        synchronized (LOCK) {
            if (task.stopMessage != null) {
                work.delete();
                finish(task, task.stopStatus, task.stopMessage);
                return;
            }
            if (failure == null) {
                File apk = new File(readyDirectory(this), AppUpdates.apkFilename(task.release.versionName));
                try {
                    Files.move(work.toPath(), apk.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                    cleanReadyFiles(this, apk);
                    finish(task, "ready", "下载完成，可以安装更新。");
                    return;
                } catch (IOException | RuntimeException error) {
                    failure = "无法保存已校验的更新包，请重试或手动下载。";
                }
            }
            work.delete();
            finish(task, "error", failure);
        }
    }

    private static void requireDirectory(File directory) throws IOException {
        if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("Cannot create update directory");
    }

    private void transfer(Transfer task, File work) throws IOException {
        URL url = new URL(task.release.downloadUrl);
        for (int redirects = 0; redirects <= MAX_REDIRECTS; redirects++) {
            HttpsURLConnection connection = (HttpsURLConnection) url.openConnection();
            task.connection = connection;
            try {
                checkRunning(task);
                connection.setInstanceFollowRedirects(false);
                connection.setConnectTimeout(15_000);
                connection.setReadTimeout(25_000);
                connection.setRequestProperty("User-Agent", "VideoDownloaderAndroid");
                connection.setRequestProperty("Accept-Encoding", "identity");
                int code = connection.getResponseCode();
                checkRunning(task);
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String location = connection.getHeaderField("Location");
                    if (location == null) break;
                    url = new URL(url, location);
                    if (!isAssetUrl(url)) break;
                    continue;
                }
                if (code != HttpURLConnection.HTTP_OK) {
                    throw new UpdateFailure("GitHub 暂时无法提供这个更新包，请重试或手动下载。");
                }
                long contentLength = connection.getContentLengthLong();
                if (contentLength >= 0 && contentLength != task.release.size) {
                    throw new UpdateFailure("更新包大小与发布信息不一致。");
                }
                receive(task, connection, work);
                return;
            } finally {
                task.connection = null;
                connection.disconnect();
            }
        }
        throw new UpdateFailure("GitHub 返回了无效的下载地址，请重试或手动下载。");
    }

    private static boolean isAssetUrl(URL url) {
        if (!"https".equals(url.getProtocol()) || url.getUserInfo() != null
                || url.getPort() != -1 && url.getPort() != 443 || url.getRef() != null
                || !url.getPath().startsWith("/github-production-release-asset")) return false;
        String host = url.getHost();
        return "release-assets.githubusercontent.com".equalsIgnoreCase(host)
                || "objects.githubusercontent.com".equalsIgnoreCase(host)
                || "github-releases.githubusercontent.com".equalsIgnoreCase(host);
    }

    private void receive(Transfer task, HttpsURLConnection connection, File work) throws IOException {
        MessageDigest digest = task.release.sha256.isEmpty() ? null : sha256();
        long lastProgress = SystemClock.elapsedRealtime();
        byte[] buffer = new byte[64 * 1024];
        try (InputStream input = connection.getInputStream(); FileOutputStream output = new FileOutputStream(work)) {
            while (true) {
                checkRunning(task);
                int count = input.read(buffer);
                if (count < 0) break;
                if (task.received + count > task.release.size) {
                    throw new UpdateFailure("更新包大小超过发布信息中的大小。");
                }
                output.write(buffer, 0, count);
                if (digest != null) digest.update(buffer, 0, count);
                task.received += count;
                long now = SystemClock.elapsedRealtime();
                if (now - lastProgress >= 1000L) {
                    reportProgress(task, false);
                    lastProgress = now;
                }
            }
            if (task.received != task.release.size) throw new UpdateFailure("更新包下载不完整，请重试。");
            if (digest != null && !task.release.sha256.equals(hex(digest.digest()))) {
                throw new UpdateFailure("更新包 SHA-256 校验未通过，请重试或手动下载。");
            }
            output.getFD().sync();
        }
    }

    private static void checkRunning(Transfer task) throws IOException {
        if (task.stopMessage != null) throw new IOException("Update stopped");
    }

    private static MessageDigest sha256() throws IOException {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException error) {
            throw new IOException(error);
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder result = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) {
            result.append(Character.forDigit((value >>> 4) & 15, 16));
            result.append(Character.forDigit(value & 15, 16));
        }
        return result.toString();
    }

    private void reportProgress(Transfer task, boolean verifying) {
        synchronized (LOCK) {
            if (task.stopMessage != null) return;
            received = task.received;
            status = verifying ? "verifying" : "downloading";
            message = verifying ? "正在校验更新包…" : "正在下载更新…";
            notify(PROGRESS_NOTIFICATION, progressNotification(task));
        }
    }

    private void finish(Transfer task, String finalStatus, String finalMessage) {
        if (active != task) return;
        active = null;
        running = null;
        received = task.received;
        status = finalStatus;
        message = finalMessage;
        save(this);
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
        if ("ready".equals(status) || "error".equals(status)) {
            notify(RESULT_NOTIFICATION, notification(android.R.drawable.stat_sys_download_done)
                    .setContentTitle("应用更新 " + release.versionName).setContentText(message)
                    .setAutoCancel(true).build());
        }
    }

    private void notify(int id, Notification notification) {
        try {
            getSystemService(NotificationManager.class).notify(id, notification);
        } catch (RuntimeException ignored) {
            // The update remains visible in the app if notifications are unavailable.
        }
    }

    private Notification progressNotification(Transfer task) {
        PendingIntent cancel = PendingIntent.getService(this, PROGRESS_NOTIFICATION,
                new Intent(this, AppUpdateDownload.class).setAction(CANCEL_ACTION).setIdentifier(task.id),
                PendingIntent.FLAG_IMMUTABLE);
        boolean verifying = "verifying".equals(status);
        String detail = received == 0 || verifying ? message
                : Formatter.formatShortFileSize(this, received) + " / " + Formatter.formatShortFileSize(this, task.release.size);
        return notification(android.R.drawable.stat_sys_download)
                .setContentTitle("下载更新 " + task.release.versionName).setContentText(detail)
                .setProgress(100, (int) (100L * received / task.release.size), received == 0 || verifying)
                .addAction(new Notification.Action.Builder(null, "停止下载", cancel).build())
                .setOnlyAlertOnce(true).setOngoing(true).build();
    }

    private Notification.Builder notification(int icon) {
        Intent intent = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra("show_app_update", true);
        PendingIntent open = PendingIntent.getActivity(this, PROGRESS_NOTIFICATION, intent,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return new Notification.Builder(this, CHANNEL).setSmallIcon(icon).setContentIntent(open);
    }

    private static final class UpdateFailure extends IOException {
        UpdateFailure(String message) {
            super(message);
        }
    }
}
