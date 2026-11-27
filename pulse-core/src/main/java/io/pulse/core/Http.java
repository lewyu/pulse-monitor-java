package io.pulse.core;

import com.sun.net.httpserver.HttpExchange;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UnsupportedEncodingException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

/** HTTP 小工具：JDK 自带 HttpServer/HttpURLConnection 已经够用，不引入框架。 */
public final class Http {

    private Http() {
    }

    public static void sendJson(HttpExchange exchange, int status, String json) {
        send(exchange, status, "application/json; charset=utf-8", json.getBytes(StandardCharsets.UTF_8));
    }

    public static void sendJson(HttpExchange exchange, int status, Object payload) {
        sendJson(exchange, status, Json.write(payload));
    }

    public static void send(HttpExchange exchange, int status, String contentType, byte[] body) {
        try {
            exchange.getResponseHeaders().set("Content-Type", contentType);
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
            if (body.length > 0) {
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(body);
                }
            }
        } catch (IOException e) {
            // 客户端提前断开，忽略
        } finally {
            exchange.close();
        }
    }

    public static void error(HttpExchange exchange, int status, String detail) {
        sendJson(exchange, status, M.of("detail", detail));
    }

    public static String body(HttpExchange exchange) throws IOException {
        try (InputStream in = exchange.getRequestBody()) {
            return new String(M.bytes(in), StandardCharsets.UTF_8);
        }
    }

    public static Map<String, Object> jsonBody(HttpExchange exchange) throws IOException {
        String raw = body(exchange);
        if (M.blank(raw)) {
            return new HashMap<>();
        }
        return Json.parseObject(raw);
    }

    public static Map<String, String> query(URI uri) {
        Map<String, String> out = new HashMap<>();
        String q = uri.getRawQuery();
        if (q == null || q.isEmpty()) {
            return out;
        }
        for (String pair : q.split("&")) {
            int eq = pair.indexOf('=');
            String k = eq < 0 ? pair : pair.substring(0, eq);
            String v = eq < 0 ? "" : pair.substring(eq + 1);
            out.put(decode(k), decode(v));
        }
        return out;
    }

    /** Java 8 里没有 decode(String, Charset) 重载。 */
    private static String decode(String s) {
        try {
            return URLDecoder.decode(s, "UTF-8");
        } catch (UnsupportedEncodingException e) {
            throw new IllegalStateException("UTF-8 不可用", e);
        }
    }

    /** Java 8 版 java.net.http.HttpClient：GET / POST JSON 够用。 */
    private static String request(String url, String method, String body,
                                  Map<String, String> headers, Duration timeout) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        try {
            conn.setRequestMethod(method);
            int timeoutMs = timeout == null
                    ? 3000
                    : (int) Math.min(Integer.MAX_VALUE, Math.max(1, timeout.toMillis()));
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setInstanceFollowRedirects(true);
            if (headers != null) {
                for (Map.Entry<String, String> e : headers.entrySet()) {
                    conn.setRequestProperty(e.getKey(), e.getValue());
                }
            }
            if (body != null) {
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                conn.setFixedLengthStreamingMode(bytes.length);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(bytes);
                }
            }
            int status = conn.getResponseCode();
            InputStream in = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
            if (in == null) {
                throw new IOException("HTTP " + status + " " + url);
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream(4096);
            try (InputStream src = in) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = src.read(buf)) != -1) {
                    out.write(buf, 0, n);
                }
            }
            if (status >= 400) {
                throw new IOException("HTTP " + status + " " + url);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            conn.disconnect();
        }
    }

    /** 简易 GET，采集器推模式下拉配置 / Web 代理进程明细都用它。 */
    public static String get(String url, Map<String, String> headers, Duration timeout) throws IOException {
        return request(url, "GET", null, headers, timeout);
    }

    public static String postJson(String url, String json, Map<String, String> headers, Duration timeout) throws IOException {
        return request(url, "POST", json, headers, timeout);
    }
}
