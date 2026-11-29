import io
import json
import runpy
import sys
import tempfile
import unittest
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path
from unittest import mock
from urllib.request import Request as UrllibRequest


ANDROID = Path(__file__).resolve().parents[2]
CORE = ANDROID / ".build" / "override-res" / "raw" / "ytdlp"
sys.path.insert(0, str(CORE))

from yt_dlp import YoutubeDL
from yt_dlp.extractor.twitter import TwitterIE
from yt_dlp.networking._urllib import UrllibRH
from yt_dlp.networking.common import Response
from yt_dlp.utils import ExtractorError


SCRIPT = runpy.run_path(str(ANDROID / "app" / "src" / "main" / "assets" / "twitter-media.py"))
POST = "https://x.com/example/status/1234"
PHOTO_URL = "https://pbs.twimg.com/media/test-a.jpg"
GIF_URL = "https://video.twimg.com/tweet_video/test-b.mp4"
JPEG = b"\xff\xd8\xff\xe0" + b"\x00" * 64
MP4 = b"\x00\x00\x00\x18ftypmp42" + b"\x00" * 64


def photo(url=PHOTO_URL):
    return {"type": "photo", "media_url_https": url}


def gif():
    return {
        "type": "animated_gif",
        "video_info": {"variants": [
            {"content_type": "video/mp4", "url": GIF_URL, "bitrate": 100},
            {"content_type": "video/mp4", "url": "https://example.com/bad.mp4", "bitrate": 200},
        ]},
    }


def video(media_id, extension="mp4"):
    return {
        "type": "video",
        "id": media_id,
        "video_info": {"variants": [{"url": f"https://video.twimg.com/{media_id}.{extension}"}]},
    }


def post(*media, **details):
    return {"full_text": "测试媒体 https://t.co/example", "user": {"name": "测试作者"},
            "extended_entities": {"media": list(media)}, **details}


class TwitterMediaTest(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.work = Path(work.name)
        self.requests = []

    def run_media(self, status, suffix="", send=None, proxy="", cookies="", action=None):
        output = io.StringIO()
        errors = io.StringIO()
        arguments = [str(CORE), POST + suffix, str(self.work), proxy, cookies, "0"]
        if action is not None:
            arguments.append(action)
        with mock.patch.object(TwitterIE, "_extract_status", return_value=status) as extract, \
                mock.patch.object(UrllibRH, "_send", autospec=True, side_effect=send or self.open_url), \
                redirect_stdout(output), redirect_stderr(errors):
            exit_code = SCRIPT["main"](arguments)
        self.assertEqual(exit_code, 0, errors.getvalue())
        extract.assert_called_once_with("1234")
        return json.loads(output.getvalue())

    def open_url(self, handler, request):
        url = request.url
        self.requests.append(url)
        body = JPEG if url.startswith("https://pbs.twimg.com/") else MP4
        return Response(io.BytesIO(body), url, {"Content-Length": str(len(body))})

    def test_probe_recognizes_mixed_attachments_without_downloading(self):
        status = post(video(1), photo(), gif(), video(4, "m3u8"))
        result = self.run_media(status, action="probe")
        self.assertEqual(result, {
            "title": "测试媒体", "hasGif": True, "hasPhoto": True,
            "coverVideoUrl": POST + "/video/1",
            "entries": [
                {"ordinal": 1, "kind": "video", "title": "视频", "url": POST + "/video/1"},
                {"ordinal": 2, "kind": "photo", "title": "图片", "url": POST + "/photo/2"},
                {"ordinal": 3, "kind": "gif", "title": "GIF", "url": POST + "/video/3"},
                {"ordinal": 4, "kind": "video", "title": "视频", "url": POST + "/video/4"},
            ],
        })
        self.assertEqual(self.requests, [])
        self.assertEqual(list(self.work.iterdir()), [])

    def test_probe_preserves_positions_and_scope_for_quoted_media(self):
        quoted = post(photo("https://example.com/media/unavailable.jpg"), video(2), gif())
        result = self.run_media(post(quoted_status=quoted), action="probe")
        self.assertEqual(result["entries"], [
            {"ordinal": 2, "kind": "video", "title": "视频", "url": POST + "/video/2"},
            {"ordinal": 3, "kind": "gif", "title": "GIF", "url": POST + "/video/3"},
        ])
        result = self.run_media(post(photo(), quoted_status=quoted), action="probe")
        self.assertEqual(result["entries"], [
            {"ordinal": 1, "kind": "photo", "title": "图片", "url": POST + "/photo/1"},
        ])
        self.assertEqual(self.requests, [])

    def test_catalog_video_links_select_distinct_videos_with_yt_dlp(self):
        mixed = post(video(101), photo(), gif(), video(202))
        for status in (mixed, post(quoted_status=mixed)):
            with self.subTest(quoted=status is not mixed):
                entries = self.run_media(status, action="probe")["entries"]
                options = {"noplaylist": True, "quiet": True, "cachedir": False}
                with YoutubeDL(options, auto_init=False) as ydl, \
                        mock.patch.object(TwitterIE, "_extract_status", return_value=status):
                    extractor = TwitterIE(ydl)
                    selected = [extractor._real_extract(entry["url"]) for entry in entries
                                if entry["kind"] == "video"]
                self.assertEqual([item["id"] for item in selected], ["101", "202"])
                self.assertEqual([item["formats"][0]["url"] for item in selected], [
                    "https://video.twimg.com/101.mp4", "https://video.twimg.com/202.mp4",
                ])

    def test_probe_obeys_media_type_and_explicit_attachment_position(self):
        ordinary_video = video(3)
        mixed = post(photo(), gif(), ordinary_video)
        cases = (
            (post(photo()), "", False, True, ""),
            (post(gif()), "", True, False, ""),
            (post(ordinary_video), "", False, False, POST + "/video/1"),
            (mixed, "/photo/1", False, True, ""),
            (mixed, "/photo/2", True, False, ""),
            (mixed, "/video/2", True, False, ""),
            (mixed, "/video/3", False, False, POST + "/video/3"),
            (mixed, "/video/1", False, False, ""),
            (mixed, "/photo/4", False, False, ""),
            (post(photo("https://example.com/media/invalid.jpg")), "", False, False, ""),
        )
        for status, suffix, has_gif, has_photo, cover_video in cases:
            with self.subTest(status=status, suffix=suffix):
                result = self.run_media(status, suffix, action="probe")
                self.assertEqual((result["hasGif"], result["hasPhoto"]), (has_gif, has_photo))
                self.assertEqual(result["coverVideoUrl"], cover_video)
        self.assertEqual(self.requests, [])

    def test_native_gif_from_image_cdn_is_detected_and_downloaded_as_gif(self):
        body = b"GIF89a" + b"\x00" * 64
        native = post(photo("https://pbs.twimg.com/media/test-a?format=gif&name=small"))

        def send_gif(handler, request):
            self.assertEqual(request.url, "https://pbs.twimg.com/media/test-a?name=orig&format=gif")
            return Response(io.BytesIO(body), request.url, {"Content-Length": str(len(body))})

        result = self.run_media(native, action="probe")
        self.assertTrue(result["hasGif"])
        self.assertFalse(result["hasPhoto"])
        self.assertEqual(result["entries"], [
            {"ordinal": 1, "kind": "gif", "title": "GIF", "url": POST + "/photo/1"},
        ])
        self.assertEqual(self.requests, [])
        result = self.run_media(native, send=send_gif, action="download")
        self.assertEqual(result["files"], [{"name": "x-media-1.gif", "kind": "gif"}])
        self.assertEqual((self.work / "x-media-1.gif").read_bytes(), body)

    def test_mixed_post_keeps_original_photo_and_mime_and_selects_first_regular_video(self):
        result = self.run_media(post(photo(), gif(), {"type": "video"}, {"type": "video"}, photo()))
        self.assertEqual(result, {
            "title": "测试媒体", "author": "测试作者", "video": True, "videoIndex": 3, "skipped": 0,
            "files": [{"name": "x-media-1.jpg", "kind": "photo"}, {"name": "x-media-2.mp4", "kind": "gif"}],
        })
        self.assertEqual(self.requests, [PHOTO_URL + "?name=orig", GIF_URL])
        self.assertEqual((self.work / "x-media-1.jpg").read_bytes(), JPEG)
        self.assertEqual((self.work / "x-media-2.mp4").read_bytes(), MP4)

    def test_explicit_index_uses_original_attachment_positions(self):
        status = post(photo(), gif(), {"type": "video"})
        animation = self.run_media(status, "/photo/2")
        self.assertEqual(animation["files"], [{"name": "x-media-2.mp4", "kind": "gif"}])
        self.assertFalse(animation["video"])
        self.assertEqual(self.run_media(status, "/photo/3")["files"], [])
        self.assertTrue(self.run_media(status, "/video/3")["video"])
        self.assertFalse(self.run_media(status, "/video/1")["video"])

    def test_photo_only_quote_and_video_card_preserve_scope(self):
        result = self.run_media(post(quoted_status=post(photo())))
        self.assertEqual(len(result["files"]), 1)
        self.assertFalse(result["video"])
        card = {"name": "unified_card", "binding_values": {"unified_card": {"string_value": json.dumps({
            "media_entities": {"1": {"type": "video"},
                               "2": photo("https://pbs.twimg.com/media/card-photo.jpg")},
        })}}}
        mixed = self.run_media(post(card=card))
        self.assertTrue(mixed["video"])
        self.assertEqual(mixed["files"], [{"name": "x-media-1.jpg", "kind": "photo"}])
        self.assertEqual(self.requests[-1], "https://pbs.twimg.com/media/card-photo.jpg?name=orig")
        self.assertFalse(self.run_media(post(entities={"urls": [{"expanded_url": "https://example.com"}]}))["video"])

    def test_rejects_false_hosts_and_invalid_or_incomplete_media(self):
        def wrong_response(handler, request):
            if "test-a" in request.url:
                return Response(io.BytesIO(JPEG), request.url, {"Content-Length": str(len(JPEG) + 1)})
            return Response(io.BytesIO(b"<html>Error</html>"), request.url, {})

        result = self.run_media(post(photo(), photo("https://pbs.twimg.com/media/test-b.jpg"),
                                     photo("https://pbs.twimg.com.example.org/media/test-c.jpg")), send=wrong_response)
        self.assertEqual(result["skipped"], 3)
        self.assertEqual(result["files"], [])
        self.assertEqual(list(self.work.iterdir()), [])

    def test_redirect_filter_checks_before_connecting_and_reuses_proxy(self):
        def check_handler(handler, request):
            self.assertEqual(handler.proxies["all"], "socks5h://127.0.0.1:9292")
            opener = handler._get_instance(proxies=handler.proxies, cookiejar=handler.cookiejar)
            redirects = [candidate for candidate in opener.handlers if hasattr(candidate, "redirect_request")]
            self.assertEqual(type(redirects[0]).__name__, "MediaRedirect")
            source = UrllibRequest(request.url)
            fp = io.BytesIO()
            with self.assertRaises(OSError):
                redirects[0].redirect_request(source, fp, 302, "found", {},
                                              "https://example.org/media/test-a.jpg")
            self.assertTrue(fp.closed)
            same_host = PHOTO_URL + "?name=orig&format=jpg"
            self.assertEqual(redirects[0].redirect_request(source, io.BytesIO(), 302, "found", {}, same_host).full_url,
                             same_host)
            return self.open_url(handler, request)

        result = self.run_media(post(photo()), send=check_handler, proxy="socks5://127.0.0.1:9292")
        self.assertEqual(len(result["files"]), 1)

    def test_metadata_reads_existing_cookie_file(self):
        cookies = self.work / "twitter.cookies.txt"
        cookies.write_text(
            "# Netscape HTTP Cookie File\n#HttpOnly_.x.com\tTRUE\t/\tTRUE\t0\tauth_token\tsynthetic\n",
            encoding="ascii",
        )
        output = io.StringIO()
        with mock.patch.object(TwitterIE, "_extract_status", autospec=True,
                               side_effect=lambda extractor, _: post() if extractor.is_logged_in else None), \
                redirect_stdout(output):
            result = SCRIPT["main"]([str(CORE), POST, str(self.work), "", str(cookies), "0"])
        self.assertEqual(result, 0)
        self.assertEqual(json.loads(output.getvalue())["author"], "测试作者")
        self.assertNotIn("synthetic", output.getvalue())

    def test_metadata_error_classifies_login_and_omits_raw_text(self):
        output = io.StringIO()
        errors = io.StringIO()
        with mock.patch.object(TwitterIE, "_extract_status",
                               side_effect=ExtractorError("This post requires authentication. HIDDEN_DATA")), \
                redirect_stdout(output), redirect_stderr(errors):
            result = SCRIPT["main"]([str(CORE), POST, str(self.work), "", "", "0"])
        self.assertEqual(result, 1)
        self.assertEqual(output.getvalue(), "")
        self.assertEqual(errors.getvalue().strip(), "requires authentication")


if __name__ == "__main__":
    unittest.main()
