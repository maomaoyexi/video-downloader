package io.github.maomaoyexi.videodownloader.prototype;

import android.content.ContentProvider;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;

public final class AppUpdateFileProvider extends ContentProvider {
    static final String APK_MIME_TYPE = "application/vnd.android.package-archive";
    private static final String AUTHORITY_SUFFIX = ".app-updates";
    private static final String[] OPENABLE_COLUMNS = { OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE };

    static Uri uriFor(Context context, File apk) {
        return new Uri.Builder()
                .scheme(ContentResolver.SCHEME_CONTENT)
                .authority(context.getPackageName() + AUTHORITY_SUFFIX)
                .appendPath(apk.getName())
                .build();
    }

    @Override public boolean onCreate() {
        return true;
    }

    @Override public String getType(Uri uri) {
        return resolveApk(uri) == null ? null : APK_MIME_TYPE;
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        File apk = resolveApk(uri);
        if (apk == null) return null;

        MatrixCursor cursor = new MatrixCursor(projection == null ? OPENABLE_COLUMNS : projection, 1);
        cursor.newRow().add(OpenableColumns.DISPLAY_NAME, apk.getName()).add(OpenableColumns.SIZE, apk.length());
        return cursor;
    }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!"r".equals(mode)) throw new FileNotFoundException("Updates can only be opened for reading");
        File apk = resolveApk(uri);
        if (apk == null) throw new FileNotFoundException("The verified update is unavailable");
        return ParcelFileDescriptor.open(apk, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    private File resolveApk(Uri uri) {
        Context context = getContext();
        if (context == null) return null;
        File apk = AppUpdateDownload.readyApk(context);
        if (apk == null || !uriFor(context, apk).equals(uri)) return null;

        try {
            File directory = new File(context.getFilesDir().getCanonicalFile(), "app-updates");
            File canonical = apk.getCanonicalFile();
            if (directory.equals(canonical.getParentFile()) && apk.getName().equals(canonical.getName())
                    && canonical.getName().endsWith(".apk") && canonical.isFile()) {
                return canonical;
            }
        } catch (IOException error) {
            return null;
        }
        return null;
    }

    @Override public Uri insert(Uri uri, ContentValues values) {
        throw new UnsupportedOperationException("Update provider is read-only");
    }

    @Override public int delete(Uri uri, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("Update provider is read-only");
    }

    @Override public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("Update provider is read-only");
    }
}
