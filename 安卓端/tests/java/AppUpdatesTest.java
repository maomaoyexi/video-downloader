package io.github.maomaoyexi.videodownloader.prototype;

public final class AppUpdatesTest {
    public static void main(String[] args) {
        int[] installed = AppUpdates.parseVersion("1.1.1");
        AppUpdates.Release first = release("1.1.2");
        AppUpdates.Release next = release("1.1.3");

        check(AppUpdates.shouldPrompt(AppUpdates.resultFor(first, installed).release, null));
        check(!AppUpdates.shouldPrompt(AppUpdates.resultFor(first, installed).release, "1.1.2"));
        check(AppUpdates.shouldPrompt(AppUpdates.resultFor(next, installed).release, "1.1.2"));
        check(!AppUpdates.shouldPrompt(AppUpdates.resultFor(first, installed).release, "1.1.3"));
        check(AppUpdates.shouldPrompt(release("1.1.10"), "1.1.9"));
        check(AppUpdates.shouldPrompt(first, "invalid"));
        check(!AppUpdates.shouldPrompt(AppUpdates.resultFor(first, AppUpdates.parseVersion("1.1.2")).release, null));
        check(!AppUpdates.shouldPrompt(AppUpdates.Result.error("offline").release, null));

        AppUpdates.Result manual = AppUpdates.resultFor(first, installed);
        check("available".equals(manual.status) && manual.release == first);
        System.out.println("AppUpdatesTest passed");
    }

    private static AppUpdates.Release release(String version) {
        return new AppUpdates.Release(version, AppUpdates.parseVersion(version), "", "", 1024, "");
    }

    private static void check(boolean value) {
        if (!value) throw new AssertionError("Update prompt policy");
    }
}
