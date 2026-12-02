package io.github.maomaoyexi.videodownloader.prototype;

import org.json.JSONArray;
import org.json.JSONObject;

public final class DownloadResumePlanTest {
    public static void main(String[] args) throws Exception {
        JSONObject video = format("30080", "mp4", "avc1", "none", "314159-1-30080.m4s");
        JSONObject audio = format("30280", "m4a", "none", "mp4a", "314159-1-30280.m4s");
        JSONObject multi = new JSONObject().put("extractor_key", "BiliBili").put("id", "BV1234567890_p2")
                .put("title", "视频/片段").put("requested_formats", new JSONArray().put(video).put(audio));
        JSONObject separate = DownloadResumePlan.fromProbe(multi, true, true);
        check("https://www.bilibili.com/video/BV1234567890?p=2".equals(DownloadResumePlan.resumeLink(separate)));
        check("b*[format_id='30080'],b*[format_id='30280']".equals(separate.getString("selector")));
        check("视频_片段 [BV1234567890_p2]".equals(DownloadResumePlan.outputStem(separate)));
        check(!separate.toString().contains("314159-1"));
        check(!separate.toString().contains("signed-token"));
        JSONObject combined = DownloadResumePlan.fromProbe(multi, true, false);
        check("b*[format_id='30080']+b*[format_id='30280']".equals(combined.getString("selector")));
        check(!DownloadResumePlan.matches(combined, separate));

        audio.put("url", "https://other.invalid/new/cdn/314159-1-30280.m4s?new-signed-token");
        multi.put("title", "改名后的视频");
        check(DownloadResumePlan.matches(separate, DownloadResumePlan.fromProbe(multi, true, true)));
        multi.put("id", "BV1234567890_p3");
        check(!DownloadResumePlan.matches(separate, DownloadResumePlan.fromProbe(multi, true, true)));
        multi.put("id", "BV1234567890_p2");
        audio.put("url", "https://other.invalid/new/cdn/999999-1-30280.m4s");
        check(!DownloadResumePlan.matches(separate, DownloadResumePlan.fromProbe(multi, true, true)));
        audio.put("protocol", "m3u8_native");
        check(DownloadResumePlan.fromProbe(multi, true, true) == null);

        JSONObject youtubeAudio = format("140", "m4a", "none", "mp4a", "videoplayback")
                .put("extractor_key", "Youtube").put("id", "abcdEFG1234").put("live_status", "not_live");
        JSONObject youtube = DownloadResumePlan.fromProbe(youtubeAudio, false, false);
        check("b*[format_id='140']".equals(youtube.getString("selector")));
        check("https://www.youtube.com/watch?v=abcdEFG1234".equals(DownloadResumePlan.resumeLink(youtube)));
        youtubeAudio.put("filesize", 16000);
        check(!DownloadResumePlan.matches(youtube, DownloadResumePlan.fromProbe(youtubeAudio, false, false)));
        youtubeAudio.put("live_status", "was_live");
        check(DownloadResumePlan.fromProbe(youtubeAudio, false, false) == null);
        System.out.println("DownloadResumePlanTest passed");
    }

    private static JSONObject format(String id, String ext, String video, String audio, String file) throws Exception {
        return new JSONObject().put("format_id", id).put("ext", ext).put("vcodec", video).put("acodec", audio)
                .put("protocol", "https").put("url", "https://example.invalid/" + file + "?signed-token");
    }

    private static void check(boolean condition) {
        if (!condition) throw new AssertionError();
    }
}
