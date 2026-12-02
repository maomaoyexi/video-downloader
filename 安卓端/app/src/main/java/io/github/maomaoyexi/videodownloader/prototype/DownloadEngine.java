package io.github.maomaoyexi.videodownloader.prototype;

import android.content.Context;

import com.yausername.youtubedl_android.YoutubeDL;
import com.yausername.youtubedl_android.YoutubeDLRequest;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

final class DownloadEngine {
    private static final int MAX_OUTPUT = 24 * 1024 * 1024;
    private static final int MAX_LINE = 4096;

    private final File work;
    private final File bin;
    private final File python;
    private final File ytDlp;
    private final Context context;
    private final String launcher;

    DownloadEngine(Context context, File work) throws Exception {
        YoutubeDL.getInstance().init(context);
        this.context = context;
        this.work = work;
        bin = new File(context.getApplicationInfo().nativeLibraryDir);
        File runtime = new File(context.getNoBackupFilesDir(), "youtubedl-android");
        python = new File(runtime, "packages/python/usr");
        ytDlp = new File(runtime, "yt-dlp/yt-dlp");
        launcher = readScript("download-engine.py");
    }

    private String readScript(String name) throws IOException {
        try (InputStream input = context.getAssets().open(name)) {
            ByteArrayOutputStream script = new ByteArrayOutputStream();
            byte[] block = new byte[4096];
            for (int count; (count = input.read(block)) != -1; ) script.write(block, 0, count);
            return new String(script.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    Response execute(YoutubeDLRequest request) throws IOException, InterruptedException {
        return execute(request, null);
    }

    Response execute(YoutubeDLRequest request, Consumer<String> progress) throws IOException, InterruptedException {
        List<String> arguments = new ArrayList<>();
        Collections.addAll(arguments, ytDlp.getPath(),
                "--js-runtimes", "quickjs:" + new File(bin, "libqjs.so").getPath(),
                "--ffmpeg-location", new File(bin, "libffmpeg.so").getPath());
        arguments.addAll(request.buildCommand());
        return run(arguments, progress);
    }

    Response twitterMedia(String url, String proxy, File cookieCopy, int rateLimitKiB)
            throws IOException, InterruptedException {
        return run(List.of("-c", readScript("twitter-media.py"), ytDlp.getPath(), url, work.getPath(),
                proxy, cookieCopy == null ? "" : cookieCopy.getPath(), Integer.toString(rateLimitKiB), "download"), null);
    }

    Response inspectTwitterMedia(String url, String proxy, File cookieCopy) throws IOException, InterruptedException {
        return run(List.of("-c", readScript("twitter-media.py"), ytDlp.getPath(), url, work.getPath(),
                proxy, cookieCopy == null ? "" : cookieCopy.getPath(), "0", "probe"), null);
    }

    private Response run(List<String> arguments, Consumer<String> progress) throws IOException, InterruptedException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        List<String> command = new ArrayList<>();
        Collections.addAll(command, new File(bin, "libpython.so").getPath(), "-c", launcher);
        command.addAll(arguments);
        ProcessBuilder builder = new ProcessBuilder(command);
        Map<String, String> environment = builder.environment();
        environment.put("LD_LIBRARY_PATH", new File(python, "lib").getPath());
        environment.put("SSL_CERT_FILE", new File(python, "etc/tls/cert.pem").getPath());
        environment.put("PATH", environment.getOrDefault("PATH", "/system/bin") + ":" + bin.getPath());
        environment.put("PYTHONHOME", python.getPath());
        environment.put("HOME", python.getPath());
        environment.put("TMPDIR", work.getPath());

        Process process = builder.start();
        Output stdout = new Output(process.getInputStream(), progress);
        Output stderr = new Output(process.getErrorStream(), null);
        try {
            stdout.start();
            stderr.start();
            int code = process.waitFor();
            stdout.join(3000);
            stderr.join(3000);
            if (stdout.isAlive() || stderr.isAlive()) throw new IOException("下载引擎未关闭输出。");
            if (stdout.failure != null) throw stdout.failure;
            if (stderr.failure != null) throw stderr.failure;
            String errors = stderr.text();
            if (code != 0) throw new IOException(errors.isEmpty() ? "下载引擎退出（" + code + "）" : errors);
            if (progress == null && stdout.truncated) throw new IOException("下载引擎返回的数据过大。");
            return new Response(progress == null ? stdout.text() : "", errors);
        } finally {
            stop(process);
        }
    }

    private static void stop(Process process) {
        try {
            process.getOutputStream().close();
        } catch (IOException ignored) {
            // The control pipe may already be closed after normal exit.
        }
        boolean interrupted = Thread.interrupted();
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            boolean forced = false;
            while (process.isAlive()) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    if (forced) break;
                    process.destroyForcibly();
                    forced = true;
                    deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
                    continue;
                }
                try {
                    process.waitFor(remaining, TimeUnit.NANOSECONDS);
                } catch (InterruptedException canceledAgain) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    static final class Response {
        private final String out;
        private final String err;

        Response(String out, String err) {
            this.out = out;
            this.err = err;
        }

        String getOut() { return out; }
        String getErr() { return err; }
    }

    private static final class Output extends Thread {
        private final InputStream input;
        private final Consumer<String> progress;
        private final ByteArrayOutputStream captured = new ByteArrayOutputStream();
        private boolean truncated;
        private IOException failure;

        Output(InputStream input, Consumer<String> progress) {
            super("download-engine-output");
            setDaemon(true);
            this.input = input;
            this.progress = progress;
        }

        @Override public void run() {
            try (InputStream stream = input) {
                ByteArrayOutputStream line = new ByteArrayOutputStream();
                byte[] block = new byte[4096];
                for (int count; (count = stream.read(block)) != -1; ) {
                    if (progress == null) {
                        int keep = Math.min(count, MAX_OUTPUT - captured.size());
                        captured.write(block, 0, keep);
                        truncated |= keep < count;
                        continue;
                    }
                    for (int index = 0; index < count; index++) {
                        byte current = block[index];
                        if (current == '\n' || current == '\r') {
                            if (line.size() > 0) progress.accept(new String(line.toByteArray(), StandardCharsets.UTF_8));
                            line.reset();
                        } else if (line.size() < MAX_LINE) {
                            line.write(current);
                        }
                    }
                }
            } catch (IOException error) {
                failure = error;
            } catch (RuntimeException error) {
                failure = new IOException("无法读取下载进度。", error);
            }
        }

        String text() {
            return new String(captured.toByteArray(), StandardCharsets.UTF_8);
        }
    }
}
