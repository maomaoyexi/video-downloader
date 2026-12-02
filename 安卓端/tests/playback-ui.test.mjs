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

function selectAttachmentOption(page, id) {
    if (!page.element("resolutionPicker").open) page.element("resolutionSummary").click();
    if (!page.element("moreOptionsPicker").open) page.element("moreOptionsSummary").click();
    const option = page.element(id);
    const picker = option.closest("details");
    if (!picker.open) picker.querySelector("summary").click();
    option.click();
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

test("下载卡片常驻，开始与停止原位切换，完成后可播放和定位文件", context => {
    let state = { phase: "等待添加任务", detail: "等待下载", percent: -1, busy: false, canPlay: false };
    let clicks = 0;
    let locationOpens = 0;
    let audioOpens = 0;
    let stops = 0;
    const page = openPage(context, {
        snapshot: () => JSON.stringify(state),
        playVideo: () => { clicks += 1; },
        playCompanionAudio: () => ++audioOpens === 1 ? "独立音频文件已删除或已移动。" : "",
        openVideoLocation: () => ++locationOpens === 1 ? "视频文件已删除或已移动。" : "",
        cancel: () => {
            stops += 1;
            state.phase = "正在取消";
        },
    });
    const detail = page.element("detail");
    assert.equal(detail.textContent, "等待下载");
    const activity = page.element("downloadActivity");
    const options = page.element("resolutionPicker");
    const start = page.element("start");
    const task = page.element("task");
    const stop = page.element("cancel");
    const progress = page.element("progress");
    assert.equal(start.parentElement, activity);
    assert.equal(start.nextElementSibling, stop);
    assert.equal(stop.nextElementSibling, task);
    assert.equal(activity.nextElementSibling, options);
    assert.equal(progress.closest("#task"), task);
    assert.equal(detail.closest("#task"), task);
    assert.equal(task.closest("[hidden], details:not([open])"), null, "首次打开应显示等待任务的卡片");
    assert.equal(page.element("phase").textContent, "等待添加任务");
    assert.equal(detail.hidden, true);
    assert.equal(progress.hidden, true);
    assert.equal(start.hidden, false);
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

    start.focus();
    state = { ...state, phase: "正在解析", detail: "正在获取视频信息。", busy: true };
    page.tick();
    assert.equal(detail.textContent, "正在获取视频信息。");
    assert.equal(detail.closest("[hidden], details:not([open])"), null);

    state = { ...state, phase: "正在下载", detail: "正在接收视频数据", busy: true,
        percent: 18.5, speed: "2.40 MiB/s", etaSeconds: 125 };
    page.tick();
    assert.equal(start.hidden, true);
    assert.equal(stop.hidden, false);
    assert.equal(page.window.document.activeElement, stop);
    assert.equal(task.hidden, false);
    assert.equal(progress.closest("[hidden], details:not([open])"), null);
    assert.equal(speed.hidden, false);
    assert.equal(speed.textContent, "2.40 MiB/s");
    assert.equal(eta.hidden, false);
    assert.equal(eta.textContent, "预计剩余 2 分 5 秒");
    assert.equal(page.element("percent").textContent, "18%");
    state.speed = "895.00 KiB/s";
    state.etaSeconds = -1;
    state.detail = "继续接收视频数据";
    page.tick();
    assert.equal(detail.textContent, "继续接收视频数据");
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
    assert.equal(start.hidden, false);
    assert.equal(stop.hidden, true);
    assert.equal(page.window.document.activeElement, start);
    assert.equal(play.closest("#task"), task);
    assert.equal(location.closest("#task"), task);
    assert.equal(location.closest("[hidden], details:not([open])"), null);
    assert.equal(detail.textContent, "已保存示例视频");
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
        assert.equal(start.hidden, state.busy, "开始按钮只在空闲时显示");
        assert.equal(play.hidden, true, phase + "时应隐藏播放按钮");
        assert.equal(companion.hidden, true, phase + "时应隐藏独立音频按钮");
        assert.equal(location.hidden, true);
        assert.equal(speed.hidden, true);
        assert.equal(detail.textContent, phase);
        if (state.busy) {
            stop.click();
            assert.equal(stops, 1);
            assert.equal(stop.disabled, true, "正在取消时禁止重复停止");
            assert.equal(task.hidden, false);
        }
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

test("独立封面可查看，独立字幕完成后可打开文件位置", context => {
    const actions = [];
    let state = { phase: "正在下载封面", detail: "", busy: true, percent: 38,
        speed: "480 KiB/s", outputMode: "cover" };
    const page = openPage(context, {
        snapshot: () => JSON.stringify(state),
        playVideo: () => { actions.push(["view", state.outputMode]); },
        openVideoLocation: () => { actions.push(["location", state.outputMode]); return ""; },
    });
    const play = page.element("playVideo");
    const location = page.element("openVideoLocation");
    const progress = page.element("progress");
    assert.equal(progress.closest("#task"), page.element("task"));
    assert.equal(progress.hidden, false);
    assert.equal(page.element("speed").textContent, "480 KiB/s");

    state = { ...state, phase: "下载完成", busy: false, percent: 100,
        canPlay: true, hasMainFile: true, imageOnly: true };
    page.tick();
    assert.equal(play.textContent, "查看封面");
    assert.equal(play.hidden, false);
    play.click();

    state = { phase: "正在下载字幕", detail: "", busy: true, percent: 50,
        speed: "12 KiB/s", outputMode: "subtitle" };
    page.tick();
    assert.equal(progress.hidden, false);
    assert.equal(page.element("speed").textContent, "12 KiB/s");

    state = { ...state, phase: "下载完成", busy: false, percent: 100, hasMainFile: true };
    page.tick();
    assert.equal(play.hidden, true);
    assert.equal(location.hidden, false);
    location.click();
    assert.deepEqual(actions, [["view", "cover"], ["location", "subtitle"]]);
});

test("普通浏览器模拟完成后仍隐藏播放按钮", context => {
    const page = openPage(context);
    assert.equal(page.element("task").hidden, false);
    assert.equal(page.element("phase").textContent, "等待添加任务");
    assert.equal(page.element("batchDetails").hidden, true);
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
    assert.equal(cover.getAttribute("aria-pressed"), "false");
    assert.equal(moreOptionsValue.textContent, "默认");
    page.element("resolutionSummary").click();
    qualitySummary.click();
    qualityPicker.querySelector('[data-height="720"]').click();
    assert.equal(qualityPicker.open, false);
    assert.equal(page.window.document.activeElement, qualitySummary);
    assert.equal(page.element("qualityValue").textContent, "720p");
    assert.equal(subtitles.getAttribute("aria-pressed"), "false");
    moreOptionsSummary.click();
    selectAttachmentOption(page, "downloadSubtitles");
    assert.equal(value.textContent, "720p");
    assert.equal(moreOptionsValue.textContent, "字幕");
    start.click();

    selectAttachmentOption(page, "downloadCover");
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
    assert.equal(subtitles.getAttribute("aria-pressed"), "true");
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

    selectAttachmentOption(page, "downloadSubtitles");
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

test("任务卡直接显示阶段说明、输出项序号和队列条数", context => {
    let state = {
        phase: "正在下载", detail: "正在接收视频数据", percent: 42, speed: "825.00 KiB/s",
        busy: true, batchTotal: 2, batchIndex: 1,
        batchItems: [{ url: "https://youtu.be/jNQXAC9IVRw", status: "downloading" },
            { url: "https://www.bilibili.com/video/av114868162141203", status: "waiting" }],
        mediaStep: 1, mediaStepTotal: 3, mediaStepLabel: "视频",
    };
    const page = openPage(context, { snapshot: () => JSON.stringify(state) });
    const task = page.element("task");
    const detail = page.element("detail");
    const mediaPosition = page.element("mediaPosition");
    const batchPosition = page.element("batchPosition");
    const progress = page.element("progress");
    const speed = page.element("speed");
    const queue = page.element("batchDetails");
    assert.equal(queue.hidden, false);
    assert.equal(queue.open, false);
    for (const status of [detail, mediaPosition, batchPosition, progress, speed]) {
        assert.equal(status.closest("#task"), task);
        assert.equal(status.closest("[hidden], details:not([open])"), null);
    }
    assert.equal(detail.textContent, state.detail);
    assert.equal(mediaPosition.textContent, "1/3 · 视频");
    assert.equal(page.element("percent").textContent, "42%");
    assert.equal(speed.textContent, "825.00 KiB/s");
    assert.equal(batchPosition.textContent, "第 1 / 2 条");

    state = { ...state, phase: "正在提取音频", percent: -1, mediaStep: 2, mediaStepLabel: "独立音频" };
    page.tick();
    assert.equal(mediaPosition.hidden, false);
    assert.equal(mediaPosition.textContent, "2/3 · 独立音频");
    assert.equal(progress.hidden, false);
    assert.equal(progress.hasAttribute("value"), false);
    assert.equal(speed.hidden, true);
    assert.equal(batchPosition.textContent, "第 1 / 2 条");

    state = { ...state, phase: "正在下载字幕", percent: 25, speed: "18.00 KiB/s", mediaStep: 3, mediaStepLabel: "字幕" };
    page.tick();
    assert.equal(mediaPosition.hidden, false);
    assert.equal(mediaPosition.textContent, "3/3 · 字幕");
    assert.equal(page.element("percent").textContent, "25%");
    assert.equal(speed.textContent, "18.00 KiB/s");
    assert.equal(batchPosition.textContent, "第 1 / 2 条");

    state = { ...state, phase: "正在解析", batchIndex: 2, mediaStep: 1, mediaStepLabel: "视频" };
    page.tick();
    assert.equal(mediaPosition.textContent, "1/3 · 视频");
    assert.equal(batchPosition.textContent, "第 2 / 2 条");

    state = { ...state, busy: false, phase: "下载完成", batchCompleted: 2, batchFailed: 0 };
    page.tick();
    assert.equal(mediaPosition.hidden, true);
    assert.equal(batchPosition.hidden, true);

    state = { ...state, busy: true, phase: "正在下载", batchTotal: 1, mediaStep: 1, mediaStepTotal: 2 };
    page.tick();
    assert.equal(mediaPosition.textContent, "1/2 · 视频");
    assert.equal(mediaPosition.closest("[hidden], details:not([open])"), null);
    assert.equal(batchPosition.hidden, true);

    state = { ...state, mediaStepTotal: 1, mediaStepLabel: "音频" };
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
    assert.equal(skip.closest("#task"), page.element("task"));
    assert.equal(skip.closest("[hidden], details:not([open])"), null);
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
    const summary = page.element("batchDetailsSummary");
    assert.equal(details.closest("#task"), page.element("task"));
    assert.equal(details.parentElement.closest("details"), null);
    assert.equal(details.hidden, false);
    assert.equal(details.open, false);
    summary.click();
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
    assert.equal(details.open, true, "任务轮询应保留用户展开的队列详情");
    assert.deepEqual(labels(), ["已完成", "已跳过"]);
    assert.equal(list.firstElementChild.querySelector(".batch-note").textContent, state.batchItems[0].note);
    assert.equal(list.lastElementChild.querySelector(".batch-note"), null);

    state = { ...state, busy: false, phase: "下载完成", batchCompleted: 1, batchFailed: 0, batchSkipped: 1 };
    page.tick();
    assert.equal(details.open, true);
    state = { ...state, busy: true, phase: "正在下载",
        batchItems: [{ url: urls[0], status: "downloading" }, { url: urls[1], status: "waiting" }] };
    page.tick();
    assert.equal(details.hidden, false);
    assert.equal(details.open, false, "下一次任务开始时收起队列详情");

    summary.click();
    assert.equal(details.open, true);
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

test("开始下载将封面模式独立入队", context => {
    const attempts = [];
    const page = openCollectionPage(context, {
        startAttachment: (...args) => { attempts.push(args); return ""; },
    });
    const url = "https://youtu.be/jNQXAC9IVRw";
    page.element("url").value = url;
    page.element("resolutionSummary").click();
    page.element("moreOptionsSummary").click();
    page.window.document.querySelector('[data-output-mode="audio"]').click();
    page.element("coverOptionSummary").click();
    const cover = page.element("downloadCoverOnly");
    assert.equal(cover.type, "button");
    assert.equal(cover.textContent.trim(), "仅下载");
    assert.equal(cover.closest("#moreOptionsPicker"), page.element("moreOptionsPicker"));
    assert.equal(cover.closest("[hidden], details:not([open])"), null);
    assert.equal(page.element("downloadSubtitlesOnly").hidden, true);
    cover.click();
    assert.equal(cover.getAttribute("aria-pressed"), "true");
    assert.deepEqual(attempts, []);
    page.element("start").click();
    assert.deepEqual(attempts.map(([value, mode]) => [value, mode]), [[url, "cover"]]);
    assert.equal(page.element("outputModeValue").textContent, "只输出音频");
    assert.equal(page.element("downloadCover").getAttribute("aria-pressed"), "false");
    assert.equal(page.downloads.length, 0);
});

test("封面和字幕折叠选项自动收起，切换仅下载时隐藏并恢复下载设置", context => {
    const attempts = [];
    const page = openSubtitlePage(context, {
        startAttachment: (...args) => { attempts.push(args); return ""; },
    });
    const start = page.element("start");
    const options = page.element("resolutionPicker");
    const primaryOptions = page.element("downloadPrimaryOptions");
    const moreOptions = page.element("moreOptionsPicker");
    const coverOnly = page.element("downloadCoverOnly");
    const subtitleOnly = page.element("downloadSubtitlesOnly");
    const coverSummary = page.element("coverOptionSummary");
    const subtitleSummary = page.element("subtitleOptionSummary");
    const coverPicker = page.element("coverOption");
    const subtitlePicker = page.element("subtitleOption");
    const coverValue = page.element("coverOptionValue");
    const subtitleValue = page.element("subtitleOptionValue");
    const conflicts = [primaryOptions, page.element("audioFormatPicker"), page.element("videoCodecPicker"),
        page.element("twitterOptionsPicker")];
    const url = "https://youtu.be/jNQXAC9IVRw";
    page.element("url").value = url;
    page.element("qualitySummary").click();
    page.element("qualityPicker").querySelector('[data-height="720"]').click();
    page.element("outputModePicker").querySelector('[data-output-mode="video-and-audio"]').click();

    assert.equal(coverPicker.closest("#moreOptionsPicker"), moreOptions);
    assert.equal(subtitlePicker.closest("#moreOptionsPicker"), moreOptions);
    assert.equal(coverPicker.open, false);
    assert.equal(subtitlePicker.open, false);
    assert.equal(coverValue.textContent, "关闭");
    assert.equal(subtitleValue.textContent, "随任务下载");
    coverSummary.click();
    assert.equal(coverPicker.open, true);
    assert.deepEqual([...coverPicker.querySelectorAll("button")].map(option => option.textContent.trim()),
        ["关闭", "随任务下载", "仅下载"]);
    page.element("downloadCover").click();
    assert.equal(coverValue.textContent, "随任务下载");
    assert.equal(coverPicker.open, false);
    assert.equal(page.window.document.activeElement, coverSummary);

    coverSummary.click();
    coverOnly.click();
    assert.equal(coverOnly.getAttribute("aria-pressed"), "true");
    assert.equal(coverValue.textContent, "仅下载");
    assert.equal(subtitleValue.textContent, "关闭");
    assert.equal(options.open && !options.hidden, true);
    assert.equal(moreOptions.open && !moreOptions.hidden, true);
    assert.ok(conflicts.every(element => element.closest("[hidden]")));
    assert.equal(coverPicker.closest("[hidden]"), null);
    assert.equal(subtitlePicker.closest("[hidden]"), null);
    assert.equal(start.textContent, "开始下载封面");
    subtitleSummary.click();
    subtitleOnly.click();
    assert.equal(coverOnly.getAttribute("aria-pressed"), "false");
    assert.equal(subtitleOnly.getAttribute("aria-pressed"), "true");
    assert.equal(coverValue.textContent, "关闭");
    assert.equal(subtitleValue.textContent, "仅下载");
    assert.equal(subtitlePicker.open, false);
    assert.equal(page.window.document.activeElement, subtitleSummary);
    assert.ok(conflicts.every(element => element.closest("[hidden]")));
    assert.equal(start.textContent, "开始下载字幕");
    assert.equal(attempts.length + page.inspections.length + page.subtitleInspections.length + page.downloads.length, 0);

    subtitleSummary.click();
    page.element("downloadSubtitlesOff").click();
    assert.equal(subtitleOnly.getAttribute("aria-pressed"), "false");
    assert.equal(subtitleValue.textContent, "关闭");
    assert.equal(coverValue.textContent, "随任务下载");
    assert.ok(conflicts.every(element => !element.closest("[hidden]")));
    assert.equal(start.textContent, "开始下载");
    assert.equal(page.element("qualityValue").textContent, "720p");
    assert.equal(page.element("outputModeValue").textContent, "视频 + 音频");
    subtitleSummary.click();
    page.element("downloadSubtitles").click();
    start.click();
    assert.deepEqual(page.subtitleInspections.map(([value]) => value), [url]);
    assert.equal(attempts.length, 0);
});

test("Twitter/X 仅下载封面时只可选择普通视频，按原附件编号入队", context => {
    const attempts = [];
    const page = openCollectionPage(context, {
        startAttachment: (url, mode) => { attempts.push([url, mode]); return ""; },
    });
    const url = "https://x.com/example/status/123456789";
    selectAttachmentOption(page, "downloadCoverOnly");
    page.submit(url);
    page.result({ status: "ready", entries: [
        { ordinal: 1, url: url + "/photo/1", kind: "photo", title: "图片" },
        { ordinal: 2, url: url + "/video/2", kind: "video", title: "视频" },
        { ordinal: 3, url: url + "/video/3", kind: "gif", title: "GIF" },
        { ordinal: 4, url: url + "/video/4", kind: "video", title: "视频" },
    ] });

    const rows = [...page.element("collectionList").querySelectorAll("li")];
    assert.deepEqual(rows.map(row => row.textContent), ["第 2 项 视频", "第 4 项 视频"]);
    page.element("collectionSelectAll").click();
    page.element("collectionStart").click();
    assert.deepEqual(attempts, [[url + "/video/2\n" + url + "/video/4", "cover"]]);
    assert.equal(page.element("collectionDialog").open, false);
});

test("分集入队失败后重建页面，保留选项、提示和原请求的设置", context => {
    const url = "https://www.bilibili.com/video/BV1Ni4y1F7wa";
    let draft = "";
    let state = { status: "loading" };
    let inspections = 0;
    let reject = true;
    const submitted = [];
    const bridge = {
        pageDraft: () => draft,
        savePageDraft: value => { draft = value; },
        inspectCollection: () => { inspections++; return ""; },
        collectionState: () => JSON.stringify(state),
        start: (...args) => {
            if (reject) return "无法启动下载服务。";
            submitted.push(args);
            return "";
        },
    };
    const original = openCollectionPage(context, bridge);
    original.element("downloadForm").querySelector('[data-height="720"]').click();
    original.submit(url);
    state = { status: "ready", entries: [1, 2].map(ordinal => ({ ordinal, url: `${url}?p=${ordinal}` })) };
    original.tick();
    original.element("collectionEntry2").click();
    original.element("collectionStart").click();
    assert.equal(original.element("collectionDialog").open, true);
    original.window.close();

    const restored = openCollectionPage(context, bridge);
    assert.equal(restored.element("collectionDialog").open, true);
    assert.equal(restored.element("collectionEntry2").checked, true);
    assert.equal(restored.element("collectionError").textContent, "无法启动下载服务。");
    assert.equal(inspections, 1);
    reject = false;
    restored.element("collectionStart").click();
    restored.element("collectionStart").click();
    assert.deepEqual(submitted.map(args => args.slice(0, 2)), [[url + "?p=2", 720]]);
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
    selectAttachmentOption(page, "downloadCover");
    selectAttachmentOption(page, "downloadSubtitles");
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

test("Twitter/X 多附件帖可勾选或全选，按帖子顺序下载所选附件", context => {
    const page = openCollectionPage(context);
    const url = "https://x.com/example/status/123456789";
    page.submit(url + "?s=20");
    assert.deepEqual(page.inspections, [[url + "?s=20", false, "", "", "http"]]);
    assert.equal(page.element("collectionDialog").open, true);
    assert.match(page.element("collectionTitle").textContent, /读取附件/);
    assert.equal(page.downloads.length, 0);

    const entries = [
        { ordinal: 1, kind: "video", title: "视频", url: url + "/video/1" },
        { ordinal: 2, kind: "photo", title: "图片", url: url + "/photo/2" },
        { ordinal: 3, kind: "gif", title: "GIF", url: url + "/video/3" },
        { ordinal: 4, kind: "video", title: "视频", url: url + "/video/4" },
    ];
    page.result({ status: "ready", title: "混合附件", entries: [...entries].reverse() });
    assert.match(page.element("collectionTitle").textContent, /选择附件/);
    assert.equal(page.element("collectionStatus").textContent, "混合附件");
    const rows = [...page.element("collectionList").querySelectorAll("li")];
    assert.deepEqual(rows.map(row => row.textContent), ["第 1 项 视频", "第 2 项 图片", "第 3 项 GIF", "第 4 项 视频"]);
    assert.equal(page.element("collectionStart").disabled, true);
    assert.equal(page.element("collectionSingle").hidden, true);
    const all = page.element("collectionSelectAll");
    assert.equal(all.hidden, false);
    all.click();
    assert.equal(page.element("collectionCount").textContent, "已选 4 / 4");
    assert.equal(page.element("collectionStart").disabled, false);
    all.click();
    assert.equal(page.element("collectionStart").disabled, true);

    page.element("collectionEntry4").click();
    page.element("collectionEntry2").click();
    page.element("collectionStart").click();
    assert.equal(page.element("collectionDialog").open, false);
    assert.deepEqual(page.downloads.map(args => [args[0], args[5]]), [[
        [entries[1].url, entries[3].url].join("\n"), false,
    ]]);
});

test("Twitter/X 单附件直接下载，解析失败可重试或按原链接下载", context => {
    const page = openCollectionPage(context);
    const url = "https://twitter.com/example/status/123456789";
    page.submit(url);
    page.result({ status: "single" });
    assert.equal(page.element("collectionDialog").open, false);
    assert.deepEqual(page.downloads.map(args => args[0]), [url]);

    page.submit(url);
    page.result({ status: "error", message: "无法读取 Twitter/X 帖子的附件，请重试。" });
    assert.equal(page.element("collectionRetry").hidden, false);
    assert.equal(page.element("collectionSelectAll").hidden, true);
    assert.match(page.element("collectionStatus").textContent, /仅下载第一段普通视频/);
    assert.equal(page.downloads.length, 1);
    page.element("collectionRetry").click();
    assert.equal(page.inspections.length, 3);
    page.result({ status: "error" });
    assert.equal(page.element("collectionSingle").textContent, "按原链接下载");
    page.element("collectionSingle").click();
    assert.deepEqual(page.downloads.map(args => args[0]), [url, url]);
});

test("Twitter/X 解析超时后入队受阻时保留窗口，可直接重试原链接", context => {
    const blocked = "请等待列表解析结束。";
    const attempts = [];
    let cleaning = true;
    const page = openCollectionPage(context, {
        start: url => { attempts.push(url); return cleaning ? blocked : ""; },
    });
    const url = "https://x.com/example/status/123456789";
    page.submit(url);
    page.result({ status: "error", message: "读取 Twitter/X 帖子附件超时，请检查网络后重试。" });

    page.element("collectionSingle").click();
    assert.equal(page.element("collectionDialog").open, true);
    assert.equal(page.element("collectionError").textContent, blocked);
    assert.equal(page.cancellations(), 0);

    cleaning = false;
    page.element("collectionSingle").click();
    page.element("collectionSingle").click();
    assert.equal(page.element("collectionDialog").open, false);
    assert.deepEqual(attempts, [url, url]);
    assert.equal(page.inspections.length, 1);
});

test("Twitter/X 只勾选图片和 GIF 时直接使用专项设置的画质", context => {
    const page = openCollectionPage(context, {
        resolveQualityPrompt: () => "",
        setNextBatchQualityPolicy: () => "",
    });
    const url = "https://x.com/example/status/123456789";
    page.element("resolutionSummary").click();
    page.element("twitterOptionsSummary").click();
    page.element("gifQualitySummary").click();
    page.element("gifQualityPicker").querySelector('[data-gif-quality="high"]').click();
    page.element("imageQualitySummary").click();
    page.element("imageQualityPicker").querySelector('[data-image-quality="light"]').click();
    page.element("downloadForm").querySelector('[data-height="2160"]').click();
    assert.deepEqual(page.inspections, []);
    page.submit(url);
    assert.deepEqual(page.inspections, [[url, false, "", "", "http"]]);
    const entries = [
        { ordinal: 1, kind: "video", title: "视频", url: url + "/video/1" },
        { ordinal: 2, kind: "photo", title: "图片", url: url + "/photo/2" },
        { ordinal: 3, kind: "gif", title: "GIF", url: url + "/video/3" },
    ];
    page.result({ status: "ready", entries });
    page.element("collectionEntry2").click();
    page.element("collectionEntry3").click();
    page.element("collectionStart").click();
    assert.equal(page.element("batchQualityDialog").open, false);
    assert.deepEqual(page.downloads.map(args => args[0]), [[entries[1].url, entries[2].url].join("\n")]);
    assert.deepEqual(page.downloads[0].slice(-2), ["high", "light"]);
});

test("批量画质取消回到已选分集，再选择策略才启动队列", async context => {
    const policies = [];
    const started = [];
    let blocked = true;
    const page = openCollectionPage(context, {
        resolveQualityPrompt: () => "",
        setNextBatchQualityPolicy: policy => { policies.push(policy); return ""; },
        start: value => {
            if (blocked) return "请先完成或取消当前任务。";
            started.push(value);
            return "";
        },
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
    assert.deepEqual(started, []);
    page.element("collectionStart").click();
    page.element("batchQualitySkip").click();
    assert.equal(page.element("batchQualityDialog").open, true);
    assert.equal(page.element("batchQualityError").textContent, "请先完成或取消当前任务。");
    assert.equal(page.element("collectionEntry1").checked, true);
    assert.equal(page.element("collectionEntry2").checked, true);
    blocked = false;
    await new Promise(resolve => {
        page.window.addEventListener("popstate", resolve, { once: true });
        page.element("batchQualitySkip").click();
    });
    assert.equal(page.element("collectionDialog").open, false);
    assert.equal(page.element("batchQualityDialog").open, false);
    assert.equal(page.window.history.state, null);
    assert.deepEqual(policies, ["skip", "skip"]);
    assert.deepEqual(started, [entries.map(entry => entry.url).join("\n")]);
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
    selectAttachmentOption(page, "downloadSubtitles");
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

test("B 站单 P 自动入队被拒绝后，可从原窗口直接重试", context => {
    const attempts = [];
    const page = openCollectionPage(context, {
        start: url => {
            attempts.push(url);
            return attempts.length === 1 ? "无法启动下载服务。" : "";
        },
    });
    const url = "https://www.bilibili.com/video/BV1Ni4y1F7wa";
    page.submit(url);
    page.result({ status: "single" });
    assert.equal(page.element("collectionDialog").open, true);
    assert.equal(page.element("collectionError").textContent, "无法启动下载服务。");
    assert.equal(page.element("collectionSingle").hidden, false);

    page.element("collectionSingle").click();
    assert.equal(page.element("collectionDialog").open, false);
    assert.deepEqual(attempts, [url, url]);
    assert.equal(page.inspections.length, 1);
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

function openSubtitlePage(context, additionalBridge = {}) {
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
        ...additionalBridge,
    });
    selectAttachmentOption(page, "downloadSubtitles");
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

test("B 站仅下载字幕先单选分集，再独立提交所选字幕轨道", context => {
    const attempts = [];
    const page = openSubtitlePage(context, {
        startAttachment: (...args) => { attempts.push(args); return ""; },
    });
    const url = "https://www.bilibili.com/video/BV1Ni4y1F7wa";
    const episodes = [url + "?p=1", url + "?p=2"];
    selectAttachmentOption(page, "downloadSubtitlesOnly");
    page.submit(url);
    page.result({ status: "ready", entries: episodes.map((url, index) => ({
        ordinal: index + 1, url, title: "示例分集 " + (index + 1),
    })) });
    page.element("collectionEntry1").click();
    page.element("collectionEntry2").click();
    assert.equal(page.element("collectionEntry1").checked, false);
    assert.equal(page.element("collectionEntry2").checked, true);
    page.element("collectionStart").click();
    assert.deepEqual(page.subtitleInspections.map(([value]) => value), [episodes[1]]);
    assert.equal(page.element("collectionDialog").open, false);
    assert.equal(page.element("subtitleDialog").open, true);
    page.subtitleResult({ status: "ready", tracks: [
        { language: "en", label: "英语", source: "manual" },
        { language: "ja", label: "日语（自动翻译）", source: "auto" },
    ] });
    assert.equal(page.element("subtitleSkip").hidden, true);
    for (const track of page.element("subtitleList").querySelectorAll("input")) track.click();
    page.element("subtitleStart").click();
    const [value, mode, , , , , , selection] = attempts[0];
    assert.equal(value, episodes[1]);
    assert.equal(mode, "subtitle");
    assert.deepEqual(JSON.parse(selection), [
        { language: "en", source: "manual" },
        { language: "ja", source: "auto" },
    ]);
    assert.equal(page.element("subtitleDialog").open, false);
    assert.equal(page.downloads.length + page.subtitleDownloads.length, 0);
});

test("仅下载字幕入队受阻后重建页面，保留错误、语言搜索和选择", context => {
    let draft = "";
    let state = { status: "idle" };
    let blocked = true;
    const accepted = [];
    const url = "https://youtu.be/jNQXAC9IVRw";
    const message = "请等待列表解析结束。";
    const bridge = {
        pageDraft: () => draft,
        savePageDraft: value => { draft = value; },
        inspectSubtitles() { state = { status: "loading" }; return ""; },
        subtitleState: () => JSON.stringify(state),
        cancelSubtitles: () => "",
        startWithSubtitles: () => "",
        startAttachment(...args) {
            if (blocked) return message;
            accepted.push(args);
            return "";
        },
    };
    const first = openCollectionPage(context, bridge);
    first.element("url").value = url;
    selectAttachmentOption(first, "downloadSubtitlesOnly");
    first.element("start").click();
    state = { status: "ready", tracks: [
        { language: "en", label: "英语（自动生成）", source: "auto" },
        { language: "ja", label: "日语", source: "manual" },
    ] };
    first.tick();
    first.element("subtitleSearch").value = "日语";
    first.element("subtitleSearch").dispatchEvent(new first.window.Event("input"));
    first.element("subtitleManual").querySelector("input").click();
    first.element("subtitleStart").click();
    assert.equal(first.element("subtitleDialog").open, true);
    assert.equal(first.element("subtitleError").textContent, message);
    first.window.close();

    const second = openCollectionPage(context, bridge);
    assert.equal(second.element("downloadSubtitlesOnly").getAttribute("aria-pressed"), "true");
    assert.equal(second.element("downloadCoverOnly").getAttribute("aria-pressed"), "false");
    assert.equal(second.element("subtitleOptionValue").textContent, "仅下载");
    assert.equal(second.element("resolutionPicker").open, true);
    assert.equal(second.element("downloadPrimaryOptions").hidden, true);
    assert.equal(second.element("subtitleOption").open, false);
    assert.equal(second.element("subtitleOptionSummary").closest("[hidden], details#moreOptionsPicker:not([open])"), null);
    assert.equal(second.element("start").textContent, "开始下载字幕");
    assert.equal(second.element("subtitleDialog").open, true);
    assert.equal(second.element("subtitleError").textContent, message);
    assert.equal(second.element("subtitleSearch").value, "日语");
    assert.equal(second.element("subtitleManual").querySelector("input").checked, true);
    assert.equal(second.element("subtitleAuto").hidden, true);
    blocked = false;
    second.element("subtitleStart").click();
    assert.equal(second.element("subtitleDialog").open, false);
    assert.equal(second.element("moreOptionsPicker").open, true);
    assert.deepEqual(accepted.map(([value, mode, , , , , , selection]) =>
        [value, mode, JSON.parse(selection)]), [[url, "subtitle", [{ language: "ja", source: "manual" }]]]);
});

test("仅下载字幕没有可用轨道时只可重试或取消", context => {
    const attempts = [];
    const page = openSubtitlePage(context, {
        startAttachment: (...args) => { attempts.push(args); return ""; },
    });
    selectAttachmentOption(page, "downloadSubtitlesOnly");
    page.submit("https://youtu.be/jNQXAC9IVRw");
    page.subtitleResult({ status: "ready", tracks: [] });
    assert.match(page.element("subtitleStatus").textContent, /没有可下载的字幕/);
    assert.equal(page.element("subtitleStart").hidden, true);
    assert.equal(page.element("subtitleSkip").hidden, true);
    assert.equal(page.element("subtitleRetry").hidden, false);
    page.element("subtitleRetry").click();
    assert.equal(page.subtitleInspections.length, 2);
    page.element("subtitleCancel").click();
    assert.equal(page.element("subtitleDialog").open, false);
    assert.equal(attempts.length + page.downloads.length + page.subtitleDownloads.length, 0);
});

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
    selectAttachmentOption(page, "downloadCover");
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
    assert.equal(page.element("downloadSubtitles").getAttribute("aria-pressed"), "true");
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
    assert.equal(page.element("subtitleOptionValue").textContent, "关闭");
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
    assert.equal(page.element("subtitleOptionValue").textContent, "随任务下载");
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

test("改动 X 链接或网络配置时只更新平台提示，无须提前读取附件", async context => {
    const url = "https://x.com/example/status/123456789";
    const inspections = [];
    let enabled = false;
    let revision = 1;
    const page = openCollectionPage(context, {
        clipboardText: () => url,
        inspectTwitterMedia: (...args) => inspections.push(args),
        twitterMediaState: () => JSON.stringify({ status: "ready" }),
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

    const input = page.element("url");
    input.value = url;
    input.dispatchEvent(new page.window.InputEvent("input"));
    await page.window.happyDOM.waitUntilComplete();
    assert.match(page.element("platformHint").textContent, /已识别为 Twitter\/X/);
    input.value = url + "/photo/1";
    input.dispatchEvent(new page.window.InputEvent("input", { inputType: "insertFromPaste" }));
    page.element("paste").click();
    assert.equal(input.value, url);

    const proxyEnabled = page.element("proxyEnabled");
    proxyEnabled.click();
    page.element("proxyAddress").value = "127.0.0.1";
    const proxyPort = page.element("proxyPort");
    proxyPort.value = "1080";
    page.element("proxyScheme").value = "socks5";
    proxyPort.dispatchEvent(new page.window.Event("input"));
    page.element("twitterCookieEnabled").click();
    page.element("twitterCookieImport").click();
    await page.window.happyDOM.waitUntilComplete();
    page.tick();
    assert.equal(proxyEnabled.checked, true);
    assert.equal(enabled, true);
    assert.equal(revision, 2);
    assert.deepEqual(inspections, [], "输入、粘贴与网络配置变化时都不应预识别附件");
    assert.deepEqual(page.inspections, [], "开始下载前不应解析附件列表");

    page.element("start").click();
    assert.deepEqual(page.inspections, [[url, true, "127.0.0.1", "1080", "socks5"]]);
    assert.equal(page.element("collectionDialog").open, true);
    assert.deepEqual(page.downloads, []);
});

test("X 下载设置始终可展开，页面草稿记住专项的展开状态和所选档位", async context => {
    let draft = JSON.stringify({ url: "", options: { height: 0, outputMode: "video" } });
    let busy = false;
    const bridge = {
        snapshot: () => JSON.stringify({ phase: "等待添加任务", detail: "", percent: -1, busy }),
        pageDraft: () => draft,
        savePageDraft: value => { draft = value; },
    };
    const page = openCollectionPage(context, bridge);
    const section = page.element("twitterOptionsPicker");
    const sectionSummary = page.element("twitterOptionsSummary");
    const gif = page.element("gifQualityPicker");
    const photo = page.element("imageQualityPicker");
    assert.equal(section.parentElement.id, "resolutionPicker");
    assert.equal(page.element("moreOptionsPicker").parentElement.id, "resolutionPicker");
    assert.equal(gif.parentElement.id, section.id);
    assert.equal(photo.parentElement.id, section.id);
    assert.match(sectionSummary.textContent, /X 下载设置/);
    assert.equal(section.open, false);
    assert.equal(page.element("gifQualityValue").textContent, "标准", "旧草稿使用标准档");
    assert.equal(page.element("imageQualityValue").textContent, "原图", "旧草稿使用原图");

    page.element("resolutionSummary").click();
    sectionSummary.click();
    await page.window.happyDOM.waitUntilComplete();
    assert.equal(section.closest("[hidden], details:not([open])")?.id, undefined);
    assert.equal(JSON.parse(draft).twitterOptionsOpen, true, "只展开专项也会保存草稿");
    for (const [picker, summary, labels, quality, valueId] of [
        [gif, page.element("gifQualitySummary"), ["高清", "标准", "轻量"], "high", "gifQualityValue"],
        [photo, page.element("imageQualitySummary"), ["原图", "标准", "轻量"], "light", "imageQualityValue"],
    ]) {
        assert.equal(summary.closest("[hidden]")?.id, undefined);
        assert.equal(picker.open, false);
        assert.deepEqual([...picker.querySelectorAll("button")].map(button => button.dataset.label), labels);
        summary.click();
        assert.equal(picker.open, true);
        const selected = picker.querySelector('[data-gif-quality="' + quality + '"], [data-image-quality="' + quality + '"]');
        selected.click();
        assert.equal(picker.open, false);
        assert.equal(page.window.document.activeElement.id, summary.id);
        assert.equal(selected.getAttribute("aria-pressed"), "true");
        assert.equal(page.element(valueId).textContent, selected.dataset.label);
    }
    assert.equal(page.element("moreOptionsValue").textContent, "默认");
    assert.match(page.element("twitterOptionsValue").textContent, /高清.*轻量/);
    const { gifQuality, imageQuality } = JSON.parse(draft).options;
    assert.deepEqual([gifQuality, imageQuality], ["high", "light"]);

    busy = true;
    page.tick();
    for (const picker of [gif, photo]) {
        assert.ok([...picker.querySelectorAll("button")].every(button => button.disabled));
    }
    busy = false;
    const restored = openCollectionPage(context, bridge);
    assert.equal(restored.element("resolutionPicker").open, true);
    assert.equal(restored.element("twitterOptionsPicker").open, true);
    assert.equal(restored.element("gifQualityValue").textContent, "高清");
    assert.equal(restored.element("imageQualityValue").textContent, "轻量");

    const input = restored.element("url");
    for (const url of ["https://youtu.be/jNQXAC9IVRw", "https://x.com/example/status/123456789", ""]) {
        input.value = url;
        input.dispatchEvent(new restored.window.Event("input"));
        assert.equal(restored.element("twitterOptionsPicker").closest("[hidden], details:not([open])")?.id, undefined);
        assert.equal(restored.element("gifQualityPicker").hidden, false);
        assert.equal(restored.element("imageQualityPicker").hidden, false);
        assert.match(restored.element("twitterOptionsValue").textContent, /高清.*轻量/);
    }
    restored.element("twitterOptionsSummary").click();
    await restored.window.happyDOM.waitUntilComplete();
    assert.equal(JSON.parse(draft).twitterOptionsOpen, false);
});
