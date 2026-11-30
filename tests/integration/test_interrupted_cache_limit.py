"""Windows startup cleanup through the application's HTTP and on-disk interfaces."""

from contextlib import contextmanager
import ctypes
import json
import os
import re
from threading import Event, Thread
from urllib.request import ProxyHandler, Request, build_opener

import pytest

from video_downloader import container
from video_downloader.core.constants import DEFAULT_CONFIG
from video_downloader.services import interrupted_downloads as recovery


pytestmark = pytest.mark.skipif(os.name != "nt", reason="Windows download recovery")
_LIMIT = "INTERRUPTED_CACHE_LIMIT_GIB"
_RECOVERY = "/api/interrupted-downloads"
_GIB = 1024 ** 3
_MIB = 1024 ** 2
_URL = "https://www.youtube.com/watch?v=abcDEF12345"
_OLD_TIME = 1780000000


def _sparse_part(path, size, modified):
    """Give the cache its true logical size without allocating GiB on disk."""
    from ctypes import wintypes
    import msvcrt

    fsctl_set_sparse = 0x000900C4
    set_sparse = ctypes.WinDLL("kernel32", use_last_error=True).DeviceIoControl
    set_sparse.argtypes = [wintypes.HANDLE, wintypes.DWORD, wintypes.LPVOID, wintypes.DWORD,
                           wintypes.LPVOID, wintypes.DWORD, ctypes.POINTER(wintypes.DWORD), wintypes.LPVOID]
    set_sparse.restype = wintypes.BOOL
    with path.open("wb") as output:
        returned = wintypes.DWORD()
        if not set_sparse(msvcrt.get_osfhandle(output.fileno()), fsctl_set_sparse,
                          None, 0, None, 0, ctypes.byref(returned), None):
            error = ctypes.get_last_error()
            if error in (1, 50):
                pytest.skip("测试临时卷不支持稀疏文件")
            raise ctypes.WinError(error)
        output.truncate(size)
    os.utime(path, (modified, modified))


@pytest.fixture
def cache(tmp_path, monkeypatch):
    # Exclude unrelated user processes, while exercising actual per-task leases.
    monkeypatch.setattr(recovery, "has_windows_download_writers", lambda: False)
    monkeypatch.setattr(container.webbrowser, "open", lambda url: None)
    monkeypatch.setattr(container.UpdaterService, "start_check_thread", lambda self, silent: None)
    downloads = tmp_path / "download"
    downloads.mkdir()
    return recovery.InterruptedDownloads(downloads)


def _write_part(job, size, modified):
    part = job.directory / "video.mp4.part"
    _sparse_part(part, size, modified)
    return part


def _seed(store, size, modified):
    with store.open(_URL, DEFAULT_CONFIG, None) as job:
        return job.id, _write_part(job, size, modified)


@contextmanager
def _start(root):
    app = container.AppContainer(root).wire()
    ready = Event()
    errors = []
    start_http = app.http_service.start

    def mark_http_started():
        result = start_http()
        ready.set()
        return result

    def run():
        try:
            app.main()
        except Exception as error:
            errors.append(error)
            ready.set()

    app.http_service.start = mark_http_started
    worker = Thread(target=run, daemon=True)
    worker.start()
    try:
        assert ready.wait(8), "应用未启动 HTTP 服务"
        assert not errors, errors
        base = app.http_service.url
        opener = build_opener(ProxyHandler({}))
        with opener.open(base, timeout=5) as response:
            token = re.search(r'window\.SESSION_TOKEN\s*=\s*"([^"]+)"', response.read().decode()).group(1)

        def request(path, data=None):
            request = Request(base + path, data=None if data is None else json.dumps(data).encode(),
                              headers={"Origin": base, "X-Session-Token": token,
                                       "Content-Type": "application/json"})
            with opener.open(request, timeout=5) as response:
                return json.load(response)

        yield request
    finally:
        app.request_exit()
        app.cancel_idle_timer()
        worker.join(8)
        app.http_service.stop()
        assert not worker.is_alive(), "应用未正常退出"
        assert not errors, errors


def _listed(request):
    return {item["id"]: item for item in request(_RECOVERY)["items"]}


def test_limit_is_off_for_existing_settings_and_applied_at_next_start(tmp_path, cache):
    (tmp_path / "settings.ini").write_text("[settings]\nresolution = 720\n", encoding="utf-8")
    old, old_part = _seed(cache, 768 * _MIB, _OLD_TIME)
    new, new_part = _seed(cache, 768 * _MIB, _OLD_TIME + 60)

    with _start(tmp_path) as request:
        assert request("/api/config")["config"][_LIMIT] == 0
        assert _listed(request).keys() == {old, new}
        assert request("/api/save-config", {_LIMIT: 1}) == {"ok": True}
        assert request("/api/config")["config"][_LIMIT] == 1
        assert _listed(request).keys() == {old, new}
        assert old_part.exists() and new_part.exists()

    with _start(tmp_path) as request:
        assert request("/api/config")["config"][_LIMIT] == 1
        assert _listed(request).keys() == {new}
        assert not old_part.exists()
        assert new_part.stat().st_size == 768 * _MIB


def test_startup_evicts_oldest_cache_and_leaves_busy_or_unsafe_paths(tmp_path, cache):
    (tmp_path / "settings.ini").write_text(f"[settings]\n{_LIMIT} = 1\n", encoding="utf-8")
    new, new_part = _seed(cache, 300 * _MIB, _OLD_TIME + 180)
    middle, middle_part = _seed(cache, 500 * _MIB, _OLD_TIME + 120)
    old, old_part = _seed(cache, 500 * _MIB, _OLD_TIME + 60)
    _, unsafe_part = _seed(cache, 16 * _MIB, _OLD_TIME)
    final = cache.download_dir / "finished.mp4"
    final.write_bytes(b"complete")
    hardlink = unsafe_part.with_name("alias.part")
    os.link(final, hardlink)

    with cache.open(_URL, DEFAULT_CONFIG, None) as busy:
        busy_part = _write_part(busy, 16 * _MIB, _OLD_TIME)
        with _start(tmp_path) as request:
            items = _listed(request)
            assert old not in items and not old_part.exists()
            assert {new, middle} <= items.keys()
            assert new_part.stat().st_size == 300 * _MIB
            assert middle_part.stat().st_size == 500 * _MIB
            assert busy_part.stat().st_size == 16 * _MIB
            assert unsafe_part.stat().st_size == 16 * _MIB
            assert hardlink.read_bytes() == final.read_bytes() == b"complete"


def test_startup_keeps_latest_cache_even_when_it_alone_exceeds_limit(tmp_path, cache):
    (tmp_path / "settings.ini").write_text(f"[settings]\n{_LIMIT} = 1\n", encoding="utf-8")
    _, old_part = _seed(cache, 128 * _MIB, _OLD_TIME)
    new, new_part = _seed(cache, _GIB + 1, _OLD_TIME + 60)

    with _start(tmp_path) as request:
        assert _listed(request).keys() == {new}
        assert not old_part.exists()
        assert new_part.stat().st_size == _GIB + 1
