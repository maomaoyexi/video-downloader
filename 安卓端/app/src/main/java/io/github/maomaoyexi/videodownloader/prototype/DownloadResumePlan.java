package io.github.maomaoyexi.videodownloader.prototype;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class DownloadResumePlan {
    private static final String[] STREAM_FIELDS = {
            "format_id", "protocol", "ext", "vcodec", "acodec", "width", "height", "fps",
            "audio_channels", "language", "filesize"
    };

    private DownloadResumePlan() {}

    static JSONObject fromProbe(JSONObject metadata, boolean bilibili, boolean silent) throws JSONException {
        String extractor = metadata.optString("extractor_key");
        String identity = metadata.optString("id");
        if (bilibili ? !"BiliBili".equals(extractor) || !identity.matches("BV[A-Za-z0-9]+(?:_p[0-9]+)?")
                : !"Youtube".equals(extractor) || !identity.matches("[A-Za-z0-9_-]{11}")) return null;
        String liveStatus = metadata.optString("live_status");
        if (!liveStatus.isEmpty() && !"not_live".equals(liveStatus)) return null;
        JSONArray streams = metadata.optJSONArray("requested_formats");
        if (streams == null) streams = new JSONArray().put(metadata);
        if (streams.length() < 1 || streams.length() > 2) return null;

        JSONArray keys = new JSONArray();
        List<String> filters = new ArrayList<>();
        for (int index = 0; index < streams.length(); index++) {
            JSONObject stream = streams.getJSONObject(index);
            String protocol = stream.optString("protocol");
            String id = stream.optString("format_id");
            if (!("https".equals(protocol) || "http".equals(protocol))
                    || !id.matches("[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}")
                    || !stream.optString("ext").matches("[a-z0-9]{2,6}")) return null;
            JSONArray key = new JSONArray();
            for (String field : STREAM_FIELDS) key.put(stream.optString(field));
            if (bilibili) {
                // Bilibili can reassign the same part number and format ID to a different media object.
                String name = mediaFileName(stream.optString("url"));
                if (name == null) return null;
                key.put(name);
            }
            keys.put(key);
            filters.add("b*[format_id='" + id + "']");
        }
        if (filters.size() == 2 && filters.get(0).equals(filters.get(1))) return null;
        boolean separate = silent && streams.length() == 2;
        return new JSONObject().put("selector", String.join(separate ? "," : "+", filters))
                .put("identity", identity).put("extractor", extractor).put("separate", separate)
                .put("fingerprint", digest(keys.toString())).put("title", displayValue(metadata.optString("title")))
                .put("author", displayValue(metadata.optString(bilibili ? "uploader" : "channel")));
    }

    static boolean matches(JSONObject saved, JSONObject current) throws JSONException {
        for (String key : new String[]{"identity", "extractor", "selector", "fingerprint"}) {
            if (!saved.getString(key).equals(current.getString(key))) return false;
        }
        return saved.getBoolean("separate") == current.getBoolean("separate");
    }

    static String resumeLink(JSONObject plan) throws JSONException {
        String id = plan.getString("identity");
        if ("Youtube".equals(plan.getString("extractor"))) return "https://www.youtube.com/watch?v=" + id;
        return "https://www.bilibili.com/video/" + id.replace("_p", "?p=");
    }

    static String outputStem(JSONObject plan) throws JSONException {
        String title = plan.getString("title").replaceAll("[\\p{Cntrl}<>:\"/\\\\|?*]", "_").trim();
        if (title.isEmpty()) title = "视频";
        int count = title.codePointCount(0, title.length());
        return title.substring(0, title.offsetByCodePoints(0, Math.min(count, 42)))
                + " [" + plan.getString("identity") + "]";
    }

    private static String displayValue(String value) {
        return value.length() > 256 ? value.substring(0, value.offsetByCodePoints(0, 128)) : value;
    }

    private static String mediaFileName(String url) {
        try {
            String path = URI.create(url).getPath();
            if (path == null) return null;
            String name = path.substring(path.lastIndexOf('/') + 1);
            return name.matches("[A-Za-z0-9_-]+\\.[A-Za-z0-9]+") ? name : null;
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    private static String digest(String value) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder encoded = new StringBuilder(hash.length * 2);
            for (byte part : hash) encoded.append(String.format(Locale.ROOT, "%02x", part & 0xff));
            return encoded.toString();
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }
}
