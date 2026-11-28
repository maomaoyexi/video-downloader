package io.github.maomaoyexi.videodownloader.prototype;

import android.content.ContentResolver;
import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.MediaStore;
import android.util.AtomicFile;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Records completed copies before their MediaStore rows become public. */
final class MediaOutputJournal implements AutoCloseable {
    private static final String TAG = "MediaOutputJournal";
    private static final String FOLDER = "pending-media-outputs";
    private static final String ID = "[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}";
    private static final String JOURNAL = ID + "_" + ID + "\\.json";
    private static final Set<String> WRITING = new HashSet<>();
    private static final String[] PROJECTION = {
            MediaStore.Downloads._ID, MediaStore.Downloads.OWNER_PACKAGE_NAME, MediaStore.Downloads.IS_PENDING,
            MediaStore.Downloads.DISPLAY_NAME, MediaStore.Downloads.MIME_TYPE, MediaStore.Downloads.SIZE
    };

    static final class Output {
        final Uri uri;
        final String fallbackName;
        final String mime;
        final long bytes;

        Output(Uri uri, String fallbackName, String mime, long bytes) {
            this.uri = uri;
            this.fallbackName = fallbackName;
            this.mime = mime;
            this.bytes = bytes;
        }

        private JSONObject toJson() throws JSONException {
            return new JSONObject().put("uri", uri.toString()).put("name", fallbackName)
                    .put("mime", mime).put("bytes", bytes);
        }

        private static Output fromJson(JSONObject value) throws JSONException {
            return new Output(Uri.parse(value.getString("uri")), value.getString("name"),
                    value.getString("mime"), value.getLong("bytes"));
        }
    }

    private final AtomicFile file;
    private final DownloadDestination.HistoryTarget history;
    private final Output primary;
    private final Output companion;

    private MediaOutputJournal(File file, DownloadDestination.HistoryTarget history, Output primary, Output companion)
            throws IOException {
        if (!history.jobId.matches(ID) || (history.resumeId != null && !history.resumeId.matches(ID))
                || !valid(primary) || (companion != null && (!valid(companion) || primary.uri.equals(companion.uri)))
                || (history.isAttachment() && companion != null)) {
            throw new IOException("无法识别要保存的下载文件。");
        }
        this.file = new AtomicFile(file);
        this.history = history;
        this.primary = primary;
        this.companion = companion;
    }

    static MediaOutputJournal begin(Context context, DownloadDestination.HistoryTarget history, Output primary,
                                    Output companion) throws IOException {
        File folder = folder(context);
        Files.createDirectories(folder.toPath());
        File path = new File(folder, history.jobId + "_" + UUID.randomUUID() + ".json");
        MediaOutputJournal journal = new MediaOutputJournal(path, history, primary, companion);
        synchronized (WRITING) {
            WRITING.add(path.getName());
        }
        try {
            journal.write();
            return journal;
        } catch (IOException | RuntimeException error) {
            journal.close();
            throw error;
        }
    }

    void complete() {
        file.delete();
    }

    @Override
    public void close() {
        synchronized (WRITING) {
            WRITING.remove(file.getBaseFile().getName());
        }
    }

    static void recover(Context context) {
        File[] files = folder(context).listFiles((directory, name) ->
                name.matches(JOURNAL + "(?:\\.new|\\.bak)?"));
        if (files == null) return;
        List<MediaOutputJournal> journals = new ArrayList<>();
        Set<File> paths = new HashSet<>();
        for (File entry : files) {
            String name = entry.getName();
            int suffix = name.lastIndexOf('.');
            if (!name.endsWith(".json")) name = name.substring(0, suffix);
            File base = new File(entry.getParentFile(), name);
            synchronized (WRITING) {
                if (WRITING.contains(name) || !paths.add(base)) continue;
            }
            try {
                if (!base.isFile() && !new File(base + ".bak").isFile()) {
                    // Publication cannot begin before the first journal write is committed.
                    new AtomicFile(base).delete();
                    continue;
                }
                journals.add(read(base));
            } catch (IOException | RuntimeException error) {
                Log.w(TAG, "Could not read a MediaStore publication");
            }
        }
        journals.sort(Comparator.comparing(journal -> journal.history.isAttachment()));
        for (MediaOutputJournal journal : journals) {
            try {
                journal.recoverOne(context);
            } catch (IOException | RuntimeException error) {
                Log.w(TAG, "Could not recover a MediaStore publication");
            }
        }
    }

    private void recoverOne(Context context) throws IOException {
        List<Uri> uris = companion == null ? Collections.singletonList(primary.uri) : Arrays.asList(primary.uri, companion.uri);
        if (DownloadHistory.containsOutputs(context, history.jobId, uris)) {
            finish(context);
            return;
        }
        Published main = published(context, primary);
        Published audio = companion == null ? null : published(context, companion);
        if (main == null || (companion != null && audio == null)) {
            // A complete batch was never published, or one of its files has been removed.
            boolean cleanup = deletePending(context, primary.uri);
            if (companion != null) cleanup = deletePending(context, companion.uri) && cleanup;
            if (cleanup) complete();
            return;
        }
        boolean stored = history.isAttachment()
                ? DownloadHistory.appendAttachment(context, history.jobId,
                        new DownloadHistory.Attachment(primary.uri, null, main.name, main.mime))
                : DownloadHistory.restoreCompleted(context, history.jobId, history.title, history.platform,
                        primary.uri, companion == null ? null : companion.uri, history.outputMode, null,
                        history.authorFolder, main.name, audio == null ? null : audio.name, null, null);
        if (stored && DownloadHistory.containsOutputs(context, history.jobId, uris)) finish(context);
    }

    private void finish(Context context) {
        if (DownloadService.finishRecoveredResume(context, history.resumeId)) complete();
    }

    private static final class Published {
        final String name;
        final String mime;

        Published(String name, String mime) {
            this.name = name;
            this.mime = mime;
        }
    }

    private static Published published(Context context, Output output) throws IOException {
        ContentResolver resolver = context.getContentResolver();
        String name;
        String mime;
        long indexedSize;
        try (Cursor row = queryIncludingPending(resolver, output.uri)) {
            if (row == null) throw new IOException("无法读取下载文件。");
            if (!row.moveToFirst() || row.getLong(0) != downloadId(output.uri)
                    || !context.getPackageName().equals(row.getString(1))) return null;
            if (row.isNull(2)) throw new IOException("无法确认下载文件的发布状态。");
            if (row.getInt(2) != 0) return null;
            name = row.getString(3);
            mime = row.getString(4);
            indexedSize = row.isNull(5) ? -1 : row.getLong(5);
        }
        try (AssetFileDescriptor descriptor = resolver.openAssetFileDescriptor(output.uri, "r")) {
            if (descriptor == null) throw new IOException("无法打开已发布的下载文件。");
            long bytes = descriptor.getLength();
            if (bytes < 0) bytes = indexedSize;
            if (bytes < 0) throw new IOException("无法确认已发布的下载文件大小。");
            if (bytes != output.bytes) return null;
        }
        return new Published(name == null || name.isEmpty() ? output.fallbackName : name,
                mime == null || mime.isEmpty() ? output.mime : mime);
    }

    @SuppressWarnings("deprecation")
    private static Cursor queryIncludingPending(ContentResolver resolver, Uri uri) {
        if (Build.VERSION.SDK_INT >= 30) {
            Bundle query = new Bundle();
            query.putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE);
            query.putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_EXCLUDE);
            return resolver.query(uri, PROJECTION, query, null);
        }
        return resolver.query(MediaStore.setIncludePending(uri), PROJECTION, null, null, null);
    }

    static void discardPending(Context context, Uri uri) {
        if (uri != null && !deletePending(context, uri)) Log.w(TAG, "Could not discard a pending download");
    }

    private static boolean deletePending(Context context, Uri uri) {
        if (downloadId(uri) < 0) return false;
        try {
            // Check the status as part of the deletion so publication racing this call wins.
            context.getContentResolver().delete(uri, MediaStore.Downloads.IS_PENDING + "=? AND "
                    + MediaStore.Downloads.OWNER_PACKAGE_NAME + "=?", new String[]{"1", context.getPackageName()});
            return true;
        } catch (RuntimeException error) {
            // An unpublished MediaStore item remains hidden and is eligible for expiration.
            return false;
        }
    }

    private static boolean valid(Output output) {
        return output != null && downloadId(output.uri) >= 0 && output.bytes > 0
                && output.fallbackName != null && !output.fallbackName.isEmpty()
                && output.mime != null && !output.mime.isEmpty();
    }

    private static long downloadId(Uri uri) {
        if (uri == null || !"content".equals(uri.getScheme()) || !MediaStore.AUTHORITY.equals(uri.getAuthority())
                || uri.getQuery() != null || uri.getFragment() != null) return -1;
        List<String> segments = uri.getPathSegments();
        if (segments.size() != 3 || !"downloads".equals(segments.get(1))
                || (!MediaStore.VOLUME_EXTERNAL.equals(segments.get(0))
                    && !MediaStore.VOLUME_EXTERNAL_PRIMARY.equals(segments.get(0)))) return -1;
        try {
            return Long.parseLong(segments.get(2));
        } catch (NumberFormatException error) {
            return -1;
        }
    }

    private static File folder(Context context) {
        return new File(context.getNoBackupFilesDir(), FOLDER);
    }

    private static MediaOutputJournal read(File base) throws IOException {
        try {
            AtomicFile file = new AtomicFile(base);
            JSONObject data = new JSONObject(new String(file.readFully(), StandardCharsets.UTF_8));
            JSONArray outputs = data.getJSONArray("files");
            if (outputs.length() < 1 || outputs.length() > 2) throw new IOException("无法读取下载保存记录。");
            DownloadDestination.HistoryTarget history = new DownloadDestination.HistoryTarget(
                    base.getName().substring(0, 36), data.optString("title", null), data.optString("platform", null),
                    data.optString("outputMode", null), data.optString("author", null), data.optString("resumeId", null));
            return new MediaOutputJournal(base, history, Output.fromJson(outputs.getJSONObject(0)),
                    outputs.length() == 2 ? Output.fromJson(outputs.getJSONObject(1)) : null);
        } catch (JSONException error) {
            throw new IOException("无法读取下载保存记录。", error);
        }
    }

    private void write() throws IOException {
        byte[] bytes;
        try {
            JSONArray outputs = new JSONArray().put(primary.toJson());
            if (companion != null) outputs.put(companion.toJson());
            bytes = new JSONObject().put("title", history.title).put("platform", history.platform)
                    .put("outputMode", history.outputMode).put("author", history.authorFolder)
                    .put("resumeId", history.resumeId).put("files", outputs).toString().getBytes(StandardCharsets.UTF_8);
        } catch (JSONException error) {
            throw new IOException("无法保存下载写入记录。", error);
        }
        FileOutputStream stream = file.startWrite();
        try {
            stream.write(bytes);
            stream.getFD().sync();
        } catch (IOException | RuntimeException error) {
            file.failWrite(stream);
            throw error;
        }
        file.finishWrite(stream);
        // AtomicFile reports a failed rename via the log. Confirm the journal before publishing.
        if (!Arrays.equals(bytes, file.readFully())) throw new IOException("无法确认下载写入记录已保存。");
    }
}
