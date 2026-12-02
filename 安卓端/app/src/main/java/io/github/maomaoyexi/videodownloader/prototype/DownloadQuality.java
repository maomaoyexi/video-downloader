package io.github.maomaoyexi.videodownloader.prototype;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

final class DownloadQuality {
    static final int FULL_HD_60 = -2;
    private static final double MIN_60_FPS = 59.94;
    private static final Pattern FORMAT_ID = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}");

    private DownloadQuality() {}

    static final class Format {
        final int width;
        final int height;
        final double fps;

        private Format(int width, int height, double fps) {
            this.width = width;
            this.height = height;
            this.fps = fps;
        }

        String label() {
            String size = width + "×" + height;
            if (fps <= 0 || !Double.isFinite(fps)) return size;
            String rate = BigDecimal.valueOf(fps).setScale(2, RoundingMode.HALF_UP)
                    .stripTrailingZeros().toPlainString();
            return size + " · " + rate + " fps";
        }
    }

    static boolean manualTarget(int heightOption) {
        return heightOption > 0 || heightOption == FULL_HD_60;
    }

    static String frameRateFilter(int heightOption) {
        return heightOption == FULL_HD_60 ? "[fps<=?60]" : "";
    }

    static String targetLabel(int heightOption) {
        switch (heightOption) {
            case FULL_HD_60: return "1080p60";
            case 4320: return "8K";
            case 2160: return "4K";
            case 1440: return "2K";
            default: return heightOption + "p";
        }
    }

    static Format belowTarget(JSONObject selected, int heightOption) {
        return manualTarget(heightOption) ? downgrade(heightOption, selectedFormat(selected)) : null;
    }

    static Format selectedFormat(JSONObject selected) {
        if (selected == null) return null;
        // A comma-separated selection can end with an audio-only stream at the top level.
        JSONArray downloads = selected.optJSONArray("requested_downloads");
        if (downloads != null) {
            for (int i = 0; i < downloads.length(); i++) {
                Format format = videoFormat(downloads.optJSONObject(i));
                if (format != null) return format;
            }
        }
        return videoFormat(selected);
    }

    static String[] selectedFormatIds(JSONObject selected) {
        if (selected == null) return new String[0];
        JSONArray downloads = selected.optJSONArray("requested_downloads");
        JSONArray streams = selected.optJSONArray("requested_formats");
        if (downloads != null && downloads.length() > 1) return streamIds(downloads);
        if (streams != null) return streamIds(streams);

        String id = formatId(selected);
        return id != null && hasVideo(selected) ? new String[]{id} : new String[0];
    }

    private static String[] streamIds(JSONArray streams) {
        if (streams.length() != 2) return new String[0];
        JSONObject first = streams.optJSONObject(0);
        JSONObject second = streams.optJSONObject(1);
        boolean videoFirst = hasVideo(first);
        if (hasVideo(second) == videoFirst) return new String[0];
        JSONObject video = videoFirst ? first : second;
        JSONObject audio = videoFirst ? second : first;
        if (audio == null || !"none".equals(audio.optString("vcodec"))
                || "none".equals(audio.optString("acodec"))) return new String[0];
        String videoId = formatId(video);
        String audioId = formatId(audio);
        return videoId != null && audioId != null && !videoId.equals(audioId)
                ? new String[]{videoId, audioId} : new String[0];
    }

    private static String formatId(JSONObject format) {
        Object id = format.opt("format_id");
        return id instanceof String && FORMAT_ID.matcher((String) id).matches() ? (String) id : null;
    }

    private static boolean hasVideo(JSONObject format) {
        if (format == null) return false;
        Object codec = format.opt("vcodec");
        if ("none".equals(codec)) return false;
        if (codec instanceof String && !((String) codec).isEmpty()) return true;
        return format.optInt("width", 0) > 0 && format.optInt("height", 0) > 0;
    }

    static boolean belowTarget(int heightOption, int width, int height, double fps) {
        if (!manualTarget(heightOption) || width <= 0 || height <= 0) return false;
        int targetHeight = heightOption == FULL_HD_60 ? 1080 : heightOption;
        int shortEdge = Math.min(width, height);
        int longEdge = Math.max(width, height);
        // Portrait or cropped video can meet a tier along its long edge.
        if (shortEdge < targetHeight && longEdge * 9L < targetHeight * 16L) return true;
        return heightOption == FULL_HD_60 && Double.isFinite(fps) && fps > 0 && fps < MIN_60_FPS;
    }

    private static Format downgrade(int heightOption, Format format) {
        return format != null && belowTarget(heightOption, format.width, format.height, format.fps) ? format : null;
    }

    private static Format videoFormat(JSONObject selected) {
        if (selected == null) return null;
        JSONArray streams = selected.optJSONArray("requested_formats");
        if (streams != null) {
            for (int i = 0; i < streams.length(); i++) {
                Format format = readFormat(streams.optJSONObject(i));
                if (format != null) return format;
            }
        }
        return readFormat(selected);
    }

    private static Format readFormat(JSONObject stream) {
        if (stream == null || "none".equals(stream.optString("vcodec"))) return null;
        int width = stream.optInt("width", 0);
        int height = stream.optInt("height", 0);
        if (width <= 0 || height <= 0) return null;
        return new Format(width, height, stream.optDouble("fps", 0));
    }
}
