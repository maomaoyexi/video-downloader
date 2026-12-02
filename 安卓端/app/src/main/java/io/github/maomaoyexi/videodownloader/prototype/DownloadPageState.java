package io.github.maomaoyexi.videodownloader.prototype;

import android.content.Context;
import android.net.Uri;
import android.os.Bundle;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.util.UUID;

/** State for the current download screen, independent of its Activity and renderer. */
final class DownloadPageState {
    private static final int MAX_DRAFT_CHARS = 128 * 1024;
    private static DownloadPageState retained;

    private final String id;
    private int pageGeneration;
    private String draft;
    private boolean linkPickerOpen;
    private boolean readingLinks;
    private long linksRevision;
    private boolean linksPending;
    private String importedLinks;
    private String linksMessage;

    static synchronized DownloadPageState restore(Bundle saved) {
        String id = saved == null ? null : saved.getString("id");
        if (retained != null && retained.id.equals(id)) return retained;
        retained = new DownloadPageState(saved, id);
        return retained;
    }

    static synchronized void discard(DownloadPageState state) {
        if (retained == state) retained = null;
    }

    private DownloadPageState(Bundle saved, String previousId) {
        id = previousId == null ? UUID.randomUUID().toString() : previousId;
        draft = saved == null ? "" : saved.getString("draft", "");
        if (draft.length() > MAX_DRAFT_CHARS) draft = "";
        linkPickerOpen = saved != null && saved.getBoolean("linksPickerOpen");
        linksRevision = saved == null ? 0 : saved.getLong("linksRevision");
        linksPending = saved != null && saved.getBoolean("linksPending");
        importedLinks = saved == null ? "" : saved.getString("importedLinks", "");
        linksMessage = saved == null ? "" : saved.getString("linksMessage", "");
        if (saved != null && saved.getBoolean("readingLinks")) {
            finishLinkImport("", "TXT 读取已中断，请重新选择文件。");
        }
    }

    synchronized Bundle save() {
        Bundle saved = new Bundle();
        saved.putString("id", id);
        saved.putString("draft", draft);
        saved.putBoolean("linksPickerOpen", linkPickerOpen);
        saved.putBoolean("readingLinks", readingLinks);
        saved.putLong("linksRevision", linksRevision);
        saved.putBoolean("linksPending", linksPending);
        saved.putString("importedLinks", importedLinks);
        saved.putString("linksMessage", linksMessage);
        return saved;
    }

    synchronized String draft() {
        return draft;
    }

    synchronized int attachPage() {
        return ++pageGeneration;
    }

    synchronized void detachPage(int generation) {
        if (generation == pageGeneration) pageGeneration++;
    }

    synchronized void updateDraft(int generation, String value, long handledRevision) {
        if (generation != pageGeneration || value == null || value.length() > MAX_DRAFT_CHARS) return;
        draft = value;
        if (linksPending && handledRevision == linksRevision) {
            linksPending = false;
            importedLinks = "";
            linksMessage = "";
        }
    }

    synchronized boolean linksBusy() {
        return linkPickerOpen || readingLinks;
    }

    synchronized boolean beginLinkPicker() {
        if (linksBusy() || linksPending) return false;
        linkPickerOpen = true;
        return true;
    }

    synchronized boolean isLinkPickerOpen() {
        return linkPickerOpen;
    }

    synchronized void readLinkDocument(Context context, Uri document) {
        linkPickerOpen = false;
        readingLinks = true;
        new Thread(() -> {
            String text = "";
            String message = "";
            try (InputStream input = context.getContentResolver().openInputStream(document)) {
                if (input == null) throw new IOException();
                text = LinkTextImport.read(input);
            } catch (LinkTextImport.InvalidText error) {
                message = error.getMessage();
            } catch (IOException | RuntimeException error) {
                message = "无法读取选中的 TXT 文件。";
            }
            finishLinkImport(message.isEmpty() ? text : "", message);
        }, "import-links").start();
    }

    synchronized void finishLinkImport(String text, String message) {
        linkPickerOpen = false;
        readingLinks = false;
        importedLinks = text;
        linksMessage = message;
        linksPending = true;
        linksRevision++;
    }

    synchronized String linksImportState() {
        try {
            return new JSONObject().put("revision", linksRevision).put("busy", linksBusy())
                    .put("pending", linksPending).put("text", importedLinks).put("message", linksMessage).toString();
        } catch (JSONException error) {
            throw new IllegalStateException(error);
        }
    }
}
