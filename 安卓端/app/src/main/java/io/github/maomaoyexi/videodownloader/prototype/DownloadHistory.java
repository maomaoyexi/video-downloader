package io.github.maomaoyexi.videodownloader.prototype;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import android.provider.MediaStore;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

final class DownloadHistory {
    private static final Object LOCK = new Object();
    private static final Object DELETE_LOCK = new Object();
    private static final String FILE_NAME = "download-history.json";
    private static final int LIMIT = 200;
    private static final String VIDEO_URI = "videoUri";
    private static final String AUDIO_URI = "audioUri";
    private static final String DIRECTORY_URI = "directoryUri";
    private static final String MAIN_NAME = "mainName";
    private static final String AUDIO_NAME = "audioName";
    private static final String MAIN_IDENTITY = "mainIdentity";
    private static final String AUDIO_IDENTITY = "audioIdentity";
    private static final String ATTACHMENTS = "attachments";
    private static final String ATTACHMENT_URI = "uri";
    private static final String ATTACHMENT_NAME = "name";
    private static final String ATTACHMENT_MIME = "mimeType";
    private static final String ATTACHMENT_IDENTITY = "identity";
    static final String SUBTITLE_MIME = "application/x-subrip";
    private static final String EXTERNAL_STORAGE_DOCUMENTS = "com.android.externalstorage.documents";
    private static final String FILE_ERROR = "无法核实或删除下载文件。请检查文件位置和目录授权后重试。";
    private static final String FILE_UNVERIFIED = "无法确认这是原始下载文件，请关闭同时删除本地文件后再删除记录。";
    private static final String FILE_CHANGED = "下载文件已被替换或修改，已保留文件。可关闭同时删除本地文件后删除记录。";
    private static final String[] PUBLIC_FIELDS = {"id", "title", "platform", "finishedAt", "status", "audioOnly"};
    private static volatile int revision;

    enum Status {
        COMPLETED("completed"), FAILED("failed"), CANCELED("canceled");

        final String id;

        Status(String id) {
            this.id = id;
        }
    }

    private DownloadHistory() {}

    static final class Identity {
        private final long size;
        private final long modifiedAt;
        private final byte[] sha256;

        Identity(long size, long modifiedAt, byte[] sha256) {
            this.size = size;
            this.modifiedAt = modifiedAt;
            this.sha256 = sha256.clone();
        }

        boolean matchesMetadata(long size, long modifiedAt) {
            return this.size == size && this.modifiedAt == modifiedAt;
        }

        boolean matchesContents(InputStream input) throws IOException {
            if (input == null) return false;
            MessageDigest digest;
            try {
                digest = MessageDigest.getInstance("SHA-256");
            } catch (NoSuchAlgorithmException error) {
                throw new IllegalStateException(error);
            }
            byte[] buffer = new byte[64 * 1024];
            long length = 0;
            for (int count; (count = input.read(buffer)) != -1; ) {
                length += count;
                if (length > size) return false;
                digest.update(buffer, 0, count);
            }
            return length == size && MessageDigest.isEqual(sha256, digest.digest());
        }

        JSONObject toJson() throws JSONException {
            return new JSONObject().put("size", size).put("modifiedAt", modifiedAt)
                    .put("sha256", Base64.getEncoder().encodeToString(sha256));
        }

        static Identity fromJson(JSONObject stored) {
            if (stored == null) return null;
            long size = stored.optLong("size", -1);
            long modifiedAt = stored.optLong("modifiedAt", -1);
            String checksum = stored.optString("sha256");
            if (size <= 0 || modifiedAt <= 0 || !checksum.matches("[A-Za-z0-9+/]{43}=")) return null;
            return new Identity(size, modifiedAt, Base64.getDecoder().decode(checksum));
        }
    }

    static Identity identity(Context context, Uri uri, byte[] writtenSha256, long writtenBytes) {
        if (DownloadDestination.documentTree(uri) == null || writtenSha256 == null
                || writtenSha256.length != 32 || writtenBytes <= 0) return null;
        try (Cursor row = context.getContentResolver().query(uri, new String[]{Document.COLUMN_DOCUMENT_ID,
                Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED}, null, null, null)) {
            if (!completeQuery(row) || !row.moveToFirst() || !DocumentsContract.getDocumentId(uri).equals(row.getString(0))
                    || row.isNull(1) || row.isNull(2) || writtenBytes != row.getLong(1)) return null;
            long modifiedAt = row.getLong(2);
            return modifiedAt > 0 && !row.moveToNext() ? new Identity(writtenBytes, modifiedAt, writtenSha256) : null;
        } catch (RuntimeException error) {
            return null;
        }
    }

    static final class Attachment {
        final Uri uri;
        final Uri directory;
        final String name;
        final String mimeType;
        final Identity identity;

        Attachment(Uri uri, String name, String mimeType) {
            this(uri, null, name, mimeType);
        }

        Attachment(Uri uri, Uri directory, String name, String mimeType) {
            this(uri, directory, name, mimeType, null);
        }

        Attachment(Uri uri, Uri directory, String name, String mimeType, Identity identity) {
            this.uri = uri;
            this.directory = directory;
            this.name = name;
            this.mimeType = mimeType;
            this.identity = identity;
        }

        private JSONObject toJson() throws JSONException {
            JSONObject file = new JSONObject().put(ATTACHMENT_URI, uri.toString())
                    .put(ATTACHMENT_NAME, name).put(ATTACHMENT_MIME, mimeType);
            if (directory != null) file.put(DIRECTORY_URI, directory.toString());
            if (identity != null) file.put(ATTACHMENT_IDENTITY, identity.toJson());
            return file;
        }
    }

    static boolean record(Context context, String id, String title, String platform, Status status, Uri media) {
        return record(context, id, title, platform, status, media, false);
    }

    static boolean record(Context context, String id, String title, String platform, Status status, Uri media,
                          boolean audioOnly) {
        return record(context, id, title, platform, status, media, null, audioOnly ? "audio" : "video");
    }

    static boolean record(Context context, String id, String title, String platform, Status status, Uri media,
                          Uri audio, String outputMode) {
        return record(context, id, title, platform, status, media, audio, outputMode, null);
    }

    static boolean record(Context context, String id, String title, String platform, Status status, Uri media,
                          Uri audio, String outputMode, Uri directory) {
        return record(context, id, title, platform, status, media, audio, outputMode, directory, null, null, null);
    }

    static boolean record(Context context, String id, String title, String platform, Status status, Uri media,
                          Uri audio, String outputMode, Uri directory, String authorFolder, String mainName,
                          String audioName) {
        return record(context, id, title, platform, status, media, audio, outputMode, directory, authorFolder,
                mainName, audioName, Collections.emptyList());
    }

    static boolean record(Context context, String id, String title, String platform, Status status, Uri media,
                          Uri audio, String outputMode, Uri directory, String authorFolder, String mainName,
                          String audioName, List<Attachment> attachments) {
        return record(context, id, title, platform, status, media, audio, outputMode, directory, authorFolder,
                mainName, audioName, attachments, null, null);
    }

    static boolean record(Context context, String id, String title, String platform, Status status, Uri media,
                          Uri audio, String outputMode, Uri directory, String authorFolder, String mainName,
                          String audioName, List<Attachment> attachments, Identity mainIdentity, Identity audioIdentity) {
        long finishedAt = System.currentTimeMillis();
        String mode = normalizeOutputMode(outputMode, false);
        synchronized (LOCK) {
            try {
                File target = historyFile(context);
                JSONArray previous = read(target);
                if (status != Status.COMPLETED) {
                    JSONObject existing = findRecord(previous, id);
                    if (existing != null && Status.COMPLETED.id.equals(existing.optString("status"))) return true;
                }
                JSONObject item = new JSONObject().put("id", id).put("title", title)
                        .put("platform", platform).put("finishedAt", finishedAt).put("status", status.id)
                        .put("audioOnly", "audio".equals(mode)).put("outputMode", mode);
                if (media != null) item.put(VIDEO_URI, media.toString()).put(MAIN_NAME, mainName);
                if (audio != null) item.put(AUDIO_URI, audio.toString()).put(AUDIO_NAME, audioName);
                if (mainIdentity != null) item.put(MAIN_IDENTITY, mainIdentity.toJson());
                if (audioIdentity != null) item.put(AUDIO_IDENTITY, audioIdentity.toJson());
                if (directory != null) item.put(DIRECTORY_URI, directory.toString());
                item.put("authorFolder", authorFolder);
                if (!attachments.isEmpty()) {
                    JSONArray stored = new JSONArray();
                    for (Attachment attachment : attachments) stored.put(attachment.toJson());
                    item.put(ATTACHMENTS, stored);
                }
                JSONArray next = new JSONArray().put(item);
                for (int i = 0; i < previous.length() && next.length() < LIMIT; i++) {
                    JSONObject entry = previous.optJSONObject(i);
                    if (entry != null && !id.equals(entry.optString("id"))) next.put(entry);
                }
                write(target, next);
                return true;
            } catch (IOException | JSONException | RuntimeException error) {
                Log.w("DownloadHistory", "Could not store download history");
                return false;
            }
        }
    }

    static boolean appendAttachment(Context context, String id, Attachment attachment) {
        synchronized (LOCK) {
            try {
                File target = historyFile(context);
                JSONArray records = read(target);
                JSONObject item = findRecord(records, id);
                if (item == null || !Status.COMPLETED.id.equals(item.optString("status"))) return false;
                if (referencesFile(item, attachment.uri)) return true;
                JSONArray files = item.optJSONArray(ATTACHMENTS);
                if (files == null) {
                    if (item.has(ATTACHMENTS)) return false;
                    files = new JSONArray();
                    item.put(ATTACHMENTS, files);
                }
                files.put(attachment.toJson());
                write(target, records);
                return true;
            } catch (IOException | JSONException | RuntimeException error) {
                Log.w("DownloadHistory", "Could not store a download attachment");
                return false;
            }
        }
    }

    static boolean restoreCompleted(Context context, String id, String title, String platform, Uri main,
                                    Uri audio, String outputMode, Uri directory, String author, String mainName,
                                    String audioName, Identity mainIdentity, Identity audioIdentity) {
        synchronized (LOCK) {
            try {
                JSONObject existing = findRecord(read(historyFile(context)), id);
                if (existing != null && Status.COMPLETED.id.equals(existing.optString("status"))) return true;
                return record(context, id, title, platform, Status.COMPLETED, main, audio, outputMode, directory,
                        author, mainName, audioName, Collections.emptyList(), mainIdentity, audioIdentity);
            } catch (IOException | JSONException | RuntimeException error) {
                Log.w("DownloadHistory", "Could not restore download history");
                return false;
            }
        }
    }

    static boolean containsOutputs(Context context, String id, List<Uri> files) throws IOException {
        if (files.isEmpty()) return false;
        synchronized (LOCK) {
            try {
                JSONObject item = findRecord(read(historyFile(context)), id);
                if (item == null || !Status.COMPLETED.id.equals(item.optString("status"))) return false;
                for (Uri file : files) {
                    if (file == null || !referencesFile(item, file)) return false;
                }
                return true;
            } catch (JSONException | RuntimeException error) {
                throw new IOException("Could not read download history", error);
            }
        }
    }

    static Set<Uri> referencedTrees(Context context) throws IOException {
        Set<Uri> trees = new HashSet<>();
        synchronized (LOCK) {
            try {
                JSONArray records = read(historyFile(context));
                for (int index = 0; index < records.length(); index++) {
                    JSONObject item = records.optJSONObject(index);
                    if (item == null) continue;
                    addTree(trees, item, VIDEO_URI);
                    addTree(trees, item, AUDIO_URI);
                    addTree(trees, item, DIRECTORY_URI);
                    JSONArray attachments = item.optJSONArray(ATTACHMENTS);
                    if (attachments == null) continue;
                    for (int i = 0; i < attachments.length(); i++) {
                        JSONObject file = attachments.optJSONObject(i);
                        if (file == null) continue;
                        addTree(trees, file, ATTACHMENT_URI);
                        addTree(trees, file, DIRECTORY_URI);
                    }
                }
                return trees;
            } catch (JSONException | RuntimeException error) {
                throw new IOException("Could not read download history", error);
            }
        }
    }

    private static void addTree(Set<Uri> trees, JSONObject item, String field) {
        Uri tree = DownloadDestination.documentTree(storedUri(item, field));
        if (tree != null) trees.add(tree);
    }

    static int revision() {
        return revision;
    }

    static String list(Context context) {
        try {
            JSONArray stored;
            synchronized (LOCK) {
                stored = read(historyFile(context));
            }
            Set<Uri> readableTrees = DownloadDestination.readableTrees(context);
            JSONArray result = new JSONArray();
            for (int i = 0; i < stored.length() && i < LIMIT; i++) {
                JSONObject item = stored.optJSONObject(i);
                if (item == null) continue;
                String mode = normalizeOutputMode(item.optString("outputMode"), item.optBoolean("audioOnly"));
                boolean completed = Status.COMPLETED.id.equals(item.optString("status"));
                boolean hasMainFile = completed && downloadUri(item, VIDEO_URI, readableTrees) != null;
                boolean hasAudioFile = completed && downloadUri(item, AUDIO_URI, readableTrees) != null;
                JSONArray mediaNames = new JSONArray();
                if (completed && !item.isNull(VIDEO_URI)) addName(mediaNames, item.optString(MAIN_NAME));
                if (completed && !item.isNull(AUDIO_URI)) addName(mediaNames, item.optString(AUDIO_NAME));
                JSONArray attachmentNames = new JSONArray();
                JSONArray attachments = item.optJSONArray(ATTACHMENTS);
                if (completed && attachments != null) {
                    for (int index = 0; index < attachments.length(); index++) {
                        JSONObject file = attachments.optJSONObject(index);
                        if (file != null) addName(attachmentNames, file.optString(ATTACHMENT_NAME));
                    }
                }
                String author = item.optString("authorFolder");
                result.put(new JSONObject(item, PUBLIC_FIELDS)
                        .put("outputMode", mode)
                        .put("hasMainFile", hasMainFile).put("hasAudioFile", hasAudioFile)
                        .put("authorFolder", author.isEmpty() ? "未知作者" : author)
                        .put("mediaNames", mediaNames)
                        .put("attachmentNames", attachmentNames));
            }
            return result.toString();
        } catch (IOException | JSONException | RuntimeException error) {
            return null;
        }
    }

    static Uri completedVideo(Context context, String id) {
        return completedMedia(context, id, VIDEO_URI);
    }

    static Uri completedAudio(Context context, String id) {
        return completedMedia(context, id, AUDIO_URI);
    }

    static Uri completedDirectory(Context context, String id) {
        return completedMedia(context, id, DIRECTORY_URI);
    }

    static final class Deletion {
        String message = "";
        boolean mainRemoved;
        boolean audioRemoved;
    }

    static Deletion delete(Context context, String id, boolean deleteFiles) {
        Deletion result = new Deletion();
        if (id == null || id.length() != 36) {
            result.message = "无法识别这条下载记录。";
            return result;
        }
        synchronized (DELETE_LOCK) {
            try {
                File target = historyFile(context);
                JSONObject item;
                synchronized (LOCK) {
                    item = findRecord(read(target), id);
                }
                if (item == null) return result;
                if (deleteFiles && Status.COMPLETED.id.equals(item.optString("status"))) {
                    deleteOutputs(context, target, id, item, result);
                }
                saveDeletion(target, id, null);
            } catch (FileActionFailure error) {
                result.message = error.getMessage();
            } catch (IOException | JSONException | RuntimeException error) {
                result.message = "无法更新下载历史，请稍后重试。";
            }
        }
        return result;
    }

    private static void deleteOutputs(Context context, File target, String id, JSONObject item, Deletion result)
            throws IOException, JSONException {
        String mode = normalizeOutputMode(item.optString("outputMode"), item.optBoolean("audioOnly"));
        if (!item.has(VIDEO_URI) || (mode.endsWith("-and-audio") && !item.has(AUDIO_URI))) {
            throw new FileActionFailure(FILE_ERROR);
        }
        Uri directory = storedUri(item, DIRECTORY_URI);
        if (!item.isNull(VIDEO_URI)) {
            deleteFile(context, target, id, storedUri(item, VIDEO_URI), directory, item.optString(MAIN_NAME),
                    mainFileMimeType(mode), item.optJSONObject(MAIN_IDENTITY));
            result.mainRemoved = true;
            markMediaDeleted(item, VIDEO_URI, MAIN_NAME, MAIN_IDENTITY);
            saveDeletion(target, id, item);
        }
        if (!item.isNull(AUDIO_URI)) {
            deleteFile(context, target, id, storedUri(item, AUDIO_URI), directory, item.optString(AUDIO_NAME),
                    "audio/", item.optJSONObject(AUDIO_IDENTITY));
            result.audioRemoved = true;
            markMediaDeleted(item, AUDIO_URI, AUDIO_NAME, AUDIO_IDENTITY);
            saveDeletion(target, id, item);
        }
        deleteAttachments(context, target, id, item, directory);
    }

    private static void markMediaDeleted(JSONObject item, String field, String name, String identity)
            throws JSONException {
        // An explicit null preserves progress across retries, even if a later file cannot be deleted.
        item.put(field, JSONObject.NULL);
        item.remove(name);
        item.remove(identity);
    }

    private static void deleteAttachments(Context context, File target, String id, JSONObject item, Uri parent)
            throws IOException, JSONException {
        if (!item.has(ATTACHMENTS)) return;
        JSONArray attachments = item.optJSONArray(ATTACHMENTS);
        if (attachments == null) throw new FileActionFailure(FILE_ERROR);
        while (attachments.length() > 0) {
            JSONObject attachment = attachments.optJSONObject(0);
            if (attachment == null) throw new FileActionFailure(FILE_ERROR);
            String name = attachment.optString(ATTACHMENT_NAME);
            String mime = attachment.optString(ATTACHMENT_MIME);
            if (name.isEmpty() || !(SUBTITLE_MIME.equals(mime) || mime.startsWith("image/"))) {
                throw new FileActionFailure(FILE_ERROR);
            }
            Uri directory = storedUri(attachment, DIRECTORY_URI);
            Uri file = storedUri(attachment, ATTACHMENT_URI);
            deleteFile(context, target, id, file, directory == null ? parent : directory, name, mime,
                    attachment.optJSONObject(ATTACHMENT_IDENTITY));
            attachments.remove(0);
            saveDeletion(target, id, item);
        }
    }

    private static void saveDeletion(File target, String id, JSONObject remaining) throws IOException, JSONException {
        synchronized (LOCK) {
            JSONArray records = read(target);
            for (int index = 0; index < records.length(); index++) {
                JSONObject item = records.optJSONObject(index);
                if (item == null || !id.equals(item.optString("id"))) continue;
                if (remaining == null) records.remove(index);
                else records.put(index, remaining);
                write(target, records);
                return;
            }
        }
    }

    private static final class FileActionFailure extends IOException {
        FileActionFailure(String message) {
            super(message);
        }
    }

    private static void deleteFile(Context context, File target, String recordId, Uri media, Uri directory,
                                   String name, String mimeType, JSONObject storedIdentity) throws FileActionFailure {
        if (media == null) throw new FileActionFailure(FILE_ERROR);
        try {
            if (downloadId(media) >= 0) {
                deleteMediaStoreFile(context, target, recordId, media, name, mimeType);
            } else {
                deleteDocument(context, target, recordId, media, directory, name, mimeType, Identity.fromJson(storedIdentity));
            }
        } catch (FileActionFailure error) {
            throw error;
        } catch (IOException | JSONException | RuntimeException error) {
            throw new FileActionFailure(FILE_ERROR);
        }
    }

    private static void requireUnshared(File target, String recordId, Uri media) throws IOException, JSONException {
        synchronized (LOCK) {
            JSONArray records = read(target);
            for (int i = 0; i < records.length(); i++) {
                JSONObject other = records.optJSONObject(i);
                if (other != null && !recordId.equals(other.optString("id")) && referencesFile(other, media)) {
                    throw new FileActionFailure("该文件还关联其他下载记录，可以仅删除当前记录。");
                }
            }
        }
    }

    private static boolean referencesFile(JSONObject record, Uri media) {
        if (sameFile(media, storedUri(record, VIDEO_URI)) || sameFile(media, storedUri(record, AUDIO_URI))) return true;
        JSONArray attachments = record.optJSONArray(ATTACHMENTS);
        if (attachments == null) return false;
        for (int index = 0; index < attachments.length(); index++) {
            JSONObject file = attachments.optJSONObject(index);
            if (file != null && sameFile(media, storedUri(file, ATTACHMENT_URI))) return true;
        }
        return false;
    }

    private static void deleteMediaStoreFile(Context context, File target, String recordId, Uri media, String name,
                                             String mimePrefix) throws IOException, JSONException {
        ContentResolver resolver = context.getContentResolver();
        try (Cursor row = resolver.query(media, new String[]{MediaStore.MediaColumns._ID,
                MediaStore.MediaColumns.OWNER_PACKAGE_NAME, MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.MIME_TYPE}, null, null, null)) {
            if (!completeQuery(row)) throw new IOException();
            if (!row.moveToFirst()) return;
            if (row.getLong(0) != downloadId(media) || !context.getPackageName().equals(row.getString(1))
                    || !matchesMedia(name, row.getString(2), mimePrefix, row.getString(3)) || row.moveToNext()) {
                throw new IOException();
            }
        }
        requireUnshared(target, recordId, media);
        int deleted = resolver.delete(media, null, null);
        if (deleted == 1) return;
        if (deleted != 0 || !queryIsEmpty(resolver, media, MediaStore.MediaColumns._ID)) throw new IOException();
    }

    private static void deleteDocument(Context context, File target, String recordId, Uri media, Uri directory,
                                       String name, String mimePrefix, Identity identity) throws IOException, JSONException {
        Uri tree = DownloadDestination.documentTree(media);
        if (tree == null || media.equals(directory) || !tree.equals(DownloadDestination.documentTree(directory))
                || !DownloadDestination.hasWriteAccess(context, tree)) {
            throw new IOException();
        }
        ContentResolver resolver = context.getContentResolver();
        String parentId = DocumentsContract.getDocumentId(directory);
        String id = DocumentsContract.getDocumentId(media);
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(directory, parentId);
        DocumentState candidate = listedDocument(resolver, children, id, name, mimePrefix);
        if (candidate != null) {
            if (identity == null) throw new FileActionFailure(FILE_UNVERIFIED);
            if (!identity.matchesMetadata(candidate.size, candidate.modifiedAt)) throw new FileActionFailure(FILE_CHANGED);
            boolean contentsMatch;
            try (InputStream input = resolver.openInputStream(media)) {
                contentsMatch = identity.matchesContents(input);
            } catch (FileNotFoundException missing) {
                // Only a complete directory query can distinguish a missing file from read failure.
                if (listedDocument(resolver, children, id, name, mimePrefix) != null) throw missing;
                contentsMatch = false;
                candidate = null;
            }
            if (candidate != null && !contentsMatch) throw new FileActionFailure(FILE_CHANGED);
        }
        if (candidate != null) {
            requireUnshared(target, recordId, media);
            DocumentState current = listedDocument(resolver, children, id, name, mimePrefix);
            if (current == null) {
                requireAbsentDocument(resolver, media, parentId, id);
                return;
            }
            if (!identity.matchesMetadata(current.size, current.modifiedAt)) throw new FileActionFailure(FILE_CHANGED);
            try {
                if (DocumentsContract.deleteDocument(resolver, media)) return;
            } catch (FileNotFoundException missing) {
                // The file manager may have removed it after the directory query.
            }
            if (listedDocument(resolver, children, id, name, mimePrefix) != null) throw new IOException();
        }
        requireAbsentDocument(resolver, media, parentId, id);
    }

    private static void requireAbsentDocument(ContentResolver resolver, Uri media, String parentId, String id)
            throws IOException {
        // The system provider uses volume-and-path IDs. A complete listing of the exact parent
        // can confirm absence even when querying the missing document would fail.
        if (EXTERNAL_STORAGE_DOCUMENTS.equals(media.getAuthority()) && isDirectChild(parentId, id)) return;
        if (!queryIsEmpty(resolver, media, Document.COLUMN_DOCUMENT_ID)) throw new IOException();
    }

    private static final class DocumentState {
        final long size;
        final long modifiedAt;

        DocumentState(long size, long modifiedAt) {
            this.size = size;
            this.modifiedAt = modifiedAt;
        }
    }

    private static DocumentState listedDocument(ContentResolver resolver, Uri children, String id,
                                                String name, String mimePrefix) throws IOException {
        DocumentState found = null;
        try (Cursor rows = resolver.query(children, new String[]{Document.COLUMN_DOCUMENT_ID,
                Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_FLAGS,
                Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED},
                null, null, null)) {
            if (!completeQuery(rows)) throw new IOException();
            while (rows.moveToNext()) {
                if (!id.equals(rows.getString(0))) continue;
                if (found != null || !matchesMedia(name, rows.getString(1), mimePrefix, rows.getString(2))
                        || (rows.getLong(3) & Document.FLAG_SUPPORTS_DELETE) == 0) {
                    throw new IOException();
                }
                found = new DocumentState(rows.isNull(4) ? -1 : rows.getLong(4),
                        rows.isNull(5) ? -1 : rows.getLong(5));
            }
        }
        return found;
    }

    private static boolean isDirectChild(String parentId, String id) {
        String prefix = parentId.endsWith(":") ? parentId : parentId + "/";
        if (!id.startsWith(prefix)) return false;
        String child = id.substring(prefix.length());
        return !child.isEmpty() && child.indexOf('/') < 0 && !".".equals(child) && !"..".equals(child);
    }

    private static boolean queryIsEmpty(ContentResolver resolver, Uri uri, String column) {
        try (Cursor row = resolver.query(uri, new String[]{column}, null, null, null)) {
            return completeQuery(row) && !row.moveToFirst();
        }
    }

    private static boolean completeQuery(Cursor rows) {
        if (rows == null) return false;
        Bundle extras = rows.getExtras();
        return extras == null || (!extras.getBoolean(DocumentsContract.EXTRA_LOADING)
                && !extras.containsKey(DocumentsContract.EXTRA_ERROR));
    }

    static boolean matchesMedia(String name, String actualName, String mimeType, String actualMime) {
        if (actualName == null || actualName.isEmpty() || (!name.isEmpty() && !name.equals(actualName))
                || actualMime == null) return false;
        if (mimeType.endsWith("/")) return actualMime.startsWith(mimeType);
        if (mimeType.equals(actualMime)) return true;
        // Some document providers report SRT as plain text or a generic binary file.
        return SUBTITLE_MIME.equals(mimeType) && !name.isEmpty()
                && ("text/plain".equals(actualMime) || "application/octet-stream".equals(actualMime));
    }

    private static boolean sameFile(Uri first, Uri second) {
        if (second == null) return false;
        if (first.equals(second)) return true;
        long firstId = downloadId(first);
        if (firstId >= 0 && firstId == downloadId(second)) {
            String firstVolume = first.getPathSegments().get(0);
            String secondVolume = second.getPathSegments().get(0);
            return firstVolume.equals(secondVolume) || MediaStore.VOLUME_EXTERNAL.equals(firstVolume)
                    || MediaStore.VOLUME_EXTERNAL.equals(secondVolume);
        }
        return DownloadDestination.documentTree(first) != null && DownloadDestination.documentTree(second) != null
                && first.getAuthority().equals(second.getAuthority())
                && DocumentsContract.getDocumentId(first).equals(DocumentsContract.getDocumentId(second));
    }

    private static long downloadId(Uri media) {
        if (media == null || !ContentResolver.SCHEME_CONTENT.equals(media.getScheme())
                || !MediaStore.AUTHORITY.equals(media.getAuthority()) || media.getQuery() != null
                || media.getFragment() != null) return -1;
        List<String> path = media.getPathSegments();
        if (path.size() != 3 || !"downloads".equals(path.get(1))) return -1;
        String volume = path.get(0);
        if (!MediaStore.VOLUME_EXTERNAL.equals(volume) && !MediaStore.VOLUME_EXTERNAL_PRIMARY.equals(volume)
                && !volume.matches("[0-9a-f]+-[0-9a-f]+")) return -1;
        try {
            long id = Long.parseLong(path.get(2));
            return id > 0 && media.equals(MediaStore.Downloads.getContentUri(volume, id)) ? id : -1;
        } catch (NumberFormatException error) {
            return -1;
        }
    }

    private static Uri completedMedia(Context context, String id, String field) {
        if (id == null || id.length() != 36) return null;
        try {
            JSONObject item;
            synchronized (LOCK) {
                item = findRecord(read(historyFile(context)), id);
            }
            if (item != null && Status.COMPLETED.id.equals(item.optString("status"))) {
                return downloadUri(item, field, DownloadDestination.readableTrees(context));
            }
        } catch (IOException | JSONException | RuntimeException error) {
            return null;
        }
        return null;
    }

    private static Uri downloadUri(JSONObject item, String field, Set<Uri> readableTrees) {
        Uri media = storedUri(item, field);
        boolean directory = DIRECTORY_URI.equals(field);
        if (!directory && downloadId(media) >= 0) return media;
        Uri tree = DownloadDestination.documentTree(media);
        Uri counterpart = storedUri(item, directory ? VIDEO_URI : DIRECTORY_URI);
        if (directory && counterpart == null) counterpart = storedUri(item, AUDIO_URI);
        return tree != null && readableTrees.contains(tree) && !media.equals(counterpart)
                && tree.equals(DownloadDestination.documentTree(counterpart)) ? media : null;
    }

    private static Uri storedUri(JSONObject item, String field) {
        return item.isNull(field) || item.optString(field).isEmpty() ? null : Uri.parse(item.optString(field));
    }

    private static void addName(JSONArray names, String name) {
        if (!name.isEmpty()) names.put(name);
    }

    private static String normalizeOutputMode(String mode, boolean audioOnly) {
        if ("video".equals(mode) || "audio".equals(mode) || "video-and-audio".equals(mode)
                || "silent-video-and-audio".equals(mode) || "image".equals(mode)
                || "cover".equals(mode) || "subtitle".equals(mode)) return mode;
        return audioOnly ? "audio" : "video";
    }

    private static String mainFileMimeType(String mode) {
        switch (mode) {
            case "audio": return "audio/";
            case "image":
            case "cover": return "image/";
            case "subtitle": return SUBTITLE_MIME;
            default: return "video/";
        }
    }

    private static File historyFile(Context context) {
        return new File(context.getNoBackupFilesDir(), FILE_NAME);
    }

    private static JSONObject findRecord(JSONArray records, String id) {
        if (id == null) return null;
        for (int index = 0; index < records.length() && index < LIMIT; index++) {
            JSONObject record = records.optJSONObject(index);
            if (record != null && id.equals(record.optString("id"))) return record;
        }
        return null;
    }

    private static JSONArray read(File file) throws IOException, JSONException {
        if (Files.notExists(file.toPath())) return new JSONArray();
        return new JSONArray(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
    }

    private static void write(File target, JSONArray records) throws IOException {
        File staging = new File(target.getParentFile(), FILE_NAME + ".new");
        boolean committed = false;
        try {
            try (FileOutputStream stream = new FileOutputStream(staging)) {
                stream.write(records.toString().getBytes(StandardCharsets.UTF_8));
                stream.getFD().sync();
            }
            Files.move(staging.toPath(), target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            committed = true;
            revision++;
        } finally {
            if (!committed) Files.deleteIfExists(staging.toPath());
        }
    }
}
