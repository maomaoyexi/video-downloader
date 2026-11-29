import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";
import test from "node:test";
import { Window } from "happy-dom";

const html = await readFile(new URL("../app/src/main/assets/index.html", import.meta.url), "utf8");

function openPage(context, downloader, configureWindow) {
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

    const intervals = new Map();
    let nextInterval = 0;
    window.setInterval = callback => {
        const id = ++nextInterval;
        intervals.set(id, callback);
        return id;
    };
    window.clearInterval = id => intervals.delete(id);
    if (downloader) window.Downloader = downloader;
    if (configureWindow) configureWindow(window);
    window.document.write(html);
    window.document.close();

    return {
        window,
        element: id => window.document.getElementById(id),
        tick: () => {
            for (const callback of intervals.values()) callback();
        },
    };
}

test("缺少所需 DOM 方法的 WebView 显示更新提示", context => {
    let polled = false;
    const page = openPage(context, { snapshot: () => { polled = true; } },
        window => {
            const prototype = window.Element.prototype;
            const replaceChildren = prototype.replaceChildren;
            prototype.replaceChildren = undefined;
            context.after(() => { prototype.replaceChildren = replaceChildren; });
        });
    assert.equal(page.window.downloadUiCompatible, false);
    assert.equal(page.element("downloadView").hidden, true);
    assert.equal(page.element("webViewCompatibility").hidden, false);
    assert.match(page.element("webViewCompatibility").textContent, /更新 Android WebView/);
    page.tick();
    assert.equal(polled, false);
});

test("进度卡显示速度和剩余时间，下载完成后可播放和打开文件位置", context => {
    let state = { phase: "等待添加任务", detail: "等待下载", percent: -1, busy: false, canPlay: false };
    let clicks = 0;
    let locationOpens = 0;
    let audioOpens = 0;
    const page = openPage(context, {
        snapshot: () => JSON.stringify(state),
        playVideo: () => { clicks += 1; },
        playCompanionAudio: () => ++audioOpens === 1 ? "独立音频文件已删除或已移动。" : "",
        openVideoLocation: () => ++locationOpens === 1 ? "视频文件已删除或已移动。" : "",
    });
    assert.equal(page.element("detail").textContent, "等待下载");
    const task = page.element("task");
    const stop = page.element("cancel");
    assert.equal(task.hidden, true, "首次打开应隐藏空任务卡");
    assert.equal(stop.hidden, true, "空闲时应隐藏停止操作");
    const play = page.element("playVideo");
    assert.ok(play, "任务卡缺少播放视频按钮");
    assert.equal(play.hidden, true, "初始状态应隐藏播放按钮");
    const location = page.element("openVideoLocation");
    assert.equal(location.hidden, true);
    const companion = page.element("playCompanionAudio");
    assert.equal(companion.hidden, true);
    const speed = page.element("speed");
    const eta = page.element("eta");
    assert.equal(speed.hidden, true);
    assert.equal(eta.hidden, true);

    state = { ...state, phase: "正在下载", busy: true, percent: 18.5, speed: "2.40 MiB/s", etaSeconds: 125 };
    page.tick();
    assert.equal(speed.hidden, false);
    assert.equal(speed.textContent, "2.40 MiB/s");
    assert.equal(eta.hidden, false);
    assert.equal(eta.textContent, "预计剩余 2 分 5 秒");
    assert.equal(page.element("percent").textContent, "18%");
    state.speed = "895.00 KiB/s";
    state.etaSeconds = -1;
    page.tick();
    assert.equal(speed.textContent, "895.00 KiB/s");
    assert.equal(eta.hidden, true);
    state.phase = "正在合并";
    state.etaSeconds = 25;
    page.tick();
    assert.equal(speed.hidden, true);
    assert.equal(speed.textContent, "");
    assert.equal(eta.hidden, true);

    state = { ...state, phase: "下载完成", detail: "已保存示例视频", percent: 100, busy: false, canPlay: true };
    page.window.setDownloaderPageVisible(false);
    page.tick();
    assert.equal(play.hidden, true, "后台暂停页面轮询");
    page.window.setDownloaderPageVisible(true);
    assert.equal(task.hidden, false, "完成后应显示任务卡");
    assert.equal(play.hidden, false, "原生完成状态应显示播放按钮");
    assert.equal(play.disabled, false, "完成状态应允许点击播放");
    assert.equal(play.textContent, "播放视频");
    assert.equal(companion.hidden, true);
    play.click();
    assert.equal(clicks, 1, "点击一次应调用原生播放一次");
    state.audioOnly = true;
    page.tick();
    assert.equal(play.textContent, "播放音频");
    play.click();
    assert.equal(clicks, 2);
    assert.equal(location.hidden, false);
    location.click();
    assert.equal(locationOpens, 1);
    const locationNote = page.element("videoLocationNote");
    assert.match(locationNote.textContent, /已删除或已移动/);
    page.tick();
    assert.match(locationNote.textContent, /已删除或已移动/);
    location.click();
    assert.equal(locationOpens, 2);
    assert.equal(locationNote.textContent, "");

    state = { ...state, audioOnly: false, outputMode: "silent-video-and-audio", hasAudioFile: true };
    page.tick();
    assert.equal(play.textContent, "播放无声视频");
    assert.equal(companion.hidden, false);
    companion.click();
    assert.equal(audioOpens, 1);
    assert.match(locationNote.textContent, /独立音频文件已删除或已移动/);
    companion.click();
    assert.equal(audioOpens, 2);
    assert.equal(locationNote.textContent, "");

    state.canPlay = false;
    page.tick();
    assert.equal(play.hidden, true);
    assert.equal(companion.hidden, false);
    assert.equal(location.hidden, false);

    for (const phase of ["正在下载", "下载失败", "已取消"]) {
        state = { phase, detail: phase, percent: -1, busy: phase === "正在下载", canPlay: false };
        page.tick();
        assert.equal(task.hidden, false, phase + "时应显示任务卡");
        assert.equal(stop.hidden, !state.busy, "停止操作只在任务运行时显示");
        assert.equal(page.element("start").hidden, state.busy, "开始按钮只在空闲时显示");
        assert.equal(play.hidden, true, phase + "时应隐藏播放按钮");
        assert.equal(companion.hidden, true, phase + "时应隐藏独立音频按钮");
        assert.equal(location.hidden, true);
        assert.equal(speed.hidden, true);
    }
});

test("图片任务完成后可查看图片和打开文件位置", context => {
    let state = { phase: "正在解析", detail: "正在读取 Twitter/X 帖子的图片和视频。", percent: -1, busy: true };
    const actions = [];
    const page = openPage(context, {
        snapshot: () => JSON.stringify(state),
        playVideo: () => actions.push("image"),
        openVideoLocation: () => { actions.push("location"); return ""; },
    });
    const play = page.element("playVideo");
    const location = page.element("openVideoLocation");
    assert.equal(page.element("progress").hidden, false);
    assert.equal(page.element("progress").hasAttribute("value"), false);
    assert.equal(play.hidden, true);

    state = { phase: "下载完成", detail: "已保存 2 个文件", percent: 100, busy: false,
        canPlay: true, imageOnly: true };
    page.tick();
    assert.equal(play.hidden, false);
    assert.equal(play.textContent, "查看图片");
    assert.equal(location.hidden, false);
    assert.equal(page.element("playCompanionAudio").hidden, true);
    play.click();
    location.click();
    assert.deepEqual(actions, ["image", "location"]);
});

test("普通浏览器模拟完成后仍隐藏播放按钮", context => {
    const page = openPage(context);
    assert.equal(page.element("playVideo")?.hidden ?? true, true, "预览初始状态应隐藏播放按钮");

    const youtube = page.element("youtubeChip");
    const bilibili = page.element("biliChip");
    assert.equal(youtube.getAttribute("aria-current"), "false");
    assert.equal(bilibili.getAttribute("aria-current"), "false");
    page.element("example").click();
    assert.equal(youtube.getAttribute("aria-current"), "true", "应高亮示例链接所属平台");
    assert.equal(bilibili.getAttribute("aria-current"), "false");
    page.element("start").click();
    for (let step = 0; step < 20; step += 1) page.tick();

    assert.equal(page.element("phase").textContent, "模拟完成");
    assert.equal(page.element("playVideo")?.hidden ?? true, true, "浏览器模拟完成应隐藏播放按钮");
    assert.equal(page.element("openVideoLocation").hidden, true);
});

test("清除视频链接会清除校验提示和平台高亮，下载中禁止清除", context => {
    let copied = "无效链接";
    let busy = false;
    const page = openPage(context, {
        snapshot: () => JSON.stringify({ phase: "等待添加任务", detail: "", percent: -1, busy }),
        clipboardText: () => copied,
    });
    const clear = page.element("clearUrl");
    const input = page.element("url");
    assert.equal(clear.disabled, true);

    page.element("paste").click();
    page.element("start").click();
    assert.notEqual(page.element("formNote").textContent, "");
    clear.click();
    assert.equal(input.value, "");
    assert.equal(page.element("formNote").textContent, "");

    copied = "https://youtu.be/jNQXAC9IVRw";
    page.element("paste").click();
    const youtube = page.element("youtubeChip");
    assert.equal(youtube.getAttribute("aria-current"), "true");
    busy = true;
    page.tick();
    assert.equal(clear.disabled, true);
    busy = false;
    page.tick();
    clear.click();
    assert.equal(input.value, "");
    assert.equal(youtube.getAttribute("aria-current"), "false");
    assert.equal(clear.disabled, true);
});

test("所有视频画质可从折叠菜单选取并传给安卓桥接", context => {
    const heights = [];
    const page = openPage(context, {
        snapshot: () => JSON.stringify({
            phase: "等待添加任务", detail: "", percent: -1, busy: false,
        }),
        start: (_url, height) => {
            heights.push(height);
            return "";
        },
    });
    const start = page.element("start");
    const downloadSummary = page.element("resolutionSummary");
    const picker = page.element("qualityPicker");
    const summary = page.element("qualitySummary");
    const value = page.element("resolutionValue");
    const choices = page.element("downloadForm").querySelectorAll("[data-height]");
    page.element("url").value = "https://youtu.be/jNQXAC9IVRw";

    assert.equal(picker.open, false, "首次打开时应收起画质选项");
    assert.equal(value.textContent, "自动");
    start.click();
    assert.deepEqual(Array.from(choices, button => button.textContent), [
        "自动", "最高", "8K", "4K", "2K", "1080p60", "1080p", "720p", "480p",
    ]);
    downloadSummary.click();
    for (const button of choices) {
        summary.click();
        assert.equal(picker.open, true, "点击画质档位应展开选项");
        button.click();
        assert.equal(picker.open, false, "选中档位后应收起画质选项");
        assert.equal(downloadSummary.closest("details").open, true, "选中档位后仍保留下载选项面板");
        assert.equal(value.textContent, button.textContent);
        start.click();
    }
    assert.deepEqual(heights, [0, 0, -1, 4320, 2160, 1440, -2, 1080, 720, 480]);
});

test("四种音画输出提交独立模式，音频模式保留原画质及字幕选择", context => {
    const url = "https://youtu.be/jNQXAC9IVRw";
    const started = [];
    let busy = false;
    const page = openPage(context, {
        snapshot: () => JSON.stringify({ phase: busy ? "正在下载" : "等待添加任务", detail: "", percent: -1, busy }),
        start: (...args) => {
            started.push(args);
            return "";
        },
    });
    const value = page.element("resolutionValue");
    const subtitles = page.element("downloadSubtitles");
    const cover = page.element("downloadCover");
    const audioPicker = page.element("audioFormatPicker");
    const audioSummary = page.element("audioFormatSummary");
    const outputPicker = page.element("outputModePicker");
    const outputSummary = page.element("outputModeSummary");
    const outputValue = page.element("outputModeValue");
    const qualityPicker = page.element("qualityPicker");
    const qualitySummary = page.element("qualitySummary");
    const moreOptionsPicker = page.element("moreOptionsPicker");
    const moreOptionsSummary = page.element("moreOptionsSummary");
    const moreOptionsValue = page.element("moreOptionsValue");
    const chooseMode = mode => {
        outputSummary.click();
        assert.equal(outputPicker.open, true);
        const button = outputPicker.querySelector(`[data-output-mode="${mode}"]`);
        button.click();
        assert.equal(button.getAttribute("aria-pressed"), "true");
        assert.equal(outputPicker.open, false);
        assert.equal(page.window.document.activeElement, outputSummary);
    };
    const chooseFormat = format => {
        if (!moreOptionsPicker.open) moreOptionsSummary.click();
        audioSummary.click();
        assert.equal(audioPicker.open, true);
        const button = audioPicker.querySelector(`[data-audio-format="${format}"]`);
        button.click();
        assert.equal(button.getAttribute("aria-pressed"), "true");
        assert.equal(audioPicker.open, false);
        assert.equal(page.window.document.activeElement, audioSummary);
    };
    const chooseCodec = codec => {
      if (!moreOptionsPicker.open) moreOptionsSummary.click();
      const summary = page.element("videoCodecSummary");
      const picker = page.element("videoCodecPicker");
      summary.click();
      assert.equal(picker.open, true);
      const button = picker.querySelector(`[data-video-codec="${codec}"]`);
      button.click();
      assert.equal(button.getAttribute("aria-pressed"), "true");
      assert.equal(picker.open, false);
      assert.equal(page.window.document.activeElement, summary);
    };
    const start = page.element("start");
    page.element("url").value = url;

    assert.equal(outputPicker.open, false);
    assert.deepEqual(Array.from(outputPicker.querySelectorAll("[data-output-mode]"), button => button.textContent), [
        "带声音的视频", "只输出音频", "带声音的视频 + 独立音频", "无声视频 + 独立音频",
    ]);
    assert.equal(outputValue.textContent, "带声音的视频");
    assert.equal(page.element("outputModePicker").parentElement.className, "download-primary-options");
    assert.equal(page.element("qualityPicker").parentElement.className, "download-primary-options");
    assert.equal(audioPicker.hidden, true);
    assert.equal(cover.checked, false);
    assert.equal(moreOptionsValue.textContent, "默认");
    page.element("resolutionSummary").click();
    qualitySummary.click();
    qualityPicker.querySelector('[data-height="720"]').click();
    assert.equal(qualityPicker.open, false);
    assert.equal(page.window.document.activeElement, qualitySummary);
    assert.equal(page.element("qualityValue").textContent, "720p");
    assert.equal(subtitles.checked, false);
    moreOptionsSummary.click();
    subtitles.click();
    assert.equal(value.textContent, "720p");
    assert.equal(moreOptionsValue.textContent, "字幕");
    start.click();

    cover.click();
    assert.equal(value.textContent, "720p");
    assert.equal(moreOptionsValue.textContent, "字幕 · 封面");
    start.click();
    busy = true;
    page.tick();
    assert.equal(subtitles.disabled, true);
    assert.equal(cover.disabled, true);
    assert.equal(Array.from(outputPicker.querySelectorAll("button")).every(button => button.disabled), true);
    busy = false;
    page.tick();
    chooseMode("audio");
    assert.equal(value.textContent, "只输出音频");
    assert.equal(outputValue.textContent, "只输出音频");
    assert.equal(audioPicker.hidden, false);
    assert.equal(page.element("audioFormatValue").textContent, "M4A");
    assert.deepEqual(Array.from(audioPicker.querySelectorAll("button"), option => option.textContent),
        ["M4A", "MP3", "FLAC", "Opus", "WAV"]);
    assert.equal(page.element("qualityChoices").hidden, true);
    assert.equal(qualityPicker.hidden, true);
    assert.equal(page.element("subtitleOption").hidden, false);
    assert.equal(subtitles.disabled, false);
    assert.equal(moreOptionsValue.textContent, "字幕 · 封面");
    assert.equal(cover.disabled, false);
    chooseFormat("mp3");
    assert.equal(page.element("audioFormatValue").textContent, "MP3");
    start.click();
    chooseFormat("flac");
    assert.equal(page.element("audioFormatValue").textContent, "FLAC");
    start.click();

    chooseMode("video-and-audio");
    assert.equal(page.element("qualityChoices").hidden, false);
    assert.equal(qualityPicker.hidden, false);
    assert.equal(audioPicker.hidden, false);
    assert.equal(page.element("audioFormatValue").textContent, "FLAC");
    assert.equal(page.element("subtitleOption").hidden, false);
    assert.equal(subtitles.checked, true);
    assert.equal(subtitles.disabled, false);
    assert.equal(value.textContent, "视频 + 音频 · 720p");
    chooseFormat("opus");
    assert.equal(moreOptionsValue.textContent, "Opus · 字幕 · 封面");
    chooseCodec("av1");
    assert.equal(moreOptionsValue.textContent, "Opus · AV1 · 字幕 · 封面");
    start.click();
    chooseMode("silent-video-and-audio");
    assert.equal(audioPicker.hidden, false);
    assert.equal(value.textContent, "无声视频 + 音频 · 720p");
    chooseFormat("wav");
    start.click();
    chooseMode("video");
    assert.equal(audioPicker.hidden, true);
    chooseMode("audio");
    assert.equal(page.element("audioFormatValue").textContent, "WAV");
    assert.deepEqual(started, [
        [url, 720, false, "", "", true, 0, "mp4", "auto", "http", 1, "video", "m4a", false, "standard", "original"],
        [url, 720, false, "", "", true, 0, "mp4", "auto", "http", 1, "video", "m4a", true, "standard", "original"],
        [url, 720, false, "", "", true, 0, "mp4", "auto", "http", 1, "audio", "mp3", true, "standard", "original"],
        [url, 720, false, "", "", true, 0, "mp4", "auto", "http", 1, "audio", "flac", true, "standard", "original"],
        [url, 720, false, "", "", true, 0, "mp4", "av1", "http", 1, "video-and-audio", "opus", true, "standard", "original"],
        [url, 720, false, "", "", true, 0, "mp4", "av1", "http", 1, "silent-video-and-audio", "wav", true, "standard", "original"],
    ]);
});

test("TXT 导入保留旧链接，忽略注释，并在校验后追加", context => {
    const youtube = "https://youtu.be/jNQXAC9IVRw";
    const bilibili = "https://www.bilibili.com/video/av114868162141203";
    let importState = { revision: 0, busy: false, text: "", message: "" };
    let starts = 0;
    const page = openPage(context, {
        snapshot: () => JSON.stringify({ phase: "等待添加任务", detail: "", percent: -1, busy: false }),
        importLinks: () => { importState.busy = true; },
        linksImportState: () => JSON.stringify(importState),
        start: () => { starts++; return ""; },
    });
    const input = page.element("url");
    const button = page.element("importLinks");
    const note = page.element("linksImportNote");
    const start = page.element("start");
    assert.equal(button.hidden, false);
    input.value = youtube;
    button.click();
    assert.equal(start.disabled, true);
    assert.equal(button.disabled, true);
    importState = { revision: 1, busy: false, text: `# 示例\r\n  ${bilibili} \r\n`, message: "" };
    page.tick();
    assert.equal(input.value, `${youtube}\n${bilibili}`);
    assert.match(note.textContent, /已导入 1 条/);
    page.tick();
    assert.equal(input.value, `${youtube}\n${bilibili}`, "同一导入结果只处理一次");
    assert.equal(starts, 0, "导入后由用户确认是否开始任务");
    assert.equal(start.disabled, false);

    button.click();
    importState = { revision: 2, busy: false, text: "# 注释\n错误内容", message: "" };
    page.tick();
    assert.match(note.textContent, /第 2 行/);
    assert.equal(input.value, `${youtube}\n${bilibili}`);
    button.click();
    importState = { revision: 3, busy: false, text: Array(19).fill(bilibili).join("\n"), message: "" };
    page.tick();
    assert.match(note.textContent, /20 条/);
    assert.equal(input.value, `${youtube}\n${bilibili}`);
    button.click();
    importState = { revision: 4, busy: false, text: "", message: "" };
    page.tick();
    assert.equal(note.textContent, "");
    assert.equal(input.value, `${youtube}\n${bilibili}`);
});

test("页面重建恢复链接和临时设置，并交付在旧页面销毁后完成的 TXT 导入", context => {
    const youtube = "https://youtu.be/jNQXAC9IVRw";
    const bilibili = "https://www.bilibili.com/video/av114868162141203";
    let draft = "";
    let imported = { revision: 0, busy: false, pending: false, text: "", message: "" };
    const bridge = {
        snapshot: () => JSON.stringify({ phase: "等待添加任务", detail: "", percent: -1, busy: false }),
        pageDraft: () => draft,
        savePageDraft: (value, revision) => {
            draft = value;
            if (revision === imported.revision) imported.pending = false;
        },
        importLinks: () => { imported.busy = true; },
        linksImportState: () => JSON.stringify(imported),
        start: () => "",
    };
    const original = openPage(context, bridge);
    const edit = (id, value) => {
        const input = original.element(id);
        input.value = value;
        input.dispatchEvent(new original.window.Event("input", { bubbles: true }));
    };
    edit("url", youtube);
    edit("proxyAddress", "127.0.0.1");
    edit("proxyPort", "8");
    original.element("proxyEnabled").click();
    original.element("downloadForm").querySelector('[data-height="1440"]').click();
    original.element("importLinks").click();
    original.window.close();
    imported = { revision: 1, busy: false, pending: true, text: bilibili, message: "" };

    const restored = openPage(context, bridge);
    assert.equal(restored.element("url").value, `${youtube}\n${bilibili}`);
    assert.equal(restored.element("proxyAddress").value, "127.0.0.1");
    assert.equal(restored.element("proxyPort").value, "8");
    assert.equal(restored.element("proxyEnabled").checked, true);
    assert.equal(restored.element("downloadForm").querySelector('[data-height="1440"]').getAttribute("aria-pressed"), "true");
    assert.equal(imported.pending, false);

    const recreatedAgain = openPage(context, bridge);
    assert.equal(recreatedAgain.element("url").value, `${youtube}\n${bilibili}`, "已交付的 TXT 不得重复追加");
});

test("批量链接按行校验并一次提交，任务卡显示队列进度和结果", context => {
    const youtube = "https://youtu.be/jNQXAC9IVRw";
    const bilibili = "https://www.bilibili.com/video/av114868162141203";
    const accepted = [];
    let stopCount = 0;
    let state = { phase: "等待添加任务", detail: "", percent: -1, busy: false };
    const page = openPage(context, {
        snapshot: () => JSON.stringify(state),
        start: (...args) => {
            accepted.push(args);
            state = { ...state, phase: "正在解析", busy: true, batchIndex: 1, batchTotal: 2 };
            return "";
        },
        cancel: () => {
            stopCount++;
            state = { ...state, busy: false, phase: "已取消", batchStopped: true };
        },
    });
    const input = page.element("url");
    const start = page.element("start");
    input.value = youtube + "\n\n无效链接";
    start.click();
    assert.equal(accepted.length, 0, "有无效行时整批不得启动");
    assert.match(page.element("formNote").textContent, /第\s*3\s*行/);

    input.value = Array(21).fill(youtube).join("\n");
    start.click();
    assert.equal(accepted.length, 0);
    assert.match(page.element("formNote").textContent, /20/);

    input.value = " " + youtube + "\n\n " + bilibili + " ";
    input.dispatchEvent(new page.window.Event("input"));
    assert.equal(page.element("youtubeChip").getAttribute("aria-current"), "true");
    assert.equal(page.element("biliChip").getAttribute("aria-current"), "true");
    const enter = new page.window.KeyboardEvent("keydown", { key: "Enter", cancelable: true });
    input.dispatchEvent(enter);
    assert.equal(enter.defaultPrevented, false, "普通回车应允许换行");
    assert.equal(accepted.length, 0);

    page.element("downloadSubtitles").click();
    start.click();
    assert.equal(accepted.length, 1);
    assert.deepEqual(accepted[0], [input.value, 0, false, "", "", true, 0, "mp4", "auto", "http", 1, "video", "m4a", false, "standard", "original"]);
    assert.match(page.element("batchPosition").textContent, /1\s*\/\s*2/);
    assert.match(page.element("cancel").textContent, /停止队列/);

    state = { ...state, batchIndex: 2, batchCompleted: 1, canPlay: true };
    page.tick();
    assert.match(page.element("batchPosition").textContent, /2\s*\/\s*2/);
    page.element("cancel").click();
    assert.equal(stopCount, 1);
    assert.match(page.element("batchSummary").textContent, /(?:完成|成功)\s*1/);
    assert.equal(page.element("playVideo").hidden, false);
});

test("单条画质确认显示可用尺寸和帧率，确认继续，返回取消并保留选项", async context => {
    const url = "https://youtu.be/jNQXAC9IVRw";
    const idle = { phase: "等待添加任务", detail: "", percent: -1, busy: false };
    const qualityPrompt = { height: -2, width: 1920, actualHeight: 1080, fps: 29.97,
        detail: "如果登录后可选所需画质，可配置 Cookie 后重试。" };
    let state = idle;
    const decisions = [];
    const page = openPage(context, {
        snapshot: () => JSON.stringify(state),
        start: () => {
            state = { ...idle, phase: "等待画质确认", busy: true, qualityPrompt };
            return "";
        },
        resolveQualityPrompt: proceed => {
            decisions.push(proceed);
            if (!proceed) state = idle;
            return "";
        },
        setNextBatchQualityPolicy: () => "",
    });
    const input = page.element("url");
    const start = page.element("start");
    const dialog = page.element("qualityPromptDialog");
    input.value = url;
    page.element("downloadForm").querySelector('[data-height="-2"]').click();
    start.click();
    assert.equal(dialog.open, true);
    assert.match(dialog.textContent, /1080p60.*1920×1080 · 30 fps/s);
    assert.match(dialog.textContent, /可配置 Cookie 后重试/);
    assert.equal(page.element("progress").hidden, true);

    await new Promise(resolve => {
        page.window.addEventListener("popstate", resolve, { once: true });
        page.element("qualityPromptContinue").click();
    });
    page.tick(); // 上一次确认结果仍在原生快照里时，不再弹窗。
    assert.equal(dialog.open, false);
    assert.deepEqual(decisions, [true]);
    state = { ...idle, phase: "正在下载", busy: true, percent: 20, downloadNotice: "YouTube 登录 Cookie 已失效。" };
    page.tick();
    assert.equal(page.element("downloadNotice").hidden, false);
    assert.match(page.element("downloadNotice").textContent, /Cookie 已失效/);
    assert.equal(page.element("percent").textContent, "20%");
    state = { ...idle, phase: "下载完成", downloadNotice: state.downloadNotice };
    page.tick();
    assert.equal(page.element("downloadNotice").hidden, true);

    start.click();
    await new Promise(resolve => {
        page.window.addEventListener("popstate", resolve, { once: true });
        page.window.history.back();
    });
    assert.equal(dialog.open, false);
    assert.deepEqual(decisions, [true, false]);
    assert.equal(input.value, url);
    assert.equal(page.element("qualityValue").textContent, "1080p60");
});

test("手选画质的批量只确认一次统一策略，自动、最高和仅音频直接提交", async context => {
    const accepted = [];
    const page = openPage(context, {
        snapshot: () => JSON.stringify({ phase: "等待添加任务", detail: "", percent: -1, busy: false }),
        start: (...args) => { accepted.push(["start", ...args]); return ""; },
        resolveQualityPrompt: () => "",
        setNextBatchQualityPolicy: policy => { accepted.push(["policy", policy]); return ""; },
    });
    const links = "https://youtu.be/jNQXAC9IVRw\nhttps://www.bilibili.com/video/av114868162141203";
    page.element("url").value = links;
    const select = height => page.element("downloadForm").querySelector(`[data-height="${height}"]`).click();
    const start = page.element("start");
    const dialog = page.element("batchQualityDialog");
    for (const [height, button, policy] of [[2160, "batchQualityAllow", "allow"], [-2, "batchQualitySkip", "skip"]]) {
        select(height);
        start.click();
        assert.equal(dialog.open, true);
        assert.equal(accepted.length, 0);
        await new Promise(resolve => {
            page.window.addEventListener("popstate", resolve, { once: true });
            page.element(button).click();
        });
        assert.equal(dialog.open, false);
        assert.deepEqual(accepted.splice(0), [["policy", policy],
            ["start", links, height, false, "", "", false, 0, "mp4", "auto", "http", 1, "video", "m4a", false, "standard", "original"]]);
    }
    for (const height of [0, -1]) {
        select(height);
        start.click();
        assert.equal(dialog.open, false);
        assert.deepEqual(accepted.splice(0).map(args => args.slice(0, 3)), [["start", links, height]]);
    }
    select(2160);
    page.element("outputModePicker").querySelector('[data-output-mode="audio"]').click();
    start.click();
    assert.equal(dialog.open, false);
    assert.deepEqual(accepted.splice(0).map(args => args[0]), ["start"]);
});

test("任务卡分别显示输出项序号和队列条数", context => {
    let state = {
        phase: "正在下载", detail: "", percent: 42, speed: "825.00 KiB/s", busy: true, batchTotal: 2, batchIndex: 1,
        mediaStep: 1, mediaStepTotal: 3, mediaStepLabel: "视频",
    };
    const page = openPage(context, { snapshot: () => JSON.stringify(state) });
    const mediaPosition = page.element("mediaPosition");
    const batchPosition = page.element("batchPosition");
    assert.equal(mediaPosition.hidden, false);
    assert.equal(mediaPosition.textContent, "1/3 · 视频");
    assert.equal(page.element("progress").hidden, false);
    assert.equal(page.element("percent").textContent, "42%");
    assert.equal(page.element("speed").textContent, "825.00 KiB/s");
    assert.equal(batchPosition.hidden, false);
    assert.equal(batchPosition.textContent, "第 1 / 2 条");

    state = { ...state, phase: "正在提取音频", percent: -1, mediaStep: 2, mediaStepLabel: "独立音频" };
    page.tick();
    assert.equal(mediaPosition.hidden, false);
    assert.equal(mediaPosition.textContent, "2/3 · 独立音频");
    assert.equal(page.element("progress").hidden, false);
    assert.equal(page.element("progress").hasAttribute("value"), false);
    assert.equal(page.element("speed").hidden, true);
    assert.equal(batchPosition.textContent, "第 1 / 2 条");

    state = { ...state, phase: "正在下载字幕", percent: 25, speed: "18.00 KiB/s", mediaStep: 3, mediaStepLabel: "字幕" };
    page.tick();
    assert.equal(mediaPosition.hidden, false);
    assert.equal(mediaPosition.textContent, "3/3 · 字幕");
    assert.equal(page.element("percent").textContent, "25%");
    assert.equal(page.element("speed").textContent, "18.00 KiB/s");
    assert.equal(batchPosition.textContent, "第 1 / 2 条");

    state = { ...state, phase: "正在解析", batchIndex: 2, mediaStep: 1, mediaStepLabel: "视频" };
    page.tick();
    assert.equal(mediaPosition.textContent, "1/3 · 视频");
    assert.equal(batchPosition.textContent, "第 2 / 2 条");

    state = { ...state, busy: false, phase: "下载完成", batchCompleted: 2, batchFailed: 0 };
    page.tick();
    assert.equal(mediaPosition.hidden, true);
    assert.equal(batchPosition.hidden, true);

    state = { ...state, busy: true, phase: "正在下载", batchTotal: 1, mediaStepTotal: 1, mediaStepLabel: "音频" };
    page.tick();
    assert.equal(mediaPosition.hidden, true);
    assert.equal(batchPosition.hidden, true);
});

test("只在队列允许时跳过当前条，结算区分跳过与未开始", context => {
    let state = { phase: "正在下载", detail: "", percent: 42, busy: true, batchTotal: 3, batchIndex: 1, canSkip: true };
    let skips = 0;
    const page = openPage(context, {
        snapshot: () => JSON.stringify(state),
        skipCurrent: () => {
            skips++;
            state = { ...state, phase: "正在跳过", percent: -1, canSkip: false };
        },
    });
    const skip = page.element("skipCurrent");
    assert.equal(skip.hidden, false);
    skip.click();
    assert.equal(skips, 1);
    assert.equal(skip.hidden, true);
    state = { ...state, batchIndex: 3, batchSkipped: 1, batchCompleted: 1, batchFailed: 0, canSkip: false };
    page.tick();
    assert.equal(skip.hidden, true);
    state = { ...state, busy: false, phase: "下载完成", batchCompleted: 2 };
    page.tick();
    assert.equal(page.element("phase").textContent, "队列已结束");
    assert.match(page.element("batchSummary").textContent, /成功 2 · 失败 0 · 跳过 1/);
    state = { ...state, batchStopped: true, batchCompleted: 1 };
    page.tick();
    assert.match(page.element("batchSummary").textContent, /跳过 1 · 未完成 1 条/);
});

test("队列详情按原顺序更新每条任务状态和链接", context => {
    const urls = ["https://youtu.be/jNQXAC9IVRw", "https://www.bilibili.com/video/av114868162141203?p=2"];
    let state = {
        phase: "正在下载", detail: "", percent: 42, busy: true, batchTotal: 2, batchIndex: 1,
        batchItems: [{ url: urls[0], status: "downloading" }, { url: urls[1], status: "waiting" }],
    };
    const page = openPage(context, { snapshot: () => JSON.stringify(state) });
    const details = page.element("batchDetails");
    assert.equal(details.hidden, false);
    assert.equal(details.open, false);
    page.element("batchDetailsSummary").click();
    assert.equal(details.open, true);
    const list = page.element("batchList");
    const labels = () => Array.from(list.querySelectorAll(".batch-status"), item => item.textContent);
    assert.deepEqual(labels(), ["进行中", "等待中"]);
    assert.deepEqual(Array.from(list.querySelectorAll(".batch-url"), item => item.textContent), urls);

    const firstRow = list.firstElementChild;
    page.tick();
    assert.equal(list.firstElementChild, firstRow, "状态相同的轮询应保留队列列表节点");
    state.batchItems[0].status = "completed";
    state.batchItems[0].note = "所选画质上限为 4K，实际下载 1920×1080。";
    state.batchItems[1].status = "skipped";
    page.tick();
    assert.equal(details.open, true);
    assert.deepEqual(labels(), ["已完成", "已跳过"]);
    assert.equal(list.firstElementChild.querySelector(".batch-note").textContent, state.batchItems[0].note);
    assert.equal(list.lastElementChild.querySelector(".batch-note"), null);
    state = { ...state, batchTotal: 1, batchItems: [state.batchItems[0]] };
    page.tick();
    assert.equal(details.hidden, true);
    assert.equal(details.open, false);
});

function openCollectionPage(context, additionalBridge = {}) {
    const inspections = [];
    const downloads = [];
    let status = { status: "idle" };
    let cancellations = 0;
    const page = openPage(context, {
        snapshot: () => JSON.stringify({ phase: "等待添加任务", detail: "", percent: -1, busy: false }),
        downloadDefaults: () => JSON.stringify({ height: 0, subtitles: false, rateLimitKiB: 0 }),
        saveDownloadDefaults: () => "",
        inspectCollection: (...args) => {
            inspections.push(args);
            status = { status: "loading" };
            return "";
        },
        collectionState: () => JSON.stringify(status),
        cancelCollection: () => {
            cancellations++;
            status = { status: "idle" };
        },
        start: (...args) => {
            downloads.push(args);
            return "";
        },
        ...additionalBridge,
    });
    return {
        ...page,
        inspections,
        downloads,
        cancellations: () => cancellations,
        result: value => {
            status = value;
            page.tick();
        },
        submit: value => {
            page.element("url").value = value;
            page.element("start").click();
        },
    };
}

test("页面重建恢复分集结果和勾选项，继续使用原请求的设置", context => {
    const url = "https://www.bilibili.com/video/BV1Ni4y1F7wa";
    let draft = "";
    let state = { status: "loading" };
    let inspections = 0;
    const bridge = {
        pageDraft: () => draft,
        savePageDraft: value => { draft = value; },
        inspectCollection: () => { inspections++; return ""; },
        collectionState: () => JSON.stringify(state),
    };
    const original = openCollectionPage(context, bridge);
    original.element("downloadForm").querySelector('[data-height="720"]').click();
    original.submit(url);
    state = { status: "ready", entries: [1, 2].map(ordinal => ({ ordinal, url: `${url}?p=${ordinal}` })) };
    original.tick();
    original.element("collectionEntry2").click();
    original.window.close();

    const restored = openCollectionPage(context, bridge);
    assert.equal(restored.element("collectionDialog").open, true);
    assert.equal(restored.element("collectionEntry2").checked, true);
    assert.equal(inspections, 1);
    restored.element("collectionStart").click();
    assert.deepEqual(restored.downloads.map(args => [args[0], args[1]]), [[`${url}?p=2`, 720]]);
});

test("B 站多 P 初始不选，按分 P 顺序提交，单次限选 20 条", context => {
    const page = openCollectionPage(context);
    const url = "https://www.bilibili.com/video/BV1Ni4y1F7wa";
    page.element("proxyEnabled").checked = true;
    page.element("proxyAddress").value = "127.0.0.1";
    page.element("proxyPort").value = "7890";
    page.element("proxyScheme").value = "socks5";
    page.element("fragments").value = "5";
    page.element("videoCodecPicker").querySelector('[data-video-codec="av1"]').click();
    page.element("rateLimit").value = "2048";
    page.element("downloadForm").querySelector('[data-height="1080"]').click();
    page.element("outputModePicker").querySelector('[data-output-mode="silent-video-and-audio"]').click();
    page.element("audioFormatPicker").querySelector('[data-audio-format="opus"]').click();
    page.element("downloadCover").click();
    page.element("downloadSubtitles").click();
    page.submit(url);
    assert.deepEqual(page.inspections, [[url, true, "127.0.0.1", "7890", "socks5"]]);
    assert.equal(page.element("collectionDialog").open, true);
    assert.equal(page.element("collectionProgress").hidden, false);
    assert.equal(page.downloads.length, 0);

    const entries = Array.from({ length: 21 }, (_, index) => ({
        ordinal: index + 1,
        title: index === 0 ? "<视频标题>" : `第 ${index + 1} P`,
        url: url + "?p=" + (index + 1),
    }));
    page.result({ status: "ready", title: "合集示例", entries: [...entries].reverse(), truncated: true });
    assert.equal(page.element("collectionList").querySelectorAll("input").length, 21);
    assert.equal(page.element("collectionStatus").textContent, "合集示例");
    assert.match(page.element("collectionLimit").textContent, /100/);
    assert.match(page.element("collectionList").textContent, /<视频标题>/);
    assert.equal(page.element("collectionStart").disabled, true);
    assert.equal(page.element("collectionSingle").hidden, true);
    for (let index = 20; index >= 1; index--) page.element(`collectionEntry${index}`).click();
    assert.match(page.element("collectionCount").textContent, /20\s*\/\s*20/);
    assert.equal(page.element("collectionEntry21").disabled, true);
    page.element("collectionEntry20").click();
    assert.equal(page.element("collectionEntry21").disabled, false);
    page.element("collectionEntry21").click();
    page.element("collectionStart").click();
    assert.equal(page.element("collectionDialog").open, false);
    const picked = [...entries.slice(0, 19), entries[20]];
    assert.deepEqual(page.downloads, [[picked.map(entry => entry.url).join("\n"), 1080, true, "127.0.0.1", "7890",
        true, 2048, "mp4", "av1", "socks5", 5, "silent-video-and-audio", "opus", true, "standard", "original"]]);
    assert.equal(page.cancellations(), 1);
});

test("批量画质取消回到已选分集，再选择策略才启动队列", async context => {
    const policies = [];
    const page = openCollectionPage(context, {
        resolveQualityPrompt: () => "",
        setNextBatchQualityPolicy: policy => { policies.push(policy); return ""; },
    });
    const url = "https://www.bilibili.com/video/BV1Ni4y1F7wa";
    page.element("downloadForm").querySelector('[data-height="2160"]').click();
    page.submit(url);
    const entries = [{ ordinal: 1, url: url + "?p=1" }, { ordinal: 2, url: url + "?p=2" }];
    page.result({ status: "ready", entries });
    page.element("collectionEntry1").click();
    page.element("collectionEntry2").click();
    page.element("collectionStart").click();
    assert.equal(page.element("batchQualityDialog").open, true);
    await new Promise(resolve => {
        page.window.addEventListener("popstate", resolve, { once: true });
        page.element("batchQualityCancel").click();
    });
    assert.equal(page.element("collectionDialog").open, true);
    assert.equal(page.element("collectionEntry1").checked, true);
    assert.equal(page.element("collectionEntry2").checked, true);
    assert.deepEqual(policies, []);
    assert.deepEqual(page.downloads, []);
    page.element("collectionStart").click();
    await new Promise(resolve => {
        page.window.addEventListener("popstate", resolve, { once: true });
        page.element("batchQualitySkip").click();
    });
    assert.equal(page.element("collectionDialog").open, false);
    assert.equal(page.element("batchQualityDialog").open, false);
    assert.equal(page.window.history.state, null);
    assert.deepEqual(policies, ["skip"]);
    assert.deepEqual(page.downloads.map(args => args[0]), [entries.map(entry => entry.url).join("\n")]);
});

test("YouTube 播放列表需单独提交，读取失败可重试并选择独立视频", context => {
    const page = openCollectionPage(context);
    const url = "https://www.youtube.com/playlist?list=PLplayback123";
    const video = "https://www.youtube.com/watch?v=jNQXAC9IVRw";
    page.submit(video + "\n" + url);
    assert.match(page.element("formNote").textContent, /第 2 行.*单独提交/);
    assert.equal(page.inspections.length, 0);
    assert.equal(page.downloads.length, 0);

    page.submit(url);
    assert.equal(page.inspections.length, 1);
    page.result({ status: "error", message: "暂时无法访问该播放列表。" });
    assert.equal(page.element("collectionError").textContent, "暂时无法访问该播放列表。");
    assert.equal(page.element("collectionSingle").hidden, true);
    page.element("collectionRetry").click();
    assert.equal(page.inspections.length, 2);
    page.result({ status: "ready", entries: [{ ordinal: 1, title: "公开视频", url: video }] });
    page.element("collectionEntry1").click();
    page.element("collectionStart").click();
    assert.deepEqual(page.downloads.map(args => args[0]), [video]);
});

test("B 站单 P 自动下载，显式分 P 不做预检，带列表的单视频保留单条入口", context => {
    const page = openCollectionPage(context);
    const url = "https://www.bilibili.com/video/BV1Ni4y1F7wa";
    page.element("downloadSubtitles").click();
    page.submit(url + "?p=2");
    assert.equal(page.inspections.length, 0);
    page.element("outputModePicker").querySelector('[data-output-mode="audio"]').click();
    page.submit(url);
    page.result({ status: "single" });
    assert.equal(page.element("collectionDialog").open, false);

    const watch = "https://youtu.be/jNQXAC9IVRw?list=PLplayback123";
    page.submit(watch);
    page.result({ status: "error" });
    assert.equal(page.element("collectionSingle").hidden, false);
    page.element("collectionSingle").click();
    assert.deepEqual(page.downloads, [
        [url + "?p=2", 0, false, "", "", true, 0, "mp4", "auto", "http", 1, "video", "m4a", false, "standard", "original"],
        [url, 0, false, "", "", true, 0, "mp4", "auto", "http", 1, "audio", "m4a", false, "standard", "original"],
        [watch, 0, false, "", "", true, 0, "mp4", "auto", "http", 1, "audio", "m4a", false, "standard", "original"],
    ]);
});

test("返回键关闭分集列表并丢弃已取消的解析结果", async context => {
    const page = openCollectionPage(context);
    const url = "https://b23.tv/example";
    page.submit(url);
    assert.equal(page.element("collectionDialog").open, true);
    await new Promise(resolve => {
        page.window.addEventListener("popstate", resolve, { once: true });
        page.window.history.back();
    });
    assert.equal(page.element("collectionDialog").open, false);
    assert.equal(page.cancellations(), 1);
    page.result({ status: "single" });
    assert.equal(page.downloads.length, 0);
    page.submit("https://youtu.be/jNQXAC9IVRw");
    assert.equal(page.downloads.length, 1);
});

test("B 站 bili2233.cn 短链可从分集解析和批量下载入口提交", context => {
    const page = openCollectionPage(context);
    const url = "https://bili2233.cn/HnN7afH";
    const input = page.element("url");
    input.value = url;
    input.dispatchEvent(new page.window.Event("input"));
    assert.equal(page.element("biliChip").getAttribute("aria-current"), "true");
    page.submit(url);
    assert.equal(page.element("formNote").textContent, "");
    assert.equal(page.inspections[0]?.[0], url);
    page.result({ status: "single" });
    assert.equal(page.downloads[0]?.[0], url);

    const batch = url + "\nhttps://youtu.be/jNQXAC9IVRw";
    page.submit(batch);
    assert.equal(page.downloads[1]?.[0], batch);

    page.submit("https://bili2233.cn/");
    assert.match(page.element("formNote").textContent, /短链接不完整/);
    page.submit("https://bili2233.cn.example/HnN7afH");
    assert.match(page.element("formNote").textContent, /安卓端支持/);
    assert.equal(page.inspections.length, 1);
    assert.equal(page.downloads.length, 2);
});

function openSubtitlePage(context) {
    const subtitleInspections = [];
    const subtitleDownloads = [];
    let subtitleState = { status: "idle" };
    let subtitleCancellations = 0;
    const page = openCollectionPage(context, {
        inspectSubtitles: (...args) => {
            subtitleInspections.push(args);
            subtitleState = { status: "loading" };
            return "";
        },
        subtitleState: () => JSON.stringify(subtitleState),
        cancelSubtitles: () => {
            subtitleCancellations++;
            subtitleState = { status: "idle" };
        },
        startWithSubtitles: (...args) => {
            subtitleDownloads.push(args);
            return "";
        },
    });
    page.element("downloadSubtitles").click();
    return {
        ...page,
        subtitleInspections,
        subtitleDownloads,
        subtitleCancellations: () => subtitleCancellations,
        subtitleResult: value => {
            subtitleState = value;
            page.tick();
        },
        searchSubtitles: value => {
            const search = page.element("subtitleSearch");
            search.value = value;
            search.dispatchEvent(new page.window.Event("input"));
        },
    };
}

test("人工和自动字幕可分别勾选，搜索语言时保留已选轨道", context => {
    const page = openSubtitlePage(context);
    const url = "https://youtu.be/jNQXAC9IVRw";
    page.element("proxyEnabled").checked = true;
    page.element("proxyAddress").value = "127.0.0.1";
    page.element("proxyPort").value = "7890";
    page.element("proxyScheme").value = "socks5";
    page.submit(url);
    assert.deepEqual(page.subtitleInspections, [[url, true, "127.0.0.1", "7890", "socks5"]]);
    assert.equal(page.element("subtitleProgress").hidden, false);
    page.subtitleResult({ status: "ready", tracks: [
        { language: "en", label: "英语", source: "manual" },
        { language: "en", label: "英语（自动生成）", source: "auto" },
        { language: "ja", label: "日语（自动翻译）", source: "auto" },
    ] });

    const list = page.element("subtitleList");
    const checks = Array.from(list.querySelectorAll("input"));
    assert.match(list.textContent, /人工字幕/);
    assert.match(list.textContent, /自动字幕/);
    assert.match(list.textContent, /自动生成/);
    assert.match(list.textContent, /自动翻译/);
    assert.equal(checks.length, 3);
    assert.ok(checks.every(check => !check.checked));
    assert.equal(page.element("subtitleStart").disabled, true);
    checks[0].click();
    page.searchSubtitles("JA");
    assert.deepEqual(checks.filter(check => !check.closest("[hidden]")), [checks[2]]);
    checks[2].click();
    page.searchSubtitles("英语");
    assert.deepEqual(checks.filter(check => !check.closest("[hidden]")), checks.slice(0, 2));
    assert.equal(checks[0].checked, true);
    checks[1].click();
    page.element("subtitleStart").click();

    assert.equal(page.element("subtitleDialog").open, false);
    assert.equal(page.downloads.length, 0);
    assert.deepEqual(page.subtitleDownloads, [[url, 0, true, "127.0.0.1", "7890", true,
        0, "mp4", "auto", "socks5", 1, "video", "m4a", false, JSON.stringify([
            { language: "en", source: "manual" }, { language: "en", source: "auto" },
            { language: "ja", source: "auto" },
        ]), "standard", "original"]]);
});

test("字幕目录读取失败可重试，无可用字幕仍可下载视频", context => {
    const page = openSubtitlePage(context);
    const url = "https://youtu.be/jNQXAC9IVRw";
    page.element("downloadCover").click();
    page.submit(url);
    page.subtitleResult({ status: "error", message: "字幕读取超时。" });
    assert.equal(page.element("subtitleError").textContent, "字幕读取超时。");
    assert.equal(page.element("subtitleRetry").hidden, false);
    assert.equal(page.element("subtitleSkip").hidden, false);
    assert.equal(page.downloads.length, 0);
    page.element("subtitleRetry").click();
    assert.equal(page.subtitleInspections.length, 2);
    assert.equal(page.element("subtitleProgress").hidden, false);
    assert.equal(page.element("subtitleError").textContent, "");
    page.subtitleResult({ status: "ready", tracks: [] });
    assert.match(page.element("subtitleStatus").textContent, /没有可下载的字幕/);
    assert.equal(page.element("subtitleStart").hidden, true);
    page.element("subtitleSkip").click();

    assert.deepEqual(page.downloads, [[url, 0, false, "", "", false, 0, "mp4", "auto", "http", 1, "video", "m4a", true, "standard", "original"]]);
    assert.equal(page.subtitleDownloads.length, 0);
    assert.equal(page.element("downloadSubtitles").checked, true);
});

test("单分集可以选择字幕，返回键取消读取并忽略迟到结果", async context => {
    const page = openSubtitlePage(context);
    const url = "https://www.bilibili.com/video/BV1ZMoeBPEqs";
    const part = url + "?p=2";
    const initialHistory = page.window.history.state;
    page.submit(url);
    page.result({ status: "ready", entries: [
        { ordinal: 1, title: "中文字幕", url: url + "?p=1" },
        { ordinal: 2, title: "日文原版", url: part },
    ] });
    page.element("collectionEntry2").click();
    page.element("collectionStart").click();
    assert.equal(page.element("collectionDialog").open, false);
    assert.equal(page.element("subtitleDialog").open, true);
    assert.equal(page.subtitleInspections[0]?.[0], part);
    await new Promise(resolve => {
        page.window.addEventListener("popstate", resolve, { once: true });
        page.window.history.back();
    });
    assert.equal(page.window.history.state, initialHistory);
    assert.equal(page.element("subtitleDialog").open, false);
    assert.equal(page.subtitleCancellations(), 1);
    page.subtitleResult({ status: "ready", tracks: [{ language: "ja", label: "日语", source: "manual" }] });
    assert.equal(page.subtitleDownloads.length, 0);
    assert.equal(page.downloads.length, 0);

    page.submit(part);
    assert.equal(page.subtitleInspections[1]?.[0], part);
    page.element("subtitleCancel").click();
    assert.equal(page.subtitleCancellations(), 2);
    assert.equal(page.element("subtitleDialog").open, false);
});

test("字幕最多选择 20 条，搜索隐藏的轨道仍计入上限", context => {
    const page = openSubtitlePage(context);
    page.submit("https://youtu.be/jNQXAC9IVRw");
    page.subtitleResult({ status: "ready", tracks: Array.from({ length: 21 }, (_, index) => ({
        language: `en-${index + 1}`, label: `英语 ${index + 1}`, source: "auto",
    })) });
    const checks = Array.from(page.element("subtitleList").querySelectorAll("input"));
    for (const check of checks.slice(0, 20)) check.click();
    page.searchSubtitles("en-21");
    assert.match(page.element("subtitleCount").textContent, /20\s*\/\s*20/);
    assert.equal(checks[20].disabled, true);
    page.searchSubtitles("en-20");
    checks[19].click();
    page.searchSubtitles("en-21");
    assert.equal(checks[20].disabled, false);
    checks[20].click();
    page.element("subtitleStart").click();
    const submitted = JSON.parse(page.subtitleDownloads[0].at(-3));
    assert.equal(submitted.length, 20);
    assert.deepEqual(submitted.at(-1), { language: "en-21", source: "auto" });
    assert.ok(!submitted.some(track => track.language === "en-20"));
});

test("只输出音频时可选择单条字幕，批量仍保存人工字幕", context => {
    const page = openSubtitlePage(context);
    const url = "https://youtu.be/jNQXAC9IVRw";
    const batch = url + "\nhttps://bili2233.cn/vaopxkP";
    page.submit(batch);
    assert.equal(page.subtitleInspections.length, 0);
    assert.equal(page.downloads[0][0], batch);
    assert.equal(page.downloads[0][5], true);

    page.element("outputModePicker").querySelector('[data-output-mode="audio"]').click();
    page.submit(batch);
    assert.equal(page.subtitleInspections.length, 0);
    assert.equal(page.downloads[1][5], true);
    assert.equal(page.downloads[1][11], "audio");

    page.submit(url);
    assert.equal(page.subtitleInspections[0][0], url);
    assert.equal(page.element("subtitleDialog").open, true);
    page.subtitleResult({ status: "ready", tracks: [{ language: "en", label: "英语", source: "auto" }] });
    page.element("subtitleList").querySelector("input").click();
    page.element("subtitleStart").click();
    assert.equal(page.downloads.length, 2);
    assert.equal(page.subtitleDownloads[0][5], true);
    assert.equal(page.subtitleDownloads[0][11], "audio");
    assert.deepEqual(JSON.parse(page.subtitleDownloads[0].at(-3)), [{ language: "en", source: "auto" }]);
});

test("Twitter/X 帖子可直接提交，混合队列保留其他平台的字幕选项", context => {
    const page = openSubtitlePage(context);
    const url = "https://mobile.twitter.com/i/web/status/123456789/video/2?s=20";
    const input = page.element("url");
    const subtitles = page.element("downloadSubtitles");
    const twitterChip = page.element("twitterChip");
    const youtubeChip = page.element("youtubeChip");
    const updateInput = value => {
        input.value = value;
        input.dispatchEvent(new page.window.Event("input"));
    };

    updateInput(url);
    assert.equal(twitterChip.getAttribute("aria-current"), "true");
    assert.equal(youtubeChip.getAttribute("aria-current"), "false");
    assert.equal(subtitles.disabled, true);
    assert.equal(subtitles.checked, true);
    assert.match(page.element("subtitleHint").textContent, /Twitter\/X/);
    page.submit(url);
    assert.equal(page.inspections.length, 0);
    assert.equal(page.subtitleInspections.length, 0);
    assert.equal(page.downloads[0][0], url);
    assert.equal(page.downloads[0][5], false);

    const batch = "https://x.com/example/status/987654321\nhttps://youtu.be/jNQXAC9IVRw";
    updateInput(batch);
    assert.equal(twitterChip.getAttribute("aria-current"), "true");
    assert.equal(youtubeChip.getAttribute("aria-current"), "true");
    assert.equal(subtitles.disabled, false);
    page.submit(batch);
    assert.equal(page.downloads[1][0], batch);
    assert.equal(page.downloads[1][5], true);
    assert.deepEqual(page.downloads[1].slice(-2), ["standard", "original"]);

    page.submit("https://t.co/example");
    assert.match(page.element("formNote").textContent, /完整的 Twitter\/X 帖子链接/);
    page.submit("https://x.com/i/spaces/abcdefghijkl");
    assert.match(page.element("formNote").textContent, /请输入 Twitter\/X 帖子链接/);
    page.submit("https://x.com.example/example/status/123456789");
    assert.match(page.element("formNote").textContent, /安卓端支持/);
    assert.equal(page.downloads.length, 2);

    const image = "https://x.com/example/status/123456789/photo/2";
    updateInput(image);
    assert.equal(twitterChip.getAttribute("aria-current"), "true");
    page.submit(image);
    assert.equal(page.downloads[2][0], image);
    assert.equal(page.downloads[2][5], false);
    page.submit(image.replace("/2", "/0"));
    assert.match(page.element("formNote").textContent, /请输入 Twitter\/X 帖子链接/);
    assert.equal(page.downloads.length, 3);
});

function openTwitterMediaPage(context, bridge = {}) {
    const inspections = [];
    const downloads = [];
    let result = { status: "ready" };
    let now = Date.now();
    const timeouts = new Map();
    let nextTimeout = 0;
    const page = openPage(context, {
        snapshot: () => JSON.stringify({ phase: "等待添加任务", detail: "", percent: -1, busy: false }),
        inspectTwitterMedia: (...args) => {
            inspections.push(args);
            result = { token: args[0], status: "loading" };
        },
        twitterMediaState: () => JSON.stringify(result),
        start: (...args) => { downloads.push(args); return ""; },
        ...bridge,
    }, window => {
        window.Date = class extends window.Date {
            static now() { return now; }
        };
        window.setTimeout = callback => {
            const id = ++nextTimeout;
            timeouts.set(id, callback);
            return id;
        };
        window.clearTimeout = id => timeouts.delete(id);
    });
    return {
        ...page,
        inspections,
        downloads,
        advanceTime(milliseconds) { now += milliseconds; },
        editLinks(value, inputType) {
            const input = page.element("url");
            input.value = value;
            input.dispatchEvent(new page.window.InputEvent("input", { inputType }));
        },
        flushChanges() {
            const callbacks = [...timeouts.values()];
            timeouts.clear();
            for (const callback of callbacks) callback();
        },
        mediaResult(value, token = inspections.at(-1)[0]) {
            result = { status: "ready", token, ...value };
            page.tick();
        },
    };
}

test("X 链接粘贴后立即识别，等待时仍可开始下载", context => {
    const url = "https://x.com/example/status/123456789";
    const page = openTwitterMediaPage(context, { clipboardText: () => url });
    const note = page.element("twitterMediaNote");
    page.editLinks(url);
    assert.equal(page.inspections.length, 0);

    page.element("paste").click();
    assert.equal(page.inspections.length, 1);
    assert.equal(page.inspections[0][1], url);
    assert.equal(note.textContent, "正在识别帖子内容…");
    assert.equal(page.element("start").disabled, false);
    page.element("start").click();
    assert.equal(page.downloads.length, 1);

    page.editLinks(url, "insertFromPaste");
    page.flushChanges();
    assert.equal(page.inspections.length, 1, "同一链接正在识别时不重复请求");
    page.mediaResult({ cacheable: true, hasGif: true, hasPhoto: false });
    assert.equal(note.textContent, "");

    const photoUrl = "https://x.com/example/status/987654321/photo/1";
    page.editLinks(photoUrl, "insertFromPaste");
    assert.equal(page.inspections.length, 2);
    assert.equal(page.inspections[1][1], photoUrl);
    page.mediaResult({ cacheable: true, hasGif: false, hasPhoto: true });

    const legacyUrl = "https://x.com/example/status/31415926";
    page.element("url").dispatchEvent(new page.window.Event("paste"));
    page.editLinks(legacyUrl);
    assert.equal(page.inspections.length, 3);
    assert.equal(page.inspections[2][1], legacyUrl);
    page.element("clearUrl").click();
    assert.equal(note.textContent, "");
});

test("X 附件识别成功后可复用十分钟，纯视频结果也会缓存", context => {
    const page = openTwitterMediaPage(context);
    const gif = page.element("gifQualityPicker");
    const photo = page.element("imageQualityPicker");
    const note = page.element("twitterMediaNote");
    const gifUrl = "https://x.com/example/status/123456789";
    const sharedGifUrl = "https://mobile.twitter.com/example/status/123456789/?s=20#media";
    const videoUrl = "https://x.com/example/status/987654321";

    page.editLinks(gifUrl, "insertFromPaste");
    page.mediaResult({ cacheable: true, hasGif: true, hasPhoto: false });
    assert.equal(gif.hidden, false);
    page.editLinks(videoUrl, "insertFromPaste");
    page.mediaResult({ cacheable: true, hasGif: false, hasPhoto: false });
    assert.equal(gif.hidden, true);

    page.advanceTime(10 * 60 * 1000 - 1);
    page.editLinks(sharedGifUrl, "insertFromPaste");
    assert.equal(page.inspections.length, 2);
    assert.equal(gif.hidden, false);
    assert.equal(note.textContent, "");
    page.editLinks(videoUrl, "insertFromPaste");
    assert.equal(page.inspections.length, 2);
    assert.equal(gif.hidden, true);
    assert.equal(photo.hidden, true);

    page.advanceTime(1);
    page.editLinks(videoUrl, "insertFromPaste");
    assert.equal(page.inspections.length, 3);
    assert.equal(page.inspections[2][1], videoUrl);
    assert.equal(note.textContent, "正在识别帖子内容…");
});

test("X 附件仅部分识别时显示已知画质选项，重新粘贴会再查询", context => {
    const page = openTwitterMediaPage(context);
    const url = "https://x.com/example/status/123456789\nhttps://x.com/example/status/987654321";
    const gif = page.element("gifQualityPicker");
    page.editLinks(url, "insertFromPaste");
    page.mediaResult({ cacheable: false, hasGif: true, hasPhoto: false });
    assert.equal(gif.hidden, false);
    assert.equal(page.element("twitterMediaNote").textContent, "");

    page.editLinks(url, "insertFromPaste");
    assert.equal(page.inspections.length, 2);
    assert.equal(gif.hidden, true);
    page.mediaResult({ cacheable: false, hasGif: false, hasPhoto: false });
    page.element("clearUrl").click();
    page.editLinks(url, "insertFromPaste");
    assert.equal(page.inspections.length, 3, "完全失败的识别结果也不复用");
});

test("X 帖子只显示实际包含的图片和 GIF 画质选项", context => {
    const page = openTwitterMediaPage(context);
    const gif = page.element("gifQualityPicker");
    const photo = page.element("imageQualityPicker");
    const videoUrl = "https://x.com/example/status/123456789/video/2";
    const photoUrl = "https://x.com/example/status/987654321/photo/1";
    page.editLinks(videoUrl);
    assert.equal(gif.hidden, true, "普通 X 链接也要先识别附件");
    assert.equal(photo.hidden, true);
    page.flushChanges();
    page.mediaResult({ hasGif: false, hasPhoto: false });
    assert.equal(gif.hidden, true);
    assert.equal(photo.hidden, true);

    page.editLinks(photoUrl);
    page.flushChanges();
    page.mediaResult({ hasGif: false, hasPhoto: true });
    assert.equal(gif.hidden, true);
    assert.equal(photo.hidden, false);
    assert.equal(photo.parentElement, page.element("moreOptionsPicker"));
    assert.deepEqual(Array.from(photo.querySelectorAll("button"), ({ dataset }) => dataset.label),
        ["原图", "标准", "轻量"]);

    const gifUrl = "https://x.com/icedrkgaqt/status/2126659332167401866";
    page.editLinks(gifUrl);
    assert.equal(photo.hidden, true);
    page.flushChanges();
    page.mediaResult({ hasGif: true, hasPhoto: false });
    assert.equal(gif.hidden, false);
    assert.equal(photo.hidden, true);

    page.editLinks(`${gifUrl}\nhttps://youtu.be/jNQXAC9IVRw\n${photoUrl}`);
    page.flushChanges();
    assert.equal(page.inspections.at(-1)[1], `${gifUrl}\n${photoUrl}`);
    page.mediaResult({ hasGif: true, hasPhoto: true });
    assert.equal(gif.hidden, false);
    assert.equal(photo.hidden, false);
});

test("快速换链接和清空输入时只接受最新的 X 附件识别结果", context => {
    const page = openTwitterMediaPage(context);
    const gif = page.element("gifQualityPicker");
    const photo = page.element("imageQualityPicker");
    const gifUrl = "https://x.com/example/status/123456789";
    const photoUrl = "https://x.com/example/status/987654321/photo/1";
    page.editLinks("https://x.com/example/status/12");
    page.editLinks(gifUrl);
    assert.equal(page.inspections.length, 0, "输入时暂不请求媒体元数据");
    page.flushChanges();
    assert.equal(page.inspections.length, 1);
    const [first, checkedUrl] = page.inspections[0];
    assert.equal(checkedUrl, gifUrl);

    page.editLinks(photoUrl);
    page.mediaResult({ hasGif: true }, first);
    assert.equal(gif.hidden, true);
    page.flushChanges();
    const [second, selection] = page.inspections.at(-1);
    assert.notEqual(second, first);
    assert.equal(selection, photoUrl);
    page.mediaResult({ hasGif: true }, first);
    assert.equal(gif.hidden, true);
    page.mediaResult({ hasPhoto: true }, second);
    assert.equal(photo.hidden, false);

    page.editLinks(gifUrl);
    assert.equal(photo.hidden, true);
    page.flushChanges();
    const [third] = page.inspections.at(-1);
    page.element("clearUrl").click();
    assert.equal(page.inspections.at(-1)[1], "");
    page.mediaResult({ hasGif: true }, third);
    assert.equal(gif.hidden, true);
    assert.equal(photo.hidden, true);
});

test("X 的代理和 Cookie 变化后重新识别附件", context => {
    let enabled = false;
    let revision = 1;
    const page = openTwitterMediaPage(context, {
        cookieState: platform => JSON.stringify(platform === "twitter" ? { enabled, configured: true, revision } : {}),
        setPlatformCookiesEnabled(platform, value) {
            assert.equal(platform, "twitter");
            enabled = value;
            return "";
        },
        importCookies(platform) {
            assert.equal(platform, "twitter");
            revision++;
        },
    });
    const photo = page.element("imageQualityPicker");
    const url = "https://x.com/example/status/987654321/photo/1";
    page.editLinks(url);
    page.flushChanges();
    page.mediaResult({ cacheable: true, hasPhoto: true });
    assert.equal(photo.hidden, false);

    page.element("proxyEnabled").click();
    assert.equal(photo.hidden, true);
    page.flushChanges();
    assert.equal(page.inspections.length, 1, "代理设置无效时不发送探测请求");
    const port = page.element("proxyPort");
    page.element("proxyAddress").value = "127.0.0.1";
    port.value = "1080";
    page.element("proxyScheme").value = "socks5";
    port.dispatchEvent(new page.window.Event("input"));
    page.flushChanges();
    assert.deepEqual(page.inspections.at(-1).slice(1), [url, true, "127.0.0.1", "1080", "socks5"]);
    page.mediaResult({ cacheable: true, hasPhoto: true });
    assert.equal(photo.hidden, false);

    const cookie = page.element("cookieList").querySelector('[data-cookie-platform="twitter"]');
    cookie.querySelector("[data-cookie-enabled]").click();
    assert.equal(photo.hidden, true);
    page.flushChanges();
    assert.equal(page.inspections.length, 3);
    page.mediaResult({ cacheable: true, hasPhoto: true });
    assert.equal(photo.hidden, false);

    cookie.querySelector("[data-cookie-import]").click();
    assert.equal(photo.hidden, true, "替换已启用的 Cookie 时也重新识别");
    page.flushChanges();
    assert.equal(page.inspections.length, 4);
    page.mediaResult({ cacheable: true, hasPhoto: false });
    assert.equal(photo.hidden, true);

    cookie.querySelector("[data-cookie-enabled]").click();
    page.flushChanges();
    assert.equal(page.inspections.length, 5, "关闭 Cookie 后不复用修改前的缓存");
    page.mediaResult({ cacheable: true, hasPhoto: false });

    page.element("proxyEnabled").click();
    page.flushChanges();
    assert.equal(page.inspections.length, 6, "恢复直连后也需要重新识别");
    assert.deepEqual(page.inspections.at(-1).slice(1), [url, false, "", "", "http"]);
});

test("下载期间暂停未完成的 X 附件识别，下载结束后继续识别", context => {
    let busy = false;
    const page = openTwitterMediaPage(context, {
        snapshot: () => JSON.stringify({ phase: busy ? "正在下载" : "等待添加任务", detail: "", percent: -1, busy }),
    });
    const gif = page.element("gifQualityPicker");
    const url = "https://x.com/example/status/123456789";
    page.editLinks(url);
    page.flushChanges();
    const [first] = page.inspections.at(-1);
    busy = true;
    page.tick();
    assert.equal(page.inspections.at(-1)[1], "");
    page.mediaResult({ hasGif: true }, first);
    assert.equal(gif.hidden, true);
    busy = false;
    page.tick();
    page.flushChanges();
    const [second, checkedUrl] = page.inspections.at(-1);
    assert.notEqual(second, first);
    assert.equal(checkedUrl, url);
    page.mediaResult({ hasGif: true }, second);
    assert.equal(gif.hidden, false);
});

test("X 图片和 GIF 画质可折叠选择，任务和页面草稿保留所选档位", context => {
    const url = "https://x.com/example/status/123456789";
    let draft = JSON.stringify({ url, options: { height: 0, outputMode: "video" } });
    let busy = false;
    const bridge = {
        snapshot: () => JSON.stringify({ phase: "等待添加任务", detail: "", percent: -1, busy }),
        pageDraft: () => draft,
        savePageDraft: value => { draft = value; },
    };
    const page = openTwitterMediaPage(context, bridge);
    const picker = page.element("gifQualityPicker");
    const summary = page.element("gifQualitySummary");
    const choiceButtons = Array.from(picker.querySelectorAll("button"));
    assert.equal(picker.parentElement, page.element("moreOptionsPicker"));
    assert.equal(picker.hidden, true);
    assert.equal(picker.open, false);
    assert.equal(page.element("gifQualityValue").textContent, "标准", "旧草稿使用标准档");
    assert.equal(page.element("imageQualityValue").textContent, "原图", "旧草稿使用原图");
    assert.deepEqual(choiceButtons.map(button => [button.dataset.gifQuality, button.dataset.label]),
        [["high", "高清"], ["standard", "标准"], ["light", "轻量"]]);
    page.flushChanges();
    page.element("start").click();
    assert.deepEqual(page.downloads[0].slice(-2), ["standard", "original"], "识别中也可直接开始下载");
    page.mediaResult({ hasGif: true, hasPhoto: true });
    assert.equal(picker.hidden, false);
    page.element("resolutionSummary").click();
    page.element("moreOptionsSummary").click();
    for (const button of [...choiceButtons].reverse()) {
        summary.click();
        assert.equal(picker.open, true);
        button.click();
        assert.equal(picker.open, false);
        assert.equal(page.window.document.activeElement, summary);
        assert.equal(picker.querySelector('[aria-pressed="true"]'), button);
        assert.equal(page.element("gifQualityValue").textContent, button.dataset.label);
        page.element("start").click();
    }
    assert.deepEqual(page.downloads.map(args => args.at(-2)), ["standard", "light", "standard", "high"]);
    const photoPicker = page.element("imageQualityPicker");
    const photoSummary = page.element("imageQualitySummary");
    photoSummary.click();
    assert.equal(photoPicker.open, true);
    photoPicker.querySelector('[data-image-quality="light"]').click();
    assert.equal(photoPicker.open, false);
    assert.equal(page.window.document.activeElement, photoSummary);
    page.element("start").click();
    assert.deepEqual(page.downloads.at(-1).slice(-2), ["high", "light"]);
    const { gifQuality, imageQuality } = JSON.parse(draft).options;
    assert.deepEqual([gifQuality, imageQuality], ["high", "light"]);
    assert.equal(page.element("moreOptionsValue").textContent, "GIF 高清 · 图片 轻量");
    busy = true;
    page.tick();
    assert.ok(choiceButtons.every(button => button.disabled));
    assert.ok(Array.from(photoPicker.querySelectorAll("button")).every(button => button.disabled));
    busy = false;
    const restored = openTwitterMediaPage(context, bridge);
    assert.equal(restored.element("gifQualityValue").textContent, "高清");
    assert.equal(restored.element("imageQualityValue").textContent, "轻量");
    restored.element("start").click();
    assert.deepEqual(restored.downloads[0].slice(-2), ["high", "light"], "识别前使用之前选中的档位");

    restored.flushChanges();
    restored.mediaResult({ hasGif: true, hasPhoto: true });
    restored.element("gifQualityPicker").open = true;
    restored.element("imageQualityPicker").open = true;
    for (const value of ["", "https://youtu.be/jNQXAC9IVRw", "https://x.com/home"]) {
        restored.editLinks(value);
        assert.equal(restored.element("gifQualityPicker").hidden, true);
        assert.equal(restored.element("gifQualityPicker").open, false);
        assert.equal(restored.element("imageQualityPicker").hidden, true);
        assert.equal(restored.element("imageQualityPicker").open, false);
        assert.equal(restored.element("moreOptionsValue").textContent, "默认");
    }
});
