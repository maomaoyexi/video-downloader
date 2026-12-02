package io.github.maomaoyexi.videodownloader.prototype;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** Temporary, application-owned receiver reachable only on this phone. */
final class BrowserCookieReceiver {
    private static final String PATH = "/cookie-bridge/v1/";
    private static final String PREFS = "debug_cookie_bridge";
    private static final String PAIRING_KEY = "pairing_key";
    private static final long VALID_SECONDS = 60;
    private static final int MAX_CLIENTS = 4;
    private static final int HEADER_LIMIT = 8192;
    private static final int IV_BYTES = 12;
    private static final int TAG_BYTES = 16;
    // The existing cookies.txt importer accepts at most 2 MiB.
    private static final int BODY_LIMIT = 2 * 1024 * 1024 + IV_BYTES + TAG_BYTES;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder ENCODE = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DECODE = Base64.getUrlDecoder();
    private static final byte[] KEY_LABEL = utf8("cookie-bridge-v1 encryption");
    private static final String WAITING_PAGE = "<!doctype html><html lang=\"zh-CN\"><meta charset=\"utf-8\">"
            + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
            + "<title>下载工具 · 获取 Cookie</title><body><h1>获取 Cookie</h1>"
            + "<p id=\"cookie-bridge-status\">等待已配对的扩展回传。完成后按返回键回到下载工具。</p></body></html>";
    private static final String CANCELLED = "已取消从浏览器获取 Cookie。";
    private static final String TIMED_OUT = "获取超时。请确认所选浏览器已安装扩展并完成配对，再试一次。";
    private static Session active;

    private BrowserCookieReceiver() {}

    static synchronized String pairingCode(Context context) {
        String value = preferences(context).getString(PAIRING_KEY, null);
        return value != null ? value : rotatePairingCode(context);
    }

    static synchronized String rotatePairingCode(Context context) {
        if (active != null) throw new IllegalStateException("正在获取 Cookie，请稍后再重置配对。");
        String code = ENCODE.encodeToString(randomBytes(32));
        if (!preferences(context).edit().putString(PAIRING_KEY, code).commit()) {
            throw new IllegalStateException("无法保存配对码。");
        }
        return code;
    }

    static synchronized Session current() {
        return active;
    }

    static synchronized Session start(Context context, PlatformCookies.Platform platform, String token)
            throws IOException {
        if (active != null) throw new IOException("已有一个获取 Cookie 的请求正在进行。");
        String code = preferences(context).getString(PAIRING_KEY, null);
        if (code == null) throw new IOException("请先配对浏览器扩展。");
        byte[] key = DECODE.decode(code);
        try {
            active = new Session(context.getApplicationContext(), key, platform, token);
        } finally {
            Arrays.fill(key, (byte) 0);
        }
        Thread thread = new Thread(active::serve, "debug-cookie-bridge");
        thread.start();
        return active;
    }

    private static synchronized void clear(Session session) {
        if (active == session) active = null;
    }

    static final class Session {
        final String url;
        final PlatformCookies.Platform platform;
        private final Context context;
        private final String token;
        private final ServerSocket server;
        private final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(VALID_SECONDS);
        private final long expirySeconds = System.currentTimeMillis() / 1000 + VALID_SECONDS;
        private final String nonce = ENCODE.encodeToString(randomBytes(16));
        private final String host;
        private final byte[] request;
        private final byte[] encryptionKey;
        private final Set<Socket> clients = new HashSet<>();
        private Socket postingClient;
        private String cancelReason;

        private Session(Context context, byte[] key, PlatformCookies.Platform platform, String token) throws IOException {
            this.context = context;
            this.platform = platform;
            this.token = token;
            this.encryptionKey = sign(key, KEY_LABEL);
            this.server = new ServerSocket(0, MAX_CLIENTS, InetAddress.getByAddress(new byte[]{127, 0, 0, 1}));
            String port = Integer.toString(server.getLocalPort());
            String expiry = Long.toString(expirySeconds);
            this.host = "127.0.0.1:" + port;
            this.request = utf8(String.join("\n", "cookie-bridge-v1", port, platform.id, nonce, expiry));
            this.url = "http://" + host + PATH + '#' + platform.id + '.' + nonce + '.' + expiry + '.'
                    + ENCODE.encodeToString(sign(key, request));
        }

        synchronized boolean isWaiting() {
            return !server.isClosed();
        }

        void cancel() {
            cancel(CANCELLED);
        }

        synchronized void cancel(String message) {
            if (server.isClosed()) return;
            cancelReason = message;
            closeQuietly(server);
        }

        private void serve() {
            String failure = platform == PlatformCookies.Platform.TWITTER
                    ? "获取超时。请确认已安装 1.0.0 或更新版本的扩展，并在扩展中授权 Twitter/X。"
                    : TIMED_OUT;
            try {
                while (!server.isClosed()) {
                    server.setSoTimeout(timeRemaining());
                    acceptClient(server.accept());
                }
            } catch (SocketTimeoutException ignored) {
                // The request expired.
            } catch (IOException error) {
                failure = "无法继续接收浏览器回传。";
            } finally {
                boolean savedByClient;
                synchronized (this) {
                    closeQuietly(server);
                    for (Socket client : clients) {
                        if (client != postingClient) closeQuietly(client);
                    }
                    Arrays.fill(encryptionKey, (byte) 0);
                    if (cancelReason != null) failure = cancelReason;
                    savedByClient = postingClient != null;
                }
                if (!savedByClient) {
                    try {
                        DownloadService.closeCookiePicker(platform, token, failure);
                    } finally {
                        clear(this);
                    }
                }
            }
        }

        private synchronized void acceptClient(Socket connection) {
            if (server.isClosed() || clients.size() >= MAX_CLIENTS) {
                closeQuietly(connection);
                return;
            }
            // Chromium may open idle HTTP sockets before issuing the actual request.
            clients.add(connection);
            new Thread(() -> {
                try (Socket client = connection) {
                    handle(client);
                } catch (IOException ignored) {
                    // A disconnected or malformed client can retry only until the deadline.
                } finally {
                    synchronized (Session.this) {
                        clients.remove(connection);
                    }
                }
            }, "debug-cookie-bridge-client").start();
        }

        private void handle(Socket connection) throws IOException {
            InputStream input = new BufferedInputStream(new FilterInputStream(connection.getInputStream()) {
                @Override public int read(byte[] bytes, int off, int len) throws IOException {
                    connection.setSoTimeout(Math.min(timeRemaining(), 5_000));
                    return in.read(bytes, off, len);
                }
            });
            OutputStream output = connection.getOutputStream();
            HeaderReader headers = new HeaderReader(input);
            String line = headers.line();
            Map<String, String> fields = new HashMap<>();
            for (String header; !(header = headers.line()).isEmpty(); ) {
                int separator = header.indexOf(':');
                if (separator < 1) throw new IOException("Malformed request");
                String name = header.substring(0, separator).toLowerCase(Locale.ROOT);
                if (fields.putIfAbsent(name, header.substring(separator + 1).trim()) != null) {
                    throw new IOException("Duplicate header");
                }
            }
            if (!host.equals(fields.get("host"))) {
                writeResponse(output, "400 Bad Request", "text/plain", "");
                return;
            }
            if (("GET " + PATH + " HTTP/1.1").equals(line)) {
                writeResponse(output, "200 OK", "text/html; charset=utf-8", WAITING_PAGE, true);
                return;
            }
            if (!("POST " + PATH + " HTTP/1.1").equals(line)) {
                writeResponse(output, "404 Not Found", "text/plain", "");
                return;
            }
            String received = fields.getOrDefault("authorization", "");
            if (!MessageDigest.isEqual(utf8("Bearer " + nonce), utf8(received))) {
                writeResponse(output, "403 Forbidden", "text/plain", "");
                return;
            }
            int length = bodyLength(fields);
            if (length < 0) {
                writeResponse(output, "400 Bad Request", "text/plain", "");
                return;
            }
            byte[] encrypted = new byte[length];
            for (int offset = 0; offset < length; ) {
                timeRemaining();
                int read = input.read(encrypted, offset, length - offset);
                if (read == -1) throw new IOException("Incomplete body");
                offset += read;
            }
            finishPost(connection, output, encrypted);
        }

        private void finishPost(Socket connection, OutputStream output, byte[] encrypted) throws IOException {
            byte[] plain;
            synchronized (this) {
                if (server.isClosed()) return;
                timeRemaining();
                plain = decrypt(encrypted);
                if (plain != null) {
                    try {
                        timeRemaining();
                    } catch (SocketTimeoutException expired) {
                        Arrays.fill(plain, (byte) 0);
                        throw expired;
                    }
                    postingClient = connection;
                    closeQuietly(server);
                }
            }
            if (plain == null) {
                writeResponse(output, "403 Forbidden", "text/plain", "");
                return;
            }
            try {
                boolean accepted = receive(plain);
                writeResponse(output, accepted ? "200 OK" : "500 Internal Server Error", "text/plain", "");
            } finally {
                Arrays.fill(plain, (byte) 0);
                clear(this);
            }
        }

        private byte[] decrypt(byte[] encrypted) {
            try {
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(encryptionKey, "AES"),
                        new GCMParameterSpec(TAG_BYTES * 8, encrypted, 0, IV_BYTES));
                cipher.updateAAD(request);
                return cipher.doFinal(encrypted, IV_BYTES, encrypted.length - IV_BYTES);
            } catch (GeneralSecurityException invalid) {
                return null;
            }
        }

        private int timeRemaining() throws SocketTimeoutException {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0 || System.currentTimeMillis() / 1000 >= expirySeconds) {
                throw new SocketTimeoutException();
            }
            return (int) Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remaining));
        }

        private boolean receive(byte[] body) {
            String error = null;
            if (Arrays.equals(body, utf8("# prototype-error: missing-permission"))) {
                error = "请在浏览器扩展里授权对应平台，再试一次。";
            } else if (Arrays.equals(body, utf8("# prototype-error: no-cookies"))) {
                error = "当前浏览器中没有这个平台的 Cookie，请先打开该站点并登录。";
            } else if (Arrays.equals(body, utf8("# prototype-error: browser-error"))) {
                error = "浏览器扩展无法读取这个平台的 Cookie。";
            }
            if (error == null) return DownloadService.installBrowserCookies(context, platform, body, token);
            // The browser already has this diagnostic and only needs confirmation it was delivered.
            DownloadService.closeCookiePicker(platform, token, error);
            return true;
        }
    }

    private static int bodyLength(Map<String, String> headers) {
        if (!"application/octet-stream".equalsIgnoreCase(headers.get("content-type"))
                || headers.containsKey("transfer-encoding") || headers.containsKey("expect")) return -1;
        String declared = headers.getOrDefault("content-length", "");
        if (!declared.matches("[0-9]{1,7}")) return -1;
        int length = Integer.parseInt(declared);
        return length >= IV_BYTES + TAG_BYTES + 1 && length <= BODY_LIMIT ? length : -1;
    }

    private static final class HeaderReader {
        private final InputStream input;
        private int budget = HEADER_LIMIT;

        private HeaderReader(InputStream input) { this.input = input; }

        private String line() throws IOException {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            while (budget-- > 0) {
                int value = input.read();
                if (value == '\r' && budget-- > 0 && input.read() == '\n') {
                    return bytes.toString(StandardCharsets.US_ASCII.name());
                }
                if (value == '\t' || (value >= 32 && value <= 126)) bytes.write(value);
                else break;
            }
            throw new IOException("Malformed or oversized HTTP header");
        }
    }

    private static void writeResponse(OutputStream out, String status, String type, String text) throws IOException {
        writeResponse(out, status, type, text, false);
    }

    private static void writeResponse(OutputStream out, String status, String type, String text,
                                      boolean allowSameOriginConnect) throws IOException {
        byte[] bytes = utf8(text);
        String headers = "HTTP/1.1 " + status + "\r\nContent-Type: " + type + "\r\nContent-Length: "
                + bytes.length + "\r\nConnection: close\r\nCache-Control: no-store\r\n"
                + "Referrer-Policy: no-referrer\r\nX-Content-Type-Options: nosniff\r\n"
                + "Content-Security-Policy: default-src 'none'; base-uri 'none'; frame-ancestors 'none'"
                + (allowSameOriginConnect ? "; connect-src 'self'" : "") + "\r\n\r\n";
        out.write(utf8(headers));
        out.write(bytes);
        out.flush();
    }

    private static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static byte[] randomBytes(int size) {
        byte[] bytes = new byte[size];
        RANDOM.nextBytes(bytes);
        return bytes;
    }

    private static byte[] sign(byte[] key, byte[] value) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(value);
        } catch (GeneralSecurityException error) {
            throw new IllegalStateException("HmacSHA256 is unavailable", error);
        }
    }

    private static byte[] utf8(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static void closeQuietly(Closeable socket) {
        if (socket != null) {
            try { socket.close(); } catch (IOException ignored) {}
        }
    }
}
