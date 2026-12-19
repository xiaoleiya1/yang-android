package com.yang.controller;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * THE network layer (7.0). Every HTTP call in the app —
 * forwarding, config, status, agent long-poll, updates,
 * model downloads — goes through here: one base, one
 * User-Agent, one body reader (capped, keep-alive friendly),
 * GET retry-once, and human error text. Callers keep their
 * own status handling and timeouts; nobody hand-rolls
 * HttpURLConnection setup anymore.
 */
public final class Net {
    public static final String BASE = "https://113.44.75.227";
    private static final int MAX_BODY = 262144;

    private Net() {
    }

    public static final class Resp {
        public final int status;
        public final String body;

        Resp(int status, String body) {
            this.status = status;
            this.body = body == null ? "" : body;
        }

        public boolean ok() {
            return status >= 200 && status < 300;
        }

        public JSONObject json() throws Exception {
            return new JSONObject(body.isEmpty() ? "{}" : body);
        }

        public JSONObject jsonOrNull() {
            try {
                return json();
            } catch (Exception e) {
                return null;
            }
        }
    }

    private static String absolute(String urlOrPath) {
        return urlOrPath.startsWith("http://")
                || urlOrPath.startsWith("https://")
                ? urlOrPath : BASE + urlOrPath;
    }

    /** Connection with the shared defaults; streaming
     *  downloads (APK/model) use this and read themselves. */
    public static HttpURLConnection open(String urlOrPath,
                                         int connectMs,
                                         int readMs)
            throws IOException {
        HttpURLConnection conn = (HttpURLConnection)
                new URL(absolute(urlOrPath)).openConnection();
        conn.setConnectTimeout(connectMs);
        conn.setReadTimeout(readMs);
        conn.setRequestProperty("User-Agent", "YANG/7.1");
        conn.setUseCaches(false);
        return conn;
    }

    public static Resp get(String urlOrPath, String token,
                           int connectMs, int readMs)
            throws IOException {
        return request("GET", urlOrPath, token, null,
                connectMs, readMs, true);
    }

    /** Long-poll GET: no auto-retry (the poll loop owns it). */
    public static Resp getNoRetry(String urlOrPath, String token,
                                  int connectMs, int readMs)
            throws IOException {
        return request("GET", urlOrPath, token, null,
                connectMs, readMs, false);
    }

    public static Resp post(String urlOrPath, String token,
                            JSONObject body,
                            int connectMs, int readMs)
            throws IOException {
        return request("POST", urlOrPath, token, body,
                connectMs, readMs, false);
    }

    public static Resp request(String method, String urlOrPath,
                               String token, JSONObject body,
                               int connectMs, int readMs,
                               boolean retryGet)
            throws IOException {
        boolean retry = retryGet && "GET".equals(method);
        IOException last = null;
        for (int attempt = 0; attempt < (retry ? 2 : 1); attempt++) {
            if (attempt > 0) {
                try {
                    Thread.sleep(800);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            try {
                Resp resp = once(method, urlOrPath, token, body,
                        connectMs, readMs);
                if (!retry || resp.status < 500
                        || attempt == 1) {
                    return resp;
                }
            } catch (IOException e) {
                last = e;
                if (!retry) throw e;
            }
        }
        throw last != null ? last
                : new IOException("请求失败");
    }

    private static Resp once(String method, String urlOrPath,
                             String token, JSONObject body,
                             int connectMs, int readMs)
            throws IOException {
        HttpURLConnection conn = open(urlOrPath, connectMs, readMs);
        conn.setRequestMethod(method);
        if (token != null && !token.isEmpty()) {
            conn.setRequestProperty("Authorization",
                    "Bearer " + token);
        }
        if (body != null) {
            conn.setRequestProperty("Content-Type",
                    "application/json");
            conn.setDoOutput(true);
            try (OutputStream out = conn.getOutputStream()) {
                out.write(body.toString()
                        .getBytes(StandardCharsets.UTF_8));
            }
        }
        int status = conn.getResponseCode();
        InputStream in = status >= 400
                ? conn.getErrorStream() : conn.getInputStream();
        String text = in == null ? "" : readCapped(in, MAX_BODY);
        // Body fully read (or capped+closed): keep-alive pool.
        return new Resp(status, text);
    }

    /** Read to EOF up to cap bytes, then close. */
    public static String readCapped(InputStream in, int cap)
            throws IOException {
        try (InputStream stream = in;
             ByteArrayOutputStream out =
                     new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while (out.size() < cap
                    && (n = stream.read(buf)) != -1) {
                out.write(buf, 0,
                        Math.min(n, cap - out.size()));
            }
            return out.toString("UTF-8");
        }
    }

    /** Human text for a failure; screens show this, not codes. */
    public static String friendly(Throwable e) {
        if (e instanceof java.net.SocketTimeoutException) {
            return "网络超时，请稍后重试";
        }
        if (e instanceof java.net.UnknownHostException
                || e instanceof java.net.ConnectException) {
            return "连不上服务器，请稍后重试";
        }
        return "网络异常，请稍后重试";
    }

    public static String friendlyStatus(int status) {
        switch (status) {
            case 401: return "配对已失效，请重新配对";
            case 403: return "没有权限执行这个操作";
            case 404: return "内容不存在或已删除";
            case 429: return "操作太频繁，稍等一下再试";
            default:
                return status >= 500 ? "服务器忙，请稍后重试"
                        : "请求失败，请稍后重试";
        }
    }
}
