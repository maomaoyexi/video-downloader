package io.github.maomaoyexi.videodownloader.prototype;

import android.Manifest;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.JavascriptInterface;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebResourceRequest;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

import io.github.maomaoyexi.videodownloader.prototype.PlatformCookies.Platform;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

public final class MainActivity extends Activity {
    private static final ThreadPoolExecutor HISTORY_WORKERS = new ThreadPoolExecutor(0, 2, 30, TimeUnit.SECONDS,
            new SynchronousQueue<>(), work -> new Thread(work, "download-history"));
    private static final int REQUEST_NOTIFICATIONS = 1;
    private static final int PICK_COOKIES = 2;
    private static final int PICK_LINKS = 3;
    private static final int PICK_DOWNLOAD_DIRECTORY = 4;
    private static final String DESTINATION_PICKER_TOKEN = "destinationPickerToken";
    private static final String PAGE_STATE = "downloadPageState";
    private static final String DOWNLOAD_DEFAULTS = "download_defaults";
    private static final String DOWNLOAD_PRESETS = "download_presets";
    private static final String PRESET_ENTRIES = "presets";
    private static final Object DOWNLOAD_PRESETS_LOCK = new Object();
    private static final String AGREEMENT_PREFERENCES = "usage_agreement";
    private static final String ACCEPTED_AGREEMENT_VERSION = "accepted_version";
    private static final int AGREEMENT_VERSION = 1;
    private static final String APP_UPDATE_PREFERENCES = "app_updates";
    private static final String IGNORED_UPDATE_VERSION = "ignored_version";
    private static final String BATTERY_SETUP_HANDLED = "battery_setup_handled";
    private static final String HEIGHT = "height";
    private static final String SUBTITLES = "subtitles";
    private static final String RATE_LIMIT = "rateLimitKiB";
    private static final String VIDEO_CONTAINER = "videoContainer";
    private static final String VIDEO_CODEC = "videoCodec";
    private static final String OUTPUT_MODE = "outputMode";
    private static final String AUDIO_FORMAT = "audioFormat";
    private static final String GIF_QUALITY = "gifQuality";
    private static final String IMAGE_QUALITY = "imageQuality";
    private static final String COVER = "cover";
    private static final String FRAGMENTS = "fragments";
    private static final String COOKIE_PICKER_TOKEN = "cookiePickerToken";
    private static final String COOKIE_PICKER_PLATFORM = "cookiePickerPlatform";
    private static final String EXTERNAL_STORAGE_DOCUMENTS = "com.android.externalstorage.documents";
    private static final String[] DIRECTORY_TYPES = {DocumentsContract.Document.MIME_TYPE_DIR, "resource/folder"};
    private static final String MT_MANAGER_PACKAGE = "bin.mt.plus";
    private static final String MT_LOCATE_ACTIVITY = MT_MANAGER_PACKAGE + ".OpenFileActivity";
    private static final Uri PROJECT_PAGE = Uri.parse("https://github.com/maomaoyexi/video-downloader");
    private volatile WebView page;
    private DownloadPageState downloadPageState;
    private BrowserCookiePairing browserCookiePairing;
    private final TwitterMediaInspection twitterMediaInspection = new TwitterMediaInspection();
    private int pageGeneration;
    private boolean pageResumed;
    private boolean startupPageLoaded;
    private boolean rendererReloaded;
    private boolean notificationPermissionPending;
    private AppDialog appDialog;
    private int nextAppDialogId;
    private String destinationPickerToken;
    private Platform cookiePickerPlatform;
    private String cookiePickerToken;
    private boolean checkingAppUpdate;
    private boolean startupUpdateChecked;
    private boolean manualUpdateRequested;
    private boolean showUpdateProgress;
    private AppUpdates.Release pendingStartupUpdate;
    private WebView handlingBack;
    private OnBackInvokedCallback backCallback;
    private AppUpdates.Release availableAppUpdate;

    @Override
    public void onCreate(Bundle state) {
        super.onCreate(state);
        showUpdateProgress = getIntent().getBooleanExtra("show_app_update", false)
                || state != null && state.getBoolean("show_app_update");
        DownloadService.runStartupMaintenance(getApplicationContext());
        downloadPageState = DownloadPageState.restore(state == null ? null : state.getBundle(PAGE_STATE));
        if (state != null) {
            destinationPickerToken = state.getString(DESTINATION_PICKER_TOKEN);
            DownloadDestination.restoreSelection(destinationPickerToken);
            String token = state.getString(COOKIE_PICKER_TOKEN);
            Platform platform = Platform.fromId(state.getString(COOKIE_PICKER_PLATFORM));
            if (token != null && platform != null && DownloadService.beginCookiePicker(platform, token)) {
                cookiePickerToken = token;
                cookiePickerPlatform = platform;
            }
        }
        getWindow().setStatusBarColor(Color.rgb(247, 247, 245));
        getWindow().setNavigationBarColor(Color.rgb(247, 247, 245));
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);

        createPage();
        if (Build.VERSION.SDK_INT >= 33) {
            backCallback = this::onBackPressed;
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, backCallback);
        }
        if (state == null && Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            notificationPermissionPending = true;
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQUEST_NOTIFICATIONS);
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (intent.getBooleanExtra("show_app_update", false)) {
            showUpdateProgress = true;
            maybeShowUpdateProgress();
        }
    }

    private void createPage() {
        startupPageLoaded = false;
        WebView view;
        try {
            view = new WebView(this);
        } catch (RuntimeException error) {
            showPageFallback("无法打开 Android WebView。请确认 WebView 已启用并更新，再重试。", true);
            return;
        }
        page = view;
        pageGeneration = downloadPageState.attachPage();
        view.getSettings().setJavaScriptEnabled(true);
        view.getSettings().setAllowFileAccess(false);
        view.getSettings().setAllowContentAccess(false);
        view.getSettings().setBlockNetworkLoads(true);
        view.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return true;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                if (!isCurrentPage(view)) return;
                view.evaluateJavascript(
                        "window.downloadUiReady === true ? 'ready' : "
                                + "window.downloadUiCompatible === false ? 'unsupported' : 'failed'",
                        result -> {
                            if (!isCurrentPage(view)) return;
                            if ("\"ready\"".equals(result)) {
                                startupPageLoaded = true;
                                if (!pageResumed) setPagePolling(false);
                                showAppDialog();
                                maybeShowBatterySetup();
                                maybeShowUpdateProgress();
                                maybeCheckStartupUpdate();
                            } else {
                                boolean unsupported = "\"unsupported\"".equals(result);
                                releasePage(view);
                                showPageFallback(unsupported ? "Android WebView 版本过旧，请更新后重试。"
                                        : "下载界面加载失败，请重新加载。", unsupported);
                            }
                        });
            }

            @Override
            public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                if (page != view) return true;
                releasePage(view);
                if (isFinishing() || isDestroyed()) return true;
                if (rendererReloaded) {
                    showPageFallback("下载界面已中断，请重新加载。", false);
                } else {
                    rendererReloaded = true;
                    getWindow().getDecorView().post(() -> {
                        if (page == null && !isFinishing() && !isDestroyed()) createPage();
                    });
                }
                return true;
            }
        });
        view.addJavascriptInterface(new Bridge(view, pageGeneration), "Downloader");
        browserCookiePairing = new BrowserCookiePairing(this, view);
        setContentView(view);
        view.loadUrl("file:///android_asset/index.html");
    }

    private boolean isCurrentPage(WebView view) {
        return page == view && !isFinishing() && !isDestroyed();
    }

    private void releasePage(WebView view) {
        if (view == null) return;
        startupPageLoaded = false;
        page = null;
        twitterMediaInspection.cancel();
        downloadPageState.detachPage(pageGeneration);
        if (browserCookiePairing != null) {
            browserCookiePairing.close();
            browserCookiePairing = null;
        }
        if (view.getParent() instanceof ViewGroup) ((ViewGroup) view.getParent()).removeView(view);
        view.destroy();
    }

    private void showPageFallback(String message, boolean allowUpdate) {
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setGravity(Gravity.CENTER_VERTICAL);
        int padding = Math.round(getResources().getDisplayMetrics().density * 24);
        content.setPadding(padding, padding, padding, padding);
        TextView notice = new TextView(this);
        notice.setText(message);
        notice.setTextSize(16);
        content.addView(notice);
        Button retry = new Button(this);
        retry.setText("重新加载");
        retry.setOnClickListener(button -> {
            rendererReloaded = false;
            createPage();
        });
        content.addView(retry);
        if (allowUpdate) {
            Button update = new Button(this);
            update.setText("打开 WebView 更新");
            update.setOnClickListener(button -> openWebViewUpdate());
            content.addView(update);
        }
        setContentView(content);
    }

    private void openWebViewUpdate() {
        PackageInfo implementation = WebView.getCurrentWebViewPackage();
        String provider = implementation == null ? "com.google.android.webview" : implementation.packageName;
        Uri details = Uri.parse("market://details?id=" + provider);
        if (launchSettings(new Intent(Intent.ACTION_VIEW, details))) return;
        if (launchSettings(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", provider, null)))) return;
        Toast.makeText(this, "请通过系统应用商店或系统更新安装新版 Android WebView。", Toast.LENGTH_LONG).show();
    }

    @Override
    protected void onResume() {
        super.onResume();
        pageResumed = true;
        if (page != null) page.onResume();
        setPagePolling(true);
        showAppDialog();
        maybeShowUpdateProgress();
        maybeCheckStartupUpdate();
    }

    @Override
    protected void onPause() {
        pageResumed = false;
        setPagePolling(false);
        if (page != null) page.onPause();
        super.onPause();
    }

    private void setPagePolling(boolean visible) {
        if (page != null && startupPageLoaded) {
            page.evaluateJavascript("window.setDownloaderPageVisible(" + visible + ")", null);
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            showAppDialog();
            maybeShowBatterySetup();
            maybeShowUpdateProgress();
            maybeShowStartupUpdate();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_NOTIFICATIONS) {
            notificationPermissionPending = false;
            maybeShowBatterySetup();
            maybeShowUpdateProgress();
            maybeShowStartupUpdate();
        }
    }

    private boolean hasAcceptedAgreement() {
        SharedPreferences agreement = getSharedPreferences(AGREEMENT_PREFERENCES, MODE_PRIVATE);
        return agreement.getInt(ACCEPTED_AGREEMENT_VERSION, 0) == AGREEMENT_VERSION;
    }

    private void maybeShowBatterySetup() {
        if (!startupPageLoaded || notificationPermissionPending || appDialog != null
                || !hasWindowFocus() || isFinishing() || isDestroyed() || !hasAcceptedAgreement()) return;

        SharedPreferences onboarding = getSharedPreferences("onboarding", MODE_PRIVATE);
        if (onboarding.getBoolean(BATTERY_SETUP_HANDLED, false)) return;
        Runnable recordChoice = () -> onboarding.edit().putBoolean(BATTERY_SETUP_HANDLED, true).apply();
        PowerManager power = getSystemService(PowerManager.class);
        if (power != null && power.isIgnoringBatteryOptimizations(getPackageName())) {
            recordChoice.run();
            return;
        }

        openAppDialog("允许后台下载", "允许应用在后台运行，可减少息屏或切到后台时的下载中断。"
                        + "如果手机还有单独的省电策略，请在「应用信息」的电池设置中选择「无限制」。",
                "暂不设置", recordChoice, () -> {
                    recordChoice.run();
                    openBatterySettings(true);
                }, "去设置", () -> {
                    recordChoice.run();
                    openBatterySettings(false);
                }, "应用信息");
    }

    private void openBatterySettings(boolean requestExemption) {
        Uri app = Uri.fromParts("package", getPackageName(), null);
        if (requestExemption && launchSettings(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, app))) {
            return;
        }
        if (launchSettings(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, app))) return;
        if (launchSettings(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))) return;
        Toast.makeText(this, "请在系统设置的应用信息中检查本应用的电池设置。", Toast.LENGTH_LONG).show();
    }

    private boolean launchSettings(Intent intent) {
        try {
            startActivity(intent);
            return true;
        } catch (ActivityNotFoundException | SecurityException error) {
            return false;
        }
    }

    @Override
    public void onBackPressed() {
        WebView view = page;
        if (view == null || !startupPageLoaded) {
            super.onBackPressed();
            return;
        }
        if (handlingBack == view) return;
        handlingBack = view;
        view.evaluateJavascript("window.dismissUpdateDownloadDialog() || window.dismissAppDialog() || window.handleDownloaderBack()", handled -> {
            if (handlingBack == view) handlingBack = null;
            if (isCurrentPage(view) && !"true".equals(handled)) super.onBackPressed();
        });
    }

    @Override
    protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putString(DESTINATION_PICKER_TOKEN, destinationPickerToken);
        state.putBoolean("show_app_update", showUpdateProgress);
        state.putBundle(PAGE_STATE, downloadPageState.save());
        if (cookiePickerToken != null) {
            state.putString(COOKIE_PICKER_TOKEN, cookiePickerToken);
            state.putString(COOKIE_PICKER_PLATFORM, cookiePickerPlatform.id);
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == PICK_DOWNLOAD_DIRECTORY) {
            String token = destinationPickerToken;
            destinationPickerToken = null;
            if (!DownloadDestination.isCurrentSelection(token)) return;
            if (resultCode != RESULT_OK || data == null) {
                DownloadDestination.finishSelection(token, "", false);
            } else {
                Context context = getApplicationContext();
                Uri destination = data.getData();
                int flags = data.getFlags();
                new Thread(() -> DownloadDestination.select(context, token, destination, flags),
                        "download-directory").start();
            }
            return;
        }
        if (requestCode == PICK_LINKS) {
            receiveLinkDocument(resultCode, data);
            return;
        }
        if (requestCode != PICK_COOKIES || cookiePickerToken == null) return;
        if (resultCode != RESULT_OK) {
            closeCookiePicker("");
            return;
        }
        Uri document = data == null ? null : data.getData();
        if (document == null || !"content".equals(document.getScheme())) {
            closeCookiePicker("无法打开选中的 Cookie 文件，请重新选择。");
            return;
        }
        DownloadService.changeCookies(getApplicationContext(), cookiePickerPlatform, document, cookiePickerToken);
        cookiePickerPlatform = null;
        cookiePickerToken = null;
    }

    private void closeCookiePicker(String message) {
        if (cookiePickerToken == null) return;
        DownloadService.closeCookiePicker(cookiePickerPlatform, cookiePickerToken, message);
        cookiePickerPlatform = null;
        cookiePickerToken = null;
    }

    private void pickCookies(Platform platform) {
        if (downloadPageState.linksBusy()) return;
        String token = UUID.randomUUID().toString();
        if (!DownloadService.beginCookiePicker(platform, token)) return;
        cookiePickerPlatform = platform;
        cookiePickerToken = token;
        Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivityForResult(picker, PICK_COOKIES);
        } catch (ActivityNotFoundException | SecurityException error) {
            closeCookiePicker("无法打开系统文件选择器。");
        }
    }

    private void pickLinkDocument() {
        if (cookiePickerToken != null || !downloadPageState.beginLinkPicker()) return;
        Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("text/plain")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivityForResult(picker, PICK_LINKS);
        } catch (ActivityNotFoundException | SecurityException error) {
            downloadPageState.finishLinkImport("", "无法打开系统文件选择器。");
        }
    }

    private void receiveLinkDocument(int resultCode, Intent data) {
        if (!downloadPageState.isLinkPickerOpen()) return;
        if (resultCode != RESULT_OK) {
            downloadPageState.finishLinkImport("", "");
            return;
        }
        Uri document = data == null ? null : data.getData();
        if (document == null || !"content".equals(document.getScheme())) {
            downloadPageState.finishLinkImport("", "无法打开选中的 TXT 文件。");
            return;
        }
        downloadPageState.readLinkDocument(getApplicationContext(), document);
    }

    private String savedMediaError(Uri media) {
        try (AssetFileDescriptor descriptor = getContentResolver().openAssetFileDescriptor(media, "r")) {
            if (descriptor == null) throw new IOException();
        } catch (FileNotFoundException error) {
            return "下载文件已删除或已移动，可在下载目录中确认。";
        } catch (IOException | RuntimeException error) {
            return "无法读取下载文件，请在下载目录中确认文件还在。";
        }
        return "";
    }

    private String openSavedMedia(Uri media) {
        String message = savedMediaError(media);
        if (!message.isEmpty()) return message;
        String type = savedMediaType(media);
        runOnUiThread(() -> {
            try {
                startActivity(savedMediaIntent(media, type));
            } catch (ActivityNotFoundException | SecurityException error) {
                Toast.makeText(MainActivity.this,
                        "无法打开此文件，可从下载目录打开。", Toast.LENGTH_SHORT).show();
            }
        });
        return "";
    }

    private String savedMediaType(Uri media) {
        try {
            String type = getContentResolver().getType(media);
            if (isViewableMediaType(type)) return type;
        } catch (RuntimeException ignored) {
            // Fall back to the original MediaStore metadata query.
        }
        try (Cursor row = getContentResolver().query(media,
                new String[]{MediaStore.MediaColumns.MIME_TYPE}, null, null, null)) {
            if (row != null && row.moveToFirst()) return playbackType(row.getString(0));
        } catch (RuntimeException ignored) {
            // Legacy video records are still playable when metadata is unavailable.
        }
        return "video/mp4";
    }

    private static String playbackType(String type) {
        return isViewableMediaType(type) ? type : "video/mp4";
    }

    private static boolean isViewableMediaType(String type) {
        return type != null && (type.startsWith("audio/") || type.startsWith("video/") || type.startsWith("image/"));
    }

    private static Intent savedMediaIntent(Uri media, String type) {
        return new Intent(Intent.ACTION_VIEW)
                .setDataAndType(media, type)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
    }

    private String openSavedMediaLocation(Uri media, Uri directory) {
        String message = savedMediaError(media);
        if (!message.isEmpty()) return message;
        if (directory != null) {
            String type = savedMediaType(media);
            String label = DownloadDestination.directoryLabel(this, directory);
            runOnUiThread(() -> browseMediaDirectory(media, type, directory, label));
            return "";
        }
        try (Cursor row = getContentResolver().query(media,
                new String[]{MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.VOLUME_NAME,
                        MediaStore.MediaColumns.MIME_TYPE},
                null, null, null)) {
            if (row != null && row.moveToFirst()) {
                String relativePath = row.getString(0);
                String root = documentRoot(row.getString(1));
                if (relativePath != null && root != null) {
                    String path = relativePath.replaceFirst("/+$", "");
                    Uri mediaDirectory = DocumentsContract.buildDocumentUri(EXTERNAL_STORAGE_DOCUMENTS, root + ":" + path);
                    String type = playbackType(row.getString(2));
                    runOnUiThread(() -> browseMediaDirectory(media, type, mediaDirectory, path));
                    return "";
                }
            }
        } catch (RuntimeException error) {
            return "无法读取文件所在目录。";
        }
        return "找不到文件所在目录。";
    }

    private String documentRoot(String volumeName) {
        if (MediaStore.VOLUME_EXTERNAL_PRIMARY.equals(volumeName)) return "primary";
        StorageManager storage = getSystemService(StorageManager.class);
        if (storage == null || volumeName == null) return null;
        for (StorageVolume volume : storage.getStorageVolumes()) {
            if (volumeName.equalsIgnoreCase(volume.getUuid())) return volume.getUuid();
        }
        return null;
    }

    private void browseMediaDirectory(Uri media, String mediaType, Uri directory, String path) {
        PackageManager packages = getPackageManager();
        Map<String, Intent> candidates = new LinkedHashMap<>();
        if (media != null) addMtLocator(packages, candidates, media, mediaType);
        for (String type : DIRECTORY_TYPES) {
            // FilesActivity restores the old navigation stack when its document task is reused.
            Intent browse = new Intent(Intent.ACTION_VIEW).setDataAndType(directory, type)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT | Intent.FLAG_ACTIVITY_MULTIPLE_TASK
                            | Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS);
            if (DocumentsContract.isTreeUri(directory)) browse.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            for (ResolveInfo match : packages.queryIntentActivities(browse,
                    PackageManager.MATCH_DEFAULT_ONLY | PackageManager.GET_RESOLVED_FILTER)) {
                if (match.activityInfo == null || !match.activityInfo.exported || !supportsDirectory(match.filter, type)) {
                    continue;
                }
                String app = match.activityInfo.packageName;
                candidates.putIfAbsent(app, new Intent(browse).setClassName(app, match.activityInfo.name));
            }
        }
        List<String> labels = new ArrayList<>();
        List<Runnable> actions = new ArrayList<>();
        for (Intent candidate : candidates.values()) {
            ResolveInfo handler = packages.resolveActivity(candidate, 0);
            if (handler == null || handler.activityInfo == null) continue;
            labels.add(handler.activityInfo.applicationInfo.loadLabel(packages).toString());
            actions.add(() -> launchVideoLocation(candidate, directory, path));
        }
        if (actions.isEmpty()) {
            labels.add("系统文件浏览器");
            actions.add(() -> openVideoDirectoryPicker(directory, path));
        }
        if (!candidates.containsKey(MT_MANAGER_PACKAGE)) {
            Intent mt = packages.getLaunchIntentForPackage(MT_MANAGER_PACKAGE);
            if (mt != null) {
                labels.add("MT 管理器（手动定位）");
                actions.add(() -> launchVideoLocation(mt, directory, path));
            }
        }
        openAppDialog("打开方式", path, labels, actions);
    }

    private static void addMtLocator(PackageManager packages, Map<String, Intent> candidates, Uri media, String mediaType) {
        // MT's locate entry takes the file URI. Its player uses a separate activity.
        Intent locate = savedMediaIntent(media, mediaType).setPackage(MT_MANAGER_PACKAGE);
        for (ResolveInfo match : packages.queryIntentActivities(locate, PackageManager.MATCH_DEFAULT_ONLY)) {
            if (match.activityInfo != null && match.activityInfo.exported
                    && MT_LOCATE_ACTIVITY.equals(match.activityInfo.name)) {
                candidates.put(MT_MANAGER_PACKAGE, locate.setClassName(MT_MANAGER_PACKAGE, MT_LOCATE_ACTIVITY));
                return;
            }
        }
    }

    private void browseDownloadDirectory() {
        Uri tree = DownloadDestination.currentTree(this);
        if (tree != null) {
            try {
                browseMediaDirectory(null, null, DownloadDestination.treeDocument(tree),
                        DownloadDestination.snapshot(this).label);
            } catch (RuntimeException error) {
                Toast.makeText(this, "无法打开自选下载目录，请在设置中重新选择。", Toast.LENGTH_SHORT).show();
            }
            return;
        }
        String downloads = Environment.DIRECTORY_DOWNLOADS;
        File folder = new File(Environment.getExternalStoragePublicDirectory(downloads), "多平台下载");
        String path = folder.isDirectory() ? downloads + "/多平台下载" : downloads;
        Uri directory = DocumentsContract.buildDocumentUri(EXTERNAL_STORAGE_DOCUMENTS, "primary:" + path);
        browseMediaDirectory(null, null, directory, path);
    }

    private static boolean supportsDirectory(IntentFilter filter, String type) {
        // Wildcard MIME filters also match directory VIEW, including apps that only open files.
        if (filter == null) return false;
        for (int index = 0; index < filter.countDataTypes(); index++) {
            if (type.equals(filter.getDataType(index))) return true;
        }
        return false;
    }

    private void launchVideoLocation(Intent intent, Uri directory, String path) {
        try {
            startActivity(intent);
        } catch (ActivityNotFoundException | SecurityException error) {
            openVideoDirectoryPicker(directory, path);
        }
    }

    private void openVideoDirectoryPicker(Uri directory, String path) {
        Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*")
                .putExtra(DocumentsContract.EXTRA_INITIAL_URI, directory);
        try {
            startActivity(picker);
        } catch (ActivityNotFoundException | SecurityException error) {
            String folder = path.isEmpty() ? "存储根目录" : "「" + path + "」";
            Toast.makeText(this, "无法打开系统文件管理器，请手动查看" + folder + "。", Toast.LENGTH_LONG).show();
        }
    }

    @Override
    protected void onDestroy() {
        if (Build.VERSION.SDK_INT >= 33 && backCallback != null) {
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(backCallback);
        }
        if (isFinishing()) DownloadDestination.finishSelection(destinationPickerToken, "", false);
        appDialog = null;
        if (isFinishing()) {
            closeCookiePicker("");
            DownloadService.cancelCollection();
            DownloadPageState.discard(downloadPageState);
        }
        releasePage(page);
        super.onDestroy();
    }

    private static String validateDownloadOptions(int height, int rateLimitKiB,
                                                  String videoCodec, int fragments, String outputMode, String audioFormat,
                                                  String gifQuality, String imageQuality) {
        if (!DownloadService.validResolution(height)) return "请选择有效的下载档位。";
        if (rateLimitKiB < 0 || rateLimitKiB > DownloadService.MAX_RATE_LIMIT_KIB) {
            return "请输入 0–102400 之间的整数限速。";
        }
        if (!DownloadService.validVideoCodec(videoCodec)) return "请选择有效的视频编码。";
        if (!DownloadService.validOutputMode(outputMode)) return "请选择有效的音画输出模式。";
        if (MediaTracks.AudioFormat.fromId(audioFormat) == null) return "请选择有效的音频格式。";
        if (MediaTracks.GifQuality.fromId(gifQuality) == null) return "请选择有效的 GIF 画质。";
        if (TwitterImages.Quality.fromId(imageQuality) == null) return "请选择有效的图片画质。";
        if (!DownloadService.validFragments(fragments)) return "分片并发请输入 1–16 之间的整数。";
        return "";
    }

    private static String validatedPresetName(String input) {
        if (input == null) return null;
        String name = input.trim();
        return name.isEmpty() || name.length() > 40 ? null : name;
    }

    private static int downloadPresetIndex(JSONArray presets, String name) {
        for (int i = 0; i < presets.length(); i++) {
            JSONObject preset = presets.optJSONObject(i);
            if (preset != null && name.equals(preset.optString("name"))) return i;
        }
        return -1;
    }

    private static boolean writeDownloadPresets(SharedPreferences store, String previous, JSONArray presets) {
        if (store.edit().putString(PRESET_ENTRIES, presets.toString()).commit()) return true;
        // A failed commit can still change the in-memory value.
        store.edit().putString(PRESET_ENTRIES, previous).apply();
        return false;
    }

    private void maybeCheckStartupUpdate() {
        if (!startupUpdateChecked && startupPageLoaded && pageResumed && hasAcceptedAgreement()) {
            startupUpdateChecked = true;
            checkAppUpdate();
        }
        maybeShowStartupUpdate();
    }

    private void requestManualAppUpdate() {
        startupUpdateChecked = true;
        pendingStartupUpdate = null;
        manualUpdateRequested = true;
        checkAppUpdate();
    }

    private void checkAppUpdate() {
        if (checkingAppUpdate || isFinishing() || isDestroyed()) return;
        checkingAppUpdate = true;
        availableAppUpdate = null;
        Context context = getApplicationContext();
        WeakReference<MainActivity> owner = new WeakReference<>(this);
        new Thread(() -> {
            AppUpdates.Result result;
            try {
                String version = context.getPackageManager().getPackageInfo(context.getPackageName(), 0).versionName;
                result = AppUpdates.check(version);
            } catch (PackageManager.NameNotFoundException error) {
                result = AppUpdates.Result.error("无法读取当前应用版本。");
            }
            AppUpdates.Result completed = result;
            new Handler(Looper.getMainLooper()).post(() -> {
                MainActivity activity = owner.get();
                if (activity != null) activity.showAppUpdate(completed);
            });
        }, "app-update-check").start();
    }

    private void showAppUpdate(AppUpdates.Result result) {
        checkingAppUpdate = false;
        if (isFinishing() || isDestroyed()) return;
        availableAppUpdate = result.release;
        if (!manualUpdateRequested) {
            pendingStartupUpdate = result.release;
            maybeShowStartupUpdate();
            return;
        }
        manualUpdateRequested = false;
        JSONObject detail = new JSONObject();
        try {
            detail.put("status", result.status).put("message", result.message);
            if (result.release != null) {
                detail.put("version", result.release.versionName).put("notes", result.release.notes);
            }
        } catch (JSONException error) {
            throw new IllegalStateException(error);
        }
        String json = detail.toString().replace("\u2028", "\\u2028").replace("\u2029", "\\u2029");
        if (page != null) {
            page.evaluateJavascript("window.dispatchEvent(new CustomEvent('app-update-result', {detail:" + json + "}))", null);
        }
    }

    private void maybeShowStartupUpdate() {
        AppUpdates.Release update = pendingStartupUpdate;
        if (update == null || appDialog != null || !startupPageLoaded || !pageResumed
                || !hasWindowFocus() || !hasAcceptedAgreement() || notificationPermissionPending
                || isFinishing() || isDestroyed()) return;
        pendingStartupUpdate = null;
        SharedPreferences preferences = getSharedPreferences(APP_UPDATE_PREFERENCES, MODE_PRIVATE);
        if (AppUpdateDownload.hasDownload(this, update.versionName)
                || !AppUpdates.shouldPrompt(update, preferences.getString(IGNORED_UPDATE_VERSION, null))) return;
        Runnable ignore = () -> preferences.edit().putString(IGNORED_UPDATE_VERSION, update.versionName).apply();
        openAppDialog("发现新版本 " + update.versionName,
                "可下载新版安装包并覆盖安装。取消后，发布更高版本时会再次提醒。",
                "取消", ignore, () -> openUpdateDownload(update), "下载更新", null, null);
    }

    private static final class AppDialog {
        final int id;
        final JSONObject detail;
        final Map<String, Runnable> actions;

        AppDialog(int id, JSONObject detail, Map<String, Runnable> actions) {
            this.id = id;
            this.detail = detail;
            this.actions = actions;
        }
    }

    private void openAppDialog(String title, String message, String cancelLabel, Runnable cancel,
                               Runnable primary, String primaryLabel, Runnable secondary, String secondaryLabel) {
        if (appDialog != null) return;
        try {
            Map<String, Runnable> actions = new LinkedHashMap<>();
            actions.put("cancel", cancel);
            actions.put("primary", primary);
            if (secondary != null) actions.put("secondary", secondary);
            showAppDialog(new JSONObject().put("title", title).put("message", message)
                    .put("cancel", cancelLabel).put("primary", primaryLabel).put("secondary", secondaryLabel), actions);
        } catch (JSONException error) {
            throw new IllegalStateException(error);
        }
    }

    private void openAppDialog(String title, String message, List<String> labels, List<Runnable> callbacks) {
        if (appDialog != null) return;
        try {
            Map<String, Runnable> actions = new LinkedHashMap<>();
            actions.put("cancel", null);
            for (int i = 0; i < callbacks.size(); i++) actions.put(Integer.toString(i), callbacks.get(i));
            showAppDialog(new JSONObject().put("title", title).put("message", message)
                    .put("cancel", "取消").put("options", new JSONArray(labels)), actions);
        } catch (JSONException error) {
            throw new IllegalStateException(error);
        }
    }

    private void showAppDialog(JSONObject detail, Map<String, Runnable> actions) throws JSONException {
        int id = ++nextAppDialogId;
        appDialog = new AppDialog(id, detail.put("id", id), actions);
        showAppDialog();
    }

    private void showAppDialog() {
        WebView view = page;
        if (appDialog == null || !startupPageLoaded || !pageResumed || !isCurrentPage(view)) return;
        String json = appDialog.detail.toString().replace("\u2028", "\\u2028").replace("\u2029", "\\u2029");
        view.evaluateJavascript("window.showAppDialog(" + json + ")", null);
    }

    private void openUpdateDownload(AppUpdates.Release update) {
        String error = AppUpdateDownload.start(this, update);
        WebView view = page;
        if (view != null && isCurrentPage(view) && startupPageLoaded) {
            view.evaluateJavascript("window.openUpdateDownloadDialog(" + JSONObject.quote(error) + ")", null);
        }
    }

    private void maybeShowUpdateProgress() {
        WebView view = page;
        if (!showUpdateProgress || view == null || !isCurrentPage(view) || !startupPageLoaded
                || !pageResumed || notificationPermissionPending || !hasAcceptedAgreement()) return;
        showUpdateProgress = false;
        getIntent().removeExtra("show_app_update");
        view.evaluateJavascript("window.openUpdateDownloadDialog()", null);
    }

    private void openProjectLink(Uri uri, String errorMessage) {
        runOnUiThread(() -> {
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE));
            } catch (ActivityNotFoundException | SecurityException error) {
                Toast.makeText(this, errorMessage, Toast.LENGTH_SHORT).show();
            }
        });
    }

    private final class Bridge {
        private final WebView source;
        private final int generation;
        private boolean skipNextBatchQualityFallback;

        Bridge(WebView source, int generation) {
            this.source = source;
            this.generation = generation;
        }

        @JavascriptInterface
        public String pageDraft() {
            return downloadPageState.draft();
        }

        @JavascriptInterface
        public void savePageDraft(String draft, long handledLinksRevision) {
            downloadPageState.updateDraft(generation, draft, handledLinksRevision);
        }

        @JavascriptInterface
        public String setNextBatchQualityPolicy(String policy) {
            if (!"allow".equals(policy) && !"skip".equals(policy)) return "请选择有效的队列画质策略。";
            skipNextBatchQualityFallback = "skip".equals(policy);
            return "";
        }

        private boolean consumeBatchQualityPolicy() {
            boolean skip = skipNextBatchQualityFallback;
            skipNextBatchQualityFallback = false;
            return skip;
        }

        @JavascriptInterface
        public String resolveQualityPrompt(boolean proceed) {
            return DownloadService.resolveQualityPrompt(proceed);
        }

        @JavascriptInterface
        public String interruptedDownloads() {
            return DownloadService.interruptedDownloads(getApplicationContext());
        }

        @JavascriptInterface
        public String resumeInterruptedDownload(String id, boolean proxyEnabled, String proxyAddress, String proxyPort,
                                                String proxyScheme, int rateLimitKiB, int fragments) {
            return DownloadService.resumeInterruptedDownload(MainActivity.this, id, proxyEnabled, proxyAddress, proxyPort,
                    proxyScheme, rateLimitKiB, fragments);
        }

        @JavascriptInterface
        public String deleteInterruptedDownload(String id) {
            return DownloadService.deleteInterruptedDownload(getApplicationContext(), id);
        }

        @JavascriptInterface
        public int interruptedCacheLimit() {
            return DownloadService.interruptedCacheLimit(getApplicationContext());
        }

        @JavascriptInterface
        public String saveInterruptedCacheLimit(String value) {
            if (value == null || !value.matches("[0-9]{1,5}")) return "请输入 0–10240 GiB 的整数。";
            int gib = Integer.parseInt(value);
            if (gib > InterruptedDownloads.MAX_LIMIT_GIB) return "请输入 0–10240 GiB 的整数。";
            return DownloadService.saveInterruptedCacheLimit(getApplicationContext(), gib) ? "" : "无法保存缓存上限。";
        }

        @JavascriptInterface
        public String clipboardText() {
            ClipboardManager clipboard = getSystemService(ClipboardManager.class);
            ClipData clip = clipboard.getPrimaryClip();
            if (clip == null || clip.getItemCount() == 0) return "";
            CharSequence text = clip.getItemAt(0).getText();
            return text == null ? "" : text.toString();
        }

        @JavascriptInterface
        public String start(String url, int height, boolean proxyEnabled, String proxyAddress, String proxyPort,
                            boolean subtitles, int rateLimitKiB, String videoContainer, String videoCodec,
                            String proxyScheme, int fragments, String outputMode, String audioFormat, boolean cover,
                            String gifQuality, String imageQuality) {
            return DownloadService.enqueue(MainActivity.this, url, height, proxyEnabled, proxyAddress, proxyPort,
                    subtitles, rateLimitKiB, outputMode, videoCodec, proxyScheme, fragments, audioFormat, cover, null,
                    consumeBatchQualityPolicy(), gifQuality, imageQuality);
        }

        @JavascriptInterface
        public String startWithSubtitles(String url, int height, boolean proxyEnabled, String proxyAddress,
                                         String proxyPort, boolean subtitles, int rateLimitKiB, String videoContainer,
                                         String videoCodec, String proxyScheme, int fragments, String outputMode,
                                         String audioFormat, boolean cover, String selection, String gifQuality,
                                         String imageQuality) {
            boolean skipQualityFallback = consumeBatchQualityPolicy();
            if (selection == null) return "请选择有效的字幕轨道。";
            return DownloadService.enqueue(MainActivity.this, url, height, proxyEnabled, proxyAddress, proxyPort,
                    subtitles, rateLimitKiB, outputMode, videoCodec, proxyScheme, fragments, audioFormat, cover, selection,
                    skipQualityFallback, gifQuality, imageQuality);
        }

        @JavascriptInterface
        public String downloadDestination() {
            Context context = getApplicationContext();
            DownloadDestination.Snapshot settings = DownloadDestination.snapshot(context);
            if (settings.tree != null) DownloadDestination.loadMissingLabel(context);
            try {
                return new JSONObject().put("custom", settings.tree != null).put("label", settings.label)
                        .put("classification", settings.classification).put("pending", settings.pending)
                        .put("message", settings.pending ? DownloadDestination.SELECTION_PENDING : settings.message)
                        .put("error", settings.error).toString();
            } catch (JSONException error) {
                throw new IllegalStateException(error);
            }
        }

        @JavascriptInterface
        public String chooseDownloadDestination() {
            String token = DownloadDestination.beginSelection();
            if (token == null) return DownloadDestination.SELECTION_PENDING;
            runOnUiThread(() -> {
                if (!DownloadDestination.isCurrentSelection(token)) return;
                if (isFinishing() || isDestroyed()) {
                    DownloadDestination.finishSelection(token, "", false);
                    return;
                }
                try {
                    Intent picker = DownloadDestination.pickerIntent();
                    Uri tree = DownloadDestination.currentTree(getApplicationContext());
                    if (tree != null) picker.putExtra(DocumentsContract.EXTRA_INITIAL_URI, DownloadDestination.treeDocument(tree));
                    destinationPickerToken = token;
                    startActivityForResult(picker, PICK_DOWNLOAD_DIRECTORY);
                } catch (RuntimeException error) {
                    destinationPickerToken = null;
                    DownloadDestination.finishSelection(token, "无法打开系统目录选择器。", true);
                }
            });
            return "";
        }

        @JavascriptInterface
        public String resetDownloadDestination() {
            try {
                DownloadDestination.reset(getApplicationContext());
                return "";
            } catch (IOException | RuntimeException error) {
                return "无法恢复默认下载目录。";
            }
        }

        @JavascriptInterface
        public String setDownloadClassification(String classification) {
            return DownloadDestination.setClassification(getApplicationContext(), classification);
        }

        @JavascriptInterface
        public void importLinks() {
            runOnUiThread(() -> {
                if (isCurrentPage(source)) pickLinkDocument();
            });
        }

        @JavascriptInterface
        public String linksImportState() {
            return downloadPageState.linksImportState();
        }

        @JavascriptInterface
        public String downloadDefaults() {
            SharedPreferences defaults = getSharedPreferences(DOWNLOAD_DEFAULTS, MODE_PRIVATE);
            try {
                return new JSONObject().put(HEIGHT, defaults.getInt(HEIGHT, 0))
                        .put(SUBTITLES, defaults.getBoolean(SUBTITLES, false))
                        .put(RATE_LIMIT, defaults.getInt(RATE_LIMIT, 0))
                        .put(VIDEO_CONTAINER, defaults.getString(VIDEO_CONTAINER, "mp4"))
                        .put(VIDEO_CODEC, defaults.getString(VIDEO_CODEC, "auto"))
                        .put(OUTPUT_MODE, defaults.getString(OUTPUT_MODE, defaults.getInt(HEIGHT, 0) == -3 ? "audio" : "video"))
                        .put(AUDIO_FORMAT, defaults.getString(AUDIO_FORMAT, "m4a"))
                        .put(GIF_QUALITY, defaults.getString(GIF_QUALITY, MediaTracks.GifQuality.STANDARD.id))
                        .put(IMAGE_QUALITY, defaults.getString(IMAGE_QUALITY, TwitterImages.Quality.ORIGINAL.id))
                        .put(COVER, defaults.getBoolean(COVER, false))
                        .put(FRAGMENTS, defaults.getInt(FRAGMENTS, 1)).toString();
            } catch (JSONException error) {
                throw new IllegalStateException(error);
            }
        }

        @JavascriptInterface
        public String saveDownloadDefaults(int height, boolean subtitles, int rateLimitKiB,
                                           String videoContainer, String videoCodec, int fragments, String outputMode,
                                           String audioFormat, boolean cover, String gifQuality, String imageQuality) {
            String error = validateDownloadOptions(height, rateLimitKiB, videoCodec, fragments, outputMode, audioFormat,
                    gifQuality, imageQuality);
            if (!error.isEmpty()) return error;
            boolean written = getSharedPreferences(DOWNLOAD_DEFAULTS, MODE_PRIVATE).edit()
                    .putInt(HEIGHT, height).putBoolean(SUBTITLES, subtitles).putInt(RATE_LIMIT, rateLimitKiB)
                    .putString(VIDEO_CONTAINER, "mp4").putString(VIDEO_CODEC, videoCodec).putString(OUTPUT_MODE, outputMode)
                    .putString(AUDIO_FORMAT, audioFormat).putBoolean(COVER, cover)
                    .putString(GIF_QUALITY, gifQuality)
                    .putString(IMAGE_QUALITY, imageQuality)
                    .putInt(FRAGMENTS, fragments).commit();
            return written ? "" : "无法保存默认下载选项。";
        }

        @JavascriptInterface
        public String downloadPresets() {
            synchronized (DOWNLOAD_PRESETS_LOCK) {
                try {
                    SharedPreferences store = getSharedPreferences(DOWNLOAD_PRESETS, MODE_PRIVATE);
                    return new JSONArray(store.getString(PRESET_ENTRIES, "[]")).toString();
                } catch (JSONException | RuntimeException error) {
                    return null;
                }
            }
        }

        @JavascriptInterface
        public String saveDownloadPreset(String input, int height, boolean subtitles, int rateLimitKiB,
                                         String videoContainer, String videoCodec, int fragments, String outputMode,
                                         String audioFormat, boolean cover, String gifQuality, String imageQuality) {
            String name = validatedPresetName(input);
            if (name == null) return "预设名称需为 1–40 个字符。";
            String invalidOptions = validateDownloadOptions(height, rateLimitKiB, videoCodec, fragments, outputMode,
                    audioFormat, gifQuality, imageQuality);
            if (!invalidOptions.isEmpty()) return invalidOptions;
            synchronized (DOWNLOAD_PRESETS_LOCK) {
                try {
                    SharedPreferences store = getSharedPreferences(DOWNLOAD_PRESETS, MODE_PRIVATE);
                    String previous = store.getString(PRESET_ENTRIES, "[]");
                    JSONArray presets = new JSONArray(previous);
                    JSONObject item = new JSONObject().put("name", name).put(HEIGHT, height)
                            .put(SUBTITLES, subtitles).put(RATE_LIMIT, rateLimitKiB)
                            .put(VIDEO_CONTAINER, "mp4").put(VIDEO_CODEC, videoCodec).put(FRAGMENTS, fragments)
                            .put(OUTPUT_MODE, outputMode).put(AUDIO_FORMAT, audioFormat).put(COVER, cover)
                            .put(GIF_QUALITY, gifQuality);
                    item.put(IMAGE_QUALITY, imageQuality);
                    int index = downloadPresetIndex(presets, name);
                    presets.put(index == -1 ? presets.length() : index, item);
                    return writeDownloadPresets(store, previous, presets) ? "" : "无法保存配置预设。";
                } catch (JSONException | RuntimeException error) {
                    return "无法保存配置预设。";
                }
            }
        }

        @JavascriptInterface
        public String deleteDownloadPreset(String input) {
            String name = validatedPresetName(input);
            if (name == null) return "预设名称需为 1–40 个字符。";
            synchronized (DOWNLOAD_PRESETS_LOCK) {
                try {
                    SharedPreferences store = getSharedPreferences(DOWNLOAD_PRESETS, MODE_PRIVATE);
                    String previous = store.getString(PRESET_ENTRIES, "[]");
                    JSONArray presets = new JSONArray(previous);
                    int index = downloadPresetIndex(presets, name);
                    if (index == -1) return "";
                    presets.remove(index);
                    return writeDownloadPresets(store, previous, presets) ? "" : "无法删除配置预设。";
                } catch (JSONException | RuntimeException error) {
                    return "无法删除配置预设。";
                }
            }
        }

        @JavascriptInterface
        public String engineInfo() {
            try {
                String version = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
                return new JSONObject().put("appVersion", version)
                        .put("engineVersion", getString(R.string.bundled_engine_version)).toString();
            } catch (PackageManager.NameNotFoundException | JSONException error) {
                return "{}";
            }
        }

        @JavascriptInterface
        public void checkAppUpdate() {
            runOnUiThread(MainActivity.this::requestManualAppUpdate);
        }

        @JavascriptInterface
        public void openAppUpdate() {
            runOnUiThread(() -> {
                if (!isFinishing() && !isDestroyed() && availableAppUpdate != null) {
                    openUpdateDownload(availableAppUpdate);
                }
            });
        }

        @JavascriptInterface
        public String updateDownloadState() {
            return AppUpdateDownload.snapshot(getApplicationContext());
        }

        @JavascriptInterface
        public void stopAppUpdate() {
            if (isCurrentPage(source)) AppUpdateDownload.cancel(getApplicationContext());
        }

        @JavascriptInterface
        public String retryAppUpdate() {
            if (!isCurrentPage(source)) return "请重新打开应用后再试。";
            return AppUpdateDownload.retry(getApplicationContext());
        }

        @JavascriptInterface
        public void installAppUpdate() {
            runOnUiThread(() -> {
                if (!isCurrentPage(source)) return;
                File apk = AppUpdateDownload.readyApk(getApplicationContext());
                String version = AppUpdateDownload.readyVersion(getApplicationContext());
                String message = AppUpdateInstaller.install(MainActivity.this, apk, version);
                if (!message.isEmpty()) {
                    source.evaluateJavascript("window.showUpdateDownloadMessage(" + JSONObject.quote(message) + ")", null);
                }
            });
        }

        @JavascriptInterface
        public void openManualAppUpdate() {
            runOnUiThread(() -> {
                if (!isCurrentPage(source)) return;
                String version = AppUpdateDownload.targetVersion(getApplicationContext());
                if (version == null && availableAppUpdate != null) version = availableAppUpdate.versionName;
                if (AppUpdates.parseVersion(version) != null) {
                    openProjectLink(Uri.parse(AppUpdates.releasePage(version)), "无法打开该版本的发布页。");
                }
            });
        }

        @JavascriptInterface
        public void respondToAppDialog(int id, String choice) {
            runOnUiThread(() -> {
                AppDialog current = appDialog;
                if (!isCurrentPage(source) || current == null || current.id != id
                        || !current.actions.containsKey(choice)) return;
                appDialog = null;
                Runnable action = current.actions.get(choice);
                if (action != null) action.run();
                source.post(MainActivity.this::maybeShowStartupUpdate);
            });
        }

        @JavascriptInterface
        public boolean isAgreementAccepted() {
            return hasAcceptedAgreement();
        }

        @JavascriptInterface
        public boolean acceptAgreement() {
            SharedPreferences agreement = getSharedPreferences(AGREEMENT_PREFERENCES, MODE_PRIVATE);
            int previousVersion = agreement.getInt(ACCEPTED_AGREEMENT_VERSION, 0);
            if (previousVersion == AGREEMENT_VERSION) return true;
            if (agreement.edit().putInt(ACCEPTED_AGREEMENT_VERSION, AGREEMENT_VERSION).commit()) {
                runOnUiThread(() -> {
                    maybeShowBatterySetup();
                    maybeShowUpdateProgress();
                    maybeCheckStartupUpdate();
                });
                return true;
            }
            agreement.edit().putInt(ACCEPTED_AGREEMENT_VERSION, previousVersion).apply();
            return false;
        }

        @JavascriptInterface
        public void openDownloadDirectory() {
            runOnUiThread(MainActivity.this::browseDownloadDirectory);
        }

        @JavascriptInterface
        public void openProjectPage() {
            openProjectLink(PROJECT_PAGE, "无法打开项目主页。");
        }

        @JavascriptInterface
        public String inspectFanbox(String url, boolean proxy, String scheme, String address, String port) {
            try {
                return FanboxArchive.inspect(url, FanboxArchive.manualProxy(proxy, scheme, address, port));
            } catch (IllegalArgumentException invalid) {
                return "请输入有效的代理地址和端口（1–65535）。";
            }
        }

        @JavascriptInterface
        public String archiveFanbox(boolean proxy, String scheme, String address, String port) {
            try {
                return FanboxArchive.archive(getApplicationContext(), FanboxArchive.manualProxy(proxy, scheme, address, port));
            } catch (IllegalArgumentException invalid) {
                return "请输入有效的代理地址和端口（1–65535）。";
            }
        }

        @JavascriptInterface
        public void cancelFanbox() {
            FanboxArchive.cancel();
        }

        @JavascriptInterface
        public String fanboxState() {
            return FanboxArchive.snapshot();
        }

        @JavascriptInterface
        public String inspectCollection(String url, boolean proxyEnabled, String proxyAddress, String proxyPort,
                                        String proxyScheme) {
            return DownloadService.inspectCollection(getApplicationContext(), url, proxyEnabled, proxyAddress,
                    proxyPort, proxyScheme);
        }

        @JavascriptInterface
        public String collectionState() {
            return DownloadService.collectionState();
        }

        @JavascriptInterface
        public void inspectTwitterMedia(String token, String urls, boolean proxyEnabled, String proxyAddress,
                                        String proxyPort, String proxyScheme) {
            if (isCurrentPage(source)) {
                twitterMediaInspection.inspect(getApplicationContext(), token, urls, proxyEnabled, proxyAddress,
                        proxyPort, proxyScheme);
            }
        }

        @JavascriptInterface
        public String twitterMediaState() {
            return twitterMediaInspection.snapshot();
        }

        @JavascriptInterface
        public void cancelCollection() {
            DownloadService.cancelCollection();
        }

        @JavascriptInterface
        public String inspectSubtitles(String url, boolean proxyEnabled, String proxyAddress, String proxyPort,
                                       String proxyScheme) {
            return DownloadService.inspectSubtitles(getApplicationContext(), url, proxyEnabled, proxyAddress,
                    proxyPort, proxyScheme);
        }

        @JavascriptInterface
        public String subtitleState() {
            return DownloadService.collectionState();
        }

        @JavascriptInterface
        public void cancelSubtitles() {
            DownloadService.cancelCollection();
        }

        @JavascriptInterface
        public void cancel() {
            DownloadService.cancel();
        }

        @JavascriptInterface
        public void skipCurrent() {
            DownloadService.skipCurrent();
        }

        @JavascriptInterface
        public String snapshot() {
            return DownloadService.snapshot();
        }

        @JavascriptInterface
        public int historyRevision() {
            return DownloadHistory.revision();
        }

        @JavascriptInterface
        public boolean requestDownloadHistory(int requestId) {
            Context context = getApplicationContext();
            return submitHistoryRequest(requestId, () -> DownloadHistory.list(context));
        }

        @JavascriptInterface
        public boolean requestDeleteDownloadHistory(int requestId, String id, boolean deleteFiles) {
            Context context = getApplicationContext();
            return submitHistoryRequest(requestId, () -> {
                if (DownloadService.isActiveJob(id)) return "任务仍在保存文件，请完成后再删除。";
                if (DownloadService.isRecoveringOutputs() || DownloadDestination.isRecovering(context, id)) {
                    return "正在恢复下载记录，请稍后再删除。";
                }
                DownloadHistory.Deletion result = DownloadHistory.delete(context, id, deleteFiles);
                if (result.mainRemoved || result.audioRemoved) {
                    DownloadService.refreshDeletedMedia(id, result.mainRemoved, result.audioRemoved);
                }
                return result.message;
            });
        }

        private boolean submitHistoryRequest(int requestId, Supplier<String> work) {
            if (requestId <= 0) return false;
            WeakReference<MainActivity> owner = new WeakReference<>(MainActivity.this);
            WeakReference<WebView> target = new WeakReference<>(source);
            try {
                HISTORY_WORKERS.execute(() -> {
                    String payload;
                    try {
                        payload = work.get();
                    } catch (RuntimeException error) {
                        payload = null;
                    }
                    String json = payload == null ? "null" : JSONObject.quote(payload)
                            .replace("\u2028", "\\u2028").replace("\u2029", "\\u2029");
                    String script = "window.dispatchEvent(new CustomEvent('download-history-result', {detail:"
                            + "{requestId:" + requestId + ",payload:" + json + "}}))";
                    new Handler(Looper.getMainLooper()).post(() -> {
                        MainActivity activity = owner.get();
                        WebView view = target.get();
                        if (activity != null && view != null && activity.isCurrentPage(view)) {
                            view.evaluateJavascript(script, null);
                        }
                    });
                });
                return true;
            } catch (RejectedExecutionException busy) {
                return false;
            }
        }

        @JavascriptInterface
        public String playHistoryVideo(String id) {
            Uri media = DownloadHistory.completedVideo(getApplicationContext(), id);
            return media == null ? "找不到可播放的下载记录。" : openSavedMedia(media);
        }

        @JavascriptInterface
        public String playHistoryAudio(String id) {
            Uri media = DownloadHistory.completedAudio(getApplicationContext(), id);
            return media == null ? "找不到可播放的独立音频。" : openSavedMedia(media);
        }

        @JavascriptInterface
        public String openHistoryVideoLocation(String id) {
            Uri media = DownloadHistory.completedVideo(getApplicationContext(), id);
            if (media == null) media = DownloadHistory.completedAudio(getApplicationContext(), id);
            return media == null ? "找不到包含文件的下载记录。"
                    : openSavedMediaLocation(media, DownloadHistory.completedDirectory(getApplicationContext(), id));
        }

        @JavascriptInterface
        public String cookieState(String id) {
            return DownloadService.cookieState(getApplicationContext(), Platform.fromId(id));
        }

        @JavascriptInterface
        public String setPlatformCookiesEnabled(String id, boolean enabled) {
            return DownloadService.setPlatformCookiesEnabled(getApplicationContext(), Platform.fromId(id), enabled);
        }

        @JavascriptInterface
        public void importCookies(String id) {
            Platform platform = Platform.fromId(id);
            if (platform != null) runOnUiThread(() -> pickCookies(platform));
        }

        @JavascriptInterface
        public void removeCookies(String id) {
            Platform platform = Platform.fromId(id);
            if (platform != null) {
                runOnUiThread(() -> DownloadService.changeCookies(getApplicationContext(), platform, null, null));
            }
        }

        @JavascriptInterface
        public void playVideo() {
            Uri media = DownloadService.completedVideo();
            if (media == null) return;
            String message = openSavedMedia(media);
            if (!message.isEmpty()) {
                runOnUiThread(() -> Toast.makeText(MainActivity.this, message, Toast.LENGTH_SHORT).show());
            }
        }

        @JavascriptInterface
        public String playCompanionAudio() {
            Uri media = DownloadService.completedAudio();
            return media == null ? "找不到本次下载的独立音频。" : openSavedMedia(media);
        }

        @JavascriptInterface
        public String openVideoLocation() {
            Uri media = DownloadService.completedVideo();
            if (media == null) media = DownloadService.completedAudio();
            return media == null ? "找不到本次下载的文件。" : openSavedMediaLocation(media, DownloadService.completedDirectory());
        }
    }
}
