package io.github.maomaoyexi.videodownloader.prototype;

import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.UriPermission;
import android.database.Cursor;
import android.net.Uri;
import android.os.Environment;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;

final class DownloadDestination {
    private static final Object SETTINGS_LOCK = new Object();
    private static final String PREFERENCES = "download-destination";
    private static final String TREE = "tree";
    private static final String LABEL = "label";
    private static final String CLASSIFICATION = "classification";
    private static final String NONE = "none";
    private static final String PLATFORM = "platform";
    static final String PLATFORM_AUTHOR = "platform-author";
    private static final String OUTPUT = "output";
    private static final String ROOT_DIRECTORY = "多平台下载";
    private static final String DEFAULT_LABEL = "下载 / " + ROOT_DIRECTORY;
    private static final String CUSTOM_LABEL = "自选下载目录";
    static final String SELECTION_PENDING = "请等待下载目录设置保存完成。";
    private static final String LOST_PERMISSION = "自选下载目录的授权已失效，请在设置中重新选择目录。";
    private static final String SAVE_FAILURE = "无法写入自选下载目录，请检查目录权限和剩余空间。";
    private static final int ACCESS = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
    private static long selectionVersion;
    private static String selectionToken;
    private static String selectionMessage = "";
    private static boolean selectionError;
    private static boolean loadingLegacyLabel;

    static final class Snapshot {
        final Uri tree;
        final String classification;
        final String label;
        final boolean pending;
        final String message;
        final boolean error;

        private Snapshot(Uri tree, String classification, String label, boolean pending, String message, boolean error) {
            this.tree = tree;
            this.classification = classification;
            this.label = label;
            this.pending = pending;
            this.message = message;
            this.error = error;
        }
    }

    static final class Output {
        final File source;
        final String displayName;
        final String mimeType;

        Output(File source, String displayName, String mimeType) {
            this.source = source;
            this.displayName = displayName;
            this.mimeType = mimeType;
        }
    }

    static final class HistoryTarget {
        final String jobId;
        final String title;
        final String platform;
        final String outputMode;
        final String authorFolder;
        final String resumeId;

        HistoryTarget(String jobId, String title, String platform, String outputMode, String authorFolder) {
            this(jobId, title, platform, outputMode, authorFolder, null);
        }

        HistoryTarget(String jobId, String title, String platform, String outputMode, String authorFolder, String resumeId) {
            this.jobId = jobId;
            this.title = title;
            this.platform = platform;
            this.outputMode = outputMode;
            this.authorFolder = authorFolder;
            this.resumeId = resumeId;
        }

        static HistoryTarget attachment(String jobId) {
            return new HistoryTarget(jobId, null, null, null, null);
        }

        boolean isAttachment() {
            return title == null;
        }
    }

    static final class SaveError extends IOException {
        SaveError(String message) {
            super(message);
        }

        SaveError(String message, Throwable cause) {
            super(message, cause);
        }
    }

    static final class Saved {
        final Uri directory;
        final List<Uri> files;
        final List<DownloadHistory.Identity> identities;
        private final SafOutputJournal journal;

        Saved(Uri directory, List<Uri> files, List<DownloadHistory.Identity> identities, SafOutputJournal journal) {
            this.directory = directory;
            this.files = Collections.unmodifiableList(files);
            this.identities = Collections.unmodifiableList(identities);
            this.journal = journal;
        }

        void complete(Context context) {
            journal.complete();
        }
    }

    private DownloadDestination() {}

    static Intent pickerIntent() {
        return new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                .addFlags(ACCESS | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
    }

    static Snapshot snapshot(Context context) {
        synchronized (SETTINGS_LOCK) {
            SharedPreferences store = settings(context);
            Uri tree = Uri.parse(store.getString(TREE, ""));
            if (!isTree(tree)) tree = null;
            String classification = store.getString(CLASSIFICATION, PLATFORM_AUTHOR);
            return new Snapshot(tree, validClassification(classification) ? classification : PLATFORM_AUTHOR,
                    tree == null ? DEFAULT_LABEL : store.getString(LABEL, CUSTOM_LABEL),
                    selectionToken != null, selectionMessage, selectionError);
        }
    }

    static Uri currentTree(Context context) {
        return snapshot(context).tree;
    }

    static String classification(Context context) {
        return snapshot(context).classification;
    }

    static String beginSelection() {
        synchronized (SETTINGS_LOCK) {
            if (selectionToken != null) return null;
            selectionVersion++;
            selectionToken = UUID.randomUUID().toString();
            selectionMessage = "";
            selectionError = false;
            return selectionToken;
        }
    }

    static void restoreSelection(String token) {
        synchronized (SETTINGS_LOCK) {
            if (token != null && selectionVersion == 0) {
                selectionToken = token;
                selectionVersion++;
            }
        }
    }

    static boolean isCurrentSelection(String token) {
        synchronized (SETTINGS_LOCK) {
            return token != null && token.equals(selectionToken);
        }
    }

    static void finishSelection(String token, String message, boolean error) {
        synchronized (SETTINGS_LOCK) {
            if (!isCurrentSelection(token)) return;
            selectionVersion++;
            selectionToken = null;
            selectionMessage = message;
            selectionError = error;
        }
    }

    static void select(Context context, String token, Uri tree, int resultFlags) {
        if (!isCurrentSelection(token)) return;
        ContentResolver resolver = context.getContentResolver();
        try {
            if (!isTree(tree)) throw new IOException("请选择有效的下载目录。");
            if ((resultFlags & ACCESS) != ACCESS) throw new IOException("所选目录没有授予读写权限。");
            String label = requireWritableDirectory(resolver, treeDocument(tree));
            synchronized (SETTINGS_LOCK) {
                if (!isCurrentSelection(token)) return;
                int addedModes = ACCESS & ~grantedModes(resolver, tree);
                resolver.takePersistableUriPermission(tree, ACCESS);
                try {
                    saveTree(context, tree.toString(), label);
                } catch (IOException | RuntimeException error) {
                    releaseGrant(resolver, tree, addedModes);
                    throw error;
                }
                finishSelection(token, "已更改下载目录。", false);
            }
            pruneUnusedGrants(context);
        } catch (IOException error) {
            finishSelection(token, error.getMessage(), true);
        } catch (RuntimeException error) {
            finishSelection(token, "无法保存所选目录的访问权限，请重新选择。", true);
        }
    }

    static void reset(Context context) throws IOException {
        synchronized (SETTINGS_LOCK) {
            selectionVersion++;
            selectionToken = null;
            selectionMessage = "";
            selectionError = false;
            saveTree(context, null, null);
            selectionMessage = "已恢复默认下载目录。";
        }
        new Thread(() -> pruneUnusedGrants(context), "download-directory-grants").start();
    }

    static void loadMissingLabel(Context context) {
        final Uri tree;
        final long version;
        synchronized (SETTINGS_LOCK) {
            if (loadingLegacyLabel || settings(context).contains(LABEL)) return;
            tree = currentTree(context);
            if (tree == null) return;
            loadingLegacyLabel = true;
            version = selectionVersion;
        }
        new Thread(() -> {
            String label = directoryLabel(context, tree);
            synchronized (SETTINGS_LOCK) {
                if (version == selectionVersion) settings(context).edit().putString(LABEL, label).apply();
                loadingLegacyLabel = false;
            }
        }, "download-directory-label").start();
    }

    private static void saveTree(Context context, String value, String label) throws IOException {
        SharedPreferences store = settings(context);
        String previous = store.getString(TREE, null);
        String previousLabel = store.getString(LABEL, null);
        if (!store.edit().putString(TREE, value).putString(LABEL, label).commit()) {
            store.edit().putString(TREE, previous).putString(LABEL, previousLabel).apply();
            throw new IOException("无法保存下载目录设置。");
        }
    }

    static String setClassification(Context context, String value) {
        if (!validClassification(value)) return "请选择有效的下载分类。";
        synchronized (SETTINGS_LOCK) {
            selectionMessage = "";
            selectionError = false;
            SharedPreferences store = settings(context);
            String previous = store.getString(CLASSIFICATION, null);
            if (store.edit().putString(CLASSIFICATION, value).commit()) return "";
            store.edit().putString(CLASSIFICATION, previous).apply();
            return "无法保存下载分类设置。";
        }
    }

    static List<String> folders(String classification, PlatformCookies.Platform platform, String outputMode, String author) {
        String platformFolder = platform == PlatformCookies.Platform.TWITTER ? "Twitter" : platform.label;
        if (PLATFORM_AUTHOR.equals(classification)) return Arrays.asList(platformFolder, authorFolder(author));
        if (PLATFORM.equals(classification)) return Collections.singletonList(platformFolder);
        if (OUTPUT.equals(classification)) {
            String folder;
            switch (outputMode == null ? "" : outputMode) {
                case "image": folder = "图片"; break;
                case "cover": folder = "封面"; break;
                case "subtitle": folder = "字幕"; break;
                case "audio": folder = "仅音频"; break;
                case "video-and-audio": folder = "有声视频与独立音频"; break;
                case "silent-video-and-audio": folder = "无声视频与独立音频"; break;
                default: folder = "有声视频";
            }
            return Collections.singletonList(folder);
        }
        return Collections.emptyList();
    }

    static String authorFolder(String author) {
        if (author == null) return "未知作者";
        String name = Normalizer.normalize(author, Normalizer.Form.NFC)
                .replaceAll("[\\p{Cntrl}\\p{Cf}\\\\/:*?\"<>|]+", "_")
                .replaceAll("^[\\p{Z}.]+|[\\p{Z}.]+$", "");
        if (name.isEmpty() || "NA".equals(name)) return "未知作者";
        if (name.codePointCount(0, name.length()) > 60) {
            name = name.substring(0, name.offsetByCodePoints(0, 60)).replaceAll("[\\p{Z}.]+$", "");
        }
        if (name.toUpperCase(Locale.ROOT).matches("(?:CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(?:\\..*)?")) name = "_" + name;
        return name;
    }

    static String mediaStorePath(String... folders) {
        StringBuilder path = new StringBuilder(Environment.DIRECTORY_DOWNLOADS).append('/').append(ROOT_DIRECTORY);
        for (String folder : folders) {
            if (!validName(folder)) throw new IllegalArgumentException("无效的下载分类目录。");
            path.append('/').append(folder);
        }
        return path.toString();
    }

    static Uri treeDocument(Uri tree) {
        return isTree(tree) ? DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree)) : null;
    }

    static String directoryLabel(Context context, Uri document) {
        if (document == null) return DEFAULT_LABEL;
        Uri uri = isTree(document) ? treeDocument(document) : document;
        try (Cursor row = context.getContentResolver().query(uri, new String[]{Document.COLUMN_DISPLAY_NAME},
                null, null, null)) {
            if (row != null && row.moveToFirst()) {
                String name = row.getString(0);
                if (name != null && !name.trim().isEmpty()) return name;
            }
        } catch (RuntimeException ignored) {
            // A removed volume or revoked grant can make the provider unavailable.
        }
        return CUSTOM_LABEL;
    }

    static Uri documentTree(Uri document) {
        if (!isContentUri(document)) return null;
        List<String> path = document.getPathSegments();
        if (path.size() != 4 || !"tree".equals(path.get(0)) || !"document".equals(path.get(2))) return null;
        return DocumentsContract.buildTreeDocumentUri(document.getAuthority(), path.get(1));
    }

    static Set<Uri> readableTrees(Context context) {
        Set<Uri> trees = new HashSet<>();
        for (UriPermission permission : context.getContentResolver().getPersistedUriPermissions()) {
            if (permission.isReadPermission() && isTree(permission.getUri())) trees.add(permission.getUri());
        }
        return trees;
    }

    static boolean hasReadAccess(Context context, Uri document) {
        Uri tree = isTree(document) ? document : documentTree(document);
        return tree != null && readableTrees(context).contains(tree);
    }

    static boolean hasWriteAccess(Context context, Uri tree) {
        return isTree(tree) && grantedModes(context.getContentResolver(), tree) == ACCESS;
    }

    private static int grantedModes(ContentResolver resolver, Uri tree) {
        for (UriPermission permission : resolver.getPersistedUriPermissions()) {
            if (tree.equals(permission.getUri())) return grantModes(permission);
        }
        return 0;
    }

    private static int grantModes(UriPermission permission) {
        return (permission.isReadPermission() ? Intent.FLAG_GRANT_READ_URI_PERMISSION : 0)
                | (permission.isWritePermission() ? Intent.FLAG_GRANT_WRITE_URI_PERMISSION : 0);
    }

    private static void releaseGrant(ContentResolver resolver, Uri tree, int flags) {
        if (flags == 0) return;
        try {
            resolver.releasePersistableUriPermission(tree, flags);
        } catch (RuntimeException error) {
            Log.w("DownloadDestination", "Could not release an unused document tree grant");
        }
    }

    static void recover(Context context) {
        try {
            SafOutputJournal.recover(context);
        } catch (IOException | RuntimeException error) {
            Log.w("DownloadDestination", "Could not read the SAF publication journals");
        }
    }

    static boolean isRecovering(Context context, String id) {
        return SafOutputJournal.isRecovering(context, id);
    }

    static void pruneUnusedGrants(Context context) {
        final long version;
        final Uri selectedTree;
        synchronized (SETTINGS_LOCK) {
            if (selectionToken != null) return;
            version = selectionVersion;
            selectedTree = currentTree(context);
        }
        try {
            // Enqueue holds the service lock until its destination snapshot is attached to the batch.
            // Read history after taking that snapshot, since finishing jobs may add history entries.
            Set<Uri> trees = new HashSet<>(DownloadService.referencedDestinationTrees());
            trees.addAll(DownloadHistory.referencedTrees(context));
            trees.addAll(SafOutputJournal.referencedTrees(context));
            trees.add(selectedTree);
            ContentResolver resolver = context.getContentResolver();
            for (UriPermission permission : resolver.getPersistedUriPermissions()) {
                Uri tree = permission.getUri();
                if (!isTree(tree) || trees.contains(tree)) continue;
                synchronized (SETTINGS_LOCK) {
                    if (selectionVersion != version) return;
                    releaseGrant(resolver, tree, grantModes(permission));
                }
            }
        } catch (IOException | RuntimeException error) {
            Log.w("DownloadDestination", "Could not check references to old document tree grants");
        }
    }

    static Saved save(Context context, HistoryTarget history, Uri tree, List<String> folders, List<Output> outputs,
                      Runnable checkCanceled, Runnable commit) throws IOException {
        if (outputs.isEmpty() || outputs.size() > 2) throw new IOException("没有可保存的下载文件。");
        checkCanceled.run();
        if (!hasWriteAccess(context, tree)) throw new SaveError(LOST_PERMISSION);

        for (String folder : folders) {
            if (!validName(folder)) throw new IOException("下载分类目录无效。");
        }
        for (Output output : outputs) {
            if (!output.source.isFile() || output.source.length() <= 0 || !validName(output.displayName)) {
                throw new IOException("下载文件不完整或文件名无效。");
            }
        }

        ContentResolver resolver = context.getContentResolver();
        SafOutputJournal journal = null;
        try {
            Uri directory = treeDocument(tree);
            for (String folder : folders) {
                checkCanceled.run();
                directory = childDirectory(resolver, tree, directory, folder);
            }
            journal = SafOutputJournal.begin(context, history, directory, outputs.size());
            List<Uri> staged = new ArrayList<>(outputs.size());
            List<byte[]> hashes = new ArrayList<>(outputs.size());
            List<Long> lengths = new ArrayList<>(outputs.size());
            byte[] buffer = new byte[64 * 1024];
            for (int i = 0; i < outputs.size(); i++) {
                checkCanceled.run();
                Output output = outputs.get(i);
                Uri document = DocumentsContract.createDocument(resolver, directory, output.mimeType,
                        journal.stagingName(i, output.displayName));
                if (!tree.equals(documentTree(document)) || directory.equals(document) || staged.contains(document)) {
                    throw new SaveError(SAVE_FAILURE);
                }
                journal.checkStagedDocument(resolver, document, i);
                staged.add(document);
                MessageDigest digest = outputDigest();
                long expected = output.source.length();
                long written = 0;
                try (FileInputStream input = new FileInputStream(output.source);
                     OutputStream stream = resolver.openOutputStream(document, "w")) {
                    if (stream == null) throw new IOException(SAVE_FAILURE);
                    for (int count; (count = input.read(buffer)) != -1; ) {
                        checkCanceled.run();
                        stream.write(buffer, 0, count);
                        digest.update(buffer, 0, count);
                        written += count;
                    }
                }
                if (written <= 0 || written != expected) throw new IOException("下载文件不完整。");
                hashes.add(digest.digest());
                lengths.add(written);
            }
            List<String> saveNames = journal.availableNames(resolver, outputs);
            checkCanceled.run();
            commit.run();
            for (int i = 0; i < outputs.size(); i++) {
                Output output = outputs.get(i);
                journal.prepareRename(resolver, staged.get(i), saveNames.get(i), output.mimeType, lengths.get(i), hashes.get(i));
                Uri finalDocument;
                try {
                    finalDocument = DocumentsContract.renameDocument(resolver, staged.get(i), saveNames.get(i));
                } catch (UnsupportedOperationException error) {
                    throw new SaveError("所选目录不支持重命名文件，请选择其他目录。", error);
                }
                if (!tree.equals(documentTree(finalDocument)) || directory.equals(finalDocument)
                        || journal.isPublished(finalDocument)) throw new SaveError(SAVE_FAILURE);
                String name = journal.publishedName(resolver, finalDocument, i, saveNames.get(i), lengths.get(i));
                DownloadHistory.Identity identity = DownloadHistory.identity(context, finalDocument, hashes.get(i), lengths.get(i));
                journal.published(finalDocument, name, output.mimeType, identity);
            }
            return journal.saved();
        } catch (IOException | RuntimeException error) {
            int recovered = journal == null ? 0 : journal.recoverFailedSave(context);
            if (error instanceof CancellationException) throw (CancellationException) error;
            if (recovered == outputs.size()) return journal.saved();
            if (recovered > 0) {
                throw new SaveError("已保存 " + recovered + " 个文件，可在下载历史查看。"
                        + "其余文件未能确认保存，请检查目录权限和剩余空间。", error);
            }
            if (error instanceof SecurityException) throw new SaveError(LOST_PERMISSION, error);
            if (error instanceof IllegalArgumentException || error instanceof UnsupportedOperationException) {
                throw new SaveError(SAVE_FAILURE, error);
            }
            throw error;
        } finally {
            if (journal != null) journal.close();
        }
    }

    private static MessageDigest outputDigest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException error) {
            throw new AssertionError(error);
        }
    }

    private static Uri childDirectory(ContentResolver resolver, Uri tree, Uri parent, String folder) throws IOException {
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(parent, DocumentsContract.getDocumentId(parent));
        boolean nameInUse = false;
        try (Cursor rows = resolver.query(children, new String[]{Document.COLUMN_DOCUMENT_ID,
                Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE}, null, null, null)) {
            if (rows == null) throw new IOException(SAVE_FAILURE);
            while (rows.moveToNext()) {
                if (!folder.equals(rows.getString(1))) continue;
                if (Document.MIME_TYPE_DIR.equals(rows.getString(2))) {
                    String id = rows.getString(0);
                    if (id == null || id.isEmpty()) throw new IOException(SAVE_FAILURE);
                    return DocumentsContract.buildDocumentUriUsingTree(tree, id);
                }
                nameInUse = true;
            }
        }
        if (nameInUse) throw new IOException("所选下载目录内有同名文件，无法创建分类目录。");
        Uri directory = DocumentsContract.createDocument(resolver, parent, Document.MIME_TYPE_DIR, folder);
        if (!tree.equals(documentTree(directory)) || parent.equals(directory)) throw new IOException(SAVE_FAILURE);
        return directory;
    }

    private static String requireWritableDirectory(ContentResolver resolver, Uri document) throws IOException {
        try (Cursor row = resolver.query(document, new String[]{Document.COLUMN_MIME_TYPE, Document.COLUMN_FLAGS,
                Document.COLUMN_DISPLAY_NAME}, null, null, null)) {
            if (row != null && row.moveToFirst() && Document.MIME_TYPE_DIR.equals(row.getString(0))
                    && (row.getLong(1) & Document.FLAG_DIR_SUPPORTS_CREATE) != 0) {
                String label = row.getString(2);
                return label == null || label.trim().isEmpty() ? CUSTOM_LABEL : label;
            }
        }
        throw new IOException("所选目录不支持保存文件，请选择其他目录。");
    }

    private static SharedPreferences settings(Context context) {
        return context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE);
    }

    private static boolean validClassification(String value) {
        return NONE.equals(value) || PLATFORM.equals(value) || PLATFORM_AUTHOR.equals(value) || OUTPUT.equals(value);
    }

    private static boolean isTree(Uri uri) {
        if (!isContentUri(uri)) return false;
        List<String> path = uri.getPathSegments();
        return path.size() == 2 && "tree".equals(path.get(0));
    }

    private static boolean isContentUri(Uri uri) {
        return uri != null && ContentResolver.SCHEME_CONTENT.equals(uri.getScheme())
                && uri.getAuthority() != null && !uri.getAuthority().isEmpty()
                && uri.getQuery() == null && uri.getFragment() == null;
    }

    private static boolean validName(String name) {
        return name != null && !name.trim().isEmpty() && !".".equals(name) && !"..".equals(name)
                && name.indexOf('/') < 0 && name.indexOf('\\') < 0 && name.indexOf('\0') < 0;
    }
}
