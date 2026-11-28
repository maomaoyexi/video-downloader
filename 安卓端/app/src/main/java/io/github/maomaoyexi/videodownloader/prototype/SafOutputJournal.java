package io.github.maomaoyexi.videodownloader.prototype;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

final class SafOutputJournal {
    private static final String TAG = "DownloadDestination";
    private static final String FOLDER = "pending-saf-outputs";
    private static final String UUID_PATTERN = "[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}";
    private static final Object LOCK = new Object();
    private static final Set<String> WRITING = new HashSet<>();
    private static volatile boolean recoveryFinished;

    private final File file;
    private final DownloadDestination.HistoryTarget history;
    private final Uri directory;
    private final int count;
    private final List<Published> published;

    private static final class Published {
        final Uri uri;
        final String name;
        final String mime;
        final DownloadHistory.Identity identity;

        Published(Uri uri, String name, String mime, DownloadHistory.Identity identity) {
            this.uri = uri;
            this.name = name;
            this.mime = mime;
            this.identity = identity;
        }
    }

    private SafOutputJournal(File file, DownloadDestination.HistoryTarget history, Uri directory, int count,
                             List<Published> published) {
        this.file = file;
        this.history = history;
        this.directory = directory;
        this.count = count;
        this.published = published;
    }

    static SafOutputJournal begin(Context context, DownloadDestination.HistoryTarget history,
                                  Uri directory, int count) throws IOException {
        if (!history.jobId.matches(UUID_PATTERN)) throw new IOException("无法识别要保存的下载任务。");
        File folder = new File(context.getNoBackupFilesDir(), FOLDER);
        Files.createDirectories(folder.toPath());
        File file = new File(folder, history.jobId + "_" + UUID.randomUUID() + ".json");
        SafOutputJournal journal = new SafOutputJournal(file, history, directory, count, new ArrayList<>());
        synchronized (LOCK) {
            WRITING.add(file.getName());
        }
        try {
            journal.write();
            return journal;
        } catch (IOException | RuntimeException error) {
            journal.close();
            throw error;
        }
    }

    String stagingName(int index, String displayName) {
        int dot = displayName.lastIndexOf('.');
        String suffix = dot > 0 ? displayName.substring(dot) : "";
        if (!suffix.matches("\\.[A-Za-z0-9]{1,10}")) suffix = "";
        return marker(index) + suffix;
    }

    void checkStagedDocument(ContentResolver resolver, Uri document, int index) throws IOException {
        try (Cursor children = children(resolver)) {
            while (children.moveToNext()) {
                if (isStagedRow(children, index) && DocumentsContract.getDocumentId(document).equals(children.getString(0))) {
                    if (!children.isNull(3) && (children.getLong(3) & Document.FLAG_SUPPORTS_RENAME) == 0) {
                        throw new DownloadDestination.SaveError("所选目录不支持重命名文件，请选择其他目录。");
                    }
                    return;
                }
            }
        }
        throw new DownloadDestination.SaveError("无法确认所选目录中创建的临时文件。");
    }

    List<String> availableNames(ContentResolver resolver, List<DownloadDestination.Output> outputs) throws IOException {
        Set<String> namesInUse = new HashSet<>();
        try (Cursor children = children(resolver)) {
            while (children.moveToNext()) {
                String name = children.getString(1);
                if (name != null) namesInUse.add(comparisonName(name));
            }
        }
        List<String> available = new ArrayList<>(outputs.size());
        for (DownloadDestination.Output output : outputs) {
            String displayName = output.displayName;
            int dot = displayName.lastIndexOf('.');
            String base = dot > 0 ? displayName.substring(0, dot) : displayName;
            String extension = dot > 0 ? displayName.substring(dot) : "";
            String name = displayName;
            for (int i = 1; !namesInUse.add(comparisonName(name)); i++) {
                name = base + " (" + i + ")" + extension;
            }
            available.add(name);
        }
        return available;
    }

    private static String comparisonName(String name) {
        return Normalizer.normalize(name, Normalizer.Form.NFC).toLowerCase(Locale.ROOT);
    }

    String publishedName(ContentResolver resolver, Uri document, int index, String fallback, long size) throws IOException {
        try (Cursor row = resolver.query(document, new String[]{Document.COLUMN_DOCUMENT_ID,
                Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE}, null, null, null)) {
            if (!completeQuery(row) || !row.moveToFirst()) return fallback;
            if (!DocumentsContract.getDocumentId(document).equals(row.getString(0)) || isStagingName(row.getString(1), index)
                    || Document.MIME_TYPE_DIR.equals(row.getString(2))
                    || (!row.isNull(3) && row.getLong(3) != size)) {
                throw new DownloadDestination.SaveError("无法确认文件已完整保存到自选下载目录。");
            }
            String name = row.getString(1);
            return name == null || name.isEmpty() ? fallback : name;
        }
    }

    void published(Uri document, String name, String mime, DownloadHistory.Identity identity) {
        published.add(new Published(document, name, mime, identity));
        try {
            write();
        } catch (IOException error) {
            // The provider already published a complete file. The caller can still checkpoint it.
            Log.w(TAG, "Could not update the SAF publication journal");
        }
    }

    void complete() {
        try {
            Files.deleteIfExists(file.toPath());
        } catch (IOException | RuntimeException error) {
            Log.w(TAG, "Could not complete the SAF publication journal");
        }
    }

    void rollback(Context context) {
        try {
            if (discardStagedFiles(context) && published.isEmpty()) complete();
        } catch (IOException | RuntimeException error) {
            // Keep the journal for recovery when the provider next becomes available.
            Log.w(TAG, "Could not recover an unfinished SAF output");
        }
    }

    void close() {
        synchronized (LOCK) {
            WRITING.remove(file.getName());
        }
    }

    static void recover(Context context) throws IOException {
        try {
            recoverJournalDrafts(context);
            List<SafOutputJournal> pending = new ArrayList<>();
            for (File file : journals(context)) {
                synchronized (LOCK) {
                    if (WRITING.contains(file.getName())) continue;
                }
                try {
                    pending.add(read(file));
                } catch (IOException | RuntimeException error) {
                    Log.w(TAG, "Could not read an unfinished SAF output");
                }
            }
            pending.sort(Comparator.comparing(journal -> journal.history.isAttachment()));
            for (SafOutputJournal journal : pending) {
                try {
                    journal.recoverOne(context);
                } catch (IOException | RuntimeException error) {
                    Log.w(TAG, "Could not recover an unfinished SAF output");
                }
            }
        } finally {
            recoveryFinished = true;
        }
    }

    static boolean isRecovering(Context context, String jobId) {
        if (recoveryFinished || jobId == null || !jobId.matches(UUID_PATTERN)) return false;
        File[] files = new File(context.getNoBackupFilesDir(), FOLDER).listFiles(
                (parent, name) -> name.startsWith(jobId + "_") && name.endsWith(".json"));
        return files != null && files.length > 0;
    }

    private void recoverOne(Context context) throws IOException {
        List<Uri> files = new ArrayList<>(published.size());
        for (Published entry : published) files.add(entry.uri);
        if (published.size() == count && DownloadHistory.containsOutputs(context, history.jobId, files)) {
            completeRecoveredPublication(context);
            return;
        }
        if (!discardStagedFiles(context)) return;
        if (published.isEmpty()) {
            complete();
            return;
        }
        if (published.size() == count && recoverHistory(context)) {
            if (DownloadHistory.containsOutputs(context, history.jobId, files)) completeRecoveredPublication(context);
            else complete();
        }
    }

    private void completeRecoveredPublication(Context context) {
        if (history.resumeId == null || DownloadService.finishRecoveredResume(context, history.resumeId)) complete();
    }

    private boolean recoverHistory(Context context) throws IOException {
        ContentResolver resolver = context.getContentResolver();
        for (Published entry : published) {
            if (entry.identity == null) return false;
            try (Cursor row = resolver.query(entry.uri, new String[] {Document.COLUMN_DOCUMENT_ID,
                    Document.COLUMN_DISPLAY_NAME, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED}, null, null, null)) {
                if (!completeQuery(row)) return false;
                if (!row.moveToFirst() || !DocumentsContract.getDocumentId(entry.uri).equals(row.getString(0))
                        || !entry.name.equals(row.getString(1)) || row.isNull(2) || row.isNull(3)
                        || !entry.identity.matchesMetadata(row.getLong(2), row.getLong(3))) return true;
            }
            try (InputStream input = resolver.openInputStream(entry.uri)) {
                if (!entry.identity.matchesContents(input)) return true;
            }
        }
        Published main = published.get(0);
        if (history.isAttachment()) {
            return DownloadHistory.appendAttachment(context, history.jobId,
                    new DownloadHistory.Attachment(main.uri, directory, main.name, main.mime, main.identity));
        }
        Published audio = count == 2 ? published.get(1) : null;
        return DownloadHistory.restoreCompleted(context, history.jobId, history.title, history.platform,
                main.uri, audio == null ? null : audio.uri, history.outputMode, directory, history.authorFolder,
                main.name, audio == null ? null : audio.name, main.identity, audio == null ? null : audio.identity);
    }

    static Set<Uri> referencedTrees(Context context) throws IOException {
        Set<Uri> trees = new HashSet<>();
        for (File file : journals(context)) {
            try {
                trees.add(DownloadDestination.documentTree(read(file).directory));
            } catch (IOException error) {
                if (Files.notExists(file.toPath())) continue;
                throw error;
            }
        }
        return trees;
    }

    private String marker(int index) {
        return "mvd-incomplete-" + file.getName().substring(37, 73) + "-" + index + ".part";
    }

    private boolean isStagedRow(Cursor row, int index) {
        String mime = row.getString(2);
        return mime != null && !Document.MIME_TYPE_DIR.equals(mime) && isStagingName(row.getString(1), index);
    }

    private boolean isStagingName(String name, int index) {
        String marker = marker(index);
        return name != null && (name.equals(marker) || name.startsWith(marker + "."));
    }

    private Cursor children(ContentResolver resolver) throws IOException {
        Uri list = DocumentsContract.buildChildDocumentsUriUsingTree(directory, DocumentsContract.getDocumentId(directory));
        Cursor children = resolver.query(list, new String[] {Document.COLUMN_DOCUMENT_ID,
                Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_FLAGS}, null, null, null);
        if (completeQuery(children)) return children;
        if (children != null) children.close();
        throw new IOException("无法读取自选下载目录的文件列表。");
    }

    private static boolean completeQuery(Cursor rows) {
        if (rows == null) return false;
        Bundle extras = rows.getExtras();
        return extras == null || (!extras.getBoolean(DocumentsContract.EXTRA_LOADING)
                && !extras.containsKey(DocumentsContract.EXTRA_ERROR));
    }

    private boolean discardStagedFiles(Context context) throws IOException {
        ContentResolver resolver = context.getContentResolver();
        List<Uri> staged = new ArrayList<>();
        Uri tree = DownloadDestination.documentTree(directory);
        if (!DownloadDestination.hasWriteAccess(context, tree)) return false;
        try (Cursor children = children(resolver)) {
            while (children.moveToNext()) {
                String id = children.getString(0);
                if (id == null || id.isEmpty()) continue;
                for (int i = 0; i < count; i++) {
                    if (!isStagedRow(children, i)) continue;
                    Uri document = DocumentsContract.buildDocumentUriUsingTree(tree, id);
                    if (!directory.equals(document) && !isPublished(document)) staged.add(document);
                    break;
                }
            }
        }
        boolean cleared = true;
        for (Uri document : staged) {
            // A provider may keep the same URI across a rename. Recheck the temporary name before deletion.
            try (Cursor row = resolver.query(document, new String[] {Document.COLUMN_DOCUMENT_ID,
                    Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE}, null, null, null)) {
                if (!completeQuery(row)) {
                    cleared = false;
                    continue;
                }
                if (!row.moveToFirst()) continue;
                for (int i = 0; i < count; i++) {
                    if (isStagedRow(row, i) && DocumentsContract.getDocumentId(document).equals(row.getString(0))) {
                        if (!DocumentsContract.deleteDocument(resolver, document)) cleared = false;
                        break;
                    }
                }
            }
        }
        return cleared;
    }

    private boolean isPublished(Uri document) {
        for (Published entry : published) {
            if (entry.uri.equals(document)) return true;
        }
        return false;
    }

    private static File[] journals(Context context) throws IOException {
        File folder = new File(context.getNoBackupFilesDir(), FOLDER);
        if (Files.notExists(folder.toPath())) return new File[0];
        File[] files = folder.listFiles((parent, name) -> name.matches(UUID_PATTERN + "_" + UUID_PATTERN + "\\.json"));
        if (files == null) throw new IOException("无法读取下载保存记录。");
        return files;
    }

    private static void recoverJournalDrafts(Context context) {
        File[] files = new File(context.getNoBackupFilesDir(), FOLDER).listFiles(
                (parent, name) -> name.matches(UUID_PATTERN + "_" + UUID_PATTERN + "\\.json\\.new"));
        if (files == null) return;
        for (File staging : files) {
            String name = staging.getName();
            String finalName = name.substring(0, name.length() - 4);
            synchronized (LOCK) {
                if (WRITING.contains(finalName)) continue;
            }
            File journal = new File(staging.getParentFile(), finalName);
            try {
                if (Files.exists(journal.toPath())) {
                    // A complete draft can describe a rename that finished before the atomic journal replacement.
                    SafOutputJournal original = read(journal);
                    SafOutputJournal draft = read(staging);
                    if (original.directory.equals(draft.directory) && original.count == draft.count
                            && original.published.size() < draft.published.size()) {
                        Files.move(staging.toPath(), journal.toPath(), StandardCopyOption.ATOMIC_MOVE,
                                StandardCopyOption.REPLACE_EXISTING);
                        continue;
                    }
                }
                Files.deleteIfExists(staging.toPath());
            } catch (IOException | RuntimeException error) {
                Log.w(TAG, "Could not recover a SAF journal draft");
            }
        }
    }

    private static SafOutputJournal read(File file) throws IOException {
        try {
            JSONObject data = new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
            Uri directory = Uri.parse(data.getString("directory"));
            Uri tree = DownloadDestination.documentTree(directory);
            int count = data.getInt("count");
            JSONArray outputs = data.getJSONArray("published");
            if (tree == null || count < 1 || count > 2 || outputs.length() > count) throw new IOException();
            List<Published> published = new ArrayList<>(outputs.length());
            for (int i = 0; i < outputs.length(); i++) {
                JSONObject entry = outputs.getJSONObject(i);
                Uri document = Uri.parse(entry.getString("uri"));
                if (directory.equals(document) || !tree.equals(DownloadDestination.documentTree(document))) {
                    throw new IOException();
                }
                published.add(new Published(document, entry.getString("name"), entry.getString("mime"),
                        DownloadHistory.Identity.fromJson(entry.optJSONObject("identity"))));
            }
            DownloadDestination.HistoryTarget target = new DownloadDestination.HistoryTarget(
                    file.getName().substring(0, 36), data.optString("title", null),
                    data.optString("platform", null), data.optString("outputMode", null), data.optString("authorFolder", null),
                    data.optString("resumeId", null));
            if (target.resumeId != null && !target.resumeId.matches(UUID_PATTERN)) throw new IOException();
            return new SafOutputJournal(file, target, directory, count, published);
        } catch (JSONException error) {
            throw new IOException("无法读取下载保存记录。", error);
        }
    }

    private void write() throws IOException {
        File staging = new File(file.getParentFile(), file.getName() + ".new");
        try {
            JSONArray outputs = new JSONArray();
            for (Published entry : published) {
                JSONObject output = new JSONObject().put("uri", entry.uri.toString())
                        .put("name", entry.name).put("mime", entry.mime);
                if (entry.identity != null) output.put("identity", entry.identity.toJson());
                outputs.put(output);
            }
            byte[] bytes = new JSONObject().put("directory", directory.toString()).put("count", count)
                    .put("title", history.title).put("platform", history.platform).put("outputMode", history.outputMode)
                    .put("authorFolder", history.authorFolder).put("resumeId", history.resumeId).put("published", outputs)
                    .toString().getBytes(StandardCharsets.UTF_8);
            try (FileOutputStream stream = new FileOutputStream(staging)) {
                stream.write(bytes);
                stream.getFD().sync();
            }
            Files.move(staging.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (JSONException error) {
            throw new IOException("无法保存下载写入记录。", error);
        } finally {
            Files.deleteIfExists(staging.toPath());
        }
    }
}
