"""Read X attachments using the Twitter extractor in the locked yt-dlp zipapp."""

import json
import re
import sys
import time
from contextlib import closing
from itertools import islice
from pathlib import Path
from tempfile import NamedTemporaryFile
from urllib.parse import urlencode, urlsplit, urlunsplit


POST_PATH = re.compile(
    r"/(?:[A-Za-z0-9_]{1,15}/status|i/web/status|statuses)/([0-9]{1,20})"
    r"(?:/(photo|video)/([1-9][0-9]{0,2}))?/?"
)
PHOTO_PATH = re.compile(r"/media/[A-Za-z0-9_-]+(?:\.[A-Za-z0-9]+)?")
GIF_PATH = re.compile(r"/[A-Za-z0-9_./-]+\.mp4", re.IGNORECASE)
MAX_ATTACHMENTS = 4
MAX_FILE_SIZE = 32 * 1024 * 1024
MAX_TOTAL_SIZE = 128 * 1024 * 1024
CDN_HOSTS = {"photo": "pbs.twimg.com", "gif": "video.twimg.com"}


def dict_value(value):
    return value if isinstance(value, dict) else {}


def text_value(value):
    return value.strip() if isinstance(value, str) else ""


def media_list(status):
    media = dict_value(status.get("extended_entities")).get("media")
    return media if isinstance(media, list) else []


def post_media(status):
    return media_list(status) or media_list(dict_value(status.get("quoted_status")))


def media_positions(media, ordinal):
    # X's explicit attachment URLs count positions across media types.
    if ordinal is None:
        return enumerate(media, 1)
    return [(ordinal, media[ordinal - 1])] if ordinal <= len(media) else []


def card_media(status):
    card = dict_value(status.get("card"))
    name = text_value(card.get("name")).split(":")[-1]
    bindings = dict_value(card.get("binding_values"))
    if name == "unified_card":
        payload = dict_value(bindings.get("unified_card")).get("string_value")
        if not isinstance(payload, str):
            return False, ()
        try:
            entities = dict_value(dict_value(json.loads(payload)).get("media_entities"))
        except ValueError:
            return False, ()
        media = [dict_value(value) for value in entities.values()]
        return any(entry.get("type") == "video" for entry in media), media
    variant = "amplify_url_vmap" if name == "amplify" else "player_stream_url"
    return bool(text_value(dict_value(bindings.get(variant)).get("string_value"))), ()


def cdn_url(url, kind):
    if not isinstance(url, str) or len(url) > 2048 or re.search(r"[\s\\\x00-\x1f\x7f]", url):
        return None
    try:
        parsed = urlsplit(url)
    except ValueError:
        return None
    if parsed.scheme != "https" or parsed.netloc != CDN_HOSTS[kind] or parsed.fragment:
        return None
    pattern = PHOTO_PATH if kind == "photo" else GIF_PATH
    return parsed if pattern.fullmatch(parsed.path) else None


def media_url(media, kind):
    if kind == "photo":
        parsed = cdn_url(media.get("media_url_https"), kind)
        if not parsed:
            return None
        query = {"name": "orig"}
        if "." not in parsed.path:
            original_query = re.search(r"(?:^|&)format=(jpg|jpeg|png|webp|gif|avif)(?:&|$)", parsed.query)
            if original_query:
                query["format"] = original_query[1]
        return urlunsplit((parsed.scheme, parsed.netloc, parsed.path, urlencode(query), ""))

    variants = dict_value(media.get("video_info")).get("variants")
    best_url = None
    best_bitrate = -1
    for variant in variants if isinstance(variants, list) else ():
        variant = dict_value(variant)
        url = variant.get("url")
        if variant.get("content_type") != "video/mp4" or not cdn_url(url, kind):
            continue
        bitrate = variant.get("bitrate")
        bitrate = bitrate if isinstance(bitrate, int) and bitrate >= 0 else 0
        if bitrate > best_bitrate:
            best_url, best_bitrate = url, bitrate
    return best_url


def file_extension(prefix, kind):
    if kind == "gif":
        return "mp4" if prefix[4:8] == b"ftyp" else None
    if prefix.startswith(b"\xff\xd8\xff"):
        return "jpg"
    if prefix.startswith(b"\x89PNG\r\n\x1a\n"):
        return "png"
    if prefix.startswith((b"GIF87a", b"GIF89a")):
        return "gif"
    if prefix.startswith(b"RIFF") and prefix[8:12] == b"WEBP":
        return "webp"
    if prefix[4:8] == b"ftyp" and prefix[8:12] in (b"avif", b"avis"):
        return "avif"
    return None


def save_media(open_url, url, kind, work, index, limit, rate_limit_kib):
    if not url or limit <= 0:
        raise OSError("Unavailable attachment")
    with open_url(url) as response:
        if response.status != 200 or not cdn_url(response.url, kind):
            raise OSError("Unavailable attachment response")
        size_header = response.get_header("Content-Length")
        expected_size = int(size_header) if size_header and re.fullmatch(r"[0-9]{1,12}", size_header) else None
        if expected_size is not None and not 0 < expected_size <= limit:
            raise OSError("Attachment size exceeds limit")
        prefix = response.read(64)
        extension = file_extension(prefix, kind)
        if extension is None:
            raise OSError("Unsupported attachment format")
        name = f"x-media-{index}.{extension}"
        output = work / name
        rate = rate_limit_kib * 1024
        chunk_size = min(65536, rate) if rate else 65536
        start = time.monotonic()
        with NamedTemporaryFile(dir=work, prefix="x-media-", suffix=".part", delete=False) as staging:
            temporary = Path(staging.name)
            try:
                total = 0
                chunk = prefix
                while chunk:
                    total += len(chunk)
                    if total > limit:
                        raise OSError("Attachment size exceeds limit")
                    staging.write(chunk)
                    if rate:
                        remaining = total / rate - (time.monotonic() - start)
                        if remaining > 0:
                            time.sleep(remaining)
                    chunk = response.read(chunk_size)
                if expected_size is not None and total != expected_size:
                    raise OSError("Incomplete attachment")
                staging.close()
                temporary.replace(output)
            finally:
                # On Windows the file needs to be closed before it can be removed.
                staging.close()
                temporary.unlink(missing_ok=True)
        return {"name": name, "kind": "gif" if extension == "gif" else kind}, total


def select_media(status, selection, ordinal):
    media = post_media(status)
    video_card, card_attachments = card_media(status) if ordinal is None else (False, ())
    candidates = list(media_positions(media, ordinal))
    candidates.extend(
        enumerate((item for item in card_attachments if item.get("type") == "photo"), len(media) + 1))
    attachments = []
    video = False
    video_index = None
    gif_before_video = False
    seen_urls = set()
    for index, entry in candidates:
        entry = dict_value(entry)
        media_type = entry.get("type")
        if media_type == "video" and selection != "photo":
            if not video and ordinal is None and gif_before_video:
                video_index = index
            video = True
        if media_type == "animated_gif":
            gif_before_video = True
            kind = "gif"
        elif media_type == "photo" and selection != "video":
            kind = "photo"
        else:
            continue
        url = media_url(entry, kind)
        if url in seen_urls:
            continue
        if url:
            seen_urls.add(url)
        attachments.append((index, kind, url))
    return attachments, video or (video_card and not gif_before_video), video_index


def attachment_kind(kind, url):
    if kind == "photo":
        parsed = urlsplit(url)
        if parsed.path.lower().endswith(".gif") or "format=gif" in parsed.query.split("&"):
            return "gif"
    return kind


def has_video_source(media):
    variants = dict_value(media.get("video_info")).get("variants")
    return isinstance(variants, list) and any(
        text_value(dict_value(variant).get("url")).startswith(("https://", "http://"))
        for variant in variants
    )


def attachment_catalog(status, post_id, post_url, selection, ordinal, attachments):
    sources = ((kind, url) for _, kind, url in attachments if url)
    kinds = {attachment_kind(kind, url) for kind, url in islice(sources, MAX_ATTACHMENTS)}
    titles = {"video": "视频", "photo": "图片", "gif": "GIF"}
    entries = []
    for index, raw in media_positions(post_media(status), ordinal):
        if index > 999:
            break
        media = dict_value(raw)
        media_type = media.get("type")
        if media_type == "video" and selection != "photo" and has_video_source(media):
            kind, path_segment = "video", "video"
        elif media_type == "animated_gif" and media_url(media, "gif"):
            kind, path_segment = "gif", "video"
        elif media_type == "photo" and selection != "video":
            url = media_url(media, "photo")
            if not url:
                continue
            kind, path_segment = attachment_kind("photo", url), "photo"
        else:
            continue
        entries.append({
            "ordinal": index, "kind": kind, "title": titles[kind],
            "url": f"{post_url}/{path_segment}/{index}",
        })
    video_url = next((entry["url"] for entry in entries if entry["kind"] == "video"), None)
    if video_url is None and ordinal is None and card_media(status)[0] and "gif" not in kinds:
        video_url = post_url
    return {
        "title": post_title(status, post_id), "entries": entries,
        "hasGif": "gif" in kinds, "hasPhoto": "photo" in kinds,
        "coverVideoUrl": video_url or "",
    }


def post_title(status, post_id):
    title = text_value(status.get("full_text")) or text_value(status.get("text"))
    title = re.sub(r"https?://t\.co/[A-Za-z0-9]+", "", title)
    return " ".join(title.split())[:160] or f"Twitter/X {post_id}"


def collect_attachments(status, post_id, selected, open_url, work, rate_limit_kib, request_error):
    attachments, video, video_index = selected
    user = dict_value(status.get("user"))
    author = (text_value(user.get("name")) or text_value(user.get("screen_name")))[:120]
    result = {"title": post_title(status, post_id), "author": author, "files": [], "video": video, "skipped": 0}
    if video_index is not None:
        result["videoIndex"] = video_index
    available = MAX_TOTAL_SIZE
    for index, kind, url in attachments:
        if len(result["files"]) >= MAX_ATTACHMENTS:
            result["skipped"] += 1
            continue
        try:
            saved, size = save_media(open_url, url, kind, work, index, min(MAX_FILE_SIZE, available), rate_limit_kib)
        except (OSError, request_error) as error:
            if hasattr(error, "response"):
                error.close()
            result["skipped"] += 1
            continue
        result["files"].append(saved)
        available -= size
    return result


def metadata_error(error, http_error):
    cause = getattr(error, "cause", None) or error
    if isinstance(cause, http_error):
        return f"HTTP Error {cause.status}"
    text = str(error).lower()
    for message in (
        "not authorized to view this protected tweet",
        "requires authentication",
        "requested tweet is unavailable",
        "could not retrieve guest token",
        "timed out",
        "certificate_verify_failed",
        "failed to resolve",
        "connection refused",
        "connection reset",
        "network is unreachable",
        "cookies file must be netscape formatted",
    ):
        if message in text:
            return message
    return "Unable to extract video data"


def main(argv):
    if len(argv) == 6:
        argv = [*argv, "download"]
    if len(argv) != 7 or argv[-1] not in {"download", "probe"}:
        return 2
    archive, url, work, proxy, cookies, rate_limit_kib, action = argv
    parsed = urlsplit(url)
    match = POST_PATH.fullmatch(parsed.path)
    if parsed.scheme != "https" or parsed.netloc != "x.com" or not match:
        return 2
    post_id, selection, index = match.groups()
    ordinal = int(index) if index else None
    sys.path.insert(0, archive)
    from yt_dlp import YoutubeDL
    from yt_dlp.extractor.twitter import TwitterIE
    from yt_dlp.networking import Request
    from yt_dlp.networking._urllib import RedirectHandler, UrllibRH
    from yt_dlp.networking.exceptions import HTTPError, RequestError
    from yt_dlp.utils import YoutubeDLError

    class MediaRedirect(RedirectHandler):
        handler_order = RedirectHandler.handler_order - 1

        def redirect_request(self, request, response, status, message, headers, url):
            # Resolve relative Location normally, but never connect to another host.
            kind = "photo" if urlsplit(request.full_url).netloc == CDN_HOSTS["photo"] else "gif"
            if cdn_url(url, kind) is None:
                response.close()
                raise OSError("Unexpected attachment redirect")
            return super().redirect_request(request, response, status, message, headers, url)

    class MediaRH(UrllibRH):
        def _create_instance(self, *args, **kwargs):
            opener = super()._create_instance(*args, **kwargs)
            opener.add_handler(MediaRedirect())
            return opener

    class QuietLogger:
        def debug(self, message):
            pass

        def warning(self, message):
            pass

        def error(self, message):
            pass

    ydl_options = {
        "proxy": proxy, "cookiefile": cookies or None, "socket_timeout": 8 if action == "probe" else 20,
        "cachedir": False, "quiet": True, "logger": QuietLogger(),
    }
    try:
        with YoutubeDL(ydl_options, auto_init=False) as ydl:
            extractor = TwitterIE(ydl)
            extractor.initialize()
            status = extractor._extract_status(post_id)
            selected = select_media(status, selection, ordinal)
            if action == "probe":
                post_url = f"https://x.com{parsed.path[:match.end(1)]}"
                result = attachment_catalog(status, post_id, post_url, selection, ordinal, selected[0])
            else:
                with closing(ydl.build_request_director([MediaRH])) as media_requests:
                    result = collect_attachments(
                        status, post_id, selected,
                        lambda url: media_requests.send(Request(url, headers={"Accept-Encoding": "identity"})),
                        Path(work), int(rate_limit_kib), RequestError,
                    )
    except (OSError, ValueError, YoutubeDLError) as error:
        print(metadata_error(error, HTTPError), file=sys.stderr)
        return 1
    print(json.dumps(result, ensure_ascii=True, separators=(",", ":")))
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
