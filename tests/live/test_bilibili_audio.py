import errno
from pathlib import Path
from types import SimpleNamespace

import pytest

from video_downloader.live.engines import bilibili_audio
from video_downloader.live.danmaku.dependencies import library
from video_downloader.live.engines.bilibili_audio import BilibiliAudioEngine


httpx = library("httpx")
HEADER = b"FLV\x01\x04\x00\x00\x00\x09\x00\x00\x00\x00"
CONFIG = bytes.fromhex("0800000400000000000000 af001190 0000000f")
AAC_FRAME = bytes.fromhex("0800000400001500000000 af012345 0000000f")
API_HOST = "api.live.bilibili.com"
CDN_HOST = "media.bilivideo.com"


def play_info(*, status=1, hosts=(f"https://{CDN_HOST}",), base_url="/live.flv", extra="?ptype=1"):
    return {
        "code": 0, "data": {
            "room_id": 12345, "live_status": status, "live_time": 1700000000,
            "playurl_info": {"playurl": {"stream": [{
                "protocol_name": "http_stream",
                "format": [{"format_name": "flv", "codec": [{
                    "base_url": base_url,
                    "url_info": [{"host": host, "extra": extra} for host in hosts],
                }]}],
            }]}},
        },
    }


def streaming(data, *, headers=None):
    return httpx.Response(200, headers=headers, stream=httpx.ByteStream(data))


class Blocks(httpx.SyncByteStream):
    def __init__(self, *blocks):
        self.blocks = blocks
        self.closed = False

    def __iter__(self):
        for block in self.blocks:
            if isinstance(block, Exception):
                raise block
            yield block

    def close(self):
        self.closed = True


@pytest.mark.parametrize(("base_url", "extra"), [
    ("/live.flv", "?ptype=1"),
    ("/live.flv?ptype=1", ""),
    ("/live.flv?foo=bar", "&ptype=1"),
])
def test_records_plain_aac_from_the_anonymous_live_interface(tmp_path, base_url, extra):
    observed = []

    def upstream(request):
        assert "cookie" not in request.headers
        if request.url.host == API_HOST:
            assert request.url.path == "/xlive/web-room/v2/index/getRoomPlayInfo"
            assert request.url.params.get("only_audio") == "1"
            assert request.url.params.get("only_video") == "0"
            if "redirected" not in request.url.params:
                return httpx.Response(302, headers={
                    "location": str(request.url) + "&redirected=1",
                    "set-cookie": "synthetic=unused; Path=/",
                })
            return httpx.Response(200, json=play_info(base_url=base_url, extra=extra))
        assert request.url.host == CDN_HOST and request.url.params.get("ptype") == "1"
        return streaming(HEADER + CONFIG + AAC_FRAME)

    engine = BilibiliAudioEngine("12345", transport=httpx.MockTransport(upstream))
    outcome = engine.record_part(tmp_path, should_stop=lambda: False, on_audio=lambda: observed.append(1))
    report = {}
    engine.annotate(report)
    assert outcome == "retry"  # CDN EOF alone is not confirmation that the broadcast ended.
    assert observed == [1]
    assert (tmp_path / "recording.flv").read_bytes() == HEADER + CONFIG + AAC_FRAME
    assert report["bilibili_audio"]["media_bytes"] == 51
    assert report["bilibili_audio"]["parts"][0]["video_tags"] == 0


@pytest.mark.parametrize("declared_video", [False, True])
def test_rejects_video_without_failing_over(tmp_path, declared_video):
    video_node = "video.bilivideo.com"
    calls = []
    audio_only = HEADER + CONFIG + AAC_FRAME
    payload = (HEADER[:4] + b"\x05" + HEADER[5:] if declared_video else
               audio_only + bytes.fromhex("0900000100001600000000 17 0000000c"))

    def upstream(request):
        calls.append(request.url.host)
        if request.url.host == API_HOST:
            return httpx.Response(200, json=play_info(hosts=(f"https://{video_node}", f"https://{CDN_HOST}")))
        return streaming(payload if request.url.host == video_node else audio_only)

    engine = BilibiliAudioEngine("12345", transport=httpx.MockTransport(upstream))
    assert engine.record_part(tmp_path, should_stop=lambda: False, on_audio=lambda: None) == "rejected"
    assert calls == [API_HOST, video_node]
    assert not list(tmp_path.iterdir())
    report = {}
    engine.annotate(report)
    assert report["bilibili_audio"]["parts"][0]["video_tags"] == (0 if declared_video else 1)
    assert ("未声明仅含音频" if declared_video else "视频标签") in engine.last_error


def test_uses_next_verified_audio_node_after_http_403(tmp_path):
    denied = "denied.bilivideo.com"
    calls = []

    def upstream(request):
        calls.append(request.url.host)
        assert "cookie" not in request.headers
        if request.url.host == API_HOST:
            return httpx.Response(200, json=play_info(
                hosts=(f"https://{denied}", f"https://{CDN_HOST}"), extra="?ptype=1&secret=not-logged",
            ))
        assert request.url.params.get("ptype") == "1"
        if request.url.host == denied:
            return httpx.Response(403, headers={"set-cookie": "synthetic=unused; Domain=.bilivideo.com; Path=/"})
        return streaming(HEADER + CONFIG + AAC_FRAME)

    engine = BilibiliAudioEngine("12345", transport=httpx.MockTransport(upstream))
    assert engine.record_part(tmp_path, should_stop=lambda: False, on_audio=lambda: None) == "retry"
    assert calls == [API_HOST, denied, CDN_HOST]
    assert (tmp_path / "recording.flv").read_bytes() == HEADER + CONFIG + AAC_FRAME
    report = {}
    engine.annotate(report)
    assert report["bilibili_audio"]["parts"][0]["node_failures"] == ["音频节点返回 HTTP 403"]
    assert "not-logged" not in str(report)


@pytest.mark.parametrize("compressed", [False, True])
def test_uses_next_verified_audio_node_after_http_200_error_page(tmp_path, compressed):
    error_node = "error.bilivideo.com"
    calls = []

    def upstream(request):
        calls.append(request.url.host)
        if request.url.host == API_HOST:
            return httpx.Response(200, json=play_info(hosts=(f"https://{error_node}", f"https://{CDN_HOST}")))
        assert request.url.params.get("ptype") == "1"
        if request.url.host == error_node:
            if compressed:
                return httpx.Response(200, headers={"content-type": "text/html", "content-encoding": "gzip"},
                                      stream=Blocks(AssertionError("unexpected compressed body read")))
            return streaming(b"<html>Node unavailable</html>", headers={"content-type": "text/html"})
        return streaming(HEADER + CONFIG + AAC_FRAME)

    engine = BilibiliAudioEngine("12345", transport=httpx.MockTransport(upstream))
    assert engine.record_part(tmp_path, should_stop=lambda: False, on_audio=lambda: None) == "retry"
    assert calls == [API_HOST, error_node, CDN_HOST]
    assert (tmp_path / "recording.flv").read_bytes() == HEADER + CONFIG + AAC_FRAME


@pytest.mark.parametrize("redirect", [
    "https://media.bilivideo.com.example/live.flv?ptype=1",
    "http://media.bilivideo.com/live.flv?ptype=1",
    "https://[malformed/live.flv?ptype=1",
    "/live.flv",
    "/live.flv?ptype=0&ptype=1",
])
def test_does_not_follow_unverified_media_redirect(tmp_path, redirect):
    calls = []

    def upstream(request):
        calls.append(request.url.host)
        if request.url.host == API_HOST:
            return httpx.Response(200, json=play_info())
        assert len(calls) == 2
        return httpx.Response(302, headers={"location": redirect})

    engine = BilibiliAudioEngine("12345", transport=httpx.MockTransport(upstream))
    assert engine.record_part(tmp_path, should_stop=lambda: False, on_audio=lambda: None) == "retry"
    assert calls == [API_HOST, CDN_HOST]
    assert "未验证" in engine.last_error
    assert not list(tmp_path.iterdir())


@pytest.mark.parametrize("cancel", [False, True])
def test_cancel_or_read_timeout_keeps_only_complete_audio_packets(tmp_path, cancel):
    recorded = HEADER + CONFIG + AAC_FRAME
    truncated = AAC_FRAME[:12]
    stream = Blocks(recorded, truncated, httpx.ReadTimeout("private signed URL"))
    stop = False

    def upstream(request):
        if request.url.host == API_HOST:
            return httpx.Response(200, json=play_info())
        return httpx.Response(200, stream=stream)

    def on_audio():
        nonlocal stop
        assert (tmp_path / ".recording.flv.capture").stat().st_size == len(recorded)
        stop = cancel

    engine = BilibiliAudioEngine("12345", transport=httpx.MockTransport(upstream))
    assert engine.record_part(tmp_path, should_stop=lambda: stop, on_audio=on_audio) == ("stopped" if cancel else "retry")
    assert stream.closed
    assert sorted(p.name for p in tmp_path.iterdir()) == ["recording.flv"]
    assert (tmp_path / "recording.flv").read_bytes() == recorded
    report = {}
    engine.annotate(report)
    assert report["bilibili_audio"]["media_bytes"] == len(recorded) + (0 if cancel else len(truncated))
    assert "private signed URL" not in str(report)


@pytest.mark.parametrize(("short_write", "truncate_blocked"), [(False, False), (True, False), (False, True)])
def test_disk_write_failure_keeps_previous_aac(tmp_path, monkeypatch, short_write, truncate_blocked):
    recorded = HEADER + CONFIG + AAC_FRAME
    capture = tmp_path / ".recording.flv.capture"
    remaining = len(recorded) + 12
    open_file = Path.open

    class DiskFull:
        def __init__(self, output):
            self.output = output

        def __enter__(self):
            self.output.__enter__()
            return self

        def __exit__(self, *args):
            return self.output.__exit__(*args)

        def __getattr__(self, name):
            return getattr(self.output, name)

        def write(self, data):
            nonlocal remaining
            count = self.output.write(data[:remaining])
            remaining -= count
            if count < len(data) and not short_write:
                raise OSError(errno.ENOSPC, "synthetic disk full")
            return count

    def open_with_fault(path, mode="r", *args, **kwargs):
        if path == capture and mode == "r+b" and truncate_blocked:
            raise PermissionError("synthetic write lock")
        output = open_file(path, mode, *args, **kwargs)
        return DiskFull(output) if path == capture and mode == "xb" else output

    def upstream(request):
        if request.url.host == API_HOST:
            return httpx.Response(200, json=play_info())
        return streaming(recorded + AAC_FRAME)

    monkeypatch.setattr(Path, "open", open_with_fault)
    engine = BilibiliAudioEngine("12345", transport=httpx.MockTransport(upstream))
    outcome = engine.record_part(tmp_path, should_stop=lambda: False, on_audio=lambda: None)
    report = {}
    engine.annotate(report)
    part = report["bilibili_audio"]["parts"][0]
    assert outcome == "unavailable" and part["audio_packets"] == 1
    if truncate_blocked:
        assert not (tmp_path / "recording.flv").exists()
        assert capture.read_bytes() == recorded + AAC_FRAME[:12]
        assert part["retained_file"] == str(capture)
    else:
        assert (tmp_path / "recording.flv").read_bytes() == recorded
        assert not capture.exists()


def test_keeps_capture_if_cannot_rename_to_recording_file(tmp_path):
    target = tmp_path / "recording.flv"
    target.write_bytes(b"existing recording")

    def upstream(request):
        if request.url.host == API_HOST:
            return httpx.Response(200, json=play_info())
        return streaming(HEADER + CONFIG + AAC_FRAME)

    engine = BilibiliAudioEngine("12345", transport=httpx.MockTransport(upstream))
    assert engine.record_part(tmp_path, should_stop=lambda: False, on_audio=lambda: None) == "unavailable"
    capture = tmp_path / ".recording.flv.capture"
    assert capture.read_bytes() == HEADER + CONFIG + AAC_FRAME
    assert target.read_bytes() == b"existing recording"
    report = {}
    engine.annotate(report)
    assert report["bilibili_audio"]["parts"][0]["retained_file"] == str(capture)


@pytest.mark.parametrize(("status", "extra", "expected"), [(0, "?ptype=1", "ended"), (1, "?ptype=0", "unavailable")])
def test_distinguishes_offline_room_from_missing_audio_node(tmp_path, status, extra, expected):
    def upstream(request):
        assert request.url.host == API_HOST
        return httpx.Response(200, json=play_info(status=status, extra=extra))

    engine = BilibiliAudioEngine("12345", transport=httpx.MockTransport(upstream))
    assert engine.record_part(tmp_path, should_stop=lambda: False, on_audio=lambda: None) == expected
    assert not list(tmp_path.iterdir())


def test_reconnects_when_live_connection_only_sends_metadata(tmp_path, monkeypatch):
    elapsed = 0
    metadata = bytes.fromhex("1200000100001600000000 02 0000000c")
    monkeypatch.setattr(bilibili_audio, "time", SimpleNamespace(monotonic=lambda: elapsed))

    class NoMoreAudio(Blocks):
        def __iter__(self):
            nonlocal elapsed
            yield HEADER + CONFIG + AAC_FRAME
            for _ in range(20):
                elapsed += 1
                yield metadata

    stream = NoMoreAudio()

    def upstream(request):
        if request.url.host == API_HOST:
            return httpx.Response(200, json=play_info())
        return httpx.Response(200, stream=stream)

    engine = BilibiliAudioEngine("12345", transport=httpx.MockTransport(upstream))
    assert engine.record_part(tmp_path, should_stop=lambda: False, on_audio=lambda: None) == "retry"
    assert stream.closed and elapsed == 10
    assert "持续未收到 AAC" in engine.last_error
    assert (tmp_path / "recording.flv").read_bytes() == HEADER + CONFIG + AAC_FRAME
