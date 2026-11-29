package io.github.maomaoyexi.videodownloader.prototype;

import android.app.Activity;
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

import io.github.maomaoyexi.videodownloader.prototype.PlatformCookies.Platform;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.Collections;
import java.util.LinkedHashMap;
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
    private static final Uri FIREFOX_EXTENSION_URL = Uri.parse(
            "https://addons.mozilla.org/firefox/downloads/file/5324935/8fe31cbd6916446d9b33-1.0.0.xpi");
    private static final Uri CHROMIUM_EXTENSION_URL = Uri.parse(
            "https://github.com/maomaoyexi/video-downloader/releases/tag/cookie-bridge-chromium-v1.0.0");

    private final Activity activity;
    private final Context context;
    private final WebView page;
    private final SharedPreferences preferences;
    private volatile boolean closed;

    BrowserCookiePairing(Activity activity, WebView page) {
        this.activity = activity;
        this.context = activity.getApplicationContext();
        this.page = page;
        this.preferences = context.getSharedPreferences("debug_cookie_bridge_ui", Context.MODE_PRIVATE);
        page.addJavascriptInterface(this, "BrowserCookiePrototype");
    }

    @JavascriptInterface
    public String browserChoices(String family) {
        if (closed) return "[]";
        JSONArray choices = new JSONArray();
        PackageManager packageManager = context.getPackageManager();
        try {
            // Probe each candidate separately. Some Android builds only return the default handler
            // for a generic VIEW query, and unrestricted queries may also contain non-browser apps.
            for (Map.Entry<String, String> candidate : browserCandidates(family).entrySet()) {
                String name = candidate.getKey();
                ActivityInfo info = resolveBrowser(browserIntent(BROWSER_PROBE_URL, name));
                if (info == null) continue;
                String label = candidate.getValue();
                if (label.isEmpty()) label = info.applicationInfo.loadLabel(packageManager).toString();
                choices.put(new JSONObject().put("packageName", name).put("label", label));
            }
            return choices.toString();
        } catch (JSONException error) {
            return "[]";
        }
    }

    @JavascriptInterface
    public void copyPairingCode(String family, String packageName, boolean rotate) {
        activity.runOnUiThread(() -> {
            if (!isPageOpen()) return;
            if (BrowserCookieReceiver.current() != null) {
                feedback("pair", "正在获取 Cookie，请稍后再配对。", true);
                return;
            }
            if (!browserCandidates(family).containsKey(packageName)
                    || resolveBrowser(browserIntent(BROWSER_PROBE_URL, packageName)) == null) {
                feedback("pair", "所选浏览器不可用，请返回上一步重新选择。", true);
                return;
            }
            copyCodeToClipboard(packageName, rotate);
        });
    }

    @JavascriptInterface
    public void openExtension(String family) {
        activity.runOnUiThread(() -> {
            if (!isPageOpen()) return;
            if ("firefox".equals(family)) openFirefoxExtension();
            if ("other".equals(family)) openChromiumExtension();
        });
    }

    @JavascriptInterface
    public void fetch(String id) {
        Platform platform = Platform.fromId(id);
        if (platform != null) {
            activity.runOnUiThread(() -> openBrowser(platform));
        }
    }

    @JavascriptInterface
    public String currentPlatform() {
        BrowserCookieReceiver.Session session = BrowserCookieReceiver.current();
        return session != null && session.isWaiting() ? session.platform.id : "";
    }

    @JavascriptInterface
    public void cancel() {
        activity.runOnUiThread(() -> {
            BrowserCookieReceiver.Session session = BrowserCookieReceiver.current();
            if (isPageOpen() && session != null) session.cancel();
        });
    }

    private void openFirefoxExtension() {
        for (String[] browser : FIREFOX_BROWSERS) {
            try {
                activity.startActivity(browserIntent(FIREFOX_EXTENSION_URL, browser[0]));
                return;
            } catch (ActivityNotFoundException | SecurityException error) {
                // Try the next Firefox channel.
            }
        }
        feedback("guide", "请先安装 Firefox 安卓版 142 或以上，再试一次。", true);
    }

    private void openChromiumExtension() {
        try {
            activity.startActivity(new Intent(Intent.ACTION_VIEW, CHROMIUM_EXTENSION_URL)
                    .addCategory(Intent.CATEGORY_BROWSABLE));
        } catch (ActivityNotFoundException | SecurityException error) {
            feedback("guide", "无法打开 GitHub，请检查设备的浏览器设置。", true);
        }
    }

    private Map<String, String> browserCandidates(String family) {
        Map<String, String> candidates = new LinkedHashMap<>();
        if ("firefox".equals(family)) {
            for (String[] browser : FIREFOX_BROWSERS) {
                candidates.put(browser[0], browser[1]);
            }
            return candidates;
        }
        if (!"other".equals(family)) return candidates;

        PackageManager packageManager = context.getPackageManager();
        candidates.put("com.android.browser", "");
        candidates.put("com.mi.globalbrowser", "");
        Intent browserCategory = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_BROWSER);
        for (ResolveInfo match : packageManager.queryIntentActivities(browserCategory, 0)) {
            ActivityInfo info = match.activityInfo;
            if (info != null && info.exported && isOtherBrowser(info.packageName)) {
                candidates.putIfAbsent(info.packageName, "");
            }
        }
        return candidates;
    }

    private static boolean isOtherBrowser(String packageName) {
        for (String[] browser : FIREFOX_BROWSERS) {
            if (browser[0].equals(packageName)) return false;
        }
        return !packageName.equals("com.android.chrome") && !packageName.equals("com.chrome.beta")
                && !packageName.equals("com.chrome.dev") && !packageName.equals("com.chrome.canary");
    }

    private ActivityInfo resolveBrowser(Intent intent) {
        PackageManager packages = context.getPackageManager();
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

    private void copyCodeToClipboard(String browser, boolean rotate) {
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
            feedback("pair", "配对码已复制，请在浏览器扩展中粘贴。", false);
        } catch (IllegalStateException | SecurityException error) {
            feedback("pair", "无法生成或复制配对码，请重试。", true);
        }
    }

    private void openBrowser(Platform platform) {
        if (!isPageOpen() || BrowserCookieReceiver.current() != null) return;
        String browser = preferences.getString(BROWSER, "");
        if (browser.isEmpty() || resolveBrowser(browserIntent(BROWSER_PROBE_URL, browser)) == null) {
            String message = browser.isEmpty() ? "请先配对已安装扩展的浏览器。"
                    : "已配对的浏览器不可用或无法打开本机回填页，请重新选择。";
            dispatch("browser-cookie-pair", new JSONObject(Collections.singletonMap("message", message)));
            return;
        }

        String token = UUID.randomUUID().toString();
        if (!DownloadService.beginCookiePicker(platform, token)) return;
        BrowserCookieReceiver.Session session;
        try {
            session = BrowserCookieReceiver.start(context, platform, token);
        } catch (IOException | RuntimeException error) {
            DownloadService.closeCookiePicker(platform, token, "无法启动本机 Cookie 接收，请重试。");
            return;
        }
        try {
            Intent launch = browserIntent(Uri.parse(session.url), browser);
            if (resolveBrowser(launch) == null) throw new ActivityNotFoundException();
            activity.startActivity(launch);
        } catch (ActivityNotFoundException | SecurityException error) {
            session.cancel("无法打开配对的浏览器，请重新配对。");
        }
    }

    private void feedback(String action, String message, boolean error) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("action", action);
        detail.put("message", message);
        detail.put("error", error);
        dispatch("browser-cookie-feedback", new JSONObject(detail));
    }

    private void dispatch(String event, JSONObject detail) {
        if (!isPageOpen()) return;
        String json = detail.toString().replace("\u2028", "\\u2028").replace("\u2029", "\\u2029");
        page.evaluateJavascript("window.dispatchEvent(new CustomEvent(" + JSONObject.quote(event)
                + ", {detail:" + json + "}))", null);
    }

    private boolean isPageOpen() {
        return !closed && !activity.isFinishing() && !activity.isDestroyed();
    }

    void close() {
        closed = true;
    }
}
