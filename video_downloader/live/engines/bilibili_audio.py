"""B 站游客态纯音频输入；由 LiveRunner 管理重试与成品封装。"""
from __future__ import annotations

import contextlib
import json
import re
import ssl
import time
from pathlib import Path
from urllib.parse import parse_qs, urlencode, urljoin, urlsplit

from . import EngineFeatures
from ..danmaku.dependencies import MissingDependency, library


API_HOST = "api.live.bilibili.com"
API_PATH = "/xlive/web-room/v2/index/getRoomPlayInfo"
HEADERS = {
    "Referer": "https://live.bilibili.com/",
    "User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                  "(KHTML, like Gecko) Chrome/142.0.0.0 Safari/537.36",
    "Accept-Encoding": "identity",
}


class _PartEnd(Exception):
    def __init__(self, outcome, reason=""):
        super().__init__(reason)
        self.outcome, self.reason = outcome, reason


def _check_stop(should_stop):
    if should_stop():
        raise _PartEnd("stopped")


def _trusted(url, *, api):
    if not isinstance(url, str) or len(url) > 8192 or any(c.isspace() or ord(c) < 32 or c == "\\" for c in url):
        return False
    try:
        address = urlsplit(url)
        host = address.hostname or ""
        if (address.scheme != "https" or address.username is not None or address.password is not None
                or address.port not in (None, 443) or address.fragment):
            return False
        query = parse_qs(address.query, keep_blank_values=True, max_num_fields=128)
        if api:
            return (host == API_HOST and address.path == API_PATH
                    and query.get("only_audio") == ["1"] and query.get("only_video") == ["0"])
        return (bool(re.fullmatch(r"[a-z0-9-]+(?:\.[a-z0-9-]+)+", host))
                and host.endswith((".bilivideo.com", ".bilivideo.cn")) and query.get("ptype") == ["1"])
    except ValueError:
        return False


def _nodes(data, key):
    values = data.get(key) if isinstance(data, dict) else None
    return (v for v in values if isinstance(v, dict)) if isinstance(values, list) else ()


def _audio_urls(info):
    playurl_info = info.get("playurl_info")
    playurl = playurl_info.get("playurl") if isinstance(playurl_info, dict) else None
    urls = {}
    for stream in _nodes(playurl, "stream"):
        if stream.get("protocol_name") != "http_stream":
            continue
        for fmt in _nodes(stream, "format"):
            if fmt.get("format_name") != "flv":
                continue
            for codec in _nodes(fmt, "codec"):
                base = codec.get("base_url")
                if not isinstance(base, str) or not base.startswith("/") or base.startswith("//"):
                    continue
                for node in _nodes(codec, "url_info"):
                    host, extra = node.get("host"), node.get("extra")
                    if not isinstance(host, str) or not isinstance(extra, str):
                        continue
                    # 查询参数有时全部在 base_url 中，extra 也可能为空或以 & 开头。
                    url = host.rstrip("/") + base + extra
                    if _trusted(url, api=False):
                        urls.setdefault(urlsplit(url).hostname, url)
                    if len(urls) >= 4:
                        return tuple(urls.values())
    return tuple(urls.values())


class _Input:
    def __init__(self, response, stats, should_stop, packet_timeout):
        if response.headers.get("content-encoding", "identity").strip().lower() != "identity":
            raise _PartEnd("retry", "音频节点返回了未请求的编码，无法核验 FLV 数据")
        self.chunks = iter(response.iter_raw())
        self.current = memoryview(b"")
        self.stats, self.should_stop = stats, should_stop
        self.packet_timeout = packet_timeout
        self.audio_deadline = time.monotonic() + packet_timeout

    def check(self):
        _check_stop(self.should_stop)
        if time.monotonic() >= self.audio_deadline:
            reason = "持续未收到 AAC 音频，连接已中断" if self.stats["audio_packets"] else "等待首个 AAC 音频包超时"
            raise _PartEnd("retry", reason)

    def take(self, count):
        result = bytearray()
        while len(result) < count:
            self.check()
            if not self.current:
                chunk = next(self.chunks, None)
                if chunk is None:
                    raise _PartEnd("retry", "纯音频流已断开")
                self.stats["media_bytes"] += len(chunk)
                self.current = memoryview(chunk)
                self.check()
            size = min(count - len(result), len(self.current))
            result.extend(self.current[:size])
            self.current = self.current[size:]
        return bytes(result)


def _write_complete(output, data):
    if output.write(data) != len(data):
        raise OSError("incomplete FLV write")
    return len(data)


def _capture(response, output, stats, should_stop, on_audio, packet_timeout):
    source = _Input(response, stats, should_stop, packet_timeout)
    signature = source.take(3)
    if signature != b"FLV":
        raise _PartEnd("retry", "音频节点未返回 FLV 数据")
    header = signature + source.take(6)
    stats["flv_flags"] = header[4]
    offset = int.from_bytes(header[5:9], "big")
    if header[3] != 1 or header[4] != 4 or not 9 <= offset <= 4096:
        raise _PartEnd("rejected", "输入流未声明仅含音频，已停止录制")
    initial = source.take(offset - 9 + 4)
    if initial[-4:] != b"\0\0\0\0":
        raise _PartEnd("rejected", "FLV 起始数据无效")
    written = _write_complete(output, header + initial)
    configured = False
    while True:
        tag = source.take(11)
        if tag[0] & 31 == 9:
            stats["video_tags"] += 1
            raise _PartEnd("rejected", "输入流含视频标签，已拒绝本段")
        size = int.from_bytes(tag[1:4], "big")
        if tag[0] not in (8, 18) or not 1 <= size <= 256 * 1024:
            raise _PartEnd("rejected", "输入流含不支持的 FLV 数据标签")
        payload, previous = source.take(size), source.take(4)
        if int.from_bytes(previous, "big") != size + 11:
            raise _PartEnd("rejected", "FLV 数据标签长度校验失败")
        if tag[0] == 18:
            # 只写音频标签；直播元数据的绝对时间戳不应写入成品。
            continue
        if len(payload) < 3 or payload[0] >> 4 != 10 or payload[1] not in (0, 1):
            raise _PartEnd("rejected", "当前纯音频流不是支持的 AAC")
        if payload[1] == 0:
            if len(payload) < 4:
                raise _PartEnd("rejected", "AAC 音频配置不完整")
            configured = True
        elif not configured:
            raise _PartEnd("retry", "尚未收到 AAC 音频配置")
        written += _write_complete(output, tag + payload + previous)
        if payload[1] == 1:
            stats["verified_file_bytes"] = written
            stats["audio_packets"] += 1
            source.audio_deadline = time.monotonic() + packet_timeout
            on_audio()


def _save_capture(pending, target, verified_size):
    size = pending.stat().st_size
    if size < verified_size:
        raise OSError("FLV capture is shorter than the verified prefix")
    if size > verified_size:
        with pending.open("r+b", buffering=0) as output:
            output.truncate(verified_size)
    if target.exists():
        raise FileExistsError(target.name)
    pending.rename(target)


class BilibiliAudioEngine:
    name = "bilibili-audio"
    features = EngineFeatures(annotate_report=True, concatenate=False)

    def __init__(self, room, *, proxy="", request_timeout=5, transport=None):
        self.room, self.proxy = str(room), proxy
        self.request_timeout, self.transport = request_timeout, transport
        self.parts, self.last_error = [], ""
        self._source_identity = None

    @contextlib.contextmanager
    def _request(self, client, httpx, url, should_stop, *, api=False):
        for _ in range(4):
            _check_stop(should_stop)
            if not _trusted(url, api=api):
                raise _PartEnd("retry", "播放地址跳转到未验证的 HTTPS 音频来源")
            # 不经客户端 Cookie jar 构建请求；服务端返回 Cookie 也不发送。
            response = client.send(httpx.Request("GET", url, headers=HEADERS), stream=True, follow_redirects=False)
            try:
                _check_stop(should_stop)
                if response.status_code in (301, 302, 303, 307, 308):
                    location = response.headers.get("location")
                    if not location:
                        raise _PartEnd("retry", "播放地址跳转缺少目标")
                    try:
                        url = urljoin(url, location)
                    except ValueError:
                        raise _PartEnd("retry", "播放地址跳转到未验证的 HTTPS 音频来源") from None
                    continue
                if response.status_code != 200:
                    raise _PartEnd("retry", f"{'B 站播放接口' if api else '音频节点'}返回 HTTP {response.status_code}")
                yield response
                return
            finally:
                response.close()
        raise _PartEnd("retry", "播放地址跳转次数超限")

    def _resolve(self, client, httpx, should_stop):
        if not re.fullmatch(r"[1-9][0-9]{0,11}", self.room):
            raise _PartEnd("unavailable", "未取得 B 站数字直播间房号")
        query = urlencode(dict(room_id=self.room, platform="android", protocol=0, format=0, codec=0,
                               qn=10000, only_audio=1, only_video=0))
        payload = bytearray()
        with self._request(client, httpx, f"https://{API_HOST}{API_PATH}?{query}", should_stop, api=True) as response:
            if response.headers.get("content-encoding", "identity").strip().lower() != "identity":
                raise _PartEnd("retry", "B 站播放接口返回了未请求的压缩响应")
            deadline = time.monotonic() + self.request_timeout
            for chunk in response.iter_bytes():
                _check_stop(should_stop)
                if time.monotonic() >= deadline or len(payload) + len(chunk) > 1024 * 1024:
                    raise _PartEnd("retry", "B 站播放接口响应超时或超限")
                payload.extend(chunk)
        try:
            reply = json.loads(payload)
        except (ValueError, UnicodeError, RecursionError):
            raise _PartEnd("retry", "B 站播放接口未返回有效的 JSON") from None
        code = reply.get("code") if isinstance(reply, dict) else None
        if type(code) is not int or code != 0:
            outcome = "retry" if code in (-352, -412, 429) else "unavailable"
            raise _PartEnd(outcome, f"B 站播放接口拒绝请求（code={code if type(code) is int else '未知'}）")
        info = reply.get("data")
        if not isinstance(info, dict):
            raise _PartEnd("retry", "B 站播放接口缺少直播状态")
        status = info.get("live_status")
        if type(status) is int and status in (0, 2):
            raise _PartEnd("ended", "直播间未开播、已下播或正在轮播")
        if type(status) is not int or status != 1:
            raise _PartEnd("retry", "B 站播放接口未确认直播状态")
        start = info.get("live_time")
        if type(start) in (str, int) and start not in ("", "0", 0, "0000-00-00 00:00:00"):
            identity = (str(info.get("room_id") or self.room), str(start))
            if self._source_identity is not None and identity != self._source_identity:
                raise _PartEnd("ended", "直播场次已变化，保留本场录音")
            self._source_identity = identity
        urls = _audio_urls(info)
        if not urls:
            raise _PartEnd("unavailable", "没有可验证的纯音频 HTTP-FLV 地址，不会改录视频")
        return urls

    def record_part(self, directory, *, should_stop, on_audio):
        stats = dict(outcome="", reason="", media_bytes=0, flv_flags=None, audio_packets=0, video_tags=0,
                     source_finished=False, node_failures=[], verified_file_bytes=0)
        self.parts.append(stats)
        pending = Path(directory) / ".recording.flv.capture"
        target = pending.with_name("recording.flv")
        created = False
        verdict = _PartEnd("retry")
        try:
            _check_stop(should_stop)
            httpx = library("httpx")
            try:
                client = httpx.Client(proxy=self.proxy or None, timeout=self.request_timeout, trust_env=False,
                                      verify=ssl.create_default_context(), transport=self.transport)
            except (ValueError, ImportError, OSError, RuntimeError):
                raise _PartEnd("unavailable", "无法初始化直播网络、代理或 TLS 验证") from None
            with client:
                try:
                    urls = self._resolve(client, httpx, should_stop)
                except (httpx.HTTPError, httpx.InvalidURL):
                    raise _PartEnd("retry", "B 站播放接口连接失败或超时") from None
                # 逐个完整标签写入，写盘失败时可以退到最后一个完整 AAC 包。
                with pending.open("xb", buffering=0) as output:
                    created = True
                    for url in urls:
                        stats["flv_flags"] = None
                        try:
                            with self._request(client, httpx, url, should_stop) as response:
                                _capture(response, output, stats, should_stop, on_audio, 2 * self.request_timeout)
                        except (httpx.HTTPError, httpx.InvalidURL):
                            verdict = _PartEnd("retry", "纯音频节点连接失败、断开或读取超时")
                        except _PartEnd as exc:
                            verdict = exc
                        if stats["audio_packets"] or verdict.outcome != "retry":
                            break
                        stats["node_failures"].append(verdict.reason)
                        output.seek(0)
                        output.truncate()
        except _PartEnd as exc:
            verdict = exc
        except MissingDependency:
            verdict = _PartEnd("unavailable", "缺少直播网络运行库，请检查配套依赖")
        except OSError:
            if verdict.outcome != "rejected":
                verdict = _PartEnd("unavailable", "无法创建或保存纯音频分段，请检查录制目录和空间")
        finally:
            if created and stats["verified_file_bytes"] and verdict.outcome != "rejected":
                try:
                    _save_capture(pending, target, stats["verified_file_bytes"])
                except OSError:
                    with contextlib.suppress(OSError):
                        if pending.is_file():
                            stats["retained_file"] = str(pending)
                    reason = ("原始捕获文件已保留" if "retained_file" in stats else "未能确认录音文件已保存")
                    verdict = _PartEnd("unavailable", f"无法封存纯音频分段，{reason}，请检查录制目录和空间")
            elif created:
                try:
                    pending.unlink(missing_ok=True)
                except OSError:
                    verdict = _PartEnd("unavailable", (verdict.reason + "；" if verdict.reason else "")
                                       + "无法清理未完成的纯音频分段")
        self.last_error = verdict.reason
        stats.update(outcome=verdict.outcome, reason=verdict.reason, source_finished=(verdict.outcome == "ended"))
        return verdict.outcome

    def annotate(self, report):
        report["bilibili_audio"] = {
            "parts": [dict(part) for part in self.parts],
            "media_bytes": sum(part["media_bytes"] for part in self.parts),
            "measurement": "纯音频引擎收到的 CDN 响应正文字节，不含握手、报头和播放 API",
        }

    def close(self):
        # 网络资源由 record_part 的上下文持有，停止后没有常驻线程。
        pass
