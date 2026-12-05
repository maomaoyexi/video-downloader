"""B 站纯音频入口、队列、收尾与文件的隔离集成验证。"""

import errno
from functools import partial
import json
from pathlib import Path
import re
import shutil
import subprocess
import time
from urllib.request import Request, urlopen

import pytest

from tests.helpers import PROJECT_ROOT
from video_downloader.container import AppContainer
from video_downloader.live import runner
from video_downloader.live.danmaku.dependencies import library
from video_downloader.live.engines.bilibili_audio import BilibiliAudioEngine


@pytest.mark.parametrize(("task_mode", "disconnect", "write_failure"), [
    (0, False, False), (1, False, False), (1, True, False), (1, False, True),
])
def test_bilibili_audio_recording_saves_m4a(tmp_path, monkeypatch, task_mode, disconnect, write_failure):
    tools = PROJECT_ROOT / "dependency"
    ffmpeg, ffprobe = tools / "ffmpeg.exe", tools / "ffprobe.exe"
    if not ffmpeg.is_file() or not ffprobe.is_file():
        pytest.skip("需要随包 FFmpeg 和 FFprobe")
    root = tmp_path / "app"
    deps = root / "dependency"
    deps.mkdir(parents=True)
    for tool in (ffmpeg, ffprobe):
        shutil.copyfile(tool, deps / tool.name)
    sample = tmp_path / "audio.flv"
    subprocess.run([str(ffmpeg), "-v", "error", "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000",
                    "-t", "2", "-c:a", "aac", str(sample)], check=True, timeout=15)
    if write_failure:
        real_open = Path.open

        class FailingCapture:
            def __init__(self, stream):
                self.stream = stream

            def __enter__(self):
                self.stream.__enter__()
                return self

            def __exit__(self, *args):
                return self.stream.__exit__(*args)

            def __getattr__(self, name):
                return getattr(self.stream, name)

            def write(self, data):
                if self.stream.tell() >= 8192:
                    self.stream.write(data[:len(data) // 2])
                    raise OSError(errno.ENOSPC, "synthetic capture write failure")
                return self.stream.write(data)

        def capture_open(path, mode="r", *args, **kwargs):
            opened = real_open(path, mode, *args, **kwargs)
            return FailingCapture(opened) if mode == "xb" and path.name == ".recording.flv.capture" else opened

        monkeypatch.setattr(Path, "open", capture_open)
    httpx = library("httpx")
    requests = []
    media_requests = 0

    class Media(httpx.SyncByteStream):
        def __init__(self, interrupt):
            self.interrupt = interrupt

        def __iter__(self):
            yield sample.read_bytes()
            if self.interrupt:
                raise httpx.ReadError("synthetic disconnect")
            # Remain connected while the HTTP control path asks to stop.
            for _ in range(30):
                time.sleep(0.1)
                yield b""

    def upstream(request):
        nonlocal media_requests
        requests.append(request)
        if request.url.host == "api.live.bilibili.com":
            return httpx.Response(200, json={"code": 0, "data": {
                "live_status": 1, "room_id": 123, "playurl_info": {"playurl": {"stream": [{
                    "protocol_name": "http_stream", "format": [{"format_name": "flv", "codec": [{
                        "base_url": "/audio.flv?ptype=1", "url_info": [{"host": "https://test.bilivideo.com", "extra": ""}],
                    }]}],
                }]}},
            }})
        media_requests += 1
        return httpx.Response(200, stream=Media(disconnect and media_requests == 1))

    monkeypatch.setattr(runner, "BilibiliAudioEngine",
                        partial(BilibiliAudioEngine, transport=httpx.MockTransport(upstream)))
    monkeypatch.chdir(tmp_path)
    app = AppContainer(root).wire()
    app.app_state.update_config({"TASK_MODE": task_mode, "USE_COOKIES": 1, "LIVE_DANMAKU_ENABLED": 1,
                                 "AUDIO_MODE": "2", "LIVE_MODE": "wait", "LIVE_MAX_RETRIES": int(disconnect)})
    base = app.http_service.start()
    jobs = root / "download" / ".live-jobs"
    try:
        with urlopen(base, timeout=5) as response:
            token = re.search(r'window\.SESSION_TOKEN\s*=\s*"([^"]+)"', response.read().decode()).group(1)

        def post(path, payload):
            request = Request(base + path, data=json.dumps(payload).encode(), headers={
                "Content-Type": "application/json", "Origin": base, "X-Session-Token": token,
            })
            with urlopen(request, timeout=5) as response:
                return json.load(response)

        option = {"bilibili_audio_only": True}
        assert "error" in post("/api/start", {"url": "https://www.twitch.tv/example", **option})
        assert "error" in post("/api/start", {"url": "https://live.bilibili.com/123", "live_mode": "wait", **option})
        assert not requests
        result = post("/api/start", {"url": "https://live.bilibili.com/123", **option})
        assert result.get("ok"), result

        def wait_for(pattern, minimum_size=1):
            deadline = time.monotonic() + 20
            while time.monotonic() < deadline:
                for path in jobs.glob(pattern):
                    if path.stat().st_size >= minimum_size:
                        return path
                time.sleep(0.025)
            pytest.fail(f"未产生预期文件：{pattern}")

        part_count = 2 if disconnect else 1
        if not write_failure:
            wait_for(f"*/media/part-{part_count:03d}/.recording.flv.capture", minimum_size=4096)
            if task_mode:
                assert post("/api/tasks/cancel", {"id": result["task"]["id"]})["ok"]
            else:
                assert post("/api/stop", {})["ok"]
        report = json.loads(wait_for("*/integrity-report.json").read_text(encoding="utf-8"))
        assert report["conclusion"] == ("gaps" if disconnect or write_failure else "complete")
        assert report["stop_reason"] == ("error" if write_failure else "user")
        assert len(report["files"]) == part_count
        assert "joined" not in report
        for file in report["files"]:
            assert file["path"].endswith("recording.m4a") and file["valid"]
            assert [(s["codec_type"], s["codec_name"]) for s in file["streams"]] == [("audio", "aac")]
        assert report["bilibili_audio"]["media_bytes"] == sample.stat().st_size * part_count
        parts = report["bilibili_audio"]["parts"]
        assert len(parts) == part_count and all(part["video_tags"] == 0 for part in parts)
        if disconnect:
            assert "recording_restarted_possible_gap" in report["warnings"]
        assert not list(jobs.glob("*/danmaku"))
        assert not list(jobs.rglob("*.capture"))
        assert "_bilibili_audio_only" not in app.app_state.config_snapshot()
        assert [r.url.host for r in requests] == ["api.live.bilibili.com", "test.bilivideo.com"] * part_count
        assert not any("cookie" in request.headers for request in requests)
    finally:
        app.request_exit()
        app.cancel_idle_timer()
        app.http_service.stop()
