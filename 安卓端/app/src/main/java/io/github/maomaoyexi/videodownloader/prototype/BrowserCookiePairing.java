package io.github.maomaoyexi.videodownloader.prototype;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.os.PersistableBundle;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;
import android.widget.Toast;

import io.github.maomaoyexi.videodownloader.prototype.PlatformCookies.Platform;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

final class BrowserCookiePairing {
    private static final String[][] FIREFOX_BROWSERS = {
            {"org.mozilla.firefox", "Firefox"},
            {"org.mozilla.firefox_beta", "Firefox Beta"},
            {"org.mozilla.fenix", "Firefox Nightly"}
    };
    private static final String BROWSER = "paired_browser";
    private static final Uri BROWSER_PROBE_URL = Uri.parse("http://127.0.0.1:49152/cookie-bridge/v1/");
    private static final Uri CHROMIUM_EXTENSION_URL = Uri.parse(
            "https://github.com/maomaoyexi/video-downloader/releases/tag/cookie-bridge-chromium-v0.1.6");

    private final Activity activity;
    private final WebView page;
    private final Context context;
    private final SharedPreferences preferences;
    private volatile String activePlatform = "";
    private BrowserCookieReceiver.Session activeSession;
    private boolean closed;

    BrowserCookiePairing(Activity activity, WebView page) {
        this.activity = activity;
        this.page = page;
        this.context = activity.getApplicationContext();
        this.preferences = context.getSharedPreferences("debug_cookie_bridge_ui", Context.MODE_PRIVATE);
        page.addJavascriptInterface(this, "BrowserCookiePrototype");
    }

    @JavascriptInterface
    public void pair() {
        activity.runOnUiThread(this::chooseBrowser);
    }

    @JavascriptInterface
    public void showGuide() {
        activity.runOnUiThread(this::showPairingGuide);
    }

    @JavascriptInterface
    public void fetch(String id) {
        Platform platform = Platform.fromId(id);
        if (platform != null) activity.runOnUiThread(() -> openBrowser(platform));
    }

    @JavascriptInterface
    public String currentPlatform() {
        return activePlatform;
    }

    @JavascriptInterface
    public void cancel() {
        activity.runOnUiThread(() -> {
            if (activeSession != null) activeSession.cancel();
        });
    }

    private void chooseBrowser() {
        if (closed || activeSession != null) return;
        new AlertDialog.Builder(activity)
                .setTitle("选择配对浏览器")
                .setItems(new String[]{"Firefox", "其他浏览器（支持本地导入扩展）"}, (dialog, choice) -> {
                    if (choice == 0) {
                        chooseKnownBrowser(FIREFOX_BROWSERS, "Firefox");
                    } else {
                        chooseOtherBrowser();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showPairingGuide() {
        if (closed) return;
        AlertDialog guide = new AlertDialog.Builder(activity)
                .setTitle("浏览器配对教程")
                .setMessage("安装扩展\n"
                        + "Firefox 安卓版 142 或以上：取得开发者提供的 Mozilla 签名 .xpi 文件后，打开「设置 → 关于 Firefox」，"
                        + "连续点 Firefox 图标 5 次。回到设置，点「从文件安装扩展」，选择刚下载的文件并确认安装。"
                        + "没有签名文件时，可在应用中导入 cookies.txt。\n\n"
                        + "其他浏览器：点「其他浏览器扩展」，从 GitHub 下载 Chromium 版 .zip 或 .crx，按浏览器支持的格式选一个。"
                        + "在该浏览器的扩展管理中导入下载的文件。\n\n"
                        + "配对并获取 Cookie\n"
                        + "1. 返回「配对浏览器」，选择安装了扩展的浏览器，再点「复制配对码」。\n"
                        + "2. 在浏览器的扩展菜单打开配对扩展，粘贴配对码并保存。授权要使用的站点，"
                        + "并在该浏览器的普通标签页登录 B 站或 YouTube。\n"
                        + "3. 回到 App，在对应平台点「获取 Cookie」。看到「已导入」后，开启该平台的「使用 Cookie」。")
                .setPositiveButton("其他浏览器扩展", null)
                .setNegativeButton("关闭", null)
                .show();
        guide.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> openChromiumExtension());
    }

    private void openChromiumExtension() {
        try {
            activity.startActivity(new Intent(Intent.ACTION_VIEW, CHROMIUM_EXTENSION_URL)
                    .addCategory(Intent.CATEGORY_BROWSABLE));
        } catch (ActivityNotFoundException | SecurityException error) {
            show("无法打开 GitHub，请检查设备的浏览器设置。");
        }
    }

    private void chooseKnownBrowser(String[][] browsers, String familyName) {
        Map<String, String> candidates = new LinkedHashMap<>();
        for (String[] browser : browsers) {
            candidates.put(browser[0], browser[1]);
        }
        showBrowserChoices(candidates, "选择 " + familyName + " 版本",
                "未找到可配对的 " + familyName + "，请先安装浏览器和配套扩展。", true);
    }

    private void chooseOtherBrowser() {
        PackageManager packageManager = activity.getPackageManager();
        Map<String, String> candidates = new LinkedHashMap<>();
        candidates.put("com.android.browser", "");
        candidates.put("com.mi.globalbrowser", "");
        Intent browserCategory = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_BROWSER);
        for (ResolveInfo match : packageManager.queryIntentActivities(browserCategory, 0)) {
            ActivityInfo info = match.activityInfo;
            if (info != null && info.exported && isOtherBrowser(info.packageName)) {
                candidates.putIfAbsent(info.packageName, "");
            }
        }
        showBrowserChoices(candidates, "选择已导入扩展的浏览器", "未找到可配对的其他浏览器。你仍可导入 cookies.txt。", false);
    }

    private static boolean isOtherBrowser(String packageName) {
        for (String[] browser : FIREFOX_BROWSERS) {
            if (browser[0].equals(packageName)) return false;
        }
        return !packageName.equals("com.android.chrome") && !packageName.equals("com.chrome.beta")
                && !packageName.equals("com.chrome.dev") && !packageName.equals("com.chrome.canary");
    }

    private void showBrowserChoices(Map<String, String> candidates, String title, String emptyMessage, boolean skipSingleChoice) {
        PackageManager packageManager = activity.getPackageManager();
        // Probe each app separately. Some Android builds only return the default handler for
        // a generic VIEW query, while an unrestricted result also contains non-browser apps.
        List<String> packages = new ArrayList<>();
        List<CharSequence> labels = new ArrayList<>();
        for (Map.Entry<String, String> candidate : candidates.entrySet()) {
            String name = candidate.getKey();
            ActivityInfo info = resolveBrowser(browserIntent(BROWSER_PROBE_URL, name));
            if (info == null) continue;
            packages.add(name);
            CharSequence label = candidate.getValue();
            if (label.length() == 0) label = info.applicationInfo.loadLabel(packageManager);
            labels.add(label);
        }
        if (packages.isEmpty()) {
            show(emptyMessage);
            return;
        }
        if (skipSingleChoice && packages.size() == 1) {
            showPairing(packages.get(0), labels.get(0));
            return;
        }
        new AlertDialog.Builder(activity)
                .setTitle(title)
                .setItems(labels.toArray(new CharSequence[0]), (dialog, choice) ->
                        showPairing(packages.get(choice), labels.get(choice)))
                .setNegativeButton("取消", null)
                .show();
    }

    private ActivityInfo resolveBrowser(Intent intent) {
        PackageManager packages = activity.getPackageManager();
        for (ResolveInfo match : packages.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)) {
            ActivityInfo info = match.activityInfo;
            if (info != null && info.exported && intent.getPackage().equals(info.packageName)) return info;
        }
        return null;
    }

    private static Intent browserIntent(Uri url, String browser) {
        return new Intent(Intent.ACTION_VIEW, url)
                .addCategory(Intent.CATEGORY_BROWSABLE)
                .setPackage(browser);
    }

    private void showPairing(String browser, CharSequence label) {
        new AlertDialog.Builder(activity)
                .setTitle("配对 " + label)
                .setMessage("自动回填需要浏览器支持安装和运行配套扩展。复制配对码，在扩展中粘贴并授权站点。"
                        + "\n\n重置配对码后，之前配对过的扩展需要重新配对。")
                .setPositiveButton("复制配对码", (dialog, which) -> copyPairingCode(browser, false))
                .setNeutralButton("重置并复制", (dialog, which) -> copyPairingCode(browser, true))
                .setNegativeButton("取消", null)
                .show();
    }

    private void copyPairingCode(String browser, boolean rotate) {
        try {
            ClipboardManager clipboard = activity.getSystemService(ClipboardManager.class);
            if (clipboard == null) throw new IllegalStateException();
            String code = rotate ? BrowserCookieReceiver.rotatePairingCode(context) : BrowserCookieReceiver.pairingCode(context);
            ClipData clip = ClipData.newPlainText("浏览器配对码", code);
            PersistableBundle extras = new PersistableBundle();
            extras.putBoolean("android.content.extra.IS_SENSITIVE", true);
            clip.getDescription().setExtras(extras);
            clipboard.setPrimaryClip(clip);
            preferences.edit().putString(BROWSER, browser).apply();
            show("配对码已复制，请在浏览器扩展中粘贴。");
        } catch (IllegalStateException error) {
            show("无法生成或复制配对码，请重试。");
        }
    }

    private void openBrowser(Platform platform) {
        if (closed || activeSession != null) return;
        String browser = preferences.getString(BROWSER, "");
        if (browser.isEmpty()) {
            chooseBrowser();
            return;
        }
        if (resolveBrowser(browserIntent(BROWSER_PROBE_URL, browser)) == null) {
            show("已配对的浏览器不可用或无法打开本机回填页，请重新选择。");
            chooseBrowser();
            return;
        }

        String token = UUID.randomUUID().toString();
        if (!DownloadService.beginCookiePicker(platform, token)) return;
        activePlatform = platform.id;
        try {
            activeSession = BrowserCookieReceiver.start(context, platform, new BrowserCookieReceiver.Listener() {
                @Override
                public void onCookieData(byte[] body) {
                    activity.runOnUiThread(() -> {
                        activeSession = null;
                        activePlatform = "";
                        if (closed) {
                            DownloadService.closeCookiePicker(platform, token, "");
                        } else {
                            DownloadService.changeCookiesFromStream(context, platform,
                                    () -> new ByteArrayInputStream(body), token);
                        }
                    });
                }

                @Override
                public void onFailure(String message) {
                    activity.runOnUiThread(() -> {
                        activeSession = null;
                        activePlatform = "";
                        DownloadService.closeCookiePicker(platform, token, message);
                    });
                }
            });
            Intent launch = browserIntent(Uri.parse(activeSession.url), browser);
            if (resolveBrowser(launch) == null) throw new ActivityNotFoundException();
            activity.startActivity(launch);
        } catch (IOException | IllegalStateException error) {
            activePlatform = "";
            DownloadService.closeCookiePicker(platform, token, "无法启动本机 Cookie 接收，请重试。");
        } catch (ActivityNotFoundException | SecurityException error) {
            DownloadService.closeCookiePicker(platform, token, "无法打开配对的浏览器，请重新配对。");
            activeSession.cancel();
        }
    }

    private void show(String message) {
        Toast.makeText(activity, message, Toast.LENGTH_LONG).show();
    }

    void close() {
        closed = true;
        if (activeSession != null) activeSession.cancel();
        page.removeJavascriptInterface("BrowserCookiePrototype");
    }
}
