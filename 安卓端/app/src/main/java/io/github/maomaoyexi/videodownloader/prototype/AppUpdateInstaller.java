package io.github.maomaoyexi.videodownloader.prototype;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.net.Uri;
import android.provider.Settings;
import android.widget.Toast;

import java.io.File;
import java.io.IOException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;

final class AppUpdateInstaller {
    private AppUpdateInstaller() {}

    static void verify(Context context, File apk, String versionName) throws IOException {
        if (apk == null || !apk.isFile() || apk.length() <= 0 || AppUpdates.parseVersion(versionName) == null) {
            throw new IOException("更新包不存在或发布版本无效。");
        }

        PackageManager manager = context.getPackageManager();
        String packageName = context.getPackageName();
        PackageInfo candidate;
        PackageInfo installed;
        try {
            candidate = manager.getPackageArchiveInfo(apk.getAbsolutePath(), PackageManager.GET_SIGNING_CERTIFICATES);
            installed = manager.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES);
        } catch (PackageManager.NameNotFoundException | RuntimeException error) {
            throw new IOException("无法读取更新包或当前应用的安装信息。", error);
        }

        if (candidate == null) throw new IOException("更新包无法读取或 APK 签名校验失败。");
        if (!packageName.equals(candidate.packageName)) {
            throw new IOException("更新包与当前应用的包名不同，无法覆盖安装。");
        }
        if (!versionName.equals(candidate.versionName)) {
            throw new IOException("更新包的版本号与 GitHub 发布版本不一致。");
        }
        if (candidate.getLongVersionCode() <= installed.getLongVersionCode()) {
            throw new IOException("更新包的版本代码未高于当前已安装版本。");
        }
        if (!sameSigners(installed.signingInfo, candidate.signingInfo)) {
            throw new IOException("更新包的签名与当前应用不一致，无法覆盖安装。");
        }
    }

    private static boolean sameSigners(SigningInfo installed, SigningInfo candidate) {
        if (installed == null || candidate == null) return false;
        Signature[] installedSigners = installed.getApkContentsSigners();
        Signature[] candidateSigners = candidate.getApkContentsSigners();
        return installedSigners != null && installedSigners.length > 0
                && candidateSigners != null && installedSigners.length == candidateSigners.length
                && new HashSet<>(Arrays.asList(installedSigners)).equals(new HashSet<>(Arrays.asList(candidateSigners)));
    }

    static String install(Activity activity, File apk, String versionName) {
        if (apk == null || versionName == null || !apk.equals(AppUpdateDownload.readyApk(activity))
                || !versionName.equals(AppUpdateDownload.readyVersion(activity))) {
            return "已校验的更新包不可用，请重新下载。";
        }

        PackageManager manager = activity.getPackageManager();
        try {
            if (!manager.canRequestPackageInstalls()) {
                Uri app = Uri.fromParts("package", activity.getPackageName(), null);
                activity.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, app));
                Toast.makeText(activity, "允许后返回应用，再点「安装更新」。", Toast.LENGTH_LONG).show();
                return "";
            }

            Intent intent = new Intent(Intent.ACTION_VIEW)
                    .setDataAndType(AppUpdateFileProvider.uriFor(activity, apk), AppUpdateFileProvider.APK_MIME_TYPE)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            List<ResolveInfo> installers = manager.queryIntentActivities(intent,
                    PackageManager.MATCH_SYSTEM_ONLY | PackageManager.MATCH_DEFAULT_ONLY);
            if (installers.isEmpty()) return "找不到系统安装器，可以手动下载更新。";
            ActivityInfo installer = installers.get(0).activityInfo;
            activity.startActivity(intent.setClassName(installer.packageName, installer.name));
            return "";
        } catch (ActivityNotFoundException | SecurityException error) {
            return "无法打开系统安装器或安装授权设置，可以手动下载更新。";
        }
    }
}
