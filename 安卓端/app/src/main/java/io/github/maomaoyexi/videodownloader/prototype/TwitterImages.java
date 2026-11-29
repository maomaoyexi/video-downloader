package io.github.maomaoyexi.videodownloader.prototype;

import android.graphics.Bitmap;
import android.graphics.ImageDecoder;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class TwitterImages {
    static final String OUTPUT_MODE = "image";
    private static final Pattern FILE = Pattern.compile("x-media-([1-9][0-9]{0,2})\\.(jpg|png|webp|gif|avif|mp4)");
    private static final Pattern POST_ID = Pattern.compile("/status(?:es)?/([0-9]{1,20})(?:/|$)");

    final String title;
    final String author;
    final String videoUrl;
    final List<Image> files = new ArrayList<>();
    int skipped;

    enum Quality {
        LIGHT("light", 720, 78),
        STANDARD("standard", 1280, 86),
        ORIGINAL("original", 0, 0);

        final String id;
        final int maxSide;
        final int jpegQuality;

        Quality(String id, int maxSide, int jpegQuality) {
            this.id = id;
            this.maxSide = maxSide;
            this.jpegQuality = jpegQuality;
        }

        static Quality fromId(String id) {
            for (Quality quality : values()) {
                if (quality.id.equals(id)) return quality;
            }
            return null;
        }
    }

    static final class Image {
        final File source;
        final String name;
        final String mime;

        Image(File source, String name, String mime) {
            this.source = source;
            this.name = name;
            this.mime = mime;
        }

        Image resize(Quality quality) throws IOException {
            boolean[] scaled = {false};
            Bitmap bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(source), (decoder, info, data) -> {
                decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                int width = info.getSize().getWidth();
                int height = info.getSize().getHeight();
                int longest = Math.max(width, height);
                if (longest > quality.maxSide) {
                    scaled[0] = true;
                    decoder.setTargetSize(Math.max(1, (int) Math.round((double) width * quality.maxSide / longest)),
                            Math.max(1, (int) Math.round((double) height * quality.maxSide / longest)));
                }
            });
            File resized = new File(source.getParentFile(), "resized-" + source.getName());
            boolean keep = false;
            try {
                boolean alpha = bitmap.hasAlpha();
                try (OutputStream output = Files.newOutputStream(resized.toPath())) {
                    if (!bitmap.compress(alpha ? Bitmap.CompressFormat.PNG : Bitmap.CompressFormat.JPEG,
                            quality.jpegQuality, output)) {
                        throw new IOException("无法压缩 Twitter/X 图片。");
                    }
                }
                if (!scaled[0] && resized.length() >= source.length()) return this;
                String extension = alpha ? ".png" : ".jpg";
                keep = true;
                return new Image(resized, name.substring(0, name.lastIndexOf('.')) + extension,
                        alpha ? "image/png" : "image/jpeg");
            } finally {
                if (!keep) resized.delete();
                bitmap.recycle();
            }
        }
    }

    TwitterImages(String output, String url, File work) throws JSONException, IOException {
        JSONObject result = new JSONObject(output.trim());
        Matcher post = POST_ID.matcher(url);
        if (!post.find()) throw new IOException("无法识别 Twitter/X 帖子。");
        String id = post.group(1);
        author = result.optString("author");
        String safe = DownloadDestination.authorFolder(result.optString("title")).replaceAll("[\\p{Z}.]+$", "");
        if ("未知作者".equals(safe)) safe = "Twitter";
        int length = safe.codePointCount(0, safe.length());
        title = safe.substring(0, safe.offsetByCodePoints(0, Math.min(42, length))) + " [" + id + "]";
        int videoIndex = result.optInt("videoIndex");
        videoUrl = !result.getBoolean("video") ? null : videoIndex >= 1 && videoIndex <= 999
                ? url + "/video/" + videoIndex : url;
        skipped = result.optInt("skipped");
        JSONArray items = result.getJSONArray("files");
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.getJSONObject(i);
            String name = item.getString("name");
            Matcher match = FILE.matcher(name);
            if (!match.matches()) throw new IOException("无法识别 Twitter/X 附件。");
            File source = new File(work, name);
            if (!Files.isRegularFile(source.toPath(), LinkOption.NOFOLLOW_LINKS) || source.length() == 0) {
                skipped++;
                continue;
            }
            String ext = match.group(2);
            String mime = "mp4".equals(ext) ? "video/mp4" : "image/" + ("jpg".equals(ext) ? "jpeg" : ext);
            files.add(new Image(source, title + " (" + match.group(1) + ")." + ext, mime));
        }
    }
}
