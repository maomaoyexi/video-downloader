import json
import os
import queue
import re
import shutil
import subprocess
import tempfile
import threading
import time
import uuid
from contextlib import ExitStack, nullcontext
from pathlib import Path

from video_downloader.core.command import (
    build_youtube_playlist_probe, parse_custom_ytdlp_args, twitcasting_hls_fallback_args,
)
from video_downloader.core.constants import LEGACY_ALL_SUBTITLE_LANGS, RECOMMENDED_SUBTITLE_LANGS
from video_downloader.core.platform import clean_url, detect_platform, is_live_url, safe_decode, youtube_playlist_url
from video_downloader.core.paths import AppPaths
from video_downloader.core.subtitles import classify_subtitle_result
from video_downloader.live import LiveModeError, decide_live
from video_downloader.live.preferences import resolve_platform_mode
from video_downloader.live.runner import LiveRunner
from video_downloader.live.urls import bilibili_audio_room
from video_downloader.services.download_archive import archived_video_id, forget_archived_videos, redownload_command
from video_downloader.services.download_lease import terminate_download_children
from video_downloader.services.interrupted_downloads import (
    LIVE_FILTER, eligible_link, eligible_parts, stage_command, uses_external_config,
)
from video_downloader.services.withny_archive import WithnyArchiveError, build_ffmpeg_command, load_and_select, redact_line


_PROXY_ENV_NAMES = {
    "all_proxy", "http_proxy", "https_proxy", "ftp_proxy", "no_proxy",
}
_YOUTUBE_PLAYLIST_LIMIT = 1000
_MANUAL_PLAYLIST_OPTIONS = {
    "--no-playlist", "--playlist-items", "--playlist-start", "--playlist-end",
    "--config-locations", "--config-location", "--batch-file", "--load-info-json",
    "--playlist-reverse", "--playlist-random", "--max-downloads", "--break-on-existing",
    "--break-on-reject", "--break-match-filters", "--skip-playlist-after-errors",
}


def _youtube_playlist_rows(metadata, url):
    if not isinstance(metadata, dict) or metadata.get("_type") != "playlist":
        raise ValueError("链接未返回可选择的 YouTube 播放列表")
    entries = metadata.get("entries")
    if not isinstance(entries, list):
        raise ValueError("未取得 YouTube 播放列表条目")
    requested = metadata.get("requested_entries")
    use_requested_indices = isinstance(requested, list) and len(requested) == len(entries)
    parts = []
    seen = set()
    for offset, entry in enumerate(entries):
        entry = entry if isinstance(entry, dict) else {}
        position = entry.get("playlist_index")
        if type(position) is not int or position < 1:
            position = requested[offset] if use_requested_indices else offset + 1
        if type(position) is not int or position < 1 or position in seen:
            raise ValueError("YouTube 播放列表条目序号无效")
        seen.add(position)
        if position > _YOUTUBE_PLAYLIST_LIMIT:
            continue
        title = entry.get("title")
        title = title.strip() if isinstance(title, str) else ""
        video_id = entry.get("id")
        available = (isinstance(video_id, str) and bool(re.fullmatch(r"[A-Za-z0-9_-]{11}", video_id))
                     and entry.get("availability") != "private"
                     and title.casefold() not in {"[private video]", "[deleted video]", "[unavailable video]"})
        duration = entry.get("duration")
        parts.append({"index": position, "title": title[:512] or f"视频 {position}",
                      "duration": duration if type(duration) in (int, float) and 0 < duration < 10**8 else 0,
                      "available": available, **({"id": video_id} if available else {})})
    reported_total = metadata.get("playlist_count")
    total = max(max(seen, default=0), reported_total if type(reported_total) is int else 0)
    return {"url": url, "parts": parts, "total": total, "truncated": total > _YOUTUBE_PLAYLIST_LIMIT}


def _publish_new_output(temporary, destination):
    """Atomically refuse to replace a file that already exists."""
    if os.name == "nt":
        temporary.rename(destination)  # Windows rename rejects existing destinations, including on exFAT.
    else:
        os.link(temporary, destination)


class _DownloadProgress:
    """稳定当前文件、当前音视频阶段的估算百分比；每个子进程独立使用。"""

    def __init__(self):
        self._scope = None
        self._percent = 0

    def update(self, percent, output_path, stage, *, line, eta):
        scope = (output_path, stage)
        if scope != self._scope:
            self._scope = scope
            self._percent = 0
        if percent >= 1:
            status = re.search(r"\s__VD_STATUS__(downloading|finished)$", line)
            finished = status.group(1) == "finished" if status else not eta.strip("0:")
            if finished:
                # 已完成的传输不参与下一次估算，重试同一路径也可从低值开始。
                self._percent = 0
                return 1.0
            # 分片大小仍在估算时，yt-dlp 可能临时上报 100%。
            return self._percent
        self._percent = max(self._percent, percent)
        return self._percent


def _win_startup_info():
    """获取 Windows 下隐藏子进程窗口的启动信息。

    返回 (STARTUPINFO, creationflags) 元组供 subprocess.Popen 使用。
    非 Windows 平台返回 (None, 0)。

    Returns:
        tuple: (STARTUPINFO | None, int) — Windows 下为隐藏窗口配置，其他平台为 (None, 0)。
    """
    if os.name != "nt":
        return None, 0
    startupinfo = subprocess.STARTUPINFO()
    startupinfo.dwFlags |= subprocess.STARTF_USESHOWWINDOW
    startupinfo.wShowWindow = subprocess.SW_HIDE
    creationflags = subprocess.CREATE_NO_WINDOW
    return startupinfo, creationflags


class DownloadExecutor:
    ARCHIVE_CHOICE_TIMEOUT = 20.0

    def __init__(
        self,
        tool_dir,
        exe_suffix,
        app_state,
        download_manager,
        build_command,
        log,
        update_progress,
        broadcast_download_state,
        add_history,
        cancel_idle_timer,
        start_idle_timer,
        emit_event,
        pick_withny_archive=None,
        pick_withny_live_config=None,
        ensure_po_token_provider=None,
        on_finished=None,
        get_twitcasting_password=None,
        save_twitcasting_password=None,
        forget_twitcasting_password=None,
        interrupted_downloads=None,
        interrupted_id=None,
    ):
        self._tool_dir = tool_dir
        self._paths = AppPaths(tool_dir)
        self._exe_suffix = exe_suffix
        self._app_state = app_state
        self._download_manager = download_manager
        self._build_command = build_command
        self._log = log
        self._update_progress = update_progress
        self._broadcast_download_state = broadcast_download_state
        self._add_history = add_history
        self._cancel_idle_timer = cancel_idle_timer
        self._start_idle_timer = start_idle_timer
        self._emit_event = emit_event
        self._pick_withny_archive = pick_withny_archive
        self._pick_withny_live_config = pick_withny_live_config
        self._ensure_po_token_provider = ensure_po_token_provider
        self._on_finished = on_finished
        self._get_twitcasting_password_cb = get_twitcasting_password
        self._save_twitcasting_password_cb = save_twitcasting_password
        self._forget_twitcasting_password_cb = forget_twitcasting_password
        self._interrupted_downloads = interrupted_downloads
        self._interrupted_id = interrupted_id
        self._tc_config = None
        self._finish_lock = threading.Lock()
        self._finished_generations = set()
        self._password_attempts = 0
        self._password_url = None
        self._password_request_id = None
        # 批量下载密码阻塞等待机制
        self._password_event = threading.Event()
        self._password_value: str | None = None
        self._password_lock = threading.Lock()
        self._waiting_for_password = False
        self._command_lock = threading.Lock()
        self._current_ytdlp_command = None
        self._archive_choice_lock = threading.Lock()
        self._archive_choice = None
        self._live_runner = None
        self._withny_live_active = False
        self._live_config = None
        self._effective_live_mode = None
        self._live_finished = threading.Event()
        self._live_finished.set()

    def submit_archive_choice(self, request_id, redownload):
        with self._archive_choice_lock:
            choice = self._archive_choice
            if (
                choice is None or choice["data"]["request_id"] != request_id
                or time.monotonic() >= choice["deadline"]
                or self._download_manager.is_cancelled(choice["handle"])
                or choice["event"].is_set()
            ):
                return {"error": "此归档确认已结束，请以当前任务状态为准"}
            choice["redownload"] = redownload
            choice["event"].set()
        return {"ok": True}

    def _wait_for_archive_choice(self, handle, url, platform, video_ids):
        if self._download_manager.is_cancelled(handle):
            return False
        if not self._app_state.has_sse_clients():
            self._log("[归档] 当前无界面连接，默认跳过", "info")
            return False
        timeout = self.ARCHIVE_CHOICE_TIMEOUT
        data = {
            "request_id": uuid.uuid4().hex,
            "generation": handle.generation,
            "url": url, "platform": platform, "count": len(video_ids),
            "expires_at": (time.time() + timeout) * 1000,
        }
        choice = {
            "data": data, "handle": handle, "event": threading.Event(),
            "deadline": time.monotonic() + timeout, "redownload": False,
        }
        with self._archive_choice_lock:
            if self._download_manager.is_cancelled(handle):
                return False
            self._archive_choice = choice
            self._app_state.archive_prompt = data
        self._log(f"[归档] 检测到 {len(video_ids)} 条已记录的视频，等待选择（{timeout:g} 秒后默认跳过）", "warn")
        self._update_progress(0, "等待归档确认，默认跳过...")
        try:
            self._emit_event("archive_choice_required", data)
            while not self._download_manager.is_cancelled(handle):
                remaining = choice["deadline"] - time.monotonic()
                if remaining <= 0 or choice["event"].wait(min(0.2, remaining)):
                    break
            with self._archive_choice_lock:
                accepted = choice["redownload"] and not self._download_manager.is_cancelled(handle)
            if not choice["event"].is_set() and not self._download_manager.is_cancelled(handle):
                self._log(f"[归档] {timeout:g} 秒未选择，自动跳过", "info")
            return accepted
        finally:
            with self._archive_choice_lock:
                if self._archive_choice is choice:
                    self._archive_choice = None
                    self._app_state.archive_prompt = None
            self._emit_event("archive_choice_closed", {"request_id": data["request_id"]})

    def _record_archive_skip(self, url, title, platform, stats):
        stats["skipped"] = stats.get("skipped", 0) + 1
        self._log("[跳过] 已保留归档记录，未重新下载", "info")
        self._update_progress(1, "已跳过（下载归档）", "", "")
        self._add_history(url, title, platform, "skipped")

    def _remember_ytdlp_command(self, command):
        with self._command_lock:
            self._current_ytdlp_command = list(command)

    def get_current_ytdlp_command(self):
        """返回最近一次实际执行的 yt-dlp 命令，敏感参数值会被遮盖。"""
        with self._command_lock:
            command = list(self._current_ytdlp_command or [])
        if not command:
            return {"error": "当前还没有可复制的 yt-dlp 下载命令"}
        sensitive_options = {"--video-password", "--password"}
        masked = []
        hide_next = False
        for value in command:
            if hide_next:
                masked.append("***")
                hide_next = False
                continue
            masked.append(str(value))
            if value in sensitive_options:
                hide_next = True
        return {
            "ok": True,
            "command": subprocess.list2cmdline(masked),
            "redacted": masked != [str(value) for value in command],
        }

    @staticmethod
    def _option_value(cmd, option):
        """返回命令中某个二元选项最后一次出现时的值。"""
        value = None
        found = False
        for index, item in enumerate(cmd):
            if item == option:
                found = True
                value = cmd[index + 1] if index + 1 < len(cmd) else None
        return found, value

    @classmethod
    def _has_effective_proxy(cls, cmd):
        found, value = cls._option_value(cmd, "--proxy")
        if found:
            return bool(value)
        return any(
            key.lower() in _PROXY_ENV_NAMES and bool(value)
            for key, value in os.environ.items()
        )

    @classmethod
    def _uses_firefox_cookies(cls, cmd):
        found, value = cls._option_value(cmd, "--cookies-from-browser")
        if not found or not value:
            return False
        return str(value).split(":", 1)[0].split("+", 1)[0].lower() == "firefox"

    @staticmethod
    def _has_cookie_auth(cmd):
        return "--cookies" in cmd or "--cookies-from-browser" in cmd

    @staticmethod
    def _replace_pair_options(cmd, options, replacement):
        result = []
        index = 0
        while index < len(cmd):
            if cmd[index] in options:
                index += 2
                continue
            result.append(cmd[index])
            index += 1
        result.extend(replacement)
        return result

    @classmethod
    def _with_direct_connection(cls, cmd):
        return cls._replace_pair_options(cmd, {"--proxy"}, ["--proxy", ""])

    @classmethod
    def _with_firefox_cookies(cls, cmd):
        return cls._replace_pair_options(
            cmd,
            {"--cookies", "--cookies-from-browser"},
            ["--cookies-from-browser", "firefox"],
        )

    @classmethod
    def _apply_twitcasting_recovery_state(cls, cmd, *, direct_tried, firefox_tried):
        """让配套命令继承主视频已经选定的 TwitCasting 恢复策略。"""
        if not cmd:
            return cmd
        recovered_cmd = list(cmd)
        if direct_tried:
            recovered_cmd = cls._with_direct_connection(recovered_cmd)
        if firefox_tried:
            recovered_cmd = cls._with_firefox_cookies(recovered_cmd)
        return recovered_cmd

    @staticmethod
    def _is_twitcasting_m3u8_400(line):
        lowered = line.lower()
        return (
            "failed to download m3u8 information" in lowered
            and ("http error 400" in lowered or "400: bad request" in lowered)
        )

    @staticmethod
    def _is_twitcasting_access_error(line):
        lowered = line.lower()
        return "failed to get m3u8 playlist" in lowered or "login required" in lowered

    @staticmethod
    def _is_browser_cookie_error(line):
        lowered = line.lower()
        return any(signature in lowered for signature in (
            "could not find firefox cookies database",
            "could not copy chrome cookie database",
            "failed to decrypt cookie",
            "invalid cookies from browser arguments",
        ))

    def _twitcasting_recovery(self, cmd, *, m3u8_400, access_error,
                              direct_tried, firefox_tried):
        """返回 TwitCasting 下一条受控恢复命令；每种兜底最多执行一次。"""
        if m3u8_400 and not direct_tried and self._has_effective_proxy(cmd):
            return self._with_direct_connection(cmd), True, firefox_tried, "direct"
        if (
            (m3u8_400 or access_error)
            and not firefox_tried
            and self._has_cookie_auth(cmd)
            and not self._uses_firefox_cookies(cmd)
        ):
            return self._with_firefox_cookies(cmd), direct_tried, True, "firefox"
        return None

    def _log_twitcasting_failure_guidance(self, *, m3u8_400, access_error, cookie_error):
        if cookie_error:
            self._log(
                "[TwitCasting] 无法读取浏览器 Cookie。请确认 Firefox 已登录 TwitCasting，"
                "并将配置文件名留空以自动探测；也可重新导出 cookies.txt",
                "warn",
            )
        elif m3u8_400:
            self._log(
                "[TwitCasting] m3u8 请求仍被拒绝。请检查登录 Cookie、视频密码与代理；"
                "若启用了代理，请换节点或关闭代理后重试",
                "warn",
            )
        elif access_error:
            self._log(
                "[TwitCasting] 未取得播放列表，内容可能需要登录或当前账号没有观看权限。"
                "请使用已登录 TwitCasting 的 Firefox，或重新导出 cookies.txt",
                "warn",
            )

    @staticmethod
    def _command_video_password(cmd):
        """返回命令中传给 TwitCasting 的密码；不存在或为空时返回 None。"""
        if not cmd:
            return None
        from ..live.danmaku.transport import option
        return option(cmd, "--video-password") or None

    @staticmethod
    def _is_twitcasting_parallel_plugin_error(line):
        """识别插件未注册导致的 yt-dlp KeyError。"""
        lowered = str(line or "").lower()
        return "keyerror" in lowered and "twitcastingparallelhlspp" in lowered

    def _password_policy(self, config=None):
        config = config if config is not None else self._tc_config
        if config is None:
            config = self._app_state.config_snapshot()
        config = config if isinstance(config, dict) else {}
        remember = str(config.get("TC_REMEMBER_PASSWORD", 0)) == "1"
        return remember, remember and str(config.get("TC_SAVE_PASSWORD_XLSX", 0)) == "1"

    def _saved_twitcasting_password(self, url, platform, config):
        remember, persist = self._password_policy(config)
        if platform == "TwitCasting" and remember and self._get_twitcasting_password_cb:
            return self._get_twitcasting_password_cb(url, persist=persist)
        return None

    def _remember_twitcasting_password(self, url, platform, cmd, config=None):
        remember, persist = self._password_policy(config)
        password = self._command_video_password(cmd)
        if platform == "TwitCasting" and remember and password and self._save_twitcasting_password_cb:
            self._save_twitcasting_password_cb(url, password, persist=persist)

    def _forget_twitcasting_password(self, url, platform, config=None):
        remember, persist = self._password_policy(config)
        if platform == "TwitCasting" and remember and self._forget_twitcasting_password_cb:
            self._forget_twitcasting_password_cb(url, persist=persist)

    @staticmethod
    def _has_twitcasting_parallel(cmd):
        return any(str(value).startswith("TwitCastingParallelHls:") for value in (cmd or []))

    @classmethod
    def _without_twitcasting_parallel(cls, cmd):
        if cmd is None:
            return None
        result, index = [], 0
        while index < len(cmd):
            if cmd[index] == "--enable-file-urls":
                index += 1
                continue
            if (cmd[index] == "--use-postprocessor" and index + 1 < len(cmd)
                    and str(cmd[index + 1]).startswith("TwitCastingParallelHls:")):
                index += 2
                continue
            result.append(cmd[index])
            index += 1
        # The fork uses the plugin on its first native-HLS attempt. Removing it
        # must explicitly select FFmpeg, without re-registering the failed plugin.
        if not any(value == "--downloader" and result[i + 1] == "m3u8:ffmpeg"
                   for i, value in enumerate(result[:-1])):
            result = cls._replace_pair_options(result, {"--downloader"}, ["--downloader", "m3u8:ffmpeg"])
        args = "ffmpeg_i:-http_persistent 1 -http_multiple 1"
        if args not in result:
            result += ["--downloader-args", args]
        return result

    @staticmethod
    def _remove_ytdl_sidecar(output_path):
        if not output_path or not Path(output_path).is_file():
            return False
        try:
            Path(str(output_path) + ".ytdl").unlink()
        except OSError:
            return False
        return True

    def _with_ffmpeg_downloader(self, cmd):
        """为单条下载补齐 TwitCasting 并发预取与 FFmpeg 兜底参数（幂等）。

        TwitCasting 的 fMP4 录像可能在同一 m3u8 播放列表中包含多个初始化片段，
        原生 hlsnative 下载器会因此报 "Initialization fragment found after media
        fragments"。重试时先由内置 yt-dlp 插件并发预取，再交给 FFmpeg 本地封装；
        插件无法接管时仍会用 FFmpeg 直接下载远端 m3u8。
        """
        if not cmd:
            return list(cmd)
        result = self._replace_pair_options(
            cmd, {"--downloader"}, ["--downloader", "m3u8:ffmpeg"])
        fallback_args = twitcasting_hls_fallback_args(self._tool_dir)
        if "--enable-file-urls" in fallback_args and "--enable-file-urls" not in result:
            result.append("--enable-file-urls")
        postprocessors = {
            result[index + 1]
            for index, value in enumerate(result[:-1])
            if value == "--use-postprocessor"
        }
        for spec in (
            "TwitCastingParallelHls:when=before_dl",
            "TwitCastingParallelHls:when=post_process;cleanup=true",
        ):
            if spec in fallback_args and spec not in postprocessors:
                result += ["--use-postprocessor", spec]
        downloader_args = {
            result[index + 1]
            for index, value in enumerate(result[:-1])
            if value == "--downloader-args"
        }
        ffmpeg_args = "ffmpeg_i:-http_persistent 1 -http_multiple 1"
        if ffmpeg_args not in downloader_args:
            result += ["--downloader-args", ffmpeg_args]
        # yt-dlp 允许选项出现在 URL 之后（如本工程末尾追加的 --verbose），
        # 直接追加到末尾即可生效。
        return result

    def _validate_custom_args(self, config_snapshot, custom_args):
        try:
            parse_custom_ytdlp_args(config_snapshot.get("YTDLP_DEFAULT_ARGS", ""))
            parse_custom_ytdlp_args(custom_args)
            return None
        except ValueError as exc:
            return str(exc)

    def _start_po_token_provider_if_needed(self, config_snapshot, platforms, handle):
        if not config_snapshot.get("YOUTUBE_PO_TOKEN_ENABLED", 0):
            return {}
        if "YouTube" not in platforms or self._ensure_po_token_provider is None:
            return {}
        self._update_progress(0, "正在准备 YouTube PO Token Provider...")
        result = self._ensure_po_token_provider(cancel_event=handle.cancel_event)
        return result if isinstance(result, dict) else {}

    def _prepare_download(self, handle, config_snapshot, platforms, run, args):
        """Keep cold starts off HTTP threads and inside the managed task lifetime."""
        self._app_state.download_thread_context.task_id = handle.generation
        try:
            if self._download_manager.is_cancelled(handle):
                return
            result = self._start_po_token_provider_if_needed(config_snapshot, platforms, handle)
            if self._download_manager.is_cancelled(handle) or result.get("cancelled"):
                return
            if result.get("error"):
                raise RuntimeError(result["error"])
            run(handle, *args, po_token_base_url=result.get("base_url"))
        except Exception as exc:
            if not self._download_manager.is_cancelled(handle):
                self._log(f"[准备失败] {exc}", "error")
                self._update_progress(0, "下载准备失败", "", "")
                stats = self._app_state.batch_stats
                stats["fail"] = stats["total"]
                self._app_state.publish({"type": "stats", "data": dict(stats)})
        finally:
            self._finish(handle, None)

    def start_download(self, url, bili_parts=None, tc_password=None, custom_args=None, live_mode=None,
                       is_live_override=None, interrupted_id=None, bilibili_audio_only=False):
        url = clean_url(url)
        if not url:
            return {"error": "请输入有效的视频链接"}

        verbose = bool(tc_password)  # 弹窗密码重试时开启 yt-dlp 详细日志用于诊断
        config_snapshot = self._app_state.config_snapshot()
        audio_only = bilibili_audio_only or config_snapshot.get("_bilibili_audio_only") is True
        interrupted_id = interrupted_id or self._interrupted_id
        if interrupted_id is not None:
            try:
                record = self._interrupted_downloads.resume(interrupted_id)
                if record["url"] != url:
                    raise ValueError("恢复链接与记录不一致")
            except (AttributeError, KeyError, OSError, TypeError, ValueError):
                return {"error": "未完成下载已不存在或仍被占用，请刷新后重试"}
            config_snapshot.update(record["config"], YTDLP_DEFAULT_ARGS="")
            bili_parts = record["parts"]
        # 本次下载的临时密码覆盖（来自密码弹窗），不写入持久配置。
        if tc_password:
            config_snapshot = dict(config_snapshot, TC_PASSWORD=tc_password)
        detected = detect_platform(url)
        effective_platform = detected if detected else config_snapshot["PLATFORM"]
        if not tc_password:
            tc_password = self._saved_twitcasting_password(url, effective_platform, config_snapshot)
            if tc_password:
                config_snapshot = dict(config_snapshot, TC_PASSWORD=tc_password)
        self._tc_config = config_snapshot
        if detected:
            self._log(f"[自动识别] 检测到{detected}链接", "info")
        else:
            self._log(f"[提示] 未识别平台，使用: {config_snapshot['PLATFORM']}", "warn")

        is_live_download = is_live_url(url, detected) if is_live_override is None else bool(is_live_override)
        if audio_only:
            if not is_live_download or not bilibili_audio_room(url) or interrupted_id is not None:
                return {"error": "仅录制音频只支持 B 站数字直播间链接"}
            if live_mode not in (None, "live_edge"):
                return {"error": "B 站仅录制音频只支持从当前时刻录制"}
            if custom_args:
                return {"error": "B 站仅录制音频不使用自定义 yt-dlp 参数"}
            live_mode = "live_edge"
            config_snapshot = dict(config_snapshot, _bilibili_audio_only=True)
        requested_live_mode = live_mode if live_mode is not None else resolve_platform_mode(
            effective_platform,
            config_snapshot.get("LIVE_MODE", "auto"),
            config_snapshot.get("LIVE_PLATFORM_MODES", "{}"),
        )
        try:
            live_decision = decide_live(effective_platform, requested_live_mode, is_live_download)
        except LiveModeError as exc:
            return {"error": str(exc)}
        if live_decision.is_live:
            self._log(
                f"[直播] 模式: {live_decision.mode.value}（请求: {live_decision.requested_mode.value}）",
                "info",
            )
        effective_live_mode = live_decision.mode.value if live_decision.is_live else None

        missing = self._missing_dependency(platform=detected, config=config_snapshot, is_live=is_live_download)
        if missing:
            return {"error": f"缺少依赖: {missing}"}
        custom_args_error = None if audio_only else self._validate_custom_args(config_snapshot, custom_args)
        if custom_args_error:
            return {"error": custom_args_error}
        handle = self._download_manager.begin("single")
        if handle is None:
            return {"error": "已有下载任务在运行"}
        self._cancel_idle_timer()
        self._broadcast_download_state()
        # 单链接下载也维护统计，让 成功/失败/总计 计数器实时更新。
        stats = self._app_state.batch_stats
        stats.clear()
        stats.update({"ok": 0, "fail": 0, "total": 1, "current": 1})
        self._app_state.publish({"type": "stats", "data": dict(stats)})
        audio_mode = config_snapshot.get("AUDIO_MODE", "0")
        initial_stage = "audio" if audio_only or audio_mode == "3" else "video"
        self._update_progress(
            0,
            "正在准备下载...",
            stage=initial_stage,
        )
        self._log(f"[下载] {url}", "info")
        try:
            threading.Thread(
                target=self._prepare_download,
                args=(handle, config_snapshot, {effective_platform}, self._build_and_run_single,
                      (url, effective_platform, is_live_download, config_snapshot,
                       bili_parts, verbose, custom_args, effective_live_mode, interrupted_id)),
                daemon=True,
            ).start()
        except Exception as exc:
            self._download_manager.finish(handle)
            self._broadcast_download_state()
            self._start_idle_timer()
            return {"error": f"下载线程启动失败: {exc}"}
        return {"ok": True}

    def _build_and_run_single(self, handle, url, effective_platform, is_live_download,
                              config_snapshot, bili_parts, verbose, custom_args, live_mode=None,
                              interrupted_id=None,
                              po_token_base_url=None):
        if config_snapshot.get("_bilibili_audio_only") is True:
            if not self._download_manager.is_cancelled(handle):
                self._live_config = config_snapshot
                self._effective_live_mode = live_mode
                self._run_single(handle, [], url, effective_platform, True)
            return
        build_kwargs = {
            "is_live": is_live_download,
            "live_mode": live_mode,
            "platform_override": effective_platform,
            "config_override": config_snapshot,
            "bili_parts": bili_parts,
        }
        if custom_args:
            build_kwargs["custom_args"] = custom_args
        if po_token_base_url:
            build_kwargs["po_token_base_url"] = po_token_base_url
        cmd = self._build_command(url, **build_kwargs, include_subtitles=False)
        subtitle_cmd = None
        if config_snapshot.get("DOWNLOAD_SUBTITLES", 0):
            subtitle_cmd = self._build_command(url, **build_kwargs, subtitle_only=True)
        if verbose:
            cmd += ["--verbose"]
        if self._download_manager.is_cancelled(handle):
            return
        self._tc_config = config_snapshot
        self._live_config = dict(config_snapshot, _custom_live_args=custom_args or "")
        self._effective_live_mode = live_mode
        self._update_progress(0, "正在连接直播..." if is_live_download else "正在下载...")
        args = (
            handle, cmd, url, effective_platform, is_live_download,
            config_snapshot.get("AUDIO_MODE", "0"),
            config_snapshot.get("AUDIO_FORMAT", "mp3"), verbose, subtitle_cmd,
        )
        store = self._interrupted_downloads
        eligible = (store is not None and not is_live_download and eligible_link(url) and eligible_parts(bili_parts)
                    and effective_platform in {"YouTube", "Bilibili"} and not custom_args
                    and not config_snapshot.get("YTDLP_DEFAULT_ARGS") and not os.environ.get("YTDLP_NO_PLUGINS"))
        # Keep legacy behaviour for user-owned downloader configuration.
        if not eligible or (interrupted_id is None and uses_external_config(cmd[0], self._tool_dir, store.download_dir)):
            if interrupted_id is not None:
                raise ValueError("无法按原参数恢复这条下载")
            self._run_single(*args)
            return
        with ExitStack() as stack:
            try:
                job = stack.enter_context(store.open(url, config_snapshot, bili_parts, job_id=interrupted_id))
                staged = stage_command(cmd, store.download_dir, job.directory)
            except (OSError, ValueError):
                if interrupted_id is not None:
                    raise
                self._log("[未完成下载] 无法准备独立缓存，仍按普通方式下载", "warn")
                use_legacy = True
            else:
                use_legacy = self._run_single(handle, staged, *args[2:], interrupted_job=job) == "live_filtered"
        store.changed()
        if use_legacy:
            if interrupted_id is not None:
                raise ValueError("该链接当前为直播，无法继续这条点播下载")
            self._run_single(*args)

    def start_withny_archive(self, selection=None):
        if selection is None:
            if self._pick_withny_archive is None:
                return {"error": "Withny 存档文件选择器不可用"}
            selection = self._pick_withny_archive()
        if selection.get("error"):
            return {"error": selection["error"]}
        if selection.get("cancelled"):
            return {"ok": True, "cancelled": True}

        ffmpeg = self._paths.executable("ffmpeg", self._exe_suffix)
        if not ffmpeg.is_file():
            return {"error": f"缺少依赖: {ffmpeg.name}"}
        try:
            selected, archive_url, duration, cookie_header = load_and_select(selection["har_path"])
            output = Path(selection["output_path"]).expanduser().resolve()
            if output.suffix.lower() not in {".mp4", ".mkv", ".ts"}:
                return {"error": "输出格式只允许 mp4、mkv 或 ts"}
            if output.exists():
                return {"error": "输出文件已存在，请选择其他文件名"}
            output.parent.mkdir(parents=True, exist_ok=True)
            command, temp = build_ffmpeg_command(ffmpeg, selected["raw_url"], output, cookie_header)
        except WithnyArchiveError as exc:
            return {"error": str(exc)}
        except OSError as exc:
            return {"error": f"无法准备输出文件: {exc}"}

        handle = self._download_manager.begin("withny-archive")
        if handle is None:
            return {"error": "已有下载任务在运行"}
        self._cancel_idle_timer()
        self._broadcast_download_state()
        stats = self._app_state.batch_stats
        stats.clear()
        stats.update({"ok": 0, "fail": 0, "total": 1, "current": 1})
        self._app_state.publish({"type": "stats", "data": dict(stats)})
        self._update_progress(0, "正在连接 Withny 存档...")
        self._log(f"[Withny] 已验证普通 HLS: {selected['display_url']}", "info")
        try:
            threading.Thread(
                target=self._run_withny_archive,
                args=(handle, command, temp, output, selected["raw_url"], archive_url, duration),
                daemon=True,
            ).start()
        except Exception as exc:
            self._download_manager.finish(handle)
            self._broadcast_download_state()
            self._start_idle_timer()
            return {"error": f"下载线程启动失败: {exc}"}
        return {"ok": True}

    def _run_withny_archive(self, handle, command, temp, output, raw_url, archive_url, duration):
        self._app_state.download_thread_context.task_id = handle.generation
        stats = self._app_state.batch_stats
        proc = None
        try:
            proc = self._spawn(command)
            if not self._download_manager.publish_process(handle, proc):
                self.kill_process_tree(proc)
                return
            self._broadcast_download_state()
            line_q, read_done = self._start_reader(proc)
            self._update_progress(-1 if duration <= 0 else 0, "正在下载 Withny 存档...")
            while not read_done.is_set() or not line_q.empty():
                if handle.cancel_event.is_set():
                    break
                try:
                    line = line_q.get(timeout=0.5).strip()
                except queue.Empty:
                    continue
                if not line:
                    continue
                if line.startswith("out_time_ms=") or line.startswith("out_time_us="):
                    try:
                        seconds = int(line.split("=", 1)[1]) / 1_000_000
                        if duration > 0:
                            self._update_progress(min(seconds / duration, 0.99), "正在下载 Withny 存档...")
                    except ValueError:
                        pass
                elif not line.startswith("progress="):
                    cleaned = redact_line(line, raw_url)
                    if cleaned:
                        self._log(f"[FFmpeg] {cleaned[:300]}", "warn" if "error" in cleaned.lower() else "info")
            self._close_process(proc)
            rc = proc.returncode if proc.returncode is not None else -1
            if handle.cancel_event.is_set():
                self._log("[Withny] 下载已取消", "warn")
                self._update_progress(0, "已停止", "", "")
            elif rc == 0 and temp.is_file() and temp.stat().st_size > 0:
                _publish_new_output(temp, output)
                stats["ok"] = 1
                self._app_state.publish({"type": "stats", "data": dict(stats)})
                self._log(f"[Withny] 保存完成: {output.name}", "success")
                self._update_progress(1, "下载完成", "", "")
                self._add_history(archive_url, output.name, "Withny", "success", str(output))
            else:
                stats["fail"] = 1
                self._app_state.publish({"type": "stats", "data": dict(stats)})
                self._log(f"[Withny] 下载失败，退出码: {rc}", "error")
                self._update_progress(0, f"失败 (退出码 {rc})", "", "")
                self._add_history(archive_url, output.name, "Withny", "fail")
        except FileExistsError:
            stats["fail"] = 1
            self._app_state.publish({"type": "stats", "data": dict(stats)})
            self._log("[Withny] 输出文件已存在，请选择其他文件名", "error")
            self._update_progress(0, "失败（输出文件已存在）", "", "")
            self._add_history(archive_url, output.name, "Withny", "fail")
        except Exception as exc:
            stats["fail"] = 1
            self._app_state.publish({"type": "stats", "data": dict(stats)})
            self._log(f"[Withny] 异常: {redact_line(str(exc), raw_url)}", "error")
            self._update_progress(0, "异常终止", "", "")
            self.kill_process_tree(proc)
        finally:
            if temp.exists():
                try:
                    temp.unlink()
                except OSError:
                    pass
            self._finish(handle, proc)

    def start_withny_live(self, selection=None):
        if selection is None:
            if self._pick_withny_live_config is None:
                return {"error": "Withny 直播配置选择器不可用"}
            selection = self._pick_withny_live_config()
        if selection.get("error"):
            return {"error": selection["error"]}
        if selection.get("cancelled"):
            return {"ok": True, "cancelled": True}

        executable = self._paths.executable("withny-dl-windows-amd64", self._exe_suffix)
        from ..live.engines.withnydl import managed_binary
        managed_executable = managed_binary(self._paths.dependency_dir)
        executable = managed_executable or executable
        if not executable.is_file():
            return {"error": f"缺少依赖: {executable.name}"}
        try:
            config_path = Path(selection["config_path"]).expanduser().resolve(strict=True)
        except (KeyError, OSError) as exc:
            return {"error": f"无法读取 Withny 直播配置: {exc}"}
        if config_path.suffix.lower() not in {".yaml", ".yml"}:
            return {"error": "Withny 直播配置只允许 yaml 或 yml 文件"}

        handle = self._download_manager.begin("withny-live")
        if handle is None:
            return {"error": "已有下载任务在运行"}
        self._cancel_idle_timer()
        self._broadcast_download_state()
        stats = self._app_state.batch_stats
        stats.clear()
        stats.update({"ok": 0, "fail": 0, "total": 1, "current": 1})
        self._app_state.publish({"type": "stats", "data": dict(stats)})
        self._update_progress(-1, "正在启动 Withny 直播监控...")
        self._log(f"[Withny 直播] 已加载配置: {config_path.name}", "info")
        command = [str(executable), "watch", "--config", str(config_path), "--pprof.listen-address", "127.0.0.1:0"]
        self._withny_live_active = True
        try:
            threading.Thread(
                target=self._run_withny_live,
                args=(handle, command, config_path, managed_executable is not None),
                daemon=True,
            ).start()
        except Exception as exc:
            self._withny_live_active = False
            self._download_manager.finish(handle)
            self._broadcast_download_state()
            self._start_idle_timer()
            return {"error": f"直播录制线程启动失败: {exc}"}
        return {"ok": True}

    def _run_withny_live(self, handle, command, config_path, managed):
        try:
            self._live_config = dict(self._app_state.config_snapshot(),
                                     _withny_config_path=str(config_path), _withny_managed=managed)
            self._effective_live_mode = "live_edge"
            self._run_live(handle, command, "withny://configured-channels", "Withny")
        except Exception as exc:
            self._log(f"[Withny 直播] 收尾失败: {type(exc).__name__}", "error")
            self._update_progress(0, "直播录制异常终止", "", "")
            stats = self._app_state.batch_stats
            stats["fail"] = 1
            self._app_state.publish({"type": "stats", "data": dict(stats)})
        finally:
            self._withny_live_active = False
            self._finish(handle, None)

    def submit_password(self, url: str, password: str, request_id=None) -> dict:
        """处理密码提交：批量下载等待中则唤醒线程，否则启动新的单链接下载（密码重试）。"""
        with self._password_lock:
            if (self._waiting_for_password and self._password_url == url
                    and (request_id is None or request_id == self._password_request_id)
                    and not self._password_event.is_set()):
                self._password_value = password
                self._password_event.set()
                return {"ok": True, "mode": "batch_retry"}
            if self._on_finished is not None:
                return {"error": "此密码确认已结束，请以当前任务状态为准"}
        # 无批量下载在等待 → 当作单链接密码重试，启动新下载任务
        return self.start_download(url, tc_password=password)

    def _wait_for_password(
        self,
        url: str,
        platform: str,
        timeout: float = 120.0,
        reason: str = "retry",
        handle=None,
    ) -> str | None:
        """阻塞等待用户通过前端弹窗提供密码。返回密码或 None（超时/取消）。"""
        with self._password_lock:
            if handle is not None and self._download_manager.is_cancelled(handle):
                return None
            self._waiting_for_password = True
            self._password_url = url
            self._password_request_id = uuid.uuid4().hex
            self._password_value = None
            self._password_event.clear()
        self._emit_event("password_required", {
            "url": url,
            "platform": platform,
            "reason": reason,
            "request_id": self._password_request_id,
            "expires_at": (time.time() + timeout) * 1000,
        })
        received = self._password_event.wait(timeout)
        with self._password_lock:
            self._waiting_for_password = False
            self._password_url = None
            self._password_request_id = None
            pw = self._password_value
            self._password_value = None
        self._emit_event("password_closed", {"url": url, "platform": platform})
        if not received:
            self._log(f"[{platform}] 等待密码超时，跳过此链接", "warn")
        return pw if received else None

    @staticmethod
    def _media_stage_from_line(line, fallback="video"):
        """从自定义 yt-dlp 进度标记中识别当前下载的是视频还是音频。"""
        match = re.search(r"__VD_STAGE__([^|\s]+)\|([^\s]+)", line)
        if not match:
            return fallback
        video_codec, audio_codec = (value.lower() for value in match.groups())
        empty_values = {"none", "null", "na", "n/a", "unknown"}
        if video_codec in empty_values and audio_codec not in empty_values:
            return "audio"
        if video_codec not in empty_values:
            return "video"
        return fallback

    @staticmethod
    def _progress_metrics_from_line(line):
        """兼容自定义模板和 yt-dlp 默认输出，提取速度与剩余时间。"""
        speed = ""
        eta = ""
        speed_match = re.search(r"\bat\s+(.+?)\s+ETA(?:\s|$)", line)
        if speed_match:
            speed = speed_match.group(1).strip().replace(" ", "")
        else:
            legacy_speed = re.search(r"(\d+(?:\.\d+)?\s*[KMGT]?i?B/s)", line)
            if legacy_speed:
                speed = legacy_speed.group(1).replace(" ", "")
        eta_match = re.search(r"\bETA\s+(.+?)(?:\s+__VD_STAGE__|$)", line)
        if eta_match:
            eta = eta_match.group(1).strip()
        # yt-dlp 未知速度/剩余时间会带单位后缀，如 "Unknown B/s"；归一化后再判断，
        # 避免把 "UnknownB/s" 这类垃圾值显示到前端速度指示器上。
        def _is_placeholder(value):
            lowered = value.lower()
            return lowered in {"", "unknown", "n/a", "na", "none"} or lowered.startswith("unknown")

        if _is_placeholder(speed):
            speed = ""
        if _is_placeholder(eta):
            eta = ""
        return speed, eta

    def _extract_audio_from_video(self, video_path, audio_fmt, handle=None, status="正在提取音频...", overwrite=False):
        """用 ffmpeg 从视频文件中提取指定格式的纯音频。

        仅用于音频模式 2（同时输出音频），从合并后的视频文件中提取音频轨。

        Args:
            video_path: 视频文件的完整路径。
            audio_fmt: 目标音频格式（mp3/m4a/wav）。
        """
        video = self._tool_dir / video_path
        audio_ext = {"mp3": "mp3", "m4a": "m4a", "wav": "wav"}.get(audio_fmt, "mp3")
        audio_path = video.with_suffix("." + audio_ext)
        temporary = audio_path.with_name(f".audio-{uuid.uuid4().hex}.{audio_ext}")
        ffmpeg = str(self._paths.executable("ffmpeg", self._exe_suffix))
        codec_map = {
            "mp3": "libmp3lame",
            "m4a": "aac",
            "wav": "pcm_s16le",
        }
        codec = codec_map.get(audio_fmt, "libmp3lame")
        extract_cmd = [
            ffmpeg, "-nostdin", "-n", "-i", str(video), "-vn", "-c:a", codec,
            "-progress", "pipe:1", "-nostats",
        ]
        if audio_fmt == "mp3":
            extract_cmd += ["-q:a", "2"]
        extract_cmd.append(str(temporary))
        proc = None
        duration = 0.0
        try:
            self._update_progress(0, status, "", "", stage="audio")
            startupinfo, creationflags = _win_startup_info()
            proc = subprocess.Popen(
                extract_cmd, cwd=self._tool_dir,
                stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                startupinfo=startupinfo, creationflags=creationflags,
            )
            if handle is not None and not self._download_manager.publish_process(handle, proc):
                self.kill_process_tree(proc)
                return False
            line_q, read_done = self._start_reader(proc)
            while not read_done.is_set() or not line_q.empty():
                if handle is not None and handle.cancel_event.is_set():
                    self.kill_process_tree(proc)
                    break
                try:
                    line = line_q.get(timeout=0.1).strip()
                except queue.Empty:
                    continue
                duration_match = re.search(r"Duration:\s*(\d+):(\d+):(\d+(?:\.\d+)?)", line)
                if duration_match:
                    hours, minutes, seconds = duration_match.groups()
                    duration = int(hours) * 3600 + int(minutes) * 60 + float(seconds)
                    continue
                time_match = re.match(r"out_time_(?:ms|us)=(\d+)", line)
                if time_match and duration > 0:
                    elapsed = int(time_match.group(1)) / 1_000_000
                    self._update_progress(
                        min(elapsed / duration, 0.99),
                        status,
                        "",
                        "",
                        stage="audio",
                    )
            self._close_process(proc)
            if handle is not None and handle.cancel_event.is_set():
                self._log("[音频提取] 已取消", "warn")
                return False
            if proc.returncode != 0:
                self._log(f"[音频提取] 失败，退出码: {proc.returncode}", "warn")
                return False
            if not temporary.is_file() or not temporary.stat().st_size:
                self._log("[音频提取] 失败，未生成有效音频文件", "warn")
                return False
            if overwrite:
                temporary.replace(audio_path)
            else:
                index = 0
                while True:
                    try:
                        _publish_new_output(temporary, audio_path)
                        break
                    except FileExistsError:
                        index += 1
                        audio_path = video.with_name(f"{video.stem}_{index}.{audio_ext}")
            self._log(f"[音频提取] 已生成: {audio_path.name}", "success")
            return True
        except Exception as exc:
            self._log(f"[音频提取] 异常: {exc}", "warn")
            self.kill_process_tree(proc)
            return False
        finally:
            if handle is not None and proc is not None:
                self._download_manager.clear_process(handle, proc)
            try:
                temporary.unlink(missing_ok=True)
            except OSError as exc:
                self._log(f"[音频提取] 临时文件清理失败: {exc}", "warn")

    def fetch_bili_playlist(self, url):
        """获取 Bilibili 视频的分P列表。

        通过 yt-dlp --flat-playlist --dump-json 获取播放列表元数据，不实际下载视频。

        Args:
            url: Bilibili 视频链接。

        Returns:
            dict: 成功时返回 {"parts": [...], "total": N}，失败时返回 {"error": "..."}。
        """
        url = clean_url(url)
        if not url:
            return {"error": "无效链接"}
        config_snapshot = self._app_state.config_snapshot()
        # 构建轻量命令：仅提取播放列表元数据，不实际下载
        ytdlp = str(self._paths.executable("yt-dlp", self._exe_suffix))
        cmd = [ytdlp, "--flat-playlist", "--dump-json", "--encoding", "utf-8"]
        if config_snapshot["USE_COOKIES"]:
            if config_snapshot["COOKIE_MODE"] == 1:
                cookie_file = self._tool_dir / "cookies.txt"
                if cookie_file.exists():
                    cmd += ["--cookies", str(cookie_file)]
            else:
                cmd += ["--cookies-from-browser", f"{config_snapshot['BROWSER_NAME']}:{config_snapshot['BROWSER_PROFILE']}"]
        if config_snapshot["PROXY_ENABLED"]:
            cmd += ["--proxy", f"{config_snapshot['PROXY_TYPE']}://{config_snapshot['PROXY_ADDR']}:{config_snapshot['PROXY_PORT']}"]
        cmd.append(url)
        proc = None
        startupinfo, creationflags = _win_startup_info()
        try:
            proc = subprocess.Popen(
                cmd, cwd=self._tool_dir,
                stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                text=True, encoding="utf-8", errors="replace",
                startupinfo=startupinfo, creationflags=creationflags,
            )
            try:
                stdout_output, stderr_output = proc.communicate(timeout=30)
            except subprocess.TimeoutExpired:
                self.kill_process_tree(proc)
                try:
                    proc.communicate(timeout=5)
                except (subprocess.TimeoutExpired, OSError):
                    pass
                return {"error": "获取分P列表超时，已终止 yt-dlp 进程"}
            parts = []
            for line in stdout_output.splitlines()[:1000]:
                line = line.strip()
                if not line:
                    continue
                try:
                    entry = json.loads(line)
                    parts.append({
                        "index": entry.get("playlist_index", len(parts) + 1),
                        "title": entry.get("title") or f"P{len(parts) + 1}",
                        "id": entry.get("id", ""),
                        "duration": entry.get("duration") or 0,
                    })
                except json.JSONDecodeError:
                    continue
            if proc.returncode != 0:
                stderr_output = stderr_output.strip()
                return {"error": f"yt-dlp 进程退出码 {proc.returncode}" + (f": {stderr_output[:300]}" if stderr_output else "")}
            if not parts:
                return {"parts": [], "total": 0, "note": "未检测到分P列表，可能是单P视频"}
            return {"parts": parts, "total": len(parts)}
        except Exception as exc:
            if proc is not None and proc.poll() is None:
                self.kill_process_tree(proc)
            return {"error": f"获取分P列表失败: {exc}"}

    def fetch_youtube_playlist(self, url, custom_args=None, cancel_event=None):
        playlist_url = youtube_playlist_url(url)
        if not playlist_url:
            return {"error": "请输入有效的 YouTube 播放列表链接"}
        if playlist_url.split("=", 1)[1].startswith("RD"):
            # YouTube Mix depends on the seed video and may change each request.
            return {"manual_selection": True}
        config = self._app_state.config_snapshot()
        try:
            user_args = parse_custom_ytdlp_args(config.get("YTDLP_DEFAULT_ARGS"))
            user_args += parse_custom_ytdlp_args(custom_args)
        except ValueError as exc:
            return {"error": str(exc)}
        if any(arg.startswith(("-I", "-a")) or arg.split("=", 1)[0] in _MANUAL_PLAYLIST_OPTIONS
               for arg in user_args):
            return {"manual_selection": True}
        ytdlp = self._paths.executable("yt-dlp", self._exe_suffix)
        if not ytdlp.is_file():
            return {"error": f"缺少依赖: {ytdlp.name}"}
        if uses_external_config(ytdlp, self._tool_dir, self._paths.download_dir):
            return {"manual_selection": True}
        cookie_file = self._tool_dir / "cookies.txt"
        startupinfo, creationflags = _win_startup_info()
        try:
            command = build_youtube_playlist_probe(
                playlist_url, config, ytdlp, cookie_file if cookie_file.is_file() else None,
                user_args, _YOUTUBE_PLAYLIST_LIMIT,
            )
            with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as directory:
                # yt-dlp writes its cookie jar on exit. Preview uses a private copy.
                if "--cookies" in command:
                    index = max(i for i, arg in enumerate(command) if arg in {"--cookies", "--no-cookies"})
                    if command[index] == "--cookies":
                        original = self._tool_dir / os.path.expandvars(os.path.expanduser(command[index + 1]))
                        copy = Path(directory) / "cookies.txt"
                        if original.is_file():
                            shutil.copyfile(original, copy)
                        command[index + 1] = str(copy)
                process = subprocess.Popen(
                    command, cwd=self._tool_dir, env=self._subprocess_env(command),
                    stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                    text=True, encoding="utf-8", errors="replace",
                    startupinfo=startupinfo, creationflags=creationflags,
                )
                try:
                    deadline = time.monotonic() + 30
                    while True:
                        if cancel_event is not None and cancel_event.is_set():
                            raise InterruptedError
                        remaining = deadline - time.monotonic()
                        if remaining <= 0:
                            raise subprocess.TimeoutExpired(command[0], 30)
                        try:
                            output, _ = process.communicate(timeout=min(0.5, remaining))
                            break
                        except subprocess.TimeoutExpired:
                            pass
                except (OSError, subprocess.TimeoutExpired) as exc:
                    # A Windows reader can still be draining an inherited pipe.
                    process._vd_pipe_owned_by_reader = True
                    self.kill_process_tree(process)
                    try:
                        process.communicate(timeout=1)
                    except (OSError, subprocess.TimeoutExpired):
                        pass
                    if isinstance(exc, InterruptedError):
                        return {"error": "程序正在关闭，已取消读取 YouTube 播放列表"}
                    if isinstance(exc, subprocess.TimeoutExpired):
                        return {"error": "读取 YouTube 播放列表超时，请重试"}
                    raise
            if process.returncode != 0:
                return {"error": f"无法读取 YouTube 播放列表（yt-dlp 退出码 {process.returncode}），请检查网络和列表访问权限"}
            return _youtube_playlist_rows(json.loads(output), playlist_url)
        except OSError:
            return {"error": "无法运行 yt-dlp 读取 YouTube 播放列表"}
        except json.JSONDecodeError:
            return {"error": "yt-dlp 返回的 YouTube 播放列表无法解析"}
        except ValueError as exc:
            return {"error": str(exc)}

    def _run_subtitle_sidecar(self, handle, cmd, prefix=""):
        if handle.cancel_event.is_set():
            return False
        proc = None
        captured_lines = []
        self._log(f"{prefix}[字幕] 开始下载字幕（失败不影响视频）", "info")
        try:
            self._remember_ytdlp_command(cmd)
            proc = self._spawn(cmd)
            if not self._download_manager.publish_process(handle, proc):
                self.kill_process_tree(proc)
                return False
            line_q, read_done = self._start_reader(proc)
            while not read_done.is_set() or not line_q.empty():
                if handle.cancel_event.is_set():
                    self.kill_process_tree(proc)
                    break
                try:
                    line = line_q.get(timeout=0.5).strip()
                except queue.Empty:
                    continue
                if not line:
                    continue
                captured_lines.append(line)
                if "ERROR" in line or "WARNING" in line:
                    self._log(f"{prefix}[字幕] {line}", "warn")
                elif any(value in line for value in ["Destination:", "Writing video subtitles", "Downloading subtitles"]):
                    self._log(f"{prefix}[字幕] {line}", "info")
            self._close_process(proc)
            returncode = proc.returncode if proc.returncode is not None else -1
            if handle.cancel_event.is_set():
                return False
            result = classify_subtitle_result(returncode, "\n".join(captured_lines))
            if result == "success":
                self._log(f"{prefix}[字幕] 字幕下载完成", "success")
                return True
            if returncode != 0 and self._should_retry_recommended_subtitles(cmd, captured_lines):
                self._download_manager.clear_process(handle, proc)
                proc = None
                retry_cmd = self._replace_subtitle_langs(cmd, RECOMMENDED_SUBTITLE_LANGS)
                self._log(f"{prefix}[字幕] 全量字幕请求被限流，改用常用字幕重试", "warn")
                return self._run_subtitle_sidecar(handle, retry_cmd, prefix=prefix)
            if result == "missing":
                self._log(f"{prefix}[字幕] 未找到匹配字幕，已跳过（不影响视频）", "warn")
            else:
                self._log(f"{prefix}[字幕] 字幕下载失败，已跳过（不影响视频）", "warn")
            return False
        except Exception as exc:
            self._log(f"{prefix}[字幕] 字幕下载异常，已跳过（不影响视频）: {exc}", "warn")
            if proc is not None:
                self.kill_process_tree(proc)
            return False
        finally:
            if proc is not None:
                self._download_manager.clear_process(handle, proc)

    @staticmethod
    def _subtitle_langs_index(cmd):
        try:
            index = cmd.index("--sub-langs") + 1
        except ValueError:
            return None
        return index if index < len(cmd) else None

    @classmethod
    def _replace_subtitle_langs(cls, cmd, langs):
        index = cls._subtitle_langs_index(cmd)
        retry_cmd = list(cmd)
        if index is not None:
            retry_cmd[index] = langs
        return retry_cmd

    @classmethod
    def _should_retry_recommended_subtitles(cls, cmd, lines):
        index = cls._subtitle_langs_index(cmd)
        if index is None or cmd[index] != LEGACY_ALL_SUBTITLE_LANGS:
            return False
        output = "\n".join(lines)
        return "HTTP Error 429" in output or "Too Many Requests" in output

    def _run_single(self, handle, cmd, url, effective_platform, is_live_download,
                    audio_mode="0", audio_fmt="mp3", verbose=False, subtitle_cmd=None,
                    tc_direct_tried=False, tc_firefox_tried=False, archive_retry=False,
                    interrupted_job=None):
        if is_live_download:
            try:
                self._run_live(handle, cmd, url, effective_platform)
            finally:
                self._finish(handle, None)
            return
        # 线程局部代际会随进度回调传递，旧工作线程无法覆盖新任务界面状态。
        self._app_state.download_thread_context.task_id = handle.generation
        stats = self._app_state.batch_stats

        def update_stats():
            if getattr(self._app_state.download_thread_context, "task_id", handle.generation) != self._download_manager.snapshot()["generation"]:
                return
            self._app_state.publish({"type": "stats", "data": dict(stats)})

        video_title = ""
        output_path = ""
        final_path = ""
        live_filtered = False
        proc = None
        archived_ids = set()
        current_stage = "audio" if audio_mode == "3" else "video"
        try:
            # 弹窗重试时记录完整命令，方便我debug。
            if verbose:
                masked = list(cmd)
                try:
                    idx = masked.index("--video-password")
                    masked[idx + 1] = "***"
                except (ValueError, IndexError):
                    pass
                self._log(f"[调试] yt-dlp 命令: {' '.join(masked)}", "info")
            self._remember_ytdlp_command(cmd)
            proc = (self._spawn(cmd, download_lease=interrupted_job.lease)
                    if interrupted_job else self._spawn(cmd))
            if not self._download_manager.publish_process(handle, proc):
                self.kill_process_tree(proc)
                return
            line_q, read_done = self._start_reader(proc)
            download_progress = _DownloadProgress()
            ffmpeg_size = ""
            ffmpeg_speed = ""
            password_required = False
            password_retry = False
            init_fragment_error = False
            tc_m3u8_400 = False
            tc_access_error = False
            tc_cookie_error = False
            parallel_plugin_error = False
            while not read_done.is_set() or not line_q.empty():
                if handle.cancel_event.is_set():
                    break
                try:
                    line = line_q.get(timeout=0.5)
                except queue.Empty:
                    continue
                line = line.strip()
                if not line:
                    continue
                if interrupted_job and line.startswith("__VD_FINAL_PATH__"):
                    try:
                        path = json.loads(line.removeprefix("__VD_FINAL_PATH__"))
                    except ValueError:
                        continue
                    if isinstance(path, str):
                        candidate = Path(path)
                        if (candidate.is_absolute() and candidate.is_file()
                                and candidate.is_relative_to(interrupted_job.cache_root.parent)
                                and not candidate.is_relative_to(interrupted_job.cache_root)):
                            final_path = path
                    continue
                if interrupted_job and "does not pass filter" in line and LIVE_FILTER in line:
                    live_filtered = True

                archived_id = archived_video_id(line)
                if archived_id:
                    archived_ids.add(archived_id)

                parallel_plugin_error = parallel_plugin_error or self._is_twitcasting_parallel_plugin_error(line)
                is_error = "ERROR" in line or parallel_plugin_error
                is_warning = "WARNING" in line
                # 密码保护期：yt-dlp 提示需要 --video-password 时，标记以便结束后弹窗索取密码。
                # 仅 TwitCasting 使用 --video-password，限定平台避免其他平台的假阳性。
                if is_error and "--video-password" in line and effective_platform == "TwitCasting":
                    password_required = True
                # TwitCasting 密码错误时 yt-dlp 不报密码错误，而是报格式不可用。
                # 标记为 password_retry 以便显示不同的提示文案。
                # 限定 TwitCasting 平台，避免其他平台因格式不匹配误触发密码弹窗。
                if is_error and "format is not available" in line.lower() and effective_platform == "TwitCasting":
                    password_retry = True
                # TwitCasting fMP4 播放列表含多个初始化片段时原生下载器会失败，
                # 标记后改用 FFmpeg 下载 m3u8 重试。
                if is_error and "Initialization fragment found after media fragments" in line and effective_platform == "TwitCasting":
                    init_fragment_error = True
                if is_error and effective_platform == "TwitCasting":
                    tc_m3u8_400 = tc_m3u8_400 or self._is_twitcasting_m3u8_400(line)
                    tc_access_error = tc_access_error or self._is_twitcasting_access_error(line)
                    tc_cookie_error = tc_cookie_error or self._is_browser_cookie_error(line)
                has_pct = bool(re.search(r"\d+(?:\.\d+)?%", line))
                has_ffmpeg_progress = bool(
                    re.search(r"(?:size|Lsize)=\s*\S+", line)
                    or re.search(r"frame=\s*\d+", line) and re.search(r"fps=", line)
                ) and any(value in line for value in ["time=", "bitrate=", "speed=", "fps="])
                is_keyword = any(kw in line for kw in [
                    "Destination:", "Merging formats", "Deleting original", "Extracting URL",
                    "Downloading webpage", "Connecting to WebSocket", "has already been recorded",
                    "video only", "audio only", "Resuming",
                    "Trying video password", "Downloading m3u8", "TwitCastingParallel",
                ])

                if is_error:
                    self._log(line, "error")
                elif is_warning:
                    self._log(line, "warn")
                elif not has_pct and not (has_ffmpeg_progress and not is_keyword):
                    if is_keyword and len(line) < 200:
                        self._log(line, "info")

                title_match = re.search(r"\[download\] Destination: (.+)", line)
                if not title_match:
                    title_match = re.search(r'\[Merger\] Merging formats into "(.+)"', line)
                if title_match:
                    raw_path = title_match.group(1).strip().strip('"')
                    # 合并输出行给出最终文件名，优先于分离流的中间文件，用于定位同名封面。
                    output_path = raw_path
                    video_title = os.path.basename(raw_path)
                    video_title = re.sub(r"\s*\[[a-zA-Z0-9_-]{6,}\]\.\w+$", "", video_title)

                # 文件名、合并路径及诊断文字中的百分号不是下载进度。
                progress_match = None if title_match or is_error or is_warning else re.search(
                    r"(\d+(?:\.\d+)?)%", line)
                if progress_match:
                    current_stage = self._media_stage_from_line(line, current_stage)
                    speed, eta = self._progress_metrics_from_line(line)
                    self._update_progress(
                        download_progress.update(
                            float(progress_match.group(1)) / 100, output_path, current_stage,
                            line=line, eta=eta),
                        speed=speed,
                        eta=eta,
                        stage=current_stage,
                    )
                elif has_ffmpeg_progress:
                    size_match = re.search(r"(?:size|Lsize)=\s*(\d+\.?\d*\s*[kKmMgG][bB]?|N/A)", line)
                    speed_match = re.search(r"speed=\s*(\d+\.?\d*x)", line)
                    fps_match = re.search(r"fps=\s*(\d+)", line)
                    bitrate_match = re.search(r"bitrate=\s*(\d+\.?\d*\s*kbits/s)", line)
                    if size_match and size_match.group(1) != "N/A":
                        ffmpeg_size = "已下载 " + size_match.group(1).replace(" ", "")
                    if speed_match:
                        ffmpeg_speed = speed_match.group(1).replace(" ", "")
                    elif fps_match:
                        ffmpeg_speed = f"{fps_match.group(1)} fps"
                    elif bitrate_match:
                        ffmpeg_speed = bitrate_match.group(1).replace(" ", "")
                    detail = " | ".join(part for part in [ffmpeg_size, ffmpeg_speed] if part)
                    status_text = "FFmpeg 下载中" + (f" - {detail}" if detail else "...")
                    self._update_progress(-1, status_text, speed=ffmpeg_speed, eta="", stage=current_stage)

            self._close_process(proc)
            self._download_manager.clear_process(handle, proc)
            rc = proc.returncode if proc.returncode is not None else -1
            if final_path:
                output_path = final_path
            if live_filtered and not output_path and rc == 0 and not handle.cancel_event.is_set():
                return "live_filtered"
            if archived_ids and not archive_retry and not self._download_manager.is_cancelled(handle):
                retry = (not (interrupted_job and interrupted_job.recovering)
                         and self._wait_for_archive_choice(handle, url, effective_platform, archived_ids))
                if self._download_manager.is_cancelled(handle):
                    return
                if retry:
                    forget_archived_videos(cmd, archived_ids, self._tool_dir)
                    self._log("[归档] 已清除本次命中的记录，重新下载并覆盖同名文件", "info")
                    self._run_single(
                        handle, redownload_command(cmd), url, effective_platform, is_live_download,
                        audio_mode, audio_fmt, verbose, subtitle_cmd,
                        tc_direct_tried, tc_firefox_tried, archive_retry=True,
                        interrupted_job=interrupted_job,
                    )
                    return
                if rc == 0 and not output_path:
                    self._record_archive_skip(url, video_title, effective_platform, stats)
                    update_stats()
                    return
            if handle.cancel_event.is_set():
                self._log("[停止] 下载已取消", "warn")
                self._update_progress(0, "已停止", "", "")
            elif rc == 0:
                if interrupted_job and final_path:
                    try:
                        interrupted_job.complete()
                    except OSError:
                        self._log("[未完成下载] 成品已保存，缓存暂未清理", "warn")
                # 模式 2（同时输出音频）：下载完成后用 ffmpeg 从合并文件提取音频
                audio_succeeded = audio_mode != "2"
                if audio_mode == "2" and output_path and os.path.isfile(output_path):
                    audio_succeeded = self._extract_audio_from_video(output_path, audio_fmt, handle=handle, overwrite=archive_retry)
                if handle.cancel_event.is_set():
                    self._log("[停止] 下载已取消", "warn")
                    self._update_progress(0, "已停止", "", "", stage="audio" if audio_mode == "2" else current_stage)
                    return
                if subtitle_cmd:
                    self._update_progress(1, "视频完成，正在下载字幕...", "", "", stage="subtitle")
                    self._run_subtitle_sidecar(handle, subtitle_cmd)
                    if handle.cancel_event.is_set():
                        self._log("[停止] 下载已取消", "warn")
                        self._update_progress(0, "已停止", "", "", stage="subtitle")
                        update_stats()
                        return
                if output_path and os.path.isfile(output_path):
                    self._remember_twitcasting_password(url, effective_platform, cmd)
                    self._remove_ytdl_sidecar(output_path)
                if not audio_succeeded:
                    stats["fail"] = 1
                    detail = "视频已保留" if output_path and os.path.isfile(output_path) else "未找到最终视频文件"
                    self._log(f"[音频提取] 失败，{detail}", "error")
                    self._update_progress(0, f"音频提取失败，{detail}", "", "", stage="audio")
                    self._add_history(url, video_title, effective_platform, "fail", output_path)
                    update_stats()
                    return
                stats["ok"] = 1
                self._log("[完成] 下载成功！", "success")
                self._update_progress(1, "下载完成", "", "")
                self._add_history(url, video_title, effective_platform, "success", output_path)
                update_stats()
            else:
                if (parallel_plugin_error and effective_platform == "TwitCasting"
                        and self._has_twitcasting_parallel(cmd)):
                    self._log("[TwitCasting] 并发插件不可用，改用 FFmpeg 重试一次", "warn")
                    self._run_single(
                        handle, self._without_twitcasting_parallel(cmd), url, effective_platform,
                        is_live_download, audio_mode, audio_fmt, verbose,
                        self._without_twitcasting_parallel(subtitle_cmd), tc_direct_tried,
                        tc_firefox_tried, archive_retry=archive_retry)
                    return
                if password_required or password_retry:
                    self._forget_twitcasting_password(url, effective_platform)
                recovery = self._twitcasting_recovery(
                    cmd,
                    m3u8_400=tc_m3u8_400,
                    access_error=tc_access_error,
                    direct_tried=tc_direct_tried,
                    firefox_tried=tc_firefox_tried,
                ) if effective_platform == "TwitCasting" else None
                if recovery:
                    retry_cmd, direct_tried, firefox_tried, mode = recovery
                    retry_subtitle_cmd = self._apply_twitcasting_recovery_state(
                        subtitle_cmd,
                        direct_tried=direct_tried,
                        firefox_tried=firefox_tried,
                    )
                    if mode == "direct":
                        self._log("[TwitCasting] m3u8 返回 400，改用直连重试一次", "warn")
                    else:
                        self._log("[TwitCasting] 播放列表访问失败，改用 Firefox 登录状态重试一次", "warn")
                    self._run_single(
                        handle,
                        retry_cmd,
                        url,
                        effective_platform,
                        is_live_download,
                        audio_mode,
                        audio_fmt,
                        verbose,
                        retry_subtitle_cmd,
                        direct_tried,
                        firefox_tried,
                        archive_retry=archive_retry,
                    )
                    return
                # TwitCasting 多初始化片段：原生下载器失败，改用 FFmpeg 重试一次。
                if init_fragment_error and effective_platform == "TwitCasting" and "--downloader" not in cmd:
                    self._log(f"[{effective_platform}] 检测到多初始化片段，改用 FFmpeg 下载器重试", "warn")
                    self._run_single(
                        handle,
                        self._with_ffmpeg_downloader(cmd),
                        url,
                        effective_platform,
                        is_live_download,
                        audio_mode,
                        audio_fmt,
                        verbose,
                        subtitle_cmd,
                        tc_direct_tried,
                        tc_firefox_tried,
                        archive_retry=archive_retry,
                    )
                    return
                if effective_platform == "TwitCasting":
                    self._log_twitcasting_failure_guidance(
                        m3u8_400=tc_m3u8_400,
                        access_error=tc_access_error,
                        cookie_error=tc_cookie_error,
                    )
                if (password_required or password_retry) and self._on_finished is not None:
                    if self._password_attempts < 2:
                        self._password_attempts += 1
                        pw = self._wait_for_password(
                            url, effective_platform, reason="retry" if password_retry else "missing",
                            handle=handle,
                        )
                        if self._download_manager.is_cancelled(handle):
                            return
                        if pw:
                            retry_cmd = list(cmd)
                            if "--video-password" in retry_cmd:
                                index = retry_cmd.index("--video-password")
                                del retry_cmd[index:index + 2]
                            retry_cmd[1:1] = ["--video-password", pw]
                            self._run_single(
                                handle, retry_cmd, url, effective_platform, is_live_download,
                                audio_mode, audio_fmt, True, subtitle_cmd,
                                tc_direct_tried, tc_firefox_tried, archive_retry,
                            )
                            return
                stats["fail"] = 1
                self._log(f"[错误] 下载结束，退出码: {rc}", "error")
                self._update_progress(0, f"失败 (退出码 {rc})", "", "")
                self._add_history(url, video_title, effective_platform, "fail")
                update_stats()
                # 密码保护/会员限定内容：通知前端弹窗索取密码后重试本条下载。
                if (password_required or password_retry) and self._on_finished is None:
                    if password_retry:
                        self._log(f"[{effective_platform}] 下载失败，密码可能不正确，请重新输入密码", "warn")
                    else:
                        self._log(f"[{effective_platform}] 该内容受密码保护，请输入密码后重试", "warn")
                    self._emit_event("password_required", {
                        "url": url,
                        "platform": effective_platform,
                        "reason": "retry" if password_retry else "missing",
                    })
        except Exception as exc:
            stats["fail"] = 1
            self._log(f"[异常] {exc}", "error")
            self._update_progress(0, "异常终止", "", "")
            try:
                self._add_history(url, video_title, effective_platform, "fail")
            except Exception:
                pass
            update_stats()
            self.kill_process_tree(proc)
        finally:
            if interrupted_job is None:
                self._finish(handle, proc)

    def _run_live(self, handle, cmd, url, platform):
        self._app_state.download_thread_context.task_id = handle.generation
        self._remember_ytdlp_command(cmd)
        config = self._live_config or self._app_state.config_snapshot()
        audio_only = config.get("_bilibili_audio_only") is True
        runner = LiveRunner(
            self._paths, self._exe_suffix, log=self._log,
            progress=(lambda percent, status: self._update_progress(percent, status, stage="audio"))
                     if audio_only else self._update_progress,
            publish_process=lambda proc: self._download_manager.publish_process(handle, proc),
            clear_process=lambda proc: self._download_manager.clear_process(handle, proc),
            force_kill=self.kill_process_tree, emit_event=self._emit_event)
        self._live_runner = runner
        self._live_finished.clear()
        try:
            direct_tried = firefox_tried = ffmpeg_tried = plugin_tried = False
            password_attempts = 0
            while True:
                self._remember_ytdlp_command(cmd)
                result = runner.run(cmd, url=url, platform=platform,
                                    mode=self._effective_live_mode or "live_edge",
                                    config=config,
                                    cancel=handle.cancel_event)
                if (platform != "TwitCasting" or result["status"] != "fail" or result.get("output")
                        or handle.cancel_event.is_set()):
                    break
                lines = result.get("error_lines", [])
                if not plugin_tried and any(self._is_twitcasting_parallel_plugin_error(line) for line in lines):
                    plugin_tried = True
                    cmd = self._without_twitcasting_parallel(cmd)
                    continue
                recovery = self._twitcasting_recovery(
                    cmd, m3u8_400=any(self._is_twitcasting_m3u8_400(line) for line in lines),
                    access_error=any(self._is_twitcasting_access_error(line) for line in lines),
                    direct_tried=direct_tried, firefox_tried=firefox_tried)
                if recovery:
                    cmd, direct_tried, firefox_tried, strategy = recovery
                    self._log(f"[TwitCasting 直播] 启动前恢复：{strategy}", "warn")
                    continue
                if not ffmpeg_tried and any("Initialization fragment found after media fragments" in line for line in lines):
                    ffmpeg_tried = True
                    cmd = self._with_ffmpeg_downloader(cmd)
                    continue
                password_required = any("--video-password" in line for line in lines)
                password_retry = any("format is not available" in line.lower() for line in lines)
                if not (password_required or password_retry):
                    break
                self._forget_twitcasting_password(url, platform, self._live_config)
                if self._on_finished is None:
                    self._emit_event("password_required", {"url": url, "platform": platform,
                                                          "reason": "retry" if password_retry else "missing"})
                    break
                if password_attempts >= 2:
                    break
                password_attempts += 1
                password = self._wait_for_password(url, platform, reason="retry" if password_retry else "missing", handle=handle)
                if not password or handle.cancel_event.is_set():
                    break
                cmd = self._replace_pair_options(cmd, {"--video-password"}, ["--video-password", password])
            labels = {"success": "直播录制完成（文件验证通过）", "stopped": "已停止（已收尾）",
                      "timeout": "已到录制时限（已收尾）", "gaps": "录制有缺口，请查看完整性报告",
                      "earliest": "已录制平台最早可用内容，请查看报告", "fail": "直播录制失败，请查看报告"}
            status = result["status"]
            verified_media = status == 'success' or (status in {'stopped', 'timeout', 'gaps', 'earliest'} and
                result.get('conclusion') in {'complete', 'gaps', 'from_earliest_available'})
            if verified_media and result.get("output") and Path(result["output"]).is_file():
                self._remember_twitcasting_password(url, platform, cmd, self._live_config)
                self._remove_ytdl_sidecar(result["output"])
            self._update_progress(1 if status == "success" else 0, labels[status], "", "",
                                  **({"stage": "audio"} if audio_only else {}))
            self._log(f"[直播] {labels[status]}；报告：{result['report']}", "success" if status == "success" else "warn")
            stats = self._app_state.batch_stats
            if status == "success":
                stats["ok"] = stats.get("ok", 0) + 1
            elif status not in {"stopped", "timeout", "earliest"}:
                stats["fail"] = stats.get("fail", 0) + 1
            self._add_history(url, result["title"], platform, status, result["output"])
            self._app_state.publish({"type": "stats", "data": dict(stats)})
            return result
        finally:
            self._live_runner = None
            self._live_finished.set()

    def wait_for_live_finalization(self, timeout=45):
        return self._live_finished.wait(timeout)

    def batch_download(self, urls, bili_parts_map=None, custom_args=None, live_mode=None):
        urls = [url for raw_url in urls if (url := clean_url(raw_url))]
        if not urls:
            return {"error": "没有有效的视频链接"}
        missing = self._missing_dependency()
        if missing:
            return {"error": f"缺少依赖: {missing}"}
        config_snapshot = self._app_state.config_snapshot()
        requested_live_mode = live_mode
        custom_args_error = self._validate_custom_args(config_snapshot, custom_args)
        if custom_args_error:
            return {"error": custom_args_error}
        effective_platforms = {
            detect_platform(url) or config_snapshot["PLATFORM"] for url in urls
        }
        handle = self._download_manager.begin("batch")
        if handle is None:
            return {"error": "已有下载任务在运行"}
        self._cancel_idle_timer()
        self._broadcast_download_state()
        stats = self._app_state.batch_stats
        stats.clear()
        audio_mode = config_snapshot.get("AUDIO_MODE", "0")
        audio_fmt = config_snapshot.get("AUDIO_FORMAT", "mp3")
        stats.update({"ok": 0, "fail": 0, "total": len(urls), "current": 0})
        self._app_state.publish({"type": "stats", "data": dict(stats)})
        self._update_progress(0, "正在准备批量下载...")
        try:
            threading.Thread(
                target=self._prepare_download,
                args=(handle, config_snapshot, effective_platforms, self._run_batch,
                      (urls, config_snapshot, stats, bili_parts_map or {}, audio_mode, audio_fmt, custom_args,
                       requested_live_mode)),
                daemon=True,
            ).start()
        except Exception as exc:
            self._download_manager.finish(handle)
            self._broadcast_download_state()
            self._start_idle_timer()
            return {"error": f"下载线程启动失败: {exc}"}
        return {"ok": True, "total": len(urls)}

    def _run_batch(self, handle, urls, config_snapshot, stats, bili_parts_map=None, audio_mode="0", audio_fmt="mp3", custom_args=None, requested_live_mode="auto", po_token_base_url=None):
        # 批量统计与进度共用任务代际，避免停止后迟到事件污染下一任务。
        self._app_state.download_thread_context.task_id = handle.generation
        stopped = False
        # 只在本次批量任务的内存中保存最近一次有效的 TwitCasting 密码。
        # 不写回配置，也不会跨任务保留。
        last_tc_password = None

        def update_stats():
            if getattr(self._app_state.download_thread_context, "task_id", handle.generation) != self._download_manager.snapshot()["generation"]:
                return
            self._app_state.publish({"type": "stats", "data": dict(stats)})

        try:
            self._log(f"[批量下载] 开始，共 {len(urls)} 个链接", "info")
            update_stats()
            for index, url in enumerate(urls, 1):
                if handle.cancel_event.is_set():
                    stopped = True
                    self._log("[批量下载] 已停止", "warn")
                    break
                stats["current"] = index
                update_stats()
                detected = detect_platform(url)
                effective_platform = detected if detected else config_snapshot["PLATFORM"]
                if detected:
                    self._log(f"[{index}/{len(urls)}] [自动识别] {detected}", "info")
                else:
                    self._log(f"[{index}/{len(urls)}] 未识别平台，使用: {config_snapshot['PLATFORM']}", "warn")
                self._log(f"[{index}/{len(urls)}] 下载: {url}", "info")
                requested_for_url = requested_live_mode
                if requested_for_url is None:
                    requested_for_url = resolve_platform_mode(
                        effective_platform,
                        config_snapshot.get("LIVE_MODE", "auto"),
                        config_snapshot.get("LIVE_PLATFORM_MODES", "{}"),
                    )
                try:
                    live_decision = decide_live(
                        effective_platform,
                        requested_for_url,
                        is_live_url(url, detected),
                    )
                except LiveModeError as exc:
                    self._log(f"[{index}/{len(urls)}] 直播模式不可用: {exc}", "error")
                    stats["fail"] += 1
                    update_stats()
                    continue
                is_live_for_url = live_decision.is_live
                live_mode_for_url = live_decision.mode.value if live_decision.is_live else None
                if live_decision.is_live:
                    self._log(
                        f"[{index}/{len(urls)}] [直播] 模式: {live_mode_for_url}",
                        "info",
                    )
                current_stage = "audio" if audio_mode == "3" else "video"
                self._update_progress(
                    0,
                    f"批量下载 {index}/{len(urls)}",
                    stage=current_stage,
                )
                bili_parts_for_url = (bili_parts_map or {}).get(url)

                # 密码重试循环（最多 2 次额外尝试）
                tc_password = (self._saved_twitcasting_password(url, effective_platform, config_snapshot)
                               or last_tc_password) if effective_platform == "TwitCasting" else None
                if tc_password:
                    self._log(f"[{effective_platform}] 自动尝试上一个已输入的密码", "info")
                max_password_attempts = 3  # 初始 + 2 次重试
                pw_attempt = 0
                url_done = False
                # TwitCasting fMP4 多初始化片段时切换到 FFmpeg 下载 m3u8 的标记。
                use_ffmpeg_for_hls = False
                parallel_plugin_tried = False
                tc_direct_tried = False
                tc_firefox_tried = False
                archive_retry = False

                while pw_attempt < max_password_attempts and not url_done:
                    if handle.cancel_event.is_set():
                        stopped = True
                        break
                    proc = None
                    output_path = ""
                    password_required = False
                    password_retry = False
                    init_fragment_error = False
                    tc_m3u8_400 = False
                    tc_access_error = False
                    tc_cookie_error = False
                    parallel_plugin_error = False
                    archived_ids = set()
                    try:
                        cmd_config = dict(config_snapshot)
                        # 避免基础配置中的旧密码绕过本次任务的失效处理。
                        cmd_config.pop("TC_PASSWORD", None)
                        if effective_platform == "TwitCasting" and tc_password:
                            cmd_config["TC_PASSWORD"] = tc_password
                        build_kwargs = {
                            "is_live": is_live_for_url,
                            "live_mode": live_mode_for_url,
                            "platform_override": effective_platform,
                            "config_override": cmd_config,
                            "bili_parts": bili_parts_for_url,
                            "use_ffmpeg_for_hls": use_ffmpeg_for_hls,
                            "include_subtitles": False,
                        }
                        if custom_args:
                            build_kwargs["custom_args"] = custom_args
                        if effective_platform == "YouTube" and po_token_base_url:
                            build_kwargs["po_token_base_url"] = po_token_base_url
                        cmd = self._build_command(url, **build_kwargs)
                        if tc_direct_tried:
                            cmd = self._with_direct_connection(cmd)
                        if tc_firefox_tried:
                            cmd = self._with_firefox_cookies(cmd)
                        if archive_retry:
                            cmd = redownload_command(cmd)
                        subtitle_cmd = None
                        if cmd_config.get("DOWNLOAD_SUBTITLES", 0):
                            subtitle_kwargs = {
                                "is_live": is_live_for_url,
                                "live_mode": live_mode_for_url,
                                "platform_override": effective_platform,
                                "config_override": cmd_config,
                                "bili_parts": bili_parts_for_url,
                                "subtitle_only": True,
                            }
                            if custom_args:
                                subtitle_kwargs["custom_args"] = custom_args
                            if effective_platform == "YouTube" and po_token_base_url:
                                subtitle_kwargs["po_token_base_url"] = po_token_base_url
                            subtitle_cmd = self._build_command(url, **subtitle_kwargs)
                            subtitle_cmd = self._apply_twitcasting_recovery_state(
                                subtitle_cmd,
                                direct_tried=tc_direct_tried,
                                firefox_tried=tc_firefox_tried,
                            )
                        if parallel_plugin_tried:
                            cmd = self._without_twitcasting_parallel(cmd)
                            subtitle_cmd = self._without_twitcasting_parallel(subtitle_cmd)
                        if is_live_for_url:
                            self._live_config = dict(cmd_config, _custom_live_args=custom_args or "")
                            self._effective_live_mode = live_mode_for_url
                            self._run_live(handle, cmd, url, effective_platform)
                            url_done = True
                            continue
                        self._remember_ytdlp_command(cmd)
                        proc = self._spawn(cmd)
                        if not self._download_manager.publish_process(handle, proc):
                            stopped = True
                            self.kill_process_tree(proc)
                            break
                        line_q, read_done = self._start_reader(proc)
                        download_progress = _DownloadProgress()
                        # 点播字节量日志按时间节流；直播时限和心跳由 LiveRunner 处理。
                        batch_size = ""
                        batch_speed = ""
                        byte_log_start = time.time()
                        while not read_done.is_set() or not line_q.empty():
                            if handle.cancel_event.is_set():
                                break
                            try:
                                line = line_q.get(timeout=0.5).strip()
                            except queue.Empty:
                                continue
                            if not line:
                                continue
                            archived_id = archived_video_id(line)
                            if archived_id:
                                archived_ids.add(archived_id)
                            # === 日志输出（保持用户可见） ===
                            parallel_plugin_error = parallel_plugin_error or self._is_twitcasting_parallel_plugin_error(line)
                            is_error = "ERROR" in line or parallel_plugin_error
                            if is_error:
                                self._log(f"  {line}", "error")
                                if "--video-password" in line and effective_platform == "TwitCasting":
                                    password_required = True
                                if "format is not available" in line.lower() and effective_platform == "TwitCasting":
                                    password_retry = True
                                if "Initialization fragment found after media fragments" in line and effective_platform == "TwitCasting":
                                    init_fragment_error = True
                                if effective_platform == "TwitCasting":
                                    tc_m3u8_400 = tc_m3u8_400 or self._is_twitcasting_m3u8_400(line)
                                    tc_access_error = tc_access_error or self._is_twitcasting_access_error(line)
                                    tc_cookie_error = tc_cookie_error or self._is_browser_cookie_error(line)
                            elif "WARNING" in line:
                                self._log(f"  {line}", "warn")
                            else:
                                # 友好的信息日志：关键词行 + 分片/进度信息
                                is_keyword = any(kw in line for kw in [
                                    "Destination:", "Downloading webpage", "Extracting URL",
                                    "Connecting to WebSocket", "Downloading m3u8",
                                    "has already been recorded",
                                ])
                                is_fragment = "fragment" in line.lower()
                                has_size = re.search(r"\d+\.?\d*\s*[KMG]iB", line)
                                if is_keyword and len(line) < 200:
                                    self._log(f"  {line}", "info")
                                elif is_fragment:
                                    # 分片下载进度：每 10 个分片或首个分片记录一次
                                    frag_match = re.search(r"fragment\s+(\d+)", line, re.IGNORECASE)
                                    if frag_match:
                                        frag_num = int(frag_match.group(1))
                                        if frag_num <= 1 or frag_num % 10 == 0:
                                            self._log(f"  {line}", "info")
                                elif has_size and not line.startswith("[download] "):
                                    # 字节量进度（如 "123.45MiB at 2.34MiB/s"）
                                    size_match = re.search(r"(\d+\.?\d*\s*[KMG]iB)", line)
                                    speed_match = re.search(r"(\d+\.?\d*\s*[KMG]iB/s)", line)
                                    if size_match:
                                        batch_size = "已下载 " + size_match.group(1).replace(" ", "")
                                    if speed_match:
                                        batch_speed = speed_match.group(1).replace(" ", "")
                                    # 每 30 秒记一次数据量日志
                                    elapsed = int(time.time() - byte_log_start)
                                    if elapsed > 0 and elapsed % 30 == 0:
                                        self._log(f"  {batch_size} | {batch_speed}", "info")
                            # === 进度更新 ===
                            path_match = re.search(r"\[download\] Destination: (.+)", line) \
                                or re.search(r'\[Merger\] Merging formats into "(.+)"', line)
                            if path_match:
                                output_path = path_match.group(1).strip().strip('"')
                                self._log(f"  → {os.path.basename(output_path)}", "info")
                            progress_match = None if path_match or is_error or "WARNING" in line else re.search(
                                r"(\d+(?:\.\d+)?)%", line)
                            ffmpeg_progress = (
                                use_ffmpeg_for_hls
                                and any(value in line for value in ["time=", "bitrate=", "speed=", "fps="])
                                and bool(re.search(r"(?:size|Lsize)=\s*\S+|frame=\s*\d+", line))
                            )
                            if progress_match:
                                # 批量统计由下方计数器单独展示；主进度条只反映
                                # 当前这一条视频/音频流，切到下一条时从 0 重新开始。
                                current_stage = self._media_stage_from_line(line, current_stage)
                                speed, eta = self._progress_metrics_from_line(line)
                                current_progress = download_progress.update(
                                    float(progress_match.group(1)) / 100, output_path, current_stage,
                                    line=line, eta=eta)
                                self._update_progress(current_progress, f"批量下载 {index}/{len(urls)}",
                                    speed=speed,
                                    eta=eta,
                                    stage=current_stage)
                            elif ffmpeg_progress:
                                speed_match = re.search(r"speed=\s*(\d+\.?\d*x)", line)
                                speed = speed_match.group(1) if speed_match else ""
                                self._update_progress(
                                    -1,
                                    f"批量下载 {index}/{len(urls)} · FFmpeg 下载中",
                                    speed=speed,
                                    eta="",
                                    stage=current_stage,
                                )
                        self._close_process(proc)
                        self._download_manager.clear_process(handle, proc)
                        if handle.cancel_event.is_set():
                            stopped = True
                            self._log(f"[{index}/{len(urls)}] ✗ 已取消", "warn")
                            update_stats()
                            break
                        rc = proc.returncode if proc.returncode is not None else -1
                        if archived_ids and not archive_retry:
                            retry = self._wait_for_archive_choice(handle, url, effective_platform, archived_ids)
                            if self._download_manager.is_cancelled(handle):
                                stopped = True
                                break
                            if retry:
                                forget_archived_videos(cmd, archived_ids, self._tool_dir)
                                self._log(f"[{index}/{len(urls)}] [归档] 重新下载命中的视频，覆盖同名文件", "info")
                                archive_retry = True
                                continue
                            if rc == 0 and not output_path:
                                self._record_archive_skip(url, "", effective_platform, stats)
                                url_done = True
                                update_stats()
                                continue
                        if rc == 0:
                            audio_succeeded = audio_mode != "2"
                            if audio_mode == "2" and output_path and os.path.isfile(output_path):
                                audio_succeeded = self._extract_audio_from_video(
                                    output_path,
                                    audio_fmt,
                                    handle=handle,
                                    status=f"批量下载 {index}/{len(urls)} · 正在提取音频",
                                    overwrite=archive_retry,
                                )
                            if handle.cancel_event.is_set():
                                stopped = True
                                self._log(f"[{index}/{len(urls)}] ✗ 已取消", "warn")
                                break
                            if subtitle_cmd:
                                self._update_progress(1, f"批量下载 {index}/{len(urls)} · 正在下载字幕", stage="subtitle")
                                self._run_subtitle_sidecar(handle, subtitle_cmd, prefix=f"[{index}/{len(urls)}] ")
                                if handle.cancel_event.is_set():
                                    stopped = True
                                    self._log(f"[{index}/{len(urls)}] ✗ 已取消", "warn")
                                    break
                            if output_path and os.path.isfile(output_path):
                                self._remember_twitcasting_password(url, effective_platform, cmd, config_snapshot)
                                self._remove_ytdl_sidecar(output_path)
                            if not audio_succeeded:
                                stats["fail"] += 1
                                detail = "视频已保留" if output_path and os.path.isfile(output_path) else "未找到最终视频文件"
                                self._log(f"[{index}/{len(urls)}] ✗ 音频提取失败，{detail}", "error")
                                self._add_history(url, "", effective_platform, "fail", output_path)
                                url_done = True
                                update_stats()
                                continue
                            stats["ok"] += 1
                            self._log(f"[{index}/{len(urls)}] ✓ 完成", "success")
                            self._add_history(url, "", effective_platform, "success", output_path)
                            url_done = True
                        else:
                            if (parallel_plugin_error and effective_platform == "TwitCasting"
                                    and not parallel_plugin_tried and self._has_twitcasting_parallel(cmd)):
                                parallel_plugin_tried = True
                                self._log("[TwitCasting] 并发插件不可用，改用 FFmpeg 重试一次", "warn")
                                continue
                            recovery = self._twitcasting_recovery(
                                cmd,
                                m3u8_400=tc_m3u8_400,
                                access_error=tc_access_error,
                                direct_tried=tc_direct_tried,
                                firefox_tried=tc_firefox_tried,
                            ) if effective_platform == "TwitCasting" else None
                            if recovery:
                                _, tc_direct_tried, tc_firefox_tried, mode = recovery
                                if mode == "direct":
                                    self._log("[TwitCasting] m3u8 返回 400，改用直连重试一次", "warn")
                                else:
                                    self._log("[TwitCasting] 播放列表访问失败，改用 Firefox 登录状态重试一次", "warn")
                                continue
                            # TwitCasting fMP4 播放列表含多个初始化片段：原生下载器
                            # 失败，切换 FFmpeg 下载 m3u8 后重试一次（不消耗密码重试次数）。
                            if init_fragment_error and effective_platform == "TwitCasting" and not use_ffmpeg_for_hls:
                                use_ffmpeg_for_hls = True
                                self._log(f"[{effective_platform}] 检测到多初始化片段，改用 FFmpeg 下载器重试", "warn")
                                continue
                            # TwitCasting 密码保护：阻塞等待密码后重试
                            if (password_required or password_retry) and effective_platform == "TwitCasting":
                                self._forget_twitcasting_password(url, effective_platform, config_snapshot)
                                pw_attempt += 1
                                if pw_attempt < max_password_attempts:
                                    reused_password_failed = bool(tc_password)
                                    if reused_password_failed:
                                        # 上一个链接的密码不适用于当前链接，失效后不得继续传播。
                                        last_tc_password = None
                                        tc_password = None
                                        self._log(
                                            f"[{effective_platform}] 上一个密码不适用于此链接，等待输入新密码... "
                                            f"({pw_attempt}/{max_password_attempts - 1})",
                                            "warn",
                                        )
                                    else:
                                        self._log(
                                            f"[{effective_platform}] 需要密码，等待用户输入... "
                                            f"({pw_attempt}/{max_password_attempts - 1})",
                                            "warn",
                                        )
                                    reason = "retry" if password_retry or reused_password_failed else "missing"
                                    pw = self._wait_for_password(
                                        url,
                                        effective_platform,
                                        reason=reason,
                                        handle=handle,
                                    )
                                    if pw:
                                        tc_password = pw
                                        last_tc_password = pw
                                        continue  # 用新密码重试
                                # 超时或达到最大重试次数
                                stats["fail"] += 1
                                self._log(f"[{index}/{len(urls)}] ✗ 失败 (密码错误或超时)", "error")
                                self._add_history(url, "", effective_platform, "fail")
                                url_done = True
                            else:
                                if effective_platform == "TwitCasting":
                                    self._log_twitcasting_failure_guidance(
                                        m3u8_400=tc_m3u8_400,
                                        access_error=tc_access_error,
                                        cookie_error=tc_cookie_error,
                                    )
                                stats["fail"] += 1
                                self._log(f"[{index}/{len(urls)}] ✗ 失败 (退出码 {rc})", "error")
                                self._add_history(url, "", effective_platform, "fail")
                                url_done = True
                        update_stats()
                    except Exception as exc:
                        stats["fail"] += 1
                        self._log(f"[{index}/{len(urls)}] ✗ 异常: {exc}", "error")
                        try:
                            self._add_history(url, "", effective_platform, "fail")
                        except Exception:
                            pass
                        update_stats()
                        if proc is not None:
                            self.kill_process_tree(proc)
                        self._download_manager.clear_process(handle, proc)
                        url_done = True
                if stopped:
                    break
            if stopped:
                self._log("[批量下载] 已停止", "warn")
                self._update_progress(0, "已停止")
            else:
                skipped = stats.get("skipped", 0)
                self._log(f"[批量下载] 完成: 成功{stats['ok']} 失败{stats['fail']} 跳过{skipped} 总计{stats['total']}", "success")
                status = f"批量下载完成 (成功{stats['ok']}，失败{stats['fail']}，跳过{skipped})"
                self._update_progress(1, status)
            update_stats()
        except Exception as exc:
            self._log(f"[批量下载] 异常: {exc}", "error")
            self._update_progress(0, "异常终止")
        finally:
            self._finish(handle, None)

    def stop_download(self):
        ticket = self._download_manager.request_stop()
        if not ticket.active:
            return {"ok": True, "stopping": False}
        # 密码输入等待没有子进程可杀，必须主动唤醒，否则批量线程会卡到 120 秒超时。
        with self._password_lock:
            if self._waiting_for_password:
                self._password_value = None
                self._password_event.set()
        self._update_progress(0, "正在停止...", "", "")
        if self._live_runner is not None or self._withny_live_active:
            # The worker retains its slot through Ctrl+C, file closure and ffprobe.
            # Never release it early or another task can collide with finalization.
            self._broadcast_download_state()
            return {"ok": True, "stopping": True, "stopped": False}
        if ticket.process is not None:
            self.kill_process_tree(ticket.process)
            self._log("[停止] 下载进程已终止", "warn")
        else:
            self._log("[停止] 下载任务已取消", "warn")
        # 进程终止后立即释放任务槽位。旧线程仍会在后台做极短的清理，
        # 但代际检查会阻止它覆盖随后启动的新任务。
        stopped = self._download_manager.complete_stop(ticket.generation)
        if stopped:
            self._update_progress(0, "已停止", "", "")
        self._broadcast_download_state()
        return {"ok": True, "stopping": not stopped, "stopped": stopped}

    def kill_process_tree(self, process):
        if process is None:
            return True
        try:
            if process.poll() is None:
                if os.name == "nt":
                    startupinfo, creationflags = _win_startup_info()
                    try:
                        # 下载器没有需要保存的交互状态，直接强制结束整棵进程树。
                        # 原先先温和等待再强制终止，最坏会额外阻塞十余秒。
                        result = subprocess.run(
                            ["taskkill", "/F", "/T", "/PID", str(process.pid)],
                            capture_output=True,
                            timeout=1,
                            startupinfo=startupinfo,
                            creationflags=creationflags,
                        )
                        tree_stopped = result.returncode == 0
                    except (OSError, subprocess.TimeoutExpired):
                        tree_stopped = False
                    if not tree_stopped:
                        try:
                            terminate_download_children(process.pid)
                        except OSError:
                            pass
                    try:
                        process.wait(timeout=0.25)
                    except Exception:
                        pass
                if process.poll() is None:
                    try:
                        process.kill()
                        process.wait(timeout=0.25)
                    except Exception:
                        pass
        except Exception:
            pass
        self._close_unowned_pipe(process)
        try:
            return process.poll() is not None
        except Exception:
            return False

    def _missing_dependency(self, platform=None, config=None, is_live=False):
        """检查必需的依赖可执行文件是否存在。

        基础依赖（yt-dlp、ffmpeg、ffprobe）始终检查。
        """
        dependencies = ("ffmpeg", "ffprobe") if (is_live and config and
                                                 config.get("_bilibili_audio_only") is True) else (
            "yt-dlp", "ffmpeg", "ffprobe")
        for dependency in dependencies:
            filename = f"{dependency}{self._exe_suffix}"
            if not self._paths.executable(dependency, self._exe_suffix).exists():
                return filename
        return None

    def _subprocess_env(self, cmd):
        env = self._paths.subprocess_env()
        # yt-dlp 的 --proxy "" 只约束自身网络层。外部 FFmpeg 仍会继承
        # HTTP_PROXY/HTTPS_PROXY 等环境变量，因此在显式直连时一并清除，保证
        # 页面、m3u8 与媒体分片使用同一网络路径。
        proxy_found, proxy_value = self._option_value(cmd, "--proxy")
        if proxy_found and not proxy_value:
            for key in list(env):
                if key.lower() in _PROXY_ENV_NAMES:
                    env.pop(key, None)
        env.update({"PYTHONUTF8": "1", "PYTHONIOENCODING": "utf-8", "PYTHONUNBUFFERED": "1", "NO_COLOR": "1"})
        return env

    def _spawn(self, cmd, cwd=None, download_lease=None):
        startupinfo, creationflags = _win_startup_info()
        options = (download_lease.popen_options(startupinfo) if download_lease is not None
                   else nullcontext({"startupinfo": startupinfo}))
        with options as popen_options:
            return subprocess.Popen(
                cmd, cwd=cwd or self._tool_dir, env=self._subprocess_env(cmd),
                stdout=subprocess.PIPE, stderr=subprocess.STDOUT, bufsize=0,
                creationflags=creationflags, **popen_options,
            )

    def _start_reader(self, process):
        # 独立读线程持续排空子进程管道，避免主线程处理日志时令子进程写端阻塞。
        line_q = queue.Queue(maxsize=1024)
        read_done = threading.Event()
        command = getattr(process, 'args', None)
        is_rplay = isinstance(command, (list, tuple)) and any(
            isinstance(value, str) and detect_platform(value) == 'Rplay' for value in command)

        def enqueue(line):
            if is_rplay:
                from video_downloader.platforms.rplay import sanitize_output
                line = sanitize_output(line)
            try:
                line_q.put_nowait(line)
            except queue.Full:
                # 消费端落后时保留最新输出，限制高频进度日志的内存占用。
                try:
                    line_q.get_nowait()
                    line_q.put_nowait(line)
                except queue.Empty:
                    pass

        def read_output():
            buffer = bytearray()
            pending_cr = False  # 上个字节是 \r，等下一个 \n 合并为 \r\n
            while True:
                try:
                    chunk = os.read(process.stdout.fileno(), 4096)
                except Exception:
                    chunk = None
                if not chunk:
                    if buffer:
                        try:
                            enqueue(safe_decode(buffer))
                        except Exception:
                            pass
                    break
                for i, value in enumerate(chunk):
                    if value == 0x0A:          # LF
                        if pending_cr:          # 前一个是 \r → \r\n 合并为一次 flush
                            pending_cr = False
                        if buffer:
                            try:
                                enqueue(safe_decode(buffer))
                            except Exception:
                                pass
                            buffer = bytearray()
                    elif value == 0x0D:         # CR — 等下一个字节判断
                        pending_cr = True
                        if i + 1 < len(chunk) and chunk[i + 1] == 0x0A:
                            pass               # 下个字节是 LF，一起 flush
                        else:
                            # 孤立的 \r（老 Mac 格式），当作换行处理
                            if buffer:
                                try:
                                    enqueue(safe_decode(buffer))
                                except Exception:
                                    pass
                                buffer = bytearray()
                            pending_cr = False
                    else:
                        if pending_cr:
                            # 前一个是 \r 但下一个不是 \n，先 flush 再追加
                            pending_cr = False
                        buffer.append(value)
            try:
                process.stdout.close()
            finally:
                read_done.set()

        process._vd_pipe_owned_by_reader = True
        try:
            threading.Thread(target=read_output, daemon=True).start()
        except Exception:
            process._vd_pipe_owned_by_reader = False
            raise
        return line_q, read_done

    @staticmethod
    def _close_unowned_pipe(process):
        # On Windows close() can block behind the reader's concurrent os.read
        # if a descendant still holds the write end. Its reader closes the pipe.
        if getattr(process, "_vd_pipe_owned_by_reader", False) is True:
            return
        try:
            if process.stdout:
                process.stdout.close()
        except Exception:
            pass

    @staticmethod
    def _close_process(process):
        try:
            if process.poll() is None:
                process.wait(timeout=5)
        except Exception:
            pass
        DownloadExecutor._close_unowned_pipe(process)

    def _finish(self, handle, process):
        self._download_manager.clear_process(handle, process)
        # 仅当前代际有权广播结束态，旧线程迟到收尾不会伪造"空闲"。
        finished = self._download_manager.finish(handle)
        if finished:
            self._broadcast_download_state()
        # complete_stop() can release the manager before this worker returns.
        # Task queue slots still need an exactly-once cleanup notification.
        if self._on_finished is not None:
            with self._finish_lock:
                notify = handle.generation not in self._finished_generations
                self._finished_generations.add(handle.generation)
            if notify:
                self._on_finished(handle)
        if not self._app_state.has_sse_clients():
            self._start_idle_timer()
