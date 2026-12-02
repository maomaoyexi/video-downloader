package io.github.maomaoyexi.videodownloader.prototype;

import java.util.Arrays;
import org.json.JSONObject;

public final class DownloadQualityTest {
    public static void main(String[] args) throws Exception {
        DownloadQuality.Format merged = DownloadQuality.belowTarget(new JSONObject("{"
                + "\"width\":3840,\"height\":2160,"
                + "\"formats\":[{\"width\":3840,\"height\":2160}],"
                + "\"requested_formats\":[{\"vcodec\":\"none\"},"
                + "{\"vcodec\":\"avc1\",\"width\":1920,\"height\":1080,\"fps\":29.97}]}"), 2160);
        expectFormat(merged, 1920, 1080);
        if (merged.fps != 29.97 || !"1920×1080 · 29.97 fps".equals(merged.label())) {
            throw new AssertionError("实际画质未保留帧率");
        }

        DownloadQuality.Format separate = DownloadQuality.belowTarget(new JSONObject("{"
                + "\"vcodec\":\"none\",\"requested_downloads\":["
                + "{\"vcodec\":\"avc1\",\"width\":854,\"height\":480},{\"vcodec\":\"none\"}]}"), 2160);
        expectFormat(separate, 854, 480);

        JSONObject slower = new JSONObject("{\"width\":1920,\"height\":1080,\"fps\":30}");
        expectFormat(DownloadQuality.belowTarget(slower, DownloadQuality.FULL_HD_60), 1920, 1080);
        expectAllowed(slower, 1080);
        expectAllowed(slower, -1);
        expectAllowed(slower, 0);
        expectAllowed(new JSONObject("{\"width\":1920,\"height\":1080,\"fps\":59.94}"), DownloadQuality.FULL_HD_60);
        expectAllowed(new JSONObject("{\"width\":1920,\"height\":1080}"), DownloadQuality.FULL_HD_60);

        expectAllowed(new JSONObject("{\"width\":3840,\"height\":1600}"), 2160);
        expectAllowed(new JSONObject("{\"width\":1600,\"height\":3840}"), 2160);
        expectFormat(DownloadQuality.belowTarget(new JSONObject("{\"width\":1080,\"height\":1920}"), 2160), 1080, 1920);
        expectAllowed(new JSONObject("{\"width\":854,\"height\":480,\"vcodec\":\"none\"}"), 2160);
        expectAllowed(new JSONObject("{\"width\":854}"), 2160);
        expectAllowed(new JSONObject("{\"formats\":[{\"width\":854,\"height\":480}]}"), 2160);
        exactSelectors();
        System.out.println("下载前画质判断通过，覆盖合并流、独立流、宽屏、竖屏、帧率、缺失数据及精确格式。");
    }

    private static void exactSelectors() throws Exception {
        expectIds("{\"format_id\":\"mp4\",\"width\":3840,\"height\":2160}", "mp4");
        expectIds("{\"format_id\":\"137+140\",\"requested_formats\":["
                + "{\"format_id\":\"140\",\"vcodec\":\"none\",\"acodec\":\"aac\"},"
                + "{\"format_id\":\"137\",\"vcodec\":\"avc1\",\"acodec\":\"none\"}]}", "137", "140");
        expectIds("{\"vcodec\":\"none\",\"requested_downloads\":["
                + "{\"format_id\":\"video-id.1\",\"vcodec\":\"avc1\"},"
                + "{\"format_id\":\"audio_id\",\"vcodec\":\"none\"}]}", "video-id.1", "audio_id");
        expectIds("{\"format_id\":\"137/18\",\"vcodec\":\"avc1\"}");
        expectIds("{\"format_id\":137,\"vcodec\":\"avc1\"}");
        expectIds("{\"format_id\":\"137\",\"vcodec\":null}");
        expectIds("{\"requested_formats\":[{\"format_id\":\"same\",\"vcodec\":\"avc1\"},"
                + "{\"format_id\":\"same\",\"vcodec\":\"none\"}]}");
        expectIds("{\"requested_formats\":[{\"format_id\":\"137\",\"vcodec\":\"avc1\"},"
                + "{\"format_id\":\"18\",\"vcodec\":\"avc1\"}]}");
        expectIds("{\"requested_formats\":[{\"format_id\":\"137\",\"vcodec\":\"avc1\"},"
                + "{\"vcodec\":\"none\"}]}");
    }

    private static void expectIds(String selected, String... expected) throws Exception {
        if (!Arrays.equals(DownloadQuality.selectedFormatIds(new JSONObject(selected)), expected)) {
            throw new AssertionError("选定的格式 ID 与预期不符");
        }
    }

    private static void expectFormat(DownloadQuality.Format format, int width, int height) {
        if (format == null || format.width != width || format.height != height) {
            throw new AssertionError("未找到预期的较低画质 " + width + "×" + height);
        }
    }

    private static void expectAllowed(JSONObject selected, int heightOption) {
        if (DownloadQuality.belowTarget(selected, heightOption) != null) {
            throw new AssertionError("该视频无需降档确认，目标为 " + heightOption);
        }
    }
}
