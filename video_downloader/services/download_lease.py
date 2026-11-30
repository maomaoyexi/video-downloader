"""Exclusive cache ownership that can outlive the application process."""

from __future__ import annotations

from contextlib import closing, contextmanager
import errno
import os
import subprocess

_WINDOWS = os.name == 'nt'

if _WINDOWS:
    import _winapi
    import ctypes
    from ctypes import wintypes

    _OPEN_ALWAYS = 4
    _FILE_FLAG_OPEN_REPARSE_POINT = 0x00200000
    _ERROR_SHARING_VIOLATION = 32
    _TH32CS_SNAPPROCESS = 2
    _ERROR_NO_MORE_FILES = 18
    _INVALID_HANDLE_VALUE = ctypes.c_void_p(-1).value
    _PROCESS_TERMINATE = 0x0001
    _PROCESS_QUERY_LIMITED_INFORMATION = 0x1000

    class _ProcessEntry(ctypes.Structure):
        _fields_ = [
            ('dwSize', wintypes.DWORD),
            ('cntUsage', wintypes.DWORD),
            ('th32ProcessID', wintypes.DWORD),
            ('th32DefaultHeapID', ctypes.c_size_t),
            ('th32ModuleID', wintypes.DWORD),
            ('cntThreads', wintypes.DWORD),
            ('th32ParentProcessID', wintypes.DWORD),
            ('pcPriClassBase', wintypes.LONG),
            ('dwFlags', wintypes.DWORD),
            ('szExeFile', wintypes.WCHAR * 260),
        ]
else:
    import fcntl


def _process_snapshot():
    kernel = ctypes.WinDLL('kernel32', use_last_error=True)
    kernel.CreateToolhelp32Snapshot.argtypes = [wintypes.DWORD, wintypes.DWORD]
    kernel.CreateToolhelp32Snapshot.restype = wintypes.HANDLE
    kernel.Process32FirstW.argtypes = [wintypes.HANDLE, ctypes.POINTER(_ProcessEntry)]
    kernel.Process32FirstW.restype = wintypes.BOOL
    kernel.Process32NextW.argtypes = kernel.Process32FirstW.argtypes
    kernel.Process32NextW.restype = wintypes.BOOL
    kernel.CloseHandle.argtypes = [wintypes.HANDLE]
    kernel.CloseHandle.restype = wintypes.BOOL

    snapshot = kernel.CreateToolhelp32Snapshot(_TH32CS_SNAPPROCESS, 0)
    if snapshot == _INVALID_HANDLE_VALUE:
        raise ctypes.WinError(ctypes.get_last_error())
    try:
        entry = _ProcessEntry(dwSize=ctypes.sizeof(_ProcessEntry))
        more = kernel.Process32FirstW(snapshot, ctypes.byref(entry))
        while more:
            yield entry.th32ProcessID, entry.th32ParentProcessID, entry.szExeFile
            more = kernel.Process32NextW(snapshot, ctypes.byref(entry))
        error = ctypes.get_last_error()
        if error != _ERROR_NO_MORE_FILES:
            raise ctypes.WinError(error)
    finally:
        kernel.CloseHandle(snapshot)


def has_windows_download_writers(image_names=('yt-dlp.exe', 'ffmpeg.exe')) -> bool:
    """Detect known writer names or raise OSError if the snapshot is incomplete."""
    if not _WINDOWS:
        return False
    names = {name.casefold() for name in image_names}
    with closing(_process_snapshot()) as snapshot:
        return any(image.casefold() in names for _, _, image in snapshot)


def terminate_download_children(parent_pid):
    """Stop descendants of the managed download when taskkill cannot do so."""
    if not _WINDOWS:
        return
    # Snapshot construction must succeed before acting. Pin opened process
    # handles and compare creation times so a reused PID cannot stand in for
    # the downloader or one of its children.
    children = {}
    for pid, parent, _ in _process_snapshot():
        children.setdefault(parent, []).append(pid)
    root = _winapi.OpenProcess(_PROCESS_QUERY_LIMITED_INFORMATION, False, parent_pid)
    kernel = ctypes.WinDLL('kernel32', use_last_error=True)
    kernel.GetProcessTimes.argtypes = [wintypes.HANDLE] + [ctypes.POINTER(wintypes.FILETIME)] * 4
    kernel.GetProcessTimes.restype = wintypes.BOOL

    def creation_time(handle):
        created, exited, system, user = (wintypes.FILETIME() for _ in range(4))
        if not kernel.GetProcessTimes(handle, created, exited, system, user):
            raise ctypes.WinError(ctypes.get_last_error())
        return (created.dwHighDateTime << 32) | created.dwLowDateTime

    visited = {parent_pid}

    def stop_children(pid, parent_created):
        for child in children.get(pid, ()):
            if child in visited:
                continue
            visited.add(child)
            try:
                handle = _winapi.OpenProcess(
                    _PROCESS_QUERY_LIMITED_INFORMATION | _PROCESS_TERMINATE, False, child,
                )
            except OSError:
                continue
            try:
                created = creation_time(handle)
                if created >= parent_created:
                    stop_children(child, created)
                    _winapi.TerminateProcess(handle, 1)
            except OSError:
                pass
            finally:
                _winapi.CloseHandle(handle)

    try:
        stop_children(parent_pid, creation_time(root))
    finally:
        _winapi.CloseHandle(root)


class DownloadLease:
    """Hold a task's cache lease until its last inherited handle closes.

    Descendants only hold the lease if they inherit the handle themselves.
    A downloader that can leave an independent writer needs an additional guard.
    """

    def __init__(self, handle: int):
        self._handle = handle

    @classmethod
    def acquire(cls, path: os.PathLike | str) -> DownloadLease | None:
        """Return None on contention. Raise OSError if ownership is uncertain."""
        if _WINDOWS:
            # Share mode 0 keeps the file exclusively open in the parent and child.
            try:
                handle = _winapi.CreateFile(
                    os.fspath(path), _winapi.GENERIC_READ, 0, 0,
                    _OPEN_ALWAYS, _FILE_FLAG_OPEN_REPARSE_POINT, 0,
                )
            except OSError as exc:
                if exc.winerror == _ERROR_SHARING_VIOLATION:
                    return None
                raise
        else:
            handle = os.open(path, os.O_RDWR | os.O_CREAT | os.O_NOFOLLOW, 0o600)
            try:
                fcntl.flock(handle, fcntl.LOCK_EX | fcntl.LOCK_NB)
            except OSError as exc:
                os.close(handle)
                if exc.errno in (errno.EACCES, errno.EAGAIN):
                    return None
                raise
        return cls(handle)

    @contextmanager
    def popen_options(self, startupinfo=None):
        """Expose the lease to the subprocess created inside this context."""
        handle = self._handle
        if handle is None:
            raise ValueError('download lease is closed')
        if not _WINDOWS:
            yield {'pass_fds': (handle,)}
            return

        startupinfo = startupinfo.copy() if startupinfo else subprocess.STARTUPINFO()
        # STARTUPINFO's explicit handle list limits inheritance to this child.
        current_process = _winapi.GetCurrentProcess()
        child_handle = _winapi.DuplicateHandle(
            current_process, handle, current_process, 0, True, _winapi.DUPLICATE_SAME_ACCESS,
        )
        try:
            startupinfo.lpAttributeList.setdefault('handle_list', []).append(child_handle)
            yield {'startupinfo': startupinfo}
        finally:
            _winapi.CloseHandle(child_handle)

    def close(self):
        handle = self._handle
        if handle is None:
            return
        self._handle = None
        if _WINDOWS:
            _winapi.CloseHandle(handle)
        else:
            # Closing, instead of unlocking explicitly, preserves inherited leases.
            os.close(handle)

    def __enter__(self):
        return self

    def __exit__(self, exc_type, exc, traceback):
        self.close()
