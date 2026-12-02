"""Exercise Windows recovery through real HTTP, task routing and yt-dlp."""

from contextlib import contextmanager
from http.client import HTTPConnection
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import re
from threading import Event, Thread
import time
from urllib.parse import urlsplit

import pytest

from video_downloader.container import AppContainer
from video_downloader.services.download_executor import DownloadExecutor
from video_downloader.services.download_lease import has_windows_download_writers


_YTDLP = Path(__file__).resolve().parents[2] / "dependency" / "yt-dlp.exe"
_PLUGIN_DIR = _YTDLP.parents[1] / "resource" / "yt-dlp-plugins"
_VIDEO_URL = "https://www.youtube.com/watch?v=abcDEF12345"
_RECOVERY = "/api/interrupted-downloads"
_CUTOFF = 1024 * 1024

pytestmark = pytest.mark.skipif(
    os.name != "nt" or not _YTDLP.is_file(), reason="需要 Windows 版 yt-dlp.exe",
)


@pytest.fixture
def range_source():
    video = bytes(range(256)) * (4 * _CUTOFF // 256)
    interrupt, finish = Event(), Event()
    ranges = []

    class Handler(BaseHTTPRequestHandler):
        def log_message(self, *args):
            pass

        def send_media_headers(self, start):
            self.send_response(206 if start else 200)
            self.send_header("Content-Type", "video/mp4")
            self.send_header("Accept-Ranges", "bytes")
            self.send_header("Content-Length", str(len(video) - start))
            if start:
                self.send_header("Content-Range", f"bytes {start}-{len(video) - 1}/{len(video)}")
            self.end_headers()

        def media_bytes(self):
            # Different formats of the same video have a different byte stream.
            return video[::-1] if self.path == "/different-format.mp4" else video

        def do_HEAD(self):
            self.send_media_headers(0)

        def do_GET(self):
            if interrupt.is_set() and not finish.is_set():
                self.send_error(410)
                return
            header = self.headers.get("Range")
            start = int(header.removeprefix("bytes=").split("-", 1)[0]) if header else 0
            ranges.append(start)
            self.send_media_headers(start)
            try:
                payload = self.media_bytes()
                if finish.is_set():
                    self.wfile.write(payload[start:])
                else:
                    self.wfile.write(payload[start:_CUTOFF])
                    interrupt.wait(30)
            except (ConnectionAbortedError, ConnectionResetError, BrokenPipeError):
                pass  # Cancelling the download closes its socket.

    with ThreadingHTTPServer(("127.0.0.1", 0), Handler) as server:
        worker = Thread(target=server.serve_forever, daemon=True)
        worker.start()
        try:
            url = f"http://127.0.0.1:{server.server_port}/stream.mp4"
            yield url, video, ranges, interrupt, finish
        finally:
            interrupt.set()
            server.shutdown()
            worker.join(5)


@contextmanager
def _serve_app(root):
    app = AppContainer(root).wire()
    app.load_config()
    url = app.http_service.start()

    def request(path, data=None, token=None):
        parsed = urlsplit(url)
        connection = HTTPConnection(parsed.hostname, parsed.port, timeout=8)
        try:
            headers = {"Content-Type": "application/json", "Origin": url}
            if token is not None:
                headers["X-Session-Token"] = token
            connection.request("GET" if data is None else "POST", path,
                               None if data is None else json.dumps(data), headers)
            response = connection.getresponse()
            return response.status, response.read().decode("utf-8")
        finally:
            connection.close()

    try:
        status, page = request("/")
        assert status == 200
        token = re.search(r'window\.SESSION_TOKEN\s*=\s*"([^"]+)"', page).group(1)

        def api(path, data=None, *, expected=200):
            status, body = request(path, data, token)
            assert status == expected, (path, status, body)
            return json.loads(body)

        yield app, api
    finally:
        app.request_exit()
        app.cancel_idle_timer()
        app.http_service.stop()


def _wait_for(probe, *, description, details=lambda: None, timeout=20):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if result := probe():
            return result
        time.sleep(0.05)
    pytest.fail(f"{description}，最近状态: {details()}")


@pytest.mark.parametrize(("first_mode", "resume_mode", "changes_format"), [
    pytest.param(0, 1, False, id="single-to-queue"),
    pytest.param(1, 0, False, id="queue-to-single"),
    pytest.param(0, 1, True, id="replacement-format"),
])
def test_resume_after_cancel_and_restart_keeps_original_options_and_bytes(
    tmp_path, monkeypatch, range_source, first_mode, resume_mode, changes_format,
):
    if has_windows_download_writers():
        pytest.skip("需要在没有其他 yt-dlp 或 FFmpeg 进程运行时测试")
    source, video, ranges, interrupt, finish = range_source
    root = tmp_path / "application"
    home = tmp_path / "home"
    home.mkdir()
    for var in ("USERPROFILE", "APPDATA", "XDG_CONFIG_HOME"):
        monkeypatch.setenv(var, str(home))
    dependency = root / "dependency"
    dependency.mkdir(parents=True)
    # The loopback fixture tests byte transfer without a remux or audio export.
    for name in ("yt-dlp.exe", "ffmpeg.exe", "ffprobe.exe"):
        (dependency / name).touch()

    actual_spawn = DownloadExecutor._spawn
    commands = []

    def use_loopback(self, cmd, **kwargs):
        assert _VIDEO_URL in cmd, cmd
        commands.append(list(cmd))
        if changes_format:
            different = finish.is_set()
            info_file = tmp_path / "video-info.json"
            host = source.rsplit("/", 1)[0]
            local_url = host + "/different-format.mp4" if different else source
            info_file.write_text(json.dumps({
                "id": "stream", "title": "stream", "ext": "mp4", "url": local_url,
                "format_id": "source-b" if different else "source-a",
                "vcodec": "h264", "acodec": "aac", "height": 720,
            }), encoding="utf-8")
            local_command = [str(_YTDLP), "--plugin-dirs", str(_PLUGIN_DIR),
                             "--load-info-json", str(info_file), *cmd[1:-1]]
            return actual_spawn(self, local_command, **kwargs)
        local_command = [str(_YTDLP), "--plugin-dirs", str(_PLUGIN_DIR),
                         *(source if arg == _VIDEO_URL else arg for arg in cmd[1:])]
        return actual_spawn(self, local_command, **kwargs)

    monkeypatch.setattr(DownloadExecutor, "_spawn", use_loopback)
    downloads = root / "download"
    cache = downloads / ".interrupted-downloads"

    with _serve_app(root) as (app, api):
        assert api("/api/save-config", {
            "TASK_MODE": first_mode, "RESOLUTION": "720", "OUTPUT_FORMAT": "mp4",
            "AUDIO_MODE": "0", "USE_COOKIES": 0, "DOWNLOAD_THUMB": 0, "EMBED_META": 0,
        })["ok"]
        started = api("/api/start", {"url": _VIDEO_URL})
        assert started["ok"], started

        def written_part():
            return next((path for path in cache.rglob("*.part") if path.stat().st_size), None)

        part = _wait_for(written_part, description="下载未创建专属缓存", details=lambda: app.app_state.log_history)
        assert api(_RECOVERY)["items"] == []
        try:
            if first_mode:
                stopped = api("/api/tasks/cancel", {"id": started["task"]["id"]})
            else:
                stopped = api("/api/stop", {})
            assert stopped["ok"], stopped
            _wait_for(lambda: not has_windows_download_writers(),
                      description="取消后下载进程仍在运行", timeout=5)
        finally:
            # Keep the test origin open while verifying process termination.
            interrupt.set()

    with _serve_app(root) as (app, api):
        items = api(_RECOVERY)["items"]
        assert len(items) == 1, items
        record = items[0]
        partial_size = part.stat().st_size
        assert record["url"] == _VIDEO_URL and record["available"]
        assert record["bytes"] == partial_size and 0 < partial_size <= _CUTOFF
        assert part.read_bytes() == video[:partial_size]
        assert not list(downloads.glob("YouTube/**/*.mp4"))

        legacy_part = downloads / "legacy.part"
        legacy_part.write_bytes(b"old temporary file")
        existing_video = downloads / "existing.mp4"
        existing_video.write_bytes(b"completed earlier")
        assert api("/api/clean-temp", {}) == {"ok": True, "count": 1}
        assert not legacy_part.exists()
        assert (downloads / "archive").is_dir()
        assert part.read_bytes() == video[:partial_size]
        assert existing_video.read_bytes() == b"completed earlier"

        assert api("/api/save-config", {
            "TASK_MODE": resume_mode, "RESOLUTION": "480", "AUDIO_MODE": "3", "OUTPUT_FORMAT": "mkv",
        })["ok"]
        ranges.clear()
        finish.set()
        resumed = api(_RECOVERY, {"id": record["id"], "action": "resume"})
        assert resumed["ok"], resumed
        task_id = resumed.get("task", {}).get("id")
        if resume_mode:
            def completed():
                task = next(task for task in api("/api/tasks")["tasks"] if task["id"] == task_id)
                if task["status"] not in {"queued", "running"}:
                    assert task["status"] == "completed", task
                    return True
        else:
            def completed():
                assert not app.app_state.batch_stats["fail"], app.app_state.log_history
                return app.app_state.batch_stats["ok"] == 1

        _wait_for(completed, description="续传任务未完成", details=lambda: app.app_state.log_history)
        if changes_format:
            assert ranges and set(ranges) == {0}, ranges
        else:
            assert partial_size in ranges, ranges
        assert len(commands) == 2, commands
        original, restored = commands
        assert restored[restored.index("-f") + 1] == original[original.index("-f") + 1]
        assert "[height<=720]" in restored[restored.index("-f") + 1]
        assert restored[restored.index("--merge-output-format") + 1] == "mp4"
        assert "-x" not in restored
        finished = list(downloads.glob("YouTube/**/*.mp4"))
        expected_video = video[::-1] if changes_format else video
        assert len(finished) == 1 and finished[0].read_bytes() == expected_video
        _wait_for(lambda: not list(cache.rglob("task.json")), description="恢复记录未清理")
        assert api(_RECOVERY)["items"] == []
        assert not part.exists()
        assert api(_RECOVERY, {"id": record["id"], "action": "delete"}, expected=409)["error"]
        assert finished[0].read_bytes() == expected_video
