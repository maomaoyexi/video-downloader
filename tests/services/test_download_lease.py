import os
from pathlib import Path
import subprocess
import sys

import pytest

from video_downloader.services.download_lease import DownloadLease


def test_download_lease_excludes_other_owners_until_closed(tmp_path):
    path = tmp_path / '.lease'
    lease = DownloadLease.acquire(path)
    assert lease is not None
    with lease:
        assert DownloadLease.acquire(path) is None

    next_lease = DownloadLease.acquire(path)
    assert next_lease is not None
    next_lease.close()


@pytest.mark.skipif(os.name != 'nt', reason='Windows process snapshot')
def test_windows_writer_probe_detects_live_process_images():
    from video_downloader.services.download_lease import has_windows_download_writers

    assert has_windows_download_writers((Path(sys.executable).name.upper(),))
    assert not has_windows_download_writers(('absent-71ed0c29-resume-writer.exe',))


def test_download_process_keeps_lease_after_parent_closes_its_handle(tmp_path):
    path = tmp_path / '.lease'
    lease = DownloadLease.acquire(path)
    assert lease is not None
    with lease, lease.popen_options() as options:
        process = subprocess.Popen(
            [sys.executable, '-c', 'import sys; sys.stdin.buffer.read(1)'],
            stdin=subprocess.PIPE,
            **options,
        )
    try:
        assert DownloadLease.acquire(path) is None
    finally:
        process.communicate(input=b'x', timeout=10)

    assert process.returncode == 0
    next_lease = DownloadLease.acquire(path)
    assert next_lease is not None
    next_lease.close()
