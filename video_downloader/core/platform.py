"""
core.platform - 纯函数工具：URL 清理、平台检测、直播检测、编码解码、版本号转换。
所有函数无副作用、无 IO、无线程操作。
从 video_downloader.utils 提取。
"""

import re
from urllib.parse import parse_qs, urlparse, urlsplit

from .constants import PLATFORM_INFO, UPDATE_HOSTS
from video_downloader.live.classifier import is_live_url as _is_live_url


def safe_decode(buf):
    """安全解码字节流，依次尝试 utf-8, gbk, cp936, shift_jis, euc-jp。"""
    if isinstance(buf, str):
        return buf
    for enc in ("utf-8", "gbk", "cp936", "shift_jis", "euc-jp"):
        try:
            return buf.decode(enc)
        except (UnicodeDecodeError, LookupError):
            continue
    return buf.decode("utf-8", errors="replace")


def clean_url(url):
    """清理 URL：去除空白、反引号、引号（最多 3 轮）。"""
    if not url:
        return ""
    for _ in range(3):
        old = url
        url = url.strip().strip("`'\"")
        if url == old:
            break
    return url.strip()


def detect_platform(url):
    """根据 URL 的 hostname 匹配平台（YouTube/Twitch/Niconico/Fantia）。"""
    try:
        host = (urlparse(url).hostname or "").lower()
    except Exception:
        return None
    for platform in PLATFORM_INFO:
        for domain in platform["domains"]:
            if host == domain or host.endswith("." + domain):
                return platform["name"]
    return None


def youtube_playlist_url(url):
    """Return the canonical playlist link for an explicit YouTube list."""
    if not isinstance(url, str) or len(url) > 4096:
        return None
    try:
        parsed = urlsplit(clean_url(url))
    except ValueError:
        return None
    if parsed.scheme not in {"http", "https"} or parsed.netloc.lower() != parsed.hostname:
        return None
    if parsed.hostname in {"youtube.com", "www.youtube.com", "m.youtube.com", "music.youtube.com"}:
        if parsed.path.rstrip("/") not in {"/playlist", "/watch"}:
            return None
    elif parsed.hostname in {"youtu.be", "www.youtu.be"}:
        if not re.fullmatch(r"/[A-Za-z0-9_-]{11}/?", parsed.path):
            return None
    else:
        return None
    lists = parse_qs(parsed.query, keep_blank_values=True).get("list", [])
    if len(lists) != 1 or not re.fullmatch(r"[A-Za-z0-9_-]{2,100}", lists[0]):
        return None
    return f"https://www.youtube.com/playlist?list={lists[0]}"


def is_live_url(url, platform=None):
    """兼容门面：实现已迁移到 ``video_downloader.live.classifier``。

    保留该函数供旧调用方/测试使用；新代码优先使用 live 包。
    """
    return _is_live_url(url, platform)


def version_num_to_str(num):
    """10905 → "v1.9.5"。"""
    major = num // 10000
    minor = (num // 100) % 100
    patch = num % 100
    return f"v{major}.{minor}.{patch}"


def parse_version_tag(tag):
    """"v1.9.5" → 10905。解析失败返回 0。"""
    if not tag:
        return 0
    match = re.match(r"v?(\d+)\.(\d+)\.(\d+)", tag.strip())
    if not match:
        return 0
    return int(match.group(1)) * 10000 + int(match.group(2)) * 100 + int(match.group(3))


def is_allowed_update_url(url):
    """仅允许白名单中的 HTTPS 主机和标准 HTTPS 端口。"""
    if not isinstance(url, str):
        return False
    try:
        parsed = urlsplit(url)
        return (
            parsed.scheme == "https"
            and parsed.hostname in UPDATE_HOSTS
            and parsed.username is None
            and parsed.port in (None, 443)
        )
    except ValueError:
        return False


def asset_digest(asset, notes=""):
    """从 GitHub Release asset 中提取 SHA-256 摘要。"""
    digest = str(asset.get("digest") or "").strip().lower()
    match = re.fullmatch(r"sha256:([0-9a-f]{64})", digest)
    if match:
        return match.group(1)
    name = re.escape(str(asset.get("name") or ""))
    if name:
        match = re.search(rf"(?im)\b([0-9a-f]{{64}})\b\s+[*]?{name}\s*$", notes or "")
        if match:
            return match.group(1).lower()
    return None
