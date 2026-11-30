import os

import pytest

from video_downloader.core.constants import DEFAULT_CONFIG
from video_downloader.services import interrupted_downloads as recovery


URL = "https://www.youtube.com/watch?v=jNQXAC9IVRw"


@pytest.fixture
def store(tmp_path, monkeypatch):
    monkeypatch.setattr(recovery, "has_windows_download_writers", lambda: False)
    download = tmp_path / "download"
    download.mkdir()
    return recovery.InterruptedDownloads(download)


def test_resume_after_restart_preserves_settings_and_removes_only_its_cache(store):
    config = dict(DEFAULT_CONFIG, RESOLUTION="720", AUDIO_MODE="2", TC_PASSWORD="secret")
    with store.open(URL, config, None) as job:
        (job.directory / "clip.mp4.part").write_bytes(b"12345")
        assert not store.items()
        job_id = job.id
    restarted = recovery.InterruptedDownloads(store.download_dir)
    assert restarted.items()[0]["bytes"] == 5
    with restarted.open(URL, config, None, job_id=job_id) as job:
        assert job.config["RESOLUTION"] == "720"
        assert job.config["AUDIO_MODE"] == "2"
        assert "TC_PASSWORD" not in job.config
        assert (job.directory / "clip.mp4.part").read_bytes() == b"12345"
        finished = store.download_dir / "clip.mp4"
        finished.write_bytes(b"completed")
        job.complete()
    assert restarted.items() == []
    assert finished.read_bytes() == b"completed"


def test_orphan_writer_blocks_resume_and_delete(store, monkeypatch):
    with store.open(URL, DEFAULT_CONFIG, None) as job:
        (job.directory / "clip.mp4.part").write_bytes(b"pending")
        job_id = job.id
        assert "error" in store.delete(job_id)
    monkeypatch.setattr(recovery, "has_windows_download_writers", lambda: True)
    assert restarted_item(store, job_id)["available"] is False
    assert "error" in store.delete(job_id)
    monkeypatch.setattr(recovery, "has_windows_download_writers", lambda: False)
    assert store.delete(job_id) == {"ok": True}
    assert store.items() == []


def test_cache_size_includes_auxiliary_files_only_for_media_jobs(store):
    with store.open(URL, DEFAULT_CONFIG, None) as job:
        (job.directory / "cover.jpg").write_bytes(b"cover")
        empty_id = job.id
    with store.open(URL, DEFAULT_CONFIG, None) as job:
        (job.directory / "clip.mp4.part").write_bytes(b"pending")
        (job.directory / "clip.mp4.ytdl").write_bytes(b"index")
        job_id = job.id

    assert not (store.root / empty_id).exists()
    assert [(item["id"], item["bytes"]) for item in store.items()] == [(job_id, 12)]


def test_deleting_one_cache_leaves_other_caches_and_finished_files_intact(store):
    with store.open(URL, DEFAULT_CONFIG, None) as job:
        (job.directory / "clip.mp4.part").write_bytes(b"first")
        first = job.id
    with store.open(URL, DEFAULT_CONFIG, None) as job:
        (job.directory / "clip.mp4.part").write_bytes(b"second")
        second = job.id
    finished = store.download_dir / "clip.mp4"
    finished.write_bytes(b"finished")

    assert store.delete(first) == {"ok": True}
    assert [item["id"] for item in store.items()] == [second]
    assert finished.read_bytes() == b"finished"


def test_prune_leaves_the_latest_cache_even_when_it_exceeds_the_limit(store):
    ids = []
    for index, content in enumerate((b"old", b"another", b"large unfinished"), 1):
        with store.open(URL, DEFAULT_CONFIG, None) as job:
            part = job.directory / "clip.mp4.part"
            part.write_bytes(content)
            modified = 1_700_000_000 + 10 * index
            os.utime(part, (modified, modified))
            ids.append(job.id)

    assert store.prune(10) == 2
    assert [(item["id"], item["bytes"]) for item in store.items()] == [(ids[-1], 16)]


def test_prune_does_not_advance_to_newer_caches_when_a_candidate_has_changed(store, monkeypatch):
    ids = []
    paths = []
    for index in range(3):
        with store.open(URL, DEFAULT_CONFIG, None) as job:
            part = job.directory / "clip.mp4.part"
            part.write_bytes(b"cached")
            modified = 1_700_000_000 + index * 10
            os.utime(part, (modified, modified))
            paths.append(part)
            ids.append(job.id)

    original_items = store.items

    def enumerate_then_change():
        items = original_items()
        paths[0].write_bytes(b"resumed another way")
        return items

    monkeypatch.setattr(store, "items", enumerate_then_change)
    assert store.prune(6) == 0
    assert {item["id"] for item in original_items()} == set(ids)


def restarted_item(store, job_id):
    restarted = recovery.InterruptedDownloads(store.download_dir)
    return next(item for item in restarted.items() if item["id"] == job_id)


def test_signed_or_unsupported_links_are_not_tracked():
    for url in (URL + "&token=secret", URL + "&list=another", "https://user:secret@youtu.be/jNQXAC9IVRw",
                "https://www.youtube.com/live/jNQXAC9IVRw", "https://b23.tv/aaaaaaa"):
        assert recovery.eligible_link(url) is None
    assert recovery.eligible_link(URL) == URL
    assert recovery.eligible_link("https://www.bilibili.com/video/BV1nx411u79K?p=2")
