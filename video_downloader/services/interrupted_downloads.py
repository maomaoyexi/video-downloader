"""Own the staging data for ordinary Windows point-in-time video downloads."""

from contextlib import contextmanager
import json
import os
from pathlib import Path
import re
import stat
from threading import Lock
from urllib.parse import urlsplit
from uuid import uuid4

from video_downloader.core.validation import validate_config
from video_downloader.live.session import atomic_json
from video_downloader.services.download_lease import DownloadLease, has_windows_download_writers


CACHE_DIR = ".interrupted-downloads"
LIVE_FILTER = "live_status!=?is_live & live_status!=?is_upcoming"
_ID = re.compile(r"[0-9a-f]{32}")
_SETTINGS = (
    "RESOLUTION", "CODEC", "AUDIO_QUALITY", "AUDIO_MODE", "AUDIO_FORMAT",
    "OUTPUT_FORMAT", "EMBED_META", "HWACCEL", "WIN_FILENAMES", "STRICT_FILENAME",
    "DOWNLOAD_THUMB", "DOWNLOAD_SUBTITLES", "SUBTITLE_TYPE", "SUBTITLE_LANGS",
)


def eligible_parts(parts):
    return parts is None or (isinstance(parts, str) and len(parts) <= 256
                             and re.fullmatch(r"[0-9,:-]+|all", parts) is not None)


def eligible_link(url):
    """Accept standalone links whose stored URL cannot include authentication."""
    try:
        parts = urlsplit(url)
        if (not isinstance(url, str) or any(char.isspace() for char in url)
                or parts.scheme not in ("http", "https")
                or parts.netloc.lower() != parts.hostname or parts.fragment):
            return None
    except (ValueError, TypeError):
        return None
    host, path, query = parts.hostname, parts.path, parts.query
    if host in {"youtube.com", "www.youtube.com", "m.youtube.com"}:
        return url if (
            (path == "/watch" and re.fullmatch(r"v=[\w-]{11}", query, re.ASCII))
            or (re.fullmatch(r"/shorts/[\w-]{11}/?", path, re.ASCII) and not query)
        ) else None
    if host == "youtu.be":
        return url if re.fullmatch(r"/[\w-]{11}/?", path, re.ASCII) and not query else None
    if host in {"bilibili.com", "www.bilibili.com", "m.bilibili.com"}:
        return url if (
            re.fullmatch(r"/video/(?:BV[a-zA-Z0-9]+|av[0-9]+)/?", path)
            and (not query or re.fullmatch(r"p=[1-9][0-9]*", query))
        ) else None
    return None


def uses_external_config(executable, cwd, download_dir):
    # Managed commands define their own output and downloader. Preserve legacy
    # behaviour when a standalone yt-dlp configuration may override them.
    try:
        home = Path.home()
    except RuntimeError:
        return True
    roots = [Path(os.environ.get("XDG_CONFIG_HOME") or home / ".config"), Path("/etc")]
    if appdata := os.environ.get("APPDATA"):
        roots.append(Path(appdata))
    candidates = [Path(folder) / "yt-dlp.conf" for folder in (Path(executable).parent, cwd, download_dir, home)]
    candidates.append(home / "yt-dlp.conf.txt")
    candidates.extend(home / ".yt-dlp" / name for name in ("config", "config.txt"))
    for root in roots:
        candidates.extend((root / "yt-dlp.conf", root / "yt-dlp/config", root / "yt-dlp/config.txt"))
    try:
        return any(path.exists() for path in candidates)
    except OSError:
        return True


def _entry(path, *, directory=False):
    info = path.lstat()
    test_mode = stat.S_ISDIR if directory else stat.S_ISREG
    if (not test_mode(info.st_mode) or getattr(info, "st_file_attributes", 0) & 0x400
            or not directory and info.st_nlink != 1):
        raise OSError("缓存中存在无法安全处理的路径")
    return info


def _contents(directory):
    files, directories = [], []
    for child in directory.iterdir():
        if stat.S_ISDIR(child.lstat().st_mode):
            _entry(child, directory=True)
            nested_files, nested_dirs = _contents(child)
            files.extend(nested_files)
            directories.extend(nested_dirs)
            directories.append(child)
        else:
            files.append((child, _entry(child)))
    return files, directories


class InterruptedDownload:
    def __init__(self, directory, record_path, record, lease, *, recovering=False):
        self.id = directory.name
        self.directory = directory / "media"
        self.cache_root = directory.parent
        self.record_path = record_path
        self.lease = lease
        self.config = record["config"]
        self.recovering = recovering

    def complete(self):
        # Never manipulate the final download directory here.
        files, directories = _contents(self.directory)
        for path, _ in files:
            path.unlink()
        for path in directories:
            path.rmdir()
        self.directory.rmdir()
        self.record_path.unlink()


class InterruptedDownloads:
    def __init__(self, download_dir, changed=None):
        self.download_dir = Path(download_dir).absolute()
        self.root = self.download_dir / CACHE_DIR
        self.changed = changed or (lambda: None)
        self._active = set()
        self._lock = Lock()

    def _root(self, create=False):
        _entry(self.download_dir, directory=True)
        if create:
            self.root.mkdir(exist_ok=True)
        _entry(self.root, directory=True)
        return self.root

    @staticmethod
    def _read(directory):
        _entry(directory, directory=True)
        record_path = directory / "task.json"
        if _entry(record_path).st_size > 16384:
            raise ValueError("恢复记录过大")
        record = json.loads(record_path.read_text(encoding="utf-8"))
        parts = record["parts"]
        config = record["config"]
        if (record["version"] != 1 or not eligible_link(record["url"])
                or not eligible_parts(parts)
                or not isinstance(config, dict) or set(config) != set(_SETTINGS)):
            raise ValueError("恢复记录格式无效")
        validated, errors = validate_config(config)
        if errors:
            raise ValueError("恢复记录中的输出设置无效")
        return dict(record, config={key: validated[key] for key in _SETTINGS})

    def _directory(self, job_id):
        if not isinstance(job_id, str) or not _ID.fullmatch(job_id):
            raise ValueError("未完成下载编号无效")
        return self._root() / job_id

    @contextmanager
    def _claim(self, directory, *, recovering):
        _entry(directory, directory=True)
        path = directory / ".lease"
        try:
            _entry(path)
        except FileNotFoundError:
            pass
        lease = DownloadLease.acquire(path)
        if lease is None:
            raise OSError("缓存仍被下载进程占用")
        with lease:
            if recovering and has_windows_download_writers():
                raise OSError("仍有下载或合并进程运行，请稍后重试")
            yield lease

    @contextmanager
    def open(self, url, config, parts, *, job_id=None):
        recovering = job_id is not None
        if recovering:
            directory = self._directory(job_id)
        else:
            directory = self._root(create=True) / uuid4().hex
            directory.mkdir()
        record_path = directory / "task.json"
        with self._claim(directory, recovering=recovering) as lease:
            if recovering:
                record = self._read(directory)
                if record["url"] != url:
                    raise ValueError("恢复链接与记录不一致")
                if not self._pending_data(directory)[0]:
                    raise ValueError("未找到这条下载的续传数据")
            else:
                if not eligible_link(url) or not eligible_parts(parts):
                    raise ValueError("该任务不支持保存恢复记录")
                record = {"version": 1, "url": url, "parts": parts,
                          "config": {key: config[key] for key in _SETTINGS}}
                (directory / "media").mkdir()
                atomic_json(record_path, record)
            job = InterruptedDownload(directory, record_path, record, lease, recovering=recovering)
            with self._lock:
                self._active.add(job.id)
            try:
                yield job
            finally:
                # Leave a journal for a failed process only if it has staging data.
                # If a descendant might still be writing, keep the directory intact.
                try:
                    if record_path.exists() and not self._pending_data(directory)[0] and not has_windows_download_writers():
                        job.complete()
                except OSError:
                    pass
                finally:
                    with self._lock:
                        self._active.discard(job.id)
        if not record_path.exists():
            try:
                (directory / ".lease").unlink()
                directory.rmdir()
            except OSError:
                pass

    @staticmethod
    def _pending_data(directory):
        media = directory / "media"
        _entry(media, directory=True)
        files, _ = _contents(media)
        # Completed component streams can still be joined on resume. Standalone
        # thumbnails and fragment indexes alone do not constitute media data.
        auxiliary = {".jpg", ".jpeg", ".png", ".webp", ".ytdl", ".json", ".tmp"}
        if not any(info.st_size and path.suffix.lower() not in auxiliary for path, info in files):
            return 0, 0
        return sum(info.st_size for _, info in files), max(info.st_mtime for _, info in files)

    def items(self, reserved=(), *, legacy_running=False):
        result = []
        writers_present = None
        try:
            directories = list(self._root().iterdir())
        except OSError:
            return result
        for directory in directories:
            if not _ID.fullmatch(directory.name):
                continue
            with self._lock:
                if directory.name in self._active or directory.name in reserved:
                    continue
            try:
                record = self._read(directory)
                size, modified = self._pending_data(directory)
                if not size:
                    continue
                if writers_present is None:
                    try:
                        writers_present = legacy_running or has_windows_download_writers()
                    except OSError:
                        writers_present = True
                available = not writers_present
                if available:
                    try:
                        with self._claim(directory, recovering=False):
                            pass
                    except OSError:
                        available = False
                reason = "" if available else "仍有下载或合并进程运行，稍后可刷新重试"
                result.append({"id": directory.name, "title": record["url"], "url": record["url"],
                               "bytes": size, "updated_at": modified, "available": available,
                               "can_resume": available, "reason": reason})
            except (KeyError, TypeError, ValueError, OSError):
                continue
        return sorted(result, key=lambda item: item["updated_at"], reverse=True)

    def resume(self, job_id):
        directory = self._directory(job_id)
        with self._claim(directory, recovering=True):
            record = self._read(directory)
            if not self._pending_data(directory)[0]:
                raise ValueError("未找到这条下载的续传数据")
            return record

    def prune(self, limit_bytes):
        """Apply the startup limit to known idle caches, keeping the newest."""
        if limit_bytes <= 0:
            return 0
        candidates = [item for item in self.items() if item["available"]]
        remaining = sum(item["bytes"] for item in candidates)
        removed = 0
        for item in reversed(candidates[1:]):
            if remaining <= limit_bytes:
                break
            expected = item["bytes"], item["updated_at"]
            if not self.delete(item["id"], expected=expected).get("ok"):
                break
            remaining -= item["bytes"]
            removed += 1
        return removed

    def delete(self, job_id, *, expected=None):
        try:
            directory = self._directory(job_id)
            with self._claim(directory, recovering=True) as lease:
                record = self._read(directory)
                if expected is not None and self._pending_data(directory) != expected:
                    return {"error": "缓存已更新，请稍后重试"}
                InterruptedDownload(directory, directory / "task.json", record, lease).complete()
            try:
                (directory / ".lease").unlink()
                directory.rmdir()
            except OSError:
                pass
            return {"ok": True}
        except (OSError, ValueError, KeyError, TypeError):
            return {"error": "缓存仍被占用、已不存在或无法安全删除，请刷新后重试"}


def stage_command(command, base, staging):
    """Keep the default filename but put yt-dlp's unfinished files aside."""
    args = list(command)
    index = args.index("-o") + 1
    relative = Path(args[index]).relative_to(base)
    if ".." in relative.parts:
        raise ValueError("输出模板超出下载目录")
    args[index] = str(relative)
    args[-1:-1] = [
        "--ignore-config", "--part", "--continue",
        "--match-filter", LIVE_FILTER,
        "--paths", f"home:{base}", "--paths", f"temp:{staging}",
        "--use-postprocessor", "InterruptedDownload:when=video",
        "--no-quiet", "--progress", "--no-simulate",
        "--print", "after_move:__VD_FINAL_PATH__%(filepath)j",
    ]
    return args
