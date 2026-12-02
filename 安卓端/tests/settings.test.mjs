import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";
import test from "node:test";
import { Window } from "happy-dom";

const html = await readFile(process.env.VD_SETTINGS_TEST_PAGE
    || new URL("../app/src/main/assets/index.html", import.meta.url), "utf8");
const url = "https://youtu.be/jNQXAC9IVRw";

function openPage(context, downloader, browserCookiePrototype) {
    const window = new Window({
        url: "file:///android_asset/index.html",
        settings: {
            enableJavaScriptEvaluation: true,
            disableJavaScriptFileLoading: true,
            disableCSSFileLoading: true,
            suppressInsecureJavaScriptEnvironmentWarning: true,
        },
    });
    context.after(() => window.close());
    let poll;
    window.setInterval = callback => { poll = callback; return 0; };
    window.Downloader = downloader?.readHistoryFixture ? historyFixtureBridge(window, downloader) : downloader;
    window.BrowserCookiePrototype = browserCookiePrototype;
    window.document.write(html);
    window.document.close();
    const element = id => window.document.getElementById(id);
    return {
        window,
        element,
        show: id => !element(id).closest("[hidden], [inert]"),
        click: id => element(id).click(),
        refresh: () => poll(),
    };
}

function historyFixtureBridge(window, { readHistoryFixture, deleteHistoryFixture, ...bridge }) {
    let revision = 0;
    let lastPayload;
    const reply = (requestId, payload) => {
        queueMicrotask(() => window.dispatchEvent(new window.CustomEvent("download-history-result", {
            detail: { requestId, payload },
        })));
        return true;
    };
    return {
        ...bridge,
        historyRevision() {
            const payload = readHistoryFixture();
            if (payload !== lastPayload) {
                revision++;
                lastPayload = payload;
            }
            return revision;
        },
        requestDownloadHistory: requestId => reply(requestId, readHistoryFixture()),
        requestDeleteDownloadHistory: deleteHistoryFixture
            ? (requestId, id, files) => reply(requestId, deleteHistoryFixture(id, files)) : undefined,
    };
}

const settleHistory = () => new Promise(resolve => setImmediate(resolve));

test("首次打开要滚到协议末尾，保存确认后再次打开不弹窗", context => {
    let accepted = false;
    let canSave = false;
    let saveAttempts = 0;
    const downloader = {
        snapshot: () => JSON.stringify({ phase: "等待添加任务", detail: "", percent: -1, busy: false }),
        isAgreementAccepted: () => accepted,
        acceptAgreement: () => {
            saveAttempts++;
            if (canSave) accepted = true;
            return canSave;
        },
    };
    const { window, element, click } = openPage(context, downloader);
    const dialog = element("agreementDialog");
    const text = element("agreementText");
    const confirm = element("agreementConfirm");
    Object.defineProperties(text, {
        clientHeight: { value: 120 },
        scrollHeight: { value: 360 },
    });

    assert.equal(dialog.open, true);
    assert.equal(confirm.disabled, true);
    assert.equal(element("agreementHint").textContent, "下滑阅读完整协议");
    const cancel = new window.Event("cancel", { cancelable: true });
    dialog.dispatchEvent(cancel);
    assert.equal(cancel.defaultPrevented, true);
    text.scrollTop = 100;
    text.dispatchEvent(new window.Event("scroll"));
    assert.equal(confirm.disabled, true);
    assert.equal(element("agreementHint").textContent, "下滑阅读完整协议");
    click("agreementConfirm");
    assert.equal(saveAttempts, 0);

    text.scrollTop = 240;
    text.dispatchEvent(new window.Event("scroll"));
    assert.equal(confirm.disabled, false);
    assert.equal(element("agreementHint").textContent, "已滑到底部");
    click("agreementConfirm");
    assert.equal(dialog.open, true);
    assert.match(element("agreementNote").textContent, /未能保存确认状态/);
    canSave = true;
    click("agreementConfirm");
    assert.equal(dialog.open, false);
    assert.equal(saveAttempts, 2);

    const reopened = openPage(context, downloader);
    assert.equal(reopened.element("agreementDialog").open, false);
    assert.equal(reopened.element("aboutAgreement").open, false);
    assert.equal(reopened.element("aboutAgreementText").textContent.trim(), text.textContent.trim());
});

test("设置目录定位并展开分类，再次选择同一项可折叠", { timeout: 4000 }, async context => {
    const { window, element, show, click } = openPage(context, {
        snapshot: () => JSON.stringify({ phase: "等待添加任务", detail: "", percent: -1, busy: false }),
        cookieState: () => JSON.stringify({ configured: false, busy: false, enabled: false }),
        setPlatformCookiesEnabled: () => "",
        downloadDefaults: () => JSON.stringify({ height: 0, subtitles: false, rateLimitKiB: 0 }),
        saveDownloadDefaults: () => "",
        fanboxState: () => JSON.stringify({ status: "idle" }),
        inspectFanbox: () => "",
        archiveFanbox: () => "",
        cancelFanbox: () => {},
    });
    element("url").value = url;
    click("openSettings");
    const directory = element("settingsDirectory");
    assert.equal(directory.tagName, "NAV");
    assert.equal(directory.getAttribute("aria-label"), "设置目录");
    assert.equal(show("settingsDirectory"), true);

    const panels = {
        proxyDisclosure: "networkPanel",
        cookieDisclosure: "cookieList",
        fanboxDisclosure: "fanboxPanel",
    };
    const entry = id => directory.querySelector(`[data-settings-target="${id}"]`);
    const currentEntry = () => [...directory.querySelectorAll('[aria-current="location"]')];
    assert.equal(entry("defaultsDisclosure"), null);
    assert.equal(entry("outputDisclosure"), null);
    for (const [id, panel] of Object.entries(panels)) {
        assert.ok(entry(id), `目录缺少 ${id}`);
        assert.equal(entry(id).closest("[hidden], [inert]"), null);
        assert.equal(entry(id).getAttribute("aria-controls"), panel);
        assert.equal(entry(id).getAttribute("aria-expanded"), "false");
        assert.equal(show(panel), false);
    }

    const network = entry("proxyDisclosure");
    network.click();
    assert.equal(show("networkPanel"), true);
    assert.equal(network.getAttribute("aria-expanded"), "true");
    assert.deepEqual(currentEntry(), [network]);
    network.click();
    assert.equal(show("networkPanel"), false);
    assert.equal(network.getAttribute("aria-expanded"), "false");
    assert.deepEqual(currentEntry(), [network]);
    assert.equal(show("vpnHint"), true);
    assert.equal(show("cookieHint"), true);
    network.click();
    assert.equal(show("networkPanel"), true);

    const archive = entry("fanboxDisclosure");
    archive.click();
    assert.equal(show("fanboxPanel"), true);
    assert.equal(show("networkPanel"), true, "切换分类应保留已展开的面板");
    assert.deepEqual(currentEntry(), [archive]);
    network.click();
    assert.equal(show("networkPanel"), true, "选择另一项已展开的分类时应保持目标展开");
    assert.deepEqual(currentEntry(), [network]);
    click("proxyDisclosure");
    assert.equal(network.getAttribute("aria-expanded"), "false", "卡片收起按钮与目录开合状态应同步");
    assert.equal(window.history.state.settings, true);
    assert.equal(window.location.hash, "#settings");

    const navigated = new Promise(resolve => window.addEventListener("popstate", resolve, { once: true }));
    click("openSettings");
    await navigated;
    assert.equal(show("downloadForm"), true);
    assert.equal(element("url").value, url);
});

test("浏览器预览的设置目录只显示可用章节", context => {
    const { element, show, click } = openPage(context);
    click("openSettings");
    const directory = element("settingsDirectory");
    const visibleEntry = id => {
        const button = directory.querySelector(`[data-settings-target="${id}"]`);
        return Boolean(button && !button.closest("[hidden], [inert]"));
    };
    assert.equal(visibleEntry("proxyDisclosure"), true);
    assert.equal(visibleEntry("cookieDisclosure"), show("cookieSection"));
    assert.equal(show("transferFields"), false);
    assert.equal(element("outputSection"), null);
    assert.equal(show("downloadDestinationSection"), false);
    assert.equal(element("toolboxSection"), null);
    assert.equal(show("fanboxSection"), false);
    assert.equal(visibleEntry("outputDisclosure"), false);
    assert.equal(visibleEntry("destinationDisclosure"), false);
    assert.equal(visibleEntry("toolboxDisclosure"), false);
    assert.equal(visibleEntry("fanboxDisclosure"), false);
});

test("从设置打开帮助和关于页，返回时保留设置和下载链接", { timeout: 4000 }, async context => {
    let projectOpens = 0;
    const { window, element, show, click } = openPage(context, {
        snapshot: () => JSON.stringify({ phase: "等待添加任务", detail: "", percent: -1, busy: false }),
        engineInfo: () => JSON.stringify({ appVersion: "1.2.3-test", engineVersion: "2026.11.23" }),
        openProjectPage: () => { projectOpens += 1; },
    });
    async function back(action) {
        const navigated = new Promise(resolve => window.addEventListener("popstate", resolve, { once: true }));
        action();
        await navigated;
    }

    element("url").value = url;
    click("openSettings");
    click("proxyDisclosure");
    element("proxyAddress").value = "127.0.0.1";
    element("proxyPort").value = "3128";
    assert.equal(show("openHelp"), true);
    assert.equal(show("openAbout"), true);
    assert.equal(show("downloadDestinationSection"), false);
    assert.doesNotMatch(element("settingsView").textContent, /1\.2\.3-test|2026\.11\.23/);

    click("openHelp");
    assert.equal(show("helpView"), true);
    assert.equal(show("settingsView"), false);
    assert.equal(show("aboutView"), false);
    assert.equal(show("downloadForm"), false);
    assert.equal(element("settingsAction").textContent, "返回设置");
    const topic = element("helpView").querySelector("details:not([open])");
    assert.ok(topic, "帮助页包含可展开的主题");
    topic.querySelector("summary").click();
    assert.equal(topic.open, true);
    const fileHelp = Array.from(element("helpView").querySelectorAll("details"))
        .find(section => section.querySelector("summary").textContent === "找不到下载的文件");
    assert.match(fileHelp.textContent, /设置 → 下载与存储/);
    assert.match(fileHelp.textContent, /按平台和作者.*平台目录下再按作者分文件夹/);
    await back(() => click("openSettings"));
    assert.equal(show("settingsView"), true);
    assert.equal(show("helpView"), false);
    assert.equal(window.document.activeElement, element("openHelp"));

    click("openAbout");
    assert.equal(show("aboutView"), true);
    assert.equal(show("settingsView"), false);
    assert.equal(element("settingsAction").textContent, "返回设置");
    assert.equal(element("aboutAppVersion").textContent, "1.2.3-test");
    assert.equal(element("aboutEngineVersion").textContent, "2026.11.23");
    assert.equal(element("aboutProjectLink").href, "https://github.com/maomaoyexi/video-downloader");
    click("aboutProjectLink");
    assert.equal(projectOpens, 1);
    assert.equal(element("aboutCredits").textContent, "安卓端作者与贡献者");
    const credits = element("aboutView").querySelector(".about-credits");
    assert.deepEqual(Array.from(credits.querySelectorAll("dt"), author => author.textContent),
        ["猫猫葉汐A_spy（@maomaoyexi）"]);
    assert.equal(credits.querySelector("dd").textContent, "安卓端移植、开发与维护");
    assert.equal(show("aboutView"), true);
    await back(() => window.history.back());
    assert.equal(show("settingsView"), true);
    assert.equal(show("aboutView"), false);
    assert.equal(window.document.activeElement, element("openAbout"));
    assert.equal(show("networkPanel"), true);
    assert.equal(element("proxyAddress").value, "127.0.0.1");
    assert.equal(element("proxyPort").value, "3128");
    await back(() => click("openSettings"));
    assert.equal(show("downloadForm"), true);
    assert.equal(element("url").value, url);
});

test("关于页可在浏览器预览及版本信息异常时打开", context => {
    const invalidVersionBridge = {
        snapshot: () => JSON.stringify({ phase: "等待添加任务", detail: "", percent: -1, busy: false }),
        engineInfo: () => "invalid json",
    };
    for (const bridge of [undefined, invalidVersionBridge]) {
        const { element, show, click } = openPage(context, bridge);
        click("openSettings");
        click("openAbout");
        assert.equal(show("aboutView"), true);
        assert.equal(element("settingsAction").textContent, "返回设置");
        assert.equal(element("aboutAppVersion").textContent, bridge ? "未读取" : "浏览器预览");
        assert.equal(element("aboutEngineVersion").textContent, "未读取");
        assert.equal(show("checkAppUpdate"), false);
    }
});

test("关于页检查应用更新，收到结果后等待用户点下载", context => {
    let checks = 0;
    let downloads = 0;
    const { window, element, show, click } = openPage(context, {
        snapshot: () => JSON.stringify({ phase: "等待添加任务", detail: "", percent: -1, busy: false }),
        checkAppUpdate: () => { checks++; },
        openAppUpdate: () => { downloads++; },
    });
    click("openSettings");
    click("openAbout");
    assert.equal(show("checkAppUpdate"), true);
    assert.equal(show("downloadAppUpdate"), false);
    assert.equal(checks, 0, "进入关于页时由用户决定是否检查");

    click("checkAppUpdate");
    assert.equal(element("checkAppUpdate").disabled, true);
    assert.match(element("appUpdateNote").textContent, /正在检查/);
    click("checkAppUpdate");
    assert.equal(checks, 1, "上一次检查结束前不能重复发起");

    const notes = "改进下载\n<img src=x onerror=alert(1)>";
    window.dispatchEvent(new window.CustomEvent("app-update-result", {
        detail: { status: "available", version: "1.2.0", notes },
    }));
    assert.equal(element("checkAppUpdate").disabled, false);
    assert.match(element("appUpdateNote").textContent, /1\.2\.0/);
    assert.equal(show("appUpdateNotes"), true);
    assert.equal(element("appUpdateNotes").textContent, notes);
    assert.equal(element("appUpdateNotes").childElementCount, 0);
    assert.equal(show("downloadAppUpdate"), true);
    assert.equal(downloads, 0, "检查完成后等待用户点下载");
    click("downloadAppUpdate");
    assert.equal(downloads, 1);

    click("checkAppUpdate");
    assert.equal(checks, 2);
    assert.equal(show("appUpdateNotes"), false);
    assert.equal(show("downloadAppUpdate"), false);
});

test("检查更新区区分已是最新版、尚未发布和检查错误，并允许重试", context => {
    let callFails = true;
    const { window, element, show, click } = openPage(context, {
        snapshot: () => JSON.stringify({ phase: "等待添加任务", detail: "", percent: -1, busy: false }),
        checkAppUpdate: () => {
            if (callFails) throw new Error("Bridge unavailable");
        },
        openAppUpdate: () => {},
    });
    click("openSettings");
    click("openAbout");
    const note = element("appUpdateNote");
    click("checkAppUpdate");
    assert.equal(element("checkAppUpdate").disabled, false);
    assert.match(note.textContent, /检查更新失败/);
    assert.equal(note.dataset.error, "true");
    callFails = false;

    function result(detail) {
        click("checkAppUpdate");
        assert.equal(element("checkAppUpdate").disabled, true);
        window.dispatchEvent(new window.CustomEvent("app-update-result", { detail }));
        assert.equal(element("checkAppUpdate").disabled, false);
        assert.equal(show("appUpdateNotes"), false);
        assert.equal(show("downloadAppUpdate"), false);
    }

    result({ status: "current", version: "1.0.0" });
    assert.match(note.textContent, /已是最新版/);
    assert.equal(note.dataset.error, "false");
    result({ status: "unpublished" });
    assert.match(note.textContent, /暂无.*发布/);
    assert.equal(note.dataset.error, "false");
    result({ status: "error", message: "网络超时，请重试。" });
    assert.equal(note.textContent, "网络超时，请重试。");
    assert.equal(note.dataset.error, "true");
    result(null);
    assert.match(note.textContent, /检查更新失败/);
});

test("应用内下载更新可转到后台，继续查看进度并在校验后安装", context => {
    const mib = 1024 * 1024;
    let state = { status: "idle" };
    let downloads = 0;
    let installs = 0;
    const { window, element, show, click, refresh } = openPage(context, {
        snapshot: () => JSON.stringify({ phase: "等待添加任务", detail: "", percent: -1, busy: false }),
        checkAppUpdate: () => {},
        openAppUpdate: () => {
            downloads++;
            state = { status: "downloading", version: "1.2.2", received: 2 * mib, total: 8 * mib };
            window.openUpdateDownloadDialog("");
        },
        updateDownloadState: () => JSON.stringify(state),
        stopAppUpdate: () => assert.fail("关闭进度窗口不能停止传输"),
        installAppUpdate: () => { installs++; },
        respondToAppDialog: () => {},
    });
    click("openSettings");
    click("openAbout");
    assert.equal(show("viewAppUpdateDownload"), false);
    click("checkAppUpdate");
    window.dispatchEvent(new window.CustomEvent("app-update-result", {
        detail: { status: "available", version: "1.2.2" },
    }));
    click("downloadAppUpdate");

    const dialog = element("updateDownloadDialog");
    assert.equal(downloads, 1);
    assert.equal(dialog.open, true);
    assert.match(element("updateDownloadTitle").textContent, /1\.2\.2/);
    const progress = element("updateDownloadProgress");
    assert.equal(progress.max, 8 * mib);
    assert.equal(progress.value, 2 * mib);
    assert.match(element("updateDownloadSize").textContent, /2 MiB \/ 8 MiB（25%）/);
    assert.equal(element("updateDownloadBackground").textContent, "后台下载");
    assert.equal(element("updateDownloadInstall").hidden, true);
    click("updateDownloadBackground");
    assert.equal(dialog.open, false);
    assert.equal(show("viewAppUpdateDownload"), true);
    assert.equal(show("downloadAppUpdate"), false);
    state.received = 4 * mib;
    refresh();
    assert.equal(dialog.open, false, "后台下载不会反复弹出进度窗口");
    click("viewAppUpdateDownload");
    assert.equal(dialog.open, true);
    assert.equal(progress.value, 4 * mib);
    assert.equal(window.dismissUpdateDownloadDialog(), true);
    assert.equal(window.dismissUpdateDownloadDialog(), false);

    window.showAppDialog({ id: 1, title: "打开方式", cancel: "取消" });
    assert.equal(element("appDialog").open, true);
    window.openUpdateDownloadDialog();
    assert.equal(dialog.open, false, "通知入口等待当前应用弹窗关闭");
    assert.equal(window.dismissUpdateDownloadDialog(), false);
    assert.equal(window.dismissAppDialog(), true);
    refresh();
    assert.equal(dialog.open, true);

    state = { ...state, status: "verifying", received: state.total };
    refresh();
    assert.match(element("updateDownloadStatus").textContent, /正在校验/);
    assert.equal(progress.hasAttribute("value"), false);
    assert.equal(element("updateDownloadInstall").hidden, true);
    state.status = "ready";
    refresh();
    assert.equal(element("updateDownloadStop").hidden, true);
    assert.equal(element("updateDownloadInstall").hidden, false);
    assert.equal(element("updateDownloadManual").hidden, true);
    click("updateDownloadInstall");
    assert.equal(installs, 1);
    window.showUpdateDownloadMessage("无法打开系统安装器，可以手动下载更新。");
    assert.match(element("updateDownloadMessage").textContent, /无法打开系统安装器/);
    assert.equal(element("updateDownloadManual").hidden, false);
});

test("停止更新仅取消传输，失败可重试或打开该版发布页", context => {
    let state = { status: "downloading", version: "1.2.2", received: 1024, total: 0 };
    let stopRequests = 0;
    let retryRequests = 0;
    let manualRequests = 0;
    const { window, element, click, refresh } = openPage(context, {
        snapshot: () => JSON.stringify({ phase: "等待添加任务", detail: "", percent: -1, busy: false }),
        updateDownloadState: () => JSON.stringify(state),
        stopAppUpdate: () => {
            stopRequests++;
            state.stopping = true;
        },
        retryAppUpdate: () => {
            retryRequests++;
            state = { status: "downloading", version: state.version, received: 0, total: 1024 };
            return "";
        },
        openManualAppUpdate: () => { manualRequests++; },
    });
    window.openUpdateDownloadDialog();
    assert.equal(element("updateDownloadProgress").hasAttribute("value"), false);
    assert.equal(element("updateDownloadSize").textContent, "已下载 1 KiB");
    click("updateDownloadStop");
    assert.equal(element("updateDownloadStop").disabled, true);
    click("updateDownloadStop");
    assert.equal(stopRequests, 1);
    assert.match(element("updateDownloadStatus").textContent, /正在停止下载/);
    state = { status: "canceled", version: state.version };
    refresh();
    assert.match(element("updateDownloadStatus").textContent, /已停止下载/);
    assert.equal(element("updateDownloadRetry").hidden, false);
    click("updateDownloadRetry");
    assert.equal(retryRequests, 1);
    assert.equal(element("updateDownloadStop").disabled, false);

    state = { status: "error", version: state.version, message: "更新包校验失败。" };
    refresh();
    assert.equal(element("updateDownloadMessage").textContent, state.message);
    assert.equal(element("updateDownloadManual").hidden, false);
    assert.equal(element("updateDownloadInstall").hidden, true);
    click("updateDownloadManual");
    assert.equal(manualRequests, 1);
    assert.equal(element("updateDownloadMessage").textContent, state.message);
    click("updateDownloadRetry");
    assert.equal(retryRequests, 2);
    assert.equal(element("updateDownloadMessage").textContent, "");
    assert.equal(element("updateDownloadManual").hidden, true);
});

test("从设置配置代理并返回下载，原有任务参数保留", { timeout: 4000 }, async context => {
    let phase = "等待添加任务";
    let busy = false;
    const started = [];
    const { window, element, show, click } = openPage(context, {
        snapshot: () => JSON.stringify({ phase, detail: "", percent: -1, busy }),
        downloadDefaults: () => JSON.stringify({ height: 0, subtitles: false, rateLimitKiB: 512, fragments: 4 }),
        saveDownloadDefaults: () => "",
        start: (...options) => {
            started.push(options);
            phase = "正在下载";
            busy = true;
            return "";
        },
        cancel: () => {
            phase = "已取消";
            busy = false;
        },
    });
    async function returnToDownload() {
        const navigated = new Promise(resolve => window.addEventListener("popstate", resolve, { once: true }));
        click("openSettings");
        await navigated;
        assert.equal(show("downloadForm"), true);
        assert.equal(element("settingsAction").textContent, "设置");
        assert.equal(element("settingsIcon").getAttribute("href"), "#i-settings");
    }

    assert.ok(element("openSettings"), "下载页缺少设置入口");
    assert.equal(show("proxyEnabled"), false);
    assert.equal(element("proxyEnabled").checked, false);
    element("url").value = url;
    click("resolutionSummary");
    click("qualitySummary");
    window.document.querySelector('[data-height="720"]').click();
    click("openSettings");
    assert.equal(show("downloadForm"), false);
    assert.equal(element("settingsAction").textContent, "返回下载");
    assert.equal(element("settingsIcon").getAttribute("href"), "#i-back");
    assert.equal(show("proxyEnabled"), false);
    assert.equal(show("networkPanel"), false);
    assert.equal(show("vpnHint"), true);
    assert.equal(show("proxyFields"), false);
    click("proxyDisclosure");
    assert.equal(show("networkPanel"), true);
    assert.equal(show("proxyEnabled"), true);
    const proxyGroup = element("proxyFields");
    const transferGroup = element("transferFields");
    assert.deepEqual(
        Array.from(element("networkPanel").querySelectorAll('.settings-content > [role="group"]'), group => [
            group.id,
            element(group.getAttribute("aria-labelledby"))?.textContent.trim(),
        ]),
        [["proxyFields", "代理"], ["transferFields", "下载传输"]],
    );
    assert.ok(proxyGroup.contains(element("proxyEnabled")));
    assert.ok(transferGroup.contains(element("rateLimit")));
    assert.ok(transferGroup.contains(element("fragments")));
    assert.equal(element("proxyEnabled").checked, false);
    assert.equal(show("proxyFields"), true, "关闭代理时仍可填写地址和端口");
    assert.equal(show("proxyHint"), true);
    click("proxyEnabled");
    assert.equal(show("networkPanel"), true, "开启代理不应折叠网络设置");
    await returnToDownload();

    click("start");
    assert.equal(started.length, 0, "错误代理参数不能开始下载");
    assert.equal(element("proxyDisclosure").getAttribute("aria-expanded"), "true");
    assert.equal(show("proxyFields"), true);
    assert.match(element("proxyNote").textContent, /有效的代理地址和端口/);

    click("proxySchemePicker");
    assert.equal(show("proxySchemeOptions"), true);
    element("proxySchemeOptions").querySelector('[value="socks5"]').click();
    assert.equal(show("proxySchemeOptions"), false);
    assert.equal(element("proxySchemePicker").textContent.trim(), "SOCKS5");
    assert.equal(element("proxyNote").textContent, "");
    element("proxyAddress").value = "127.0.0.1";
    element("proxyPort").value = "3128";
    await returnToDownload();
    assert.equal(element("url").value, url);
    assert.equal(element("resolutionValue").textContent, "720p");
    click("start");
    assert.deepEqual(started, [[url, 720, true, "127.0.0.1", "3128", false, 512, "mp4", "auto", "socks5", 4, "video", "m4a", false, "standard", "original"]]);

    click("openSettings");
    assert.equal(element("proxyEnabled").disabled, true);
    assert.equal(element("proxySchemePicker").disabled, true);
    assert.equal(element("fragments").disabled, true);
    await returnToDownload();
    click("cancel");
    assert.equal(element("phase").textContent, "已取消");
    click("openSettings");
    assert.equal(element("proxyEnabled").disabled, false);
    click("proxyEnabled");
    assert.equal(element("proxyEnabled").checked, false);
    assert.equal(element("rateLimit").disabled, false);
    assert.equal(element("fragments").disabled, false);
    assert.equal(show("transferFields"), true);
    element("proxyPort").value = "";
    element("rateLimit").value = "1024";
    element("fragments").value = "6";
    await returnToDownload();
    click("start");
    assert.deepEqual(started[1], [url, 720, false, "127.0.0.1", "", false, 1024, "mp4", "auto", "socks5", 6, "video", "m4a", false, "standard", "original"]);
});

test("加载默认画质和分片设置，使用 MP4 并保留编码偏好", { timeout: 4000 }, async context => {
    const defaults = { height: 720, subtitles: true, rateLimitKiB: 3500, videoContainer: "mkv", videoCodec: "h264", fragments: 8 };
    const starts = [];
    const bridge = {
        snapshot: () => JSON.stringify({ phase: "等待添加任务", detail: "", percent: -1, busy: false }),
        downloadDefaults: () => JSON.stringify(defaults),
        saveDownloadDefaults: () => "",
        start: (...options) => { starts.push(options); return ""; },
    };
    const { window, element, show, click } = openPage(context, bridge);
    const rate = element("rateLimit");
    const codec = element("videoCodecPicker");
    const fragmentsInput = element("fragments");
    const transferNote = element("transferNote");
    assert.ok(element("networkPanel").contains(fragmentsInput));
    assert.ok(element("networkPanel").contains(rate));
    element("url").value = url;
    assert.equal(element("resolutionValue").textContent, "720p");
    assert.equal(element("moreOptionsValue").textContent, "H.264 · 字幕");
    assert.equal(rate.value, "3500");
    assert.equal(element("videoContainer"), null);
    assert.equal(element("outputSection"), null);
    assert.ok(element("downloadForm").contains(codec));
    assert.equal(element("videoCodecValue").textContent, "H.264");
    assert.equal(fragmentsInput.value, "8");
    click("start");
    assert.deepEqual(starts, [[url, 720, false, "", "", true, 3500, "mp4", "h264", "http", 8, "video", "m4a", false, "standard", "original"]]);

    fragmentsInput.value = "17";
    click("start");
    assert.equal(starts.length, 1);
    assert.equal(show("networkPanel"), true);
    assert.match(transferNote.textContent, /1–16/);
    assert.equal(element("settingsDirectory").querySelector('[aria-current="location"]').dataset.settingsTarget,
        "proxyDisclosure");
    fragmentsInput.value = "6";
    fragmentsInput.dispatchEvent(new window.Event("input"));
    assert.equal(transferNote.textContent, "");
    let navigated = new Promise(resolve => window.addEventListener("popstate", resolve, { once: true }));
    click("openSettings");
    await navigated;

    rate.value = "102401";
    click("start");
    assert.equal(starts.length, 1);
    assert.equal(show("networkPanel"), true);
    assert.match(transferNote.textContent, /102400/);
    rate.value = "2048";
    navigated = new Promise(resolve => window.addEventListener("popstate", resolve, { once: true }));
    click("openSettings");
    await navigated;
    click("resolutionSummary");
    assert.equal(codec.open, false);
    click("moreOptionsSummary");
    click("videoCodecSummary");
    assert.equal(codec.open, true);
    assert.equal(codec.querySelector('[data-video-codec="h264"]').disabled, false);
    codec.querySelector('[data-video-codec="vp9"]').click();
    assert.equal(codec.open, false);
    assert.equal(element("videoCodecValue").textContent, "VP9");
    assert.equal(window.document.activeElement, element("videoCodecSummary"));
    click("outputModeSummary");
    element("outputModePicker").querySelector('[data-output-mode="audio"]').click();
    assert.equal(codec.hidden, true);
    click("start");
    assert.deepEqual(starts[1], [url, 720, false, "", "", true, 2048, "mp4", "vp9", "http", 6, "audio", "m4a", false, "standard", "original"]);
});

test("设置可异步读取所选下载目录、保存分类方式并恢复默认位置", context => {
    const defaultLabel = "下载 / 多平台下载";
    let destination = { custom: false, label: defaultLabel, classification: "none", message: "" };
    let choosing = 0;
    let opening = 0;
    let busy = false;
    const classifications = [];
    const { element, show, click, refresh } = openPage(context, {
        snapshot: () => JSON.stringify({ phase: "等待添加任务", detail: "", percent: -1, busy }),
        downloadDestination: () => JSON.stringify(destination),
        openDownloadDirectory() { opening++; },
        chooseDownloadDestination() {
            choosing++;
            destination = { ...destination, pending: true, message: "请等待下载目录设置保存完成。" };
        },
        resetDownloadDestination() {
            destination = { ...destination, custom: false, label: defaultLabel, pending: false, message: "已恢复默认下载目录。" };
            return "";
        },
        setDownloadClassification(value) {
            classifications.push(value);
            if (value === "output" && classifications.length === 2) return "无法保存分类方式。";
            destination = { ...destination, classification: value, message: "" };
            return "";
        },
    });
    const picker = element("downloadClassificationPicker");
    const options = element("downloadClassificationOptions");
    const status = element("downloadDestinationNote");
    const choose = element("chooseDownloadDestination");
    const reset = element("resetDownloadDestination");
    const setClassification = value => {
        picker.click();
        assert.equal(show("downloadClassificationOptions"), true);
        options.querySelector(`[value="${value}"]`).click();
        assert.equal(show("downloadClassificationOptions"), false);
    };

    click("openSettings");
    const settingsDirectory = element("settingsDirectory");
    const entry = settingsDirectory.querySelector('[data-settings-target="destinationDisclosure"]');
    assert.equal(entry.textContent, "下载与存储");
    assert.equal(element("destinationDisclosure").textContent, "下载与存储");
    assert.equal(settingsDirectory.querySelector('[data-settings-target="toolboxDisclosure"]'), null);
    assert.equal(entry.hidden, false);
    assert.equal(show("downloadDestinationPanel"), false);
    entry.click();
    assert.equal(show("downloadDestinationPanel"), true);
    assert.equal(entry.getAttribute("aria-expanded"), "true");
    assert.equal(element("downloadDestinationPanel").contains(element("openDownloadDirectory")), true);
    assert.equal(show("openDownloadDirectory"), true);
    click("openDownloadDirectory");
    assert.equal(opening, 1);
    assert.equal(element("downloadDestinationLabel").textContent, "默认位置 · " + defaultLabel);
    assert.equal(element("downloadDestinationSummary").textContent, "保存到「" + defaultLabel + "」");
    assert.equal(reset.disabled, true);
    assert.equal(picker.textContent.trim(), "不分类");
    assert.deepEqual(Array.from(options.querySelectorAll("button"), button => [button.value, button.textContent]), [
        ["none", "不分类"], ["platform", "按平台"], ["platform-author", "按平台和作者"], ["output", "按输出模式"],
    ]);
    choose.click();
    assert.equal(choosing, 1);
    assert.equal(choose.disabled, true);
    assert.equal(reset.disabled, false);
    assert.equal(element("downloadDestinationSummary").textContent, "正在保存下载目录设置…");
    assert.equal(status.textContent, "请等待下载目录设置保存完成。");
    reset.click();
    assert.equal(choose.disabled, false);
    assert.equal(reset.disabled, true);
    assert.equal(status.textContent, "已恢复默认下载目录。");
    choose.click();
    assert.equal(choosing, 2);
    const customLabel = "媒体 / 安卓";
    destination = { ...destination, custom: true, label: customLabel, pending: false, message: "已更改下载目录。" };
    refresh();
    assert.equal(element("downloadDestinationLabel").textContent, "自选位置 · " + customLabel);
    assert.equal(element("downloadDestinationSummary").textContent, "保存到「" + customLabel + "」");
    assert.equal(status.textContent, "已更改下载目录。");
    assert.equal(reset.disabled, false);

    setClassification("platform");
    assert.equal(picker.textContent.trim(), "按平台");
    setClassification("output");
    assert.equal(picker.textContent.trim(), "按平台");
    assert.equal(status.textContent, "无法保存分类方式。");
    assert.equal(status.dataset.error, "true");
    refresh();
    assert.equal(status.textContent, "无法保存分类方式。");
    setClassification("output");
    assert.equal(picker.textContent.trim(), "按输出模式");
    assert.equal(status.textContent, "");
    setClassification("platform-author");
    refresh();
    assert.equal(picker.textContent.trim(), "按平台和作者");
    assert.equal(options.querySelector('[value="platform-author"]').getAttribute("aria-pressed"), "true");
    assert.deepEqual(classifications, ["platform", "output", "output", "platform-author"]);

    picker.click();
    busy = true;
    refresh();
    assert.equal(choose.disabled, true);
    assert.equal(reset.disabled, true);
    assert.equal(picker.disabled, true);
    assert.equal(show("downloadClassificationOptions"), false);
    busy = false;
    refresh();
    reset.click();
    assert.equal(reset.disabled, true);
    assert.equal(element("downloadDestinationLabel").textContent, "默认位置 · " + defaultLabel);
    assert.equal(element("downloadDestinationSummary").textContent, "保存到「" + defaultLabel + "」");
    assert.equal(status.textContent, "已恢复默认下载目录。");
    assert.equal(picker.textContent.trim(), "按平台和作者");
});

test("打开方式弹窗逐项提交选择，取消后不打开目录", context => {
    const actions = [];
    const { window, element } = openPage(context, {
        snapshot: () => JSON.stringify({ phase: "等待添加任务", detail: "", percent: -1, busy: false }),
        respondToAppDialog: (...args) => actions.push(args),
    });
    const payload = { id: 1, title: "打开方式", message: "Download/多平台下载", cancel: "取消",
        options: ["系统文件浏览器", "<MT>（手动定位）"] };
    window.showAppDialog(payload);
    const dialog = element("appDialog");
    const list = element("appDialogOptions");
    const choices = [...list.querySelectorAll("button")];
    assert.equal(dialog.open, true);
    assert.deepEqual(choices.map(button => button.textContent), payload.options);
    assert.equal(choices[1].children.length, 0);
    assert.equal(element("appDialogPrimary").hidden, true);
    choices[1].click();
    assert.equal(dialog.open, false);
    window.showAppDialog({ ...payload, id: 2, options: [payload.options[0]] });
    assert.equal(list.querySelectorAll("button").length, 1);
    assert.equal(window.dismissAppDialog(), true);
    assert.equal(dialog.open, false);
    assert.deepEqual(actions, [[1, "1"], [2, "cancel"]]);
});

test("仅提供打开目录接口时，「下载与存储」仍可打开下载目录", context => {
    let opening = 0;
    const { element, show, click } = openPage(context, {
        snapshot: () => JSON.stringify({ phase: "等待添加任务", detail: "", percent: -1, busy: false }),
        openDownloadDirectory() { opening++; },
    });
    click("openSettings");
    const entry = element("settingsDirectory").querySelector('[data-settings-target="destinationDisclosure"]');
    assert.equal(entry.hidden, false);
    entry.click();
    assert.equal(show("openDownloadDirectory"), true);
    assert.equal(show("chooseDownloadDestination"), false);
    assert.equal(show("downloadClassificationPicker"), false);
    assert.equal(show("interruptedCacheLimitForm"), false);
    click("openDownloadDirectory");
    assert.equal(opening, 1);
});

test("首页按任务状态和缓存版本刷新未完成下载，继续下载使用当前网络设置", context => {
    let busy = false;
    let interruptedRevision = 0;
    let scans = 0;
    let cached = [{ id: "one", title: "<视频一>", url, bytes: 2 * 1024 * 1024 },
        { id: "two", title: "", url: "https://www.bilibili.com/video/BV1BW411C7Y3", bytes: 512 * 1024 }];
    const resumed = [];
    const { click, element, refresh, show } = openPage(context, {
        snapshot: () => JSON.stringify({ phase: busy ? "正在下载" : "等待添加任务", busy, detail: "", percent: -1, interruptedRevision }),
        interruptedDownloads: () => { scans++; return JSON.stringify(cached); },
        resumeInterruptedDownload: (...args) => {
            resumed.push(args);
            busy = true;
            cached = cached.slice(1);
            interruptedRevision++;
            return "";
        },
        deleteInterruptedDownload: () => "",
    });
    const panel = element("interruptedDownloadsPanel");
    assert.equal(show("interruptedDownloadsPanel"), true);
    assert.equal(panel.open, false);
    assert.match(element("interruptedDownloadsCount").textContent, /2 项.*2\.5 MiB/);
    click("interruptedDownloadsSummary");
    assert.equal(panel.open, true);
    const list = element("interruptedDownloadsList");
    assert.match(list.textContent, /<视频一>/);
    assert.match(list.textContent, /已保存 2 MiB/);
    assert.match(list.textContent, /bilibili\.com/);
    assert.equal(list.querySelector("视频一"), null);
    const readCount = scans;
    refresh();
    refresh();
    assert.equal(scans, readCount);
    interruptedRevision++;
    refresh();
    assert.equal(scans, readCount + 1);

    const resume = () => list.querySelector('button[data-interrupted-action="resume"]');
    busy = true;
    refresh();
    assert.equal(resume().disabled, true);
    busy = false;
    refresh();
    element("proxyEnabled").checked = true;
    element("proxyAddress").value = "192.0.2.1";
    element("proxyPort").value = "8080";
    element("rateLimit").value = "256";
    element("fragments").value = "4";
    resume().click();
    assert.deepEqual(resumed, [["one", true, "192.0.2.1", "8080", "http", 256, 4]]);
    assert.match(element("interruptedDownloadsCount").textContent, /1 项.*512 KiB/);
    assert.equal(resume().disabled, true);
    assert.equal(show("task"), true);
    assert.equal(element("phase").textContent, "正在下载");

    const preview = openPage(context);
    assert.equal(preview.show("interruptedDownloadsPanel"), false);
});

test("删除未完成下载缓存需确认，失败可以重试", async context => {
    let cached = [{ id: "one", title: "测试缓存", url, bytes: 1024 }];
    const deleted = [];
    const { window, click, element, show } = openPage(context, {
        snapshot: () => JSON.stringify({ phase: "等待添加任务", detail: "", percent: -1, busy: false }),
        interruptedDownloads: () => JSON.stringify(cached),
        resumeInterruptedDownload: () => "",
        deleteInterruptedDownload: id => {
            deleted.push(id);
            if (deleted.length === 1) return "暂时无法删除。";
            cached = [];
            return "";
        },
    });
    const dialog = element("interruptedDeleteDialog");
    click("interruptedDownloadsSummary");
    const requestDeletion = () => element("interruptedDownloadsList").querySelector('button[data-interrupted-action="delete"]').click();
    const back = async button => {
        const popped = new Promise(resolve => window.addEventListener("popstate", resolve, { once: true }));
        click(button);
        await popped;
    };
    requestDeletion();
    assert.equal(dialog.open, true);
    assert.equal(element("interruptedDeleteTitle").textContent, "测试缓存");
    assert.deepEqual(deleted, []);
    await back("interruptedDeleteCancel");
    assert.equal(dialog.open, false);
    assert.deepEqual(deleted, []);

    requestDeletion();
    await back("interruptedDeleteConfirm");
    assert.match(element("interruptedDownloadsMessage").textContent, /暂时无法删除/);
    assert.equal(show("interruptedDownloadsPanel"), true);
    requestDeletion();
    await back("interruptedDeleteConfirm");
    assert.deepEqual(deleted, ["one", "one"]);
    assert.equal(show("interruptedDownloadsPanel"), false);
});

test("在「下载与存储」保存未完成缓存上限，支持 0 关闭并校验 GiB 整数", context => {
    let limit = 3;
    let failure = "";
    const saved = [];
    const downloader = {
        snapshot: () => JSON.stringify({ phase: "等待添加任务", detail: "", percent: -1, busy: false }),
        interruptedCacheLimit: () => limit,
        saveInterruptedCacheLimit: value => {
            saved.push(value);
            if (!failure) limit = value;
            return failure;
        },
    };
    const { click, element, show } = openPage(context, downloader);
    click("openSettings");
    click("destinationDisclosure");
    const input = element("interruptedCacheLimit");
    assert.equal(element("downloadDestinationPanel").contains(element("interruptedCacheLimitForm")), true);
    assert.equal(show("interruptedCacheLimitForm"), true);
    assert.equal(show("openDownloadDirectory"), false);
    assert.equal(show("chooseDownloadDestination"), false);
    assert.equal(input.value, "3");
    for (const invalid of ["", "-1", "1.5", "10241"]) {
        input.value = invalid;
        click("saveInterruptedCacheLimit");
        assert.match(element("interruptedCacheLimitMessage").textContent, /0–10240/);
    }
    assert.deepEqual(saved, []);
    input.value = "0";
    failure = "暂时无法保存。";
    click("saveInterruptedCacheLimit");
    assert.match(element("interruptedCacheLimitMessage").textContent, /暂时无法保存/);
    failure = "";
    click("saveInterruptedCacheLimit");
    assert.deepEqual(saved, [0, 0]);
    assert.match(element("interruptedCacheLimitMessage").textContent, /已保存/);
    assert.match(element("interruptedCacheLimitHint").textContent, /冷启动.*最新一条/);
    const reopened = openPage(context, downloader);
    assert.equal(reopened.element("interruptedCacheLimit").value, "0");
    const preview = openPage(context);
    assert.equal(preview.show("interruptedCacheLimitForm"), false);
});

test("FANBOX 预览在专项归档内单独确认保存，支持取消和失败反馈", context => {
    const inspected = [];
    const saves = [];
    let canceled = 0;
    let state = { status: "idle" };
    const { window, element, show, click, refresh } = openPage(context, {
        snapshot: () => JSON.stringify({ phase: "等待添加任务", detail: "", percent: -1, busy: false }),
        fanboxState: () => JSON.stringify(state),
        inspectFanbox: (...args) => { inspected.push(args); state = { status: "loading", detail: "正在读取帖子。" }; return ""; },
        archiveFanbox: (...args) => { saves.push(args); state = { ...state, status: "saving" }; return ""; },
        cancelFanbox: () => { canceled++; state = { status: "idle" }; },
    });
    click("openSettings");
    element("proxyEnabled").checked = true;
    element("proxyScheme").value = "socks5";
    element("proxyAddress").value = "127.0.0.1";
    element("proxyPort").value = "1080";
    assert.equal(show("fanboxPanel"), false);
    click("fanboxDisclosure");
    const input = element("fanboxUrl");
    const link = "https://www.fanbox.cc/@creator/posts/123";
    input.value = link;
    input.dispatchEvent(new window.Event("input"));
    click("inspectFanbox");
    assert.deepEqual(inspected, [[link, true, "socks5", "127.0.0.1", "1080"]]);
    assert.equal(show("fanboxProgress"), true);
    assert.equal(input.disabled, true);

    state = { status: "ready", title: "<作品标题>", preview: "第一行\n第二行", files: 3 };
    refresh();
    assert.equal(show("fanboxPreview"), true);
    assert.equal(element("fanboxTitle").textContent, "<作品标题>");
    assert.equal(element("fanboxTitle").children.length, 0);
    assert.equal(element("fanboxExcerpt").textContent, "第一行\n第二行");
    assert.match(element("fanboxFileCount").textContent, /3 项/);
    assert.equal(saves.length, 0);
    click("archiveFanbox");
    assert.deepEqual(saves, [[true, "socks5", "127.0.0.1", "1080"]]);
    assert.equal(show("archiveFanbox"), false);
    assert.equal(show("cancelFanbox"), true);
    click("cancelFanbox");
    assert.equal(canceled, 1);
    assert.equal(show("fanboxPreview"), false);
    assert.equal(input.disabled, false);

    state = { status: "error", detail: "此帖子仅对赞助者开放。" };
    refresh();
    assert.match(element("fanboxNote").textContent, /赞助者/);
    assert.equal(show("archiveFanbox"), false);
    state = { status: "saved", filename: "作品.zip", detail: "已保存。" };
    refresh();
    assert.equal(element("fanboxFilename").textContent, "作品.zip");
});

test("各平台 Cookie 显示常驻导入状态，开关独立且关闭时仍可管理", async context => {
    let downloading = false;
    let busy = false;
    let toggleError = "";
    const cookies = {
        bilibili: { configured: true, enabled: true, message: "" },
        youtube: { configured: false, enabled: false, message: "" },
        twitter: { configured: false, enabled: false, message: "" },
    };
    const actions = [];
    const { window, element, show, click, refresh } = openPage(context, {
        snapshot: () => JSON.stringify({
            phase: downloading ? "正在下载" : "等待添加任务",
            detail: "", percent: -1, busy: downloading,
        }),
        cookieState: platform => JSON.stringify({ ...cookies[platform], busy }),
        setPlatformCookiesEnabled: (platform, value) => {
            if (!toggleError) Object.assign(cookies[platform], { enabled: value, message: "" });
            return toggleError;
        },
        importCookies: platform => {
            actions.push(["import", platform]);
            busy = true;
        },
        removeCookies: platform => {
            actions.push(["remove", platform]);
            Object.assign(cookies[platform], { configured: false, message: "已移除。" });
        },
    });
    const biliToggle = element("biliCookieEnabled");
    const youtubeToggle = element("youtubeCookieEnabled");
    const youtubeToggleNote = youtubeToggle.closest("[data-cookie-platform]").querySelector("[data-cookie-toggle-note]");
    const disclosure = element("cookieDisclosure");
    const status = element("youtubeCookieStatus");
    const note = element("youtubeCookieNote");
    const importButton = element("youtubeCookieImport");
    const removeButton = element("youtubeCookieRemove");

    assert.equal(show("cookieSection"), false);
    click("openSettings");
    assert.equal(show("cookieSection"), true);
    assert.equal(element("cookieEnabled"), null);
    assert.equal(show("cookieList"), false);
    assert.equal(show("cookieHint"), true);
    assert.equal(show("biliCookieEnabled"), false);
    assert.equal(show("youtubeCookieEnabled"), false);
    click("cookieDisclosure");
    assert.equal(show("cookieList"), true);
    assert.equal(disclosure.getAttribute("aria-expanded"), "true");
    assert.equal(element("twitterCookieStatus").textContent, "未导入 Twitter/X Cookie");
    assert.equal(biliToggle.checked, true);
    assert.equal(youtubeToggle.checked, false);
    assert.equal(element("biliCookieStatus").textContent, "已导入 B 站 Cookie");
    assert.equal(status.textContent, "未导入 YouTube Cookie");
    assert.equal(status.previousElementSibling, importButton.closest(".cookie-actions"));
    toggleError = "无法保存 Cookie 开关。";
    click("youtubeCookieEnabled");
    assert.equal(youtubeToggle.checked, false);
    assert.match(youtubeToggleNote.textContent, /无法保存/);
    toggleError = "";
    click("youtubeCookieEnabled");
    assert.equal(youtubeToggle.checked, true);
    assert.equal(biliToggle.checked, true);
    assert.equal(youtubeToggleNote.textContent, "");
    click("biliCookieEnabled");
    assert.equal(biliToggle.checked, false);
    assert.equal(youtubeToggle.checked, true);
    assert.equal(show("cookieList"), true, "关闭 Cookie 不应收起列表");
    assert.equal(element("biliCookieStatus").textContent, "已导入 B 站 Cookie");
    assert.equal(status.textContent, "未导入 YouTube Cookie");
    assert.equal(removeButton.hidden, true);

    click("youtubeCookieEnabled");
    click("youtubeCookieImport");
    assert.match(element("cookieBusy").textContent, /正在处理/);
    assert.equal(importButton.disabled, true);
    assert.equal(youtubeToggle.disabled, true);
    assert.equal(biliToggle.disabled, true);
    assert.equal(disclosure.disabled, false);
    Object.assign(cookies.youtube, { configured: true, message: "已导入 YouTube Cookie。" });
    busy = false;
    refresh();
    assert.equal(status.textContent, "已导入 YouTube Cookie");
    assert.equal(youtubeToggle.checked, false);
    assert.equal(removeButton.hidden, false);
    assert.equal(note.textContent, "");
    click("youtubeCookieEnabled");
    assert.equal(youtubeToggle.checked, true);
    assert.equal(status.textContent, "已导入 YouTube Cookie");

    const navigated = new Promise(resolve => window.addEventListener("popstate", resolve, { once: true }));
    click("openSettings");
    await navigated;
    assert.equal(show("settingsView"), false);
    click("openSettings");
    if (!show("cookieList")) click("cookieDisclosure");
    assert.equal(show("cookieList"), true);
    assert.equal(status.textContent, "已导入 YouTube Cookie");

    click("youtubeCookieImport");
    cookies.youtube.message = "格式无效。";
    busy = false;
    refresh();
    assert.equal(status.textContent, "已导入 YouTube Cookie");
    assert.equal(note.textContent, "格式无效。");

    downloading = true;
    refresh();
    assert.equal(importButton.disabled, true);
    assert.equal(removeButton.disabled, true);
    assert.equal(youtubeToggle.disabled, true);
    click("cookieDisclosure");
    assert.equal(show("cookieList"), false);
    assert.equal(disclosure.getAttribute("aria-expanded"), "false");
    click("cookieDisclosure");
    assert.equal(show("cookieList"), true);
    assert.match(element("cookieBusy").textContent, /任务结束/);
    downloading = false;
    refresh();
    click("youtubeCookieRemove");
    assert.equal(status.textContent, "未导入 YouTube Cookie");
    assert.equal(removeButton.hidden, true);
    assert.equal(element("biliCookieStatus").textContent, "已导入 B 站 Cookie");
    assert.deepEqual(actions, [["import", "youtube"], ["import", "youtube"], ["remove", "youtube"]]);

    click("twitterCookieImport");
    Object.assign(cookies.twitter, { configured: true, message: "已导入 Twitter/X Cookie。" });
    busy = false;
    refresh();
    assert.equal(element("twitterCookieStatus").textContent, "已导入 Twitter/X Cookie");
    click("twitterCookieEnabled");
    assert.equal(cookies.twitter.enabled, true);
    click("twitterCookieRemove");
    assert.equal(element("twitterCookieStatus").textContent, "未导入 Twitter/X Cookie");
    assert.deepEqual(actions.slice(-2), [["import", "twitter"], ["remove", "twitter"]]);
});

const cookiePairingDownloader = {
    snapshot: () => JSON.stringify({ phase: "等待添加任务", detail: "", percent: -1, busy: false }),
    cookieState: () => JSON.stringify({ configured: false, busy: false, enabled: false }),
    setPlatformCookiesEnabled: () => "",
};

function openCookieSettings(context, browserCookiePrototype) {
    const page = openPage(context, cookiePairingDownloader, browserCookiePrototype);
    page.click("openSettings");
    page.click("cookieDisclosure");
    return page;
}

test("配对教程在应用内打开，分别提供 Firefox 和其他浏览器的扩展下载", context => {
    const actions = [];
    const prototype = {
        currentPlatform: () => "",
        browserChoices: family => { actions.push(["choose", family]); return "[]"; },
        copyPairingCode: (...args) => actions.push(["copy", ...args]),
        openExtension: family => actions.push(["openExtension", family]),
    };
    const { window, element, show, click } = openCookieSettings(context, prototype);
    const guide = element("browserCookieGuide");
    assert.equal(guide?.parentElement, element("browserCookieTools"));
    assert.equal(guide.previousElementSibling, element("browserCookiePair"));
    assert.equal(show("browserCookieGuide"), true);
    click("browserCookieGuide");
    const dialog = element("browserCookieGuideDialog");
    assert.equal(dialog.open, true);
    assert.equal(element("browserCookiePairDialog").open, false);
    assert.match(dialog.textContent, /Firefox.*142/);
    assert.match(dialog.textContent, /Firefox 图标\s*5\s*次/);
    assert.match(dialog.textContent, /从文件安装扩展/);
    assert.match(dialog.textContent, /Twitter\/X.*扩展 1\.0\.0/);
    assert.deepEqual(actions, []);

    dialog.querySelector('[data-browser-extension="firefox"]').click();
    dialog.querySelector('[data-browser-extension="other"]').click();
    assert.deepEqual(actions, [["openExtension", "firefox"], ["openExtension", "other"]]);
    const message = "没有找到可打开链接的浏览器。";
    window.dispatchEvent(new window.CustomEvent("browser-cookie-feedback", {
        detail: { action: "guide", message, error: true },
    }));
    assert.equal(element("browserCookieGuideFeedback").textContent, message);
    assert.equal(element("browserCookieGuideFeedback").dataset.error, "true");
    assert.equal(window.handleDownloaderBack(), true);
    assert.equal(dialog.open, false);
    assert.equal(show("cookieList"), true);
    assert.equal(window.document.activeElement, guide);
    click("browserCookieGuide");
    assert.equal(element("browserCookieGuideFeedback").textContent, "");
    click("browserCookieGuideClose");
    assert.equal(dialog.open, false);

    const withoutPrototype = openCookieSettings(context);
    assert.equal(withoutPrototype.show("browserCookieGuide"), false);
    const preview = openPage(context, undefined, prototype);
    preview.click("openSettings");
    assert.equal(preview.show("browserCookieGuide"), false);
});

test("配对浏览器可选择安装项、复制和重置配对码，并逐步返回", context => {
    const copies = [];
    const label = "<em>测试浏览器</em>";
    const browsers = {
        firefox: [{ packageName: "org.mozilla.firefox", label: "Firefox" }],
        other: [
            { packageName: "com.mi.globalbrowser", label: "小米浏览器" },
            { packageName: "com.example.browser", label },
        ],
    };
    const { window, element, show, click } = openCookieSettings(context, {
        currentPlatform: () => "",
        browserChoices: family => JSON.stringify(browsers[family]),
        copyPairingCode: (...args) => copies.push(args),
        openExtension: () => {},
    });
    const dialog = element("browserCookiePairDialog");
    const family = value => dialog.querySelector(`[data-browser-family="${value}"]`);
    const browser = value => dialog.querySelector(`[data-browser-package="${value}"]`);
    click("browserCookiePair");
    assert.equal(dialog.open, true);
    family("other").click();
    const choice = browser("com.example.browser");
    assert.equal(choice.textContent.trim(), label);
    assert.equal(choice.querySelector("em"), null);
    choice.click();
    assert.equal(show("browserCookieCopy"), true);
    click("browserCookieCopy");
    const message = "配对码已复制，请在浏览器扩展中粘贴。";
    window.dispatchEvent(new window.CustomEvent("browser-cookie-feedback", {
        detail: { action: "pair", message, error: false },
    }));
    assert.equal(element("browserCookiePairFeedback").textContent, message);
    click("browserCookieReset");

    assert.equal(window.handleDownloaderBack(), true);
    assert.equal(dialog.open, true);
    assert.ok(browser("com.mi.globalbrowser"));
    assert.equal(show("browserCookieCopy"), false);
    click("browserCookiePairBack");
    family("firefox").click();
    assert.equal(show("browserCookieCopy"), true);
    click("browserCookieCopy");
    assert.deepEqual(copies, [
        ["other", "com.example.browser", false],
        ["other", "com.example.browser", true],
        ["firefox", "org.mozilla.firefox", false],
    ]);

    click("browserCookiePairClose");
    assert.equal(dialog.open, false);
    assert.equal(show("cookieList"), true);
    assert.equal(window.document.activeElement, element("browserCookiePair"));
});

test("获取 Cookie 需要配对时打开配对窗口，未找到浏览器时可返回设置", context => {
    const message = "请先配对已安装扩展的浏览器。";
    const platforms = [];
    const { window, element, show } = openCookieSettings(context, {
        currentPlatform: () => "",
        browserChoices: () => "[]",
        copyPairingCode: () => {},
        fetch(platform) {
            platforms.push(platform);
            window.dispatchEvent(new window.CustomEvent("browser-cookie-pair", { detail: { message } }));
        },
    });
    const dialog = element("browserCookiePairDialog");
    const supportedPlatforms = ["bilibili", "youtube", "twitter"];
    for (const platform of supportedPlatforms) {
        const row = element("cookieList").querySelector('[data-cookie-platform="' + platform + '"]');
        const fetchButton = row.querySelector("[data-cookie-fetch]");
        assert.ok(fetchButton, platform + " 缺少获取 Cookie 按钮");
        assert.equal(fetchButton.hidden, false);
        fetchButton.click();
        assert.equal(dialog.open, true);
        assert.equal(element("browserCookiePairFeedback").textContent, message);

        dialog.querySelector('[data-browser-family="other"]').click();
        assert.equal(dialog.querySelector("[data-browser-package]"), null);
        assert.equal(show("browserCookieCopy"), false);
        assert.match(element("browserCookiePairFeedback").textContent, /未找到|未检测到|没有找到/);
        assert.equal(window.handleDownloaderBack(), true);
        assert.equal(dialog.open, true);
        assert.equal(window.handleDownloaderBack(), true);
        assert.equal(dialog.open, false);
        assert.equal(show("cookieList"), true);
        assert.equal(window.document.activeElement, fetchButton);
    }
    assert.deepEqual(platforms, supportedPlatforms);
});

test("下载历史按变更异步刷新，部分删除后刷新剩余文件", { timeout: 4000 }, async context => {
    let revision = 0;
    const reads = [];
    const deletions = [];
    const { window, element, click, refresh } = openPage(context, {
        snapshot: () => JSON.stringify({ phase: "等待添加任务", detail: "", percent: -1, busy: false }),
        historyRevision: () => revision,
        requestDownloadHistory(requestId) { reads.push(requestId); return true; },
        requestDeleteDownloadHistory(requestId, id, deleteFiles) {
            deletions.push({ requestId, id, deleteFiles });
            return true;
        },
        playHistoryVideo: () => "",
        playHistoryAudio: () => "",
    });
    const record = {
        id: "2e17f243-4897-4c79-836b-daca4f4dff1e", title: "双文件", platform: "bilibili",
        finishedAt: 1700000000000, status: "completed", outputMode: "video-and-audio",
        hasMainFile: true, hasAudioFile: true, mediaNames: ["视频.mp4", "音频.m4a"],
    };
    const reply = (requestId, payload) => window.dispatchEvent(new window.CustomEvent("download-history-result", {
        detail: { requestId, payload },
    }));
    const row = () => element("historyList").querySelector("[data-history-id]");

    refresh();
    assert.deepEqual(reads, []);
    click("openHistory");
    refresh();
    assert.equal(reads.length, 1);
    reply(reads[0], JSON.stringify([record]));
    await settleHistory();
    assert.ok(row());
    refresh();
    assert.equal(reads.length, 1);
    element("historySearch").dispatchEvent(new window.Event("input"));
    assert.equal(reads.length, 1);

    click("historyDeleteFiles");
    row().querySelector("[data-history-delete]").click();
    click("historyDeleteConfirm");
    assert.equal(element("historyDeleteConfirm").disabled, true);
    assert.equal(deletions.length, 1);
    assert.equal(deletions[0].id, record.id);
    assert.equal(deletions[0].deleteFiles, true);
    revision++;
    reply(deletions[0].requestId, "无法删除独立音频。");
    await settleHistory();
    assert.equal(reads.length, 2);
    reply(reads[1], JSON.stringify([{ ...record, hasMainFile: false, mediaNames: ["音频.m4a"] }]));
    await settleHistory();
    assert.equal(row().querySelector("[data-history-play]").hidden, true);
    assert.equal(row().querySelector("[data-history-audio]").hidden, false);
    assert.match(element("historyNote").textContent, /无法删除独立音频/);
});

test("历史刷新并通过记录 ID 播放和打开文件位置，返回下载保留链接", { timeout: 4000 }, async context => {
    const history = [];
    const opened = [];
    const companion = [];
    const locations = [];
    const { window, element, show, click, refresh } = openPage(context, {
        snapshot: () => JSON.stringify({ phase: "等待添加任务", detail: "", percent: -1, busy: false }),
        downloadDestination: () => JSON.stringify({ custom: false, label: "下载 / 多平台下载", classification: "none" }),
        readHistoryFixture: () => JSON.stringify(history),
        playHistoryVideo: id => {
            opened.push(id);
            return "找不到视频文件。";
        },
        playHistoryAudio: id => {
            companion.push(id);
            return "找不到独立音频文件。";
        },
        openHistoryVideoLocation: id => {
            locations.push(id);
            return "文件已移出下载目录。";
        },
    });
    const link = element("url");
    link.value = url;
    assert.equal(show("historyView"), false);
    click("openHistory");
    await settleHistory();
    assert.equal(show("historyView"), true);
    assert.equal(show("downloadForm"), false);
    assert.equal(show("historyEmpty"), true);

    history.push(
        { id: "saved", title: "<已保存的示例>", platform: "bilibili", finishedAt: 1700000000000, status: "completed" },
        { id: "failed", title: "", platform: "youtube", finishedAt: 1699999999000, status: "failed" },
        { id: "canceled", title: "", platform: "bilibili", finishedAt: 1699999998000, status: "canceled" },
        { id: "audio", title: "示例音频", platform: "youtube", finishedAt: 1699999997000, status: "completed", audioOnly: true },
        { id: "dual", title: "双文件", platform: "youtube", finishedAt: 1699999996000, status: "completed",
          outputMode: "silent-video-and-audio", hasAudioFile: true },
    );
    refresh();
    await settleHistory();
    assert.equal(show("historyEmpty"), false);
    const list = element("historyList");
    const records = Array.from(list.querySelectorAll("[data-history-id]"));
    assert.deepEqual(records.map(record => record.dataset.historyId), ["saved", "failed", "canceled", "audio", "dual"]);
    assert.match(records[0].textContent, /<已保存的示例>/);
    assert.match(records[1].textContent, /YouTube/);
    assert.match(records[1].textContent, /失败/);
    assert.match(records[2].textContent, /取消/);
    const plays = list.querySelectorAll("button[data-history-play]");
    assert.equal(plays.length, 3);
    assert.equal(plays[0].textContent, "播放视频");
    assert.equal(plays[1].textContent, "播放音频");
    assert.equal(plays[1].getAttribute("aria-label"), "播放音频：示例音频");
    assert.equal(plays[2].textContent, "播放无声视频");
    assert.deepEqual([0, 3, 4].map(index => records[index].querySelector("[data-history-audio]").hidden), [true, true, false]);
    plays[0].click();
    assert.deepEqual(opened, ["saved"]);
    assert.ok(window.document.body.textContent.includes("找不到视频文件。"));
    plays[1].click();
    assert.deepEqual(opened, ["saved", "audio"]);
    const locationButtons = list.querySelectorAll("button[data-history-location]");
    assert.equal(locationButtons.length, 3);
    assert.equal(locationButtons[0].hidden, false);
    locationButtons[0].focus();
    locationButtons[0].click();
    assert.deepEqual(locations, ["saved"]);
    assert.match(records[0].querySelector(".note").textContent, /移出下载目录/);

    const companionButton = list.querySelector('[data-history-id="dual"] [data-history-audio]');
    assert.equal(companionButton.getAttribute("aria-label"), "播放独立音频：双文件");
    companionButton.focus();
    companionButton.click();
    assert.deepEqual(companion, ["dual"]);
    assert.match(records[4].querySelector(".note").textContent, /找不到独立音频/);
    history.push({ id: "newer", title: "新任务", platform: "youtube", finishedAt: 1700000001000, status: "completed" });
    refresh();
    await settleHistory();
    assert.equal(window.document.activeElement, list.querySelector('[data-history-id="dual"] [data-history-audio]'));
    list.querySelector('[data-history-id="saved"] [data-history-location]').focus();

    history.push({ id: "newest", title: "最新任务", platform: "youtube", finishedAt: 1700000002000, status: "completed" });
    refresh();
    await settleHistory();
    assert.equal(window.document.activeElement, list.querySelector('[data-history-id="saved"] [data-history-location]'));

    const navigated = new Promise(resolve => window.addEventListener("popstate", resolve, { once: true }));
    click("openSettings");
    await navigated;
    assert.equal(show("downloadForm"), true);
    assert.equal(show("historyView"), false);
    assert.equal(link.value, url);
});

test("下载历史可用平台和作者下拉筛选，列表倒序并保留播放和定位", async context => {
    const records = [
        { id: "old", platform: "bilibili", title: "旧音频", audioOnly: true, finishedAt: 1700000000000 },
        { id: "youtube", platform: "youtube", title: "音画", authorFolder: "作者甲", outputMode: "video-and-audio",
          finishedAt: 1700000001000, hasAudioFile: true },
        { id: "bilibilinew", platform: "bilibili", title: "视频", authorFolder: "作者甲", outputMode: "video",
          finishedAt: 1700000002000 },
        { id: "youtubeold", platform: "youtube", title: "无声视频", authorFolder: "作者乙",
          outputMode: "silent-video-and-audio", finishedAt: 1699999999000 },
        { id: "bilibilisecond", platform: "bilibili", title: "另一个视频", authorFolder: "作者甲", outputMode: "video",
          finishedAt: 1700000001500 },
        { id: "twitter", platform: "twitter", title: "帖子视频", authorFolder: "x-author",
          outputMode: "video", finishedAt: 1699999998000 },
    ].map(record => ({ status: "completed", ...record }));
    const actions = [];
    const { window, element, click, refresh } = openPage(context, {
        snapshot: () => JSON.stringify({ phase: "等待添加任务", detail: "", percent: -1, busy: false }),
        readHistoryFixture: () => JSON.stringify(records),
        playHistoryAudio(id) { actions.push(["audio", id]); return ""; },
        openHistoryVideoLocation(id) { actions.push(["location", id]); return ""; },
    });
    click("openHistory");
    await settleHistory();
    const list = element("historyList");
    const ids = () => Array.from(list.querySelectorAll(":scope > [data-history-id]"), row => row.dataset.historyId);
    const action = (id, name) => list.querySelector(`[data-history-id="${id}"] [data-history-${name}]`);
    const select = (id, value) => {
        element(id + "Picker").click();
        element(id + "Options").querySelector(`button[value="${value}"]`).click();
    };
    const platforms = element("historyPlatformFilterOptions");
    const authors = element("historyAuthorFilterOptions");
    const expectedIds = ["bilibilinew", "bilibilisecond", "youtube", "old", "youtubeold", "twitter"];
    assert.deepEqual(ids(), expectedIds);
    assert.deepEqual(Array.from(platforms.querySelectorAll("button"), button => button.value), ["", "bilibili", "youtube", "twitter"]);
    assert.deepEqual(Array.from(authors.querySelectorAll("button"), button => button.value),
        ["", "未知作者", "作者甲", "作者乙", "x-author"]);

    select("historyPlatformFilter", "youtube");
    assert.deepEqual(ids(), ["youtube", "youtubeold"]);
    assert.equal(window.document.activeElement, element("historyPlatformFilterPicker"));
    assert.deepEqual(Array.from(authors.querySelectorAll("button"), button => button.value), ["", "作者甲", "作者乙"]);
    select("historyAuthorFilter", "作者甲");
    assert.deepEqual(ids(), ["youtube"]);
    assert.equal(window.document.activeElement, element("historyAuthorFilterPicker"));
    action("youtube", "audio").click();

    const matching = element("historySearch");
    matching.value = "音画";
    matching.dispatchEvent(new window.Event("input"));
    assert.deepEqual(ids(), ["youtube"]);
    action("youtube", "location").click();
    assert.deepEqual(actions, [["audio", "youtube"], ["location", "youtube"]]);
    matching.value = "";
    matching.dispatchEvent(new window.Event("input"));

    select("historyPlatformFilter", "");
    assert.equal(element("historyAuthorFilter").value, "");
    assert.deepEqual(ids(), expectedIds);
    select("historyPlatformFilter", "twitter");
    assert.deepEqual(ids(), ["twitter"]);
    assert.match(list.textContent, /Twitter\/X/);
    assert.deepEqual(Array.from(authors.querySelectorAll("button"), button => button.value), ["", "x-author"]);
    assert.equal(list.querySelectorAll(".history-group, .history-disclosure").length, 0);
    assert.equal(element("historyEmpty").hidden, true);
});

test("独立封面和字幕在历史中标明类型，字幕可定位并删除全部轨道", async context => {
    const actions = [];
    const records = [
        { id: "cover", title: "示例一", platform: "twitter", status: "completed", finishedAt: 1700000000000,
          hasMainFile: true, outputMode: "cover", mediaNames: ["示例一.jpg"] },
        { id: "subtitle", title: "示例二", platform: "bilibili", status: "completed", finishedAt: 1700000100000,
          hasMainFile: true, outputMode: "subtitle", mediaNames: ["示例二.zh.srt"], attachmentNames: ["示例二.en.srt"] },
    ];
    const { window, element, click } = openPage(context, {
        snapshot: () => '{"busy":false}',
        readHistoryFixture: () => JSON.stringify(records),
        playHistoryVideo(id) { actions.push(["view", id]); return ""; },
        openHistoryVideoLocation(id) { actions.push(["location", id]); return ""; },
        deleteHistoryFixture(id, deleteFiles) {
            actions.push(["delete", id, deleteFiles]);
            records.splice(records.findIndex(record => record.id === id), 1);
            return "";
        },
    });
    click("openHistory");
    await settleHistory();
    const list = element("historyList");
    const cover = list.querySelector('[data-history-id="cover"]');
    const subtitle = list.querySelector('[data-history-id="subtitle"]');
    assert.match(cover.querySelector(".history-meta").textContent, /封面/);
    assert.match(subtitle.querySelector(".history-meta").textContent, /字幕/);
    const preview = cover.querySelector("[data-history-play]");
    assert.equal(preview.textContent, "查看封面");
    preview.click();
    assert.equal(subtitle.querySelector("[data-history-play]").hidden, true);
    const locate = subtitle.querySelector("[data-history-location]");
    assert.equal(locate.hidden, false);
    locate.click();
    assert.deepEqual(actions, [["view", "cover"], ["location", "subtitle"]]);

    click("historyDeleteFiles");
    subtitle.querySelector("[data-history-delete]").click();
    assert.deepEqual(Array.from(element("historyDeleteMediaNames").children, file => file.textContent),
        ["示例二.zh.srt", "示例二.en.srt"]);
    const closed = new Promise(resolve => window.addEventListener("popstate", resolve, { once: true }));
    click("historyDeleteConfirm");
    await closed;
    assert.deepEqual(actions.at(-1), ["delete", "subtitle", true]);
    assert.equal(list.querySelector('[data-history-id="subtitle"]'), null);
});

test("Twitter/X 图片历史可查看首张，并列出待删除的原图和 GIF", async context => {
    const actions = [];
    const records = [{ id: "images", title: "原图和动图", platform: "twitter", authorFolder: "作者",
        status: "completed", finishedAt: 1700000000000, outputMode: "image", hasMainFile: true,
        mediaNames: ["第一张.jpg"], attachmentNames: ["第二张.png", "第三张.gif"] }];
    const { window, element, click } = openPage(context, {
        snapshot: () => '{"busy":false}',
        readHistoryFixture: () => JSON.stringify(records),
        playHistoryVideo: id => { actions.push(["image", id]); return ""; },
        openHistoryVideoLocation: id => { actions.push(["location", id]); return ""; },
        deleteHistoryFixture(id, deleteFiles) {
            actions.push(["delete", id, deleteFiles]);
            records.length = 0;
            return "";
        },
    });
    click("openHistory");
    await settleHistory();
    const list = element("historyList");
    const play = list.querySelector("[data-history-play]");
    assert.equal(play.textContent, "查看图片");
    assert.equal(play.getAttribute("aria-label"), "查看图片：原图和动图");
    play.click();
    list.querySelector("[data-history-location]").click();
    assert.deepEqual(actions, [["image", "images"], ["location", "images"]]);

    click("historyDeleteFiles");
    list.querySelector("[data-history-delete]").click();
    assert.deepEqual(Array.from(element("historyDeleteMediaNames").children, file => file.textContent),
        ["第一张.jpg", "第二张.png", "第三张.gif"]);
    const closed = new Promise(resolve => window.addEventListener("popstate", resolve, { once: true }));
    click("historyDeleteConfirm");
    await closed;
    assert.deepEqual(actions.at(-1), ["delete", "images", true]);
    assert.equal(list.querySelector("[data-history-id]"), null);
});

test("批量删除只处理已筛选结果中的勾选记录，取消不删除，失败可重试", { timeout: 4000 }, async context => {
    const records = [
        { id: "main", title: "VIDEO 主文件", authorFolder: "作者甲", mediaNames: ["video.mp4"], attachmentNames: ["video.webp"] },
        { id: "audio", title: "Video 音频", authorFolder: "作者甲", mediaNames: ["video.m4a"] },
        { id: "other", title: "VIDEO 其他作者", authorFolder: "另一作者" },
    ].map((record, index) => ({platform: "bilibili", status: "completed", finishedAt: 1700000002000 - index, ...record}));
    const calls = [];
    let failAudio = true;
    const { window, element, click, show } = openPage(context, {
        snapshot: () => '{"busy":false}',
        readHistoryFixture: () => JSON.stringify(records),
        deleteHistoryFixture(id, deleteFiles) {
            calls.push([id, deleteFiles]);
            if (id === "audio" && failAudio) return "没有目录授权。";
            records.splice(records.findIndex(record => record.id === id), 1);
            return "";
        },
    });
    const closeDialog = action => new Promise(resolve => {
        window.addEventListener("popstate", resolve, { once: true });
        action();
    });
    const search = value => {
        element("historySearch").value = value;
        element("historySearch").dispatchEvent(new window.Event("input"));
    };
    const row = id => element("historyList").querySelector(`[data-history-id="${id}"]`);
    click("openHistory");
    await settleHistory();
    click("historyBulkToggle");
    row("other").querySelector("[data-history-select]").click();
    assert.equal(element("historySelectionCount").textContent, "已选 1 条");
    element("historyAuthorFilterPicker").click();
    element("historyAuthorFilterOptions").querySelector('button[value="作者甲"]').click();
    assert.equal(row("other"), null);
    assert.equal(element("historySelectionCount").textContent, "已选 0 条");
    search("  video  ");
    assert.equal(row("other"), null);
    assert.equal(element("historyBulkDelete").disabled, true);
    click("historySelectAll");
    assert.equal(element("historySelectionCount").textContent, "已选 2 条");
    click("historySelectAll");
    assert.equal(element("historyBulkDelete").disabled, true);
    click("historySelectAll");
    click("historyBulkDelete");
    assert.match(element("historyDeleteTitle").textContent, /2 条/);
    assert.match(element("historyDeleteEffect").textContent, /只删除/);
    assert.equal(element("historyDeleteMediaNames").children.length, 2);
    await closeDialog(() => click("historyDeleteCancel"));
    assert.deepEqual(calls, []);

    click("historyDeleteFiles");
    click("historyBulkDelete");
    assert.deepEqual(Array.from(element("historyDeleteMediaNames").children, item => item.textContent), [
        "VIDEO 主文件", "VIDEO 主文件 · video.mp4", "VIDEO 主文件 · video.webp",
        "Video 音频", "Video 音频 · video.m4a",
    ]);
    assert.match(element("historyDeleteEffect").textContent, /关联的本地文件/);
    await closeDialog(() => click("historyDeleteConfirm"));
    assert.deepEqual(calls, [["main", true], ["audio", true]]);
    assert.equal(row("main"), null);
    assert.equal(row("audio").querySelector("[data-history-select]").checked, true);
    assert.match(element("historyNote").textContent, /1 条未能删除.*没有目录授权/);
    failAudio = false;
    search("音频");
    click("historyBulkDelete");
    await closeDialog(() => click("historyDeleteConfirm"));
    assert.equal(show("historyEmpty"), true);
    assert.equal(element("historyEmpty").textContent, "没有符合筛选条件的下载记录。");
    search("");
    assert.ok(row("other"));
    assert.deepEqual(calls, [["main", true], ["audio", true], ["audio", true]]);
});

test("逐条删除列出媒体和附件，重试时只列出剩余文件，离开历史后关闭本地文件删除", { timeout: 4000 }, async context => {
    const records = [
        { id: "dual", platform: "youtube", title: "<示例音画>", outputMode: "video-and-audio", status: "completed",
          finishedAt: 1700000002000, hasMainFile: true, hasAudioFile: true, mediaNames: ["示例.mp4", "<示例>.opus"],
          attachmentNames: ["示例.webp", "示例.zh-Hans.srt", "<示例>.auto.en.srt"] },
        { id: "failed", platform: "bilibili", title: "解析失败", status: "failed", finishedAt: 1700000001000 },
        { id: "old", platform: "bilibili", title: "旧下载", status: "completed", finishedAt: 1700000000000 },
    ];
    const calls = [];
    const { window, element, show, click, refresh } = openPage(context, {
        snapshot: () => JSON.stringify({ phase: "等待添加任务", detail: "", percent: -1, busy: false }),
        readHistoryFixture: () => JSON.stringify(records),
        playHistoryAudio: () => "",
        openHistoryVideoLocation: () => "",
        deleteHistoryFixture(id, deleteFiles) {
            calls.push([id, deleteFiles]);
            const index = records.findIndex(record => record.id === id);
            if (id === "dual" && deleteFiles) {
                if (records[index].hasMainFile) {
                    records[index] = { ...records[index], hasMainFile: false, mediaNames: ["<示例>.opus"] };
                    return "无法删除独立音频。";
                }
                if (records[index].hasAudioFile) {
                    records[index] = { ...records[index], hasAudioFile: false,
                        mediaNames: [], attachmentNames: ["<示例>.auto.en.srt"] };
                    return "无法删除字幕。";
                }
            }
            records.splice(index, 1);
            return "";
        },
    });
    const away = async action => {
        const navigated = new Promise(resolve => window.addEventListener("popstate", resolve, { once: true }));
        action();
        await navigated;
    };
    const row = id => element("historyList").querySelector(`[data-history-id="${id}"]`);
    const remove = id => row(id).querySelector("[data-history-delete]");
    const dialog = element("historyDeleteDialog");
    const mode = element("historyDeleteFiles");
    const files = element("historyDeleteMediaNames");
    const effect = element("historyDeleteEffect");
    const fileNames = () => Array.from(files.children, file => file.textContent);

    click("openHistory");
    await settleHistory();
    assert.equal(show("historyDeleteFilesOption"), true);
    assert.equal(mode.checked, false);
    remove("old").click();
    assert.equal(dialog.open, true);
    assert.equal(window.document.activeElement, element("historyDeleteCancel"));
    assert.equal(element("historyDeleteTitle").textContent, "旧下载");
    assert.match(element("historyDeleteMetadata").textContent, /B 站/);
    assert.match(effect.textContent, /只删除.*记录/);
    assert.equal(files.hidden, true);
    assert.deepEqual(calls, []);
    await away(() => window.history.back());
    assert.equal(dialog.open, false);
    assert.equal(window.document.activeElement, remove("old"));
    assert.deepEqual(calls, []);

    remove("old").click();
    await away(() => click("historyDeleteConfirm"));
    assert.equal(row("old"), null);
    assert.deepEqual(calls, [["old", false]]);

    mode.click();
    remove("dual").click();
    assert.equal(element("historyDeleteTitle").textContent, "<示例音画>");
    assert.deepEqual(fileNames(), ["示例.mp4", "<示例>.opus", "示例.webp", "示例.zh-Hans.srt", "<示例>.auto.en.srt"]);
    assert.match(effect.textContent, /关联的本地文件/);
    assert.equal(files.querySelector("img, script"), null);
    await away(() => click("historyDeleteCancel"));
    assert.deepEqual(calls, [["old", false]]);

    remove("dual").click();
    await away(() => click("historyDeleteConfirm"));
    assert.equal(row("dual").querySelector("[data-history-play]").hidden, true);
    assert.equal(row("dual").querySelector("[data-history-audio]").hidden, false);
    assert.equal(row("dual").querySelector("[data-history-location]").hidden, false);
    assert.equal(row("dual").querySelector(".note").textContent, "无法删除独立音频。");
    refresh();
    assert.equal(element("historyNote").textContent, "无法删除独立音频。");
    remove("dual").click();
    assert.deepEqual(fileNames(), ["<示例>.opus", "示例.webp", "示例.zh-Hans.srt", "<示例>.auto.en.srt"]);
    await away(() => click("historyDeleteConfirm"));
    assert.equal(row("dual").querySelector("[data-history-audio]").hidden, true);
    assert.equal(row("dual").querySelector(".note").textContent, "无法删除字幕。");
    remove("dual").click();
    assert.deepEqual(fileNames(), ["<示例>.auto.en.srt"]);
    assert.match(effect.textContent, /关联的本地文件/);
    await away(() => click("historyDeleteConfirm"));
    assert.equal(row("dual"), null);
    assert.equal(element("historyNote").textContent, "");

    remove("failed").click();
    assert.match(effect.textContent, /只删除.*记录/);
    await away(() => click("historyDeleteCancel"));
    assert.equal(mode.checked, true);
    await away(() => click("openSettings"));
    click("openHistory");
    await settleHistory();
    assert.equal(mode.checked, false);
    remove("failed").click();
    await away(() => click("historyDeleteConfirm"));
    assert.equal(show("historyEmpty"), true);
    assert.deepEqual(calls, [["old", false], ["dual", true], ["dual", true], ["dual", true], ["failed", false]]);
});

