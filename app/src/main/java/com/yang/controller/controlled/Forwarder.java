package com.yang.controller.controlled;

import android.content.Context;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Sends one notification to the workbench server, which dispatches
 *  it by the server's push mode (auto/yang/bark); tapping a
 *  Bark push opens yang://remote in the iPhone app. The
 *  dispatch answer's effective channel is mirrored read-only
 *  for the status page （推送模式）. All network work
 *  runs on one background thread, in arrival order, so a burst of
 *  notifications cannot spawn unbounded threads or reorder. Nothing is
 *  recorded locally; failed sends queue in ControlledStore's offline
 *  pending-push queue. A new notification always goes first — the
 *  offline queue flushes after it, a few at a time and stopping at
 *  the first failure, so a backlog of stale pushes (each up to a
 *  network timeout) can never delay fresh news. */
final class Forwarder {
    static final String PUSH_ENDPOINT = "https://113.44.75.227/api/push/send";
    static final String ICON_UPLOAD_ENDPOINT =
            "https://113.44.75.227/api/icons/upload";
    static final String ICON_BASE = "https://113.44.75.227/api/icons/";

    /** Bounded: a notification storm must not pile unbounded
     *  avatar bytes in memory. Overflow goes straight to the
     *  offline queue (no avatar) instead of being dropped. */
    private static final ThreadPoolExecutor EXECUTOR =
            new ThreadPoolExecutor(1, 1, 0L,
                    TimeUnit.MILLISECONDS,
                    new ArrayBlockingQueue<>(64),
                    runnable -> {
                        Thread thread = new Thread(runnable,
                                "yang-forwarder");
                        thread.setDaemon(true);
                        return thread;
                    },
                    new ThreadPoolExecutor.AbortPolicy());

    /** Offline pushes flushed per pass; the rest continue in
     *  a follow-up task queued BEHIND any new notifications. */
    private static final int FLUSH_PER_PASS = 5;

    // Written from the activity, listener service and receivers.
    static volatile Context appContext;

    static void send(String title, String body) { send(title, body, null, null); }

    static void send(String title, String body, String pkg) {
        send(title, body, pkg, null);
    }

    static void send(String title, String body, String pkg,
                     byte[] avatarPng) {
        send(title, body, pkg, avatarPng, false);
    }

    /** @param avatarPng sender-avatar PNG bytes, uploaded before the push
     *                    so the push can carry its URL; may be null.
     *  @param isLong    long (persistent) reminder on the iPhone instead
     *                    of a normal one; sent as {@code long:true}. */
    static void send(String title, String body, String pkg, byte[] avatarPng,
                     boolean isLong) {
        send(title, body, pkg, avatarPng, isLong, null);
    }

    static void send(String title, String body, String pkg, byte[] avatarPng,
                     boolean isLong, String nid) {
        Context context = appContext;
        try {
            EXECUTOR.execute(() -> {
            // Cloud master switch off: pause forwarding (drop,
            // do not queue — stale news must not flood the
            // iPhone when it is switched back on). Standby,
            // remote control and the agent channel are separate
            // paths and keep running.
            if (context != null
                    && !ControlledStore.notifyEnabled(context)) {
                return;
            }
            String token = context == null ? "" : ControlledStore.token(context);
            // Unpaired: the server would only reject the push (401),
            // and there is no local list to keep it in any more.
            if (token.isEmpty()) return;
            JSONObject payload = new JSONObject();
            try {
                String avatar = avatarPng == null
                        ? null : uploadAvatar(avatarPng, token);
                payload.put("title",
                        title == null || title.isEmpty() ? "安卓通知" : title);
                payload.put("body", body == null ? "" : body);
                payload.put("source", "android");
                payload.put("url", "yang://remote");
                if (pkg != null) payload.put("pkg", pkg);
                if (nid != null) payload.put("nid", nid);
                if (avatar != null) payload.put("avatar", avatar);
                if (isLong) payload.put("long", true);
            } catch (Exception ignored) {
                return;
            }
            // New notification first; only then flush a few
            // offline ones. Snapshot taken before sending so
            // a just-failed new push is not retried instantly.
            org.json.JSONArray backlog =
                    ControlledStore.takePending(context);
            deliver(context, payload, token, true);
            flushBacklog(context, token, backlog);
            });
        } catch (RejectedExecutionException storm) {
            // Executor saturated: keep the news in the offline
            // queue (avatar dropped) rather than losing it.
            if (context != null) {
                try {
                    JSONObject payload = new JSONObject();
                    payload.put("title", title == null
                            || title.isEmpty()
                            ? "安卓通知" : title);
                    payload.put("body", body == null ? "" : body);
                    payload.put("source", "android");
                    payload.put("url", "yang://remote");
                    if (pkg != null) payload.put("pkg", pkg);
                    if (isLong) payload.put("long", true);
                    ControlledStore.queuePending(context,
                            payload.toString());
                } catch (Exception ignored) {
                }
            }
        }
    }

    /** Sends one payload; on a network/server failure it is queued
     *  and retried on the next send or app open instead of being
     *  lost. A 401 means the pairing was replaced server-side: drop
     *  the dead token so the UI shows 未配对 again instead of
     *  silently forwarding into the void. */
    /** @return true when settled (delivered, or 401 = dead
     *  pairing dropped); false on network/server failure.
     *  The offline-queue stamp never reaches the server. */
    private static boolean deliver(Context context,
                                   JSONObject payload,
                                   String token,
                                   boolean queueOnFail) {
        String queued = payload.toString();
        try {
            JSONObject wire = new JSONObject(queued);
            wire.remove("_queued_at");
            JSONObject answer = postJson(PUSH_ENDPOINT, wire, token);
            int status = answer == null ? -1
                    : answer.optInt("_http_status", -1);
            if (status == 401) {
                ControlledStore.clearTokenExpired(context);
                return true;
            }
            if (status == 200) {
                // Mirror the channel the server actually used
                // (yang/bark/off) + iPhone presence, read-only.
                ControlledStore.recordDispatch(context,
                        answer.optString("mode", ""),
                        answer.has("ios_online")
                                ? answer.optBoolean("ios_online")
                                : null);
                return true;
            }
        } catch (Exception ignored) {
            // Fall through to queue / report failure.
        }
        if (queueOnFail) {
            ControlledStore.queuePending(context, queued);
        }
        return false;
    }

    /** Retries queued pushes (bounded pass, see flushBacklog).
     *  Called from the activity on open and standby ticks;
     *  new sends flush after themselves. */
    static void flushPending() {
        Context context = appContext;
        if (context == null) return;
        try {
            EXECUTOR.execute(() -> {
                // Paused by the cloud master switch: hold the
                // offline queue (accepted while enabled) until
                // forwarding is switched back on.
                if (!ControlledStore.notifyEnabled(context)) return;
                String token = ControlledStore.token(context);
                if (!token.isEmpty()) {
                    flushBacklog(context, token,
                            ControlledStore.takePending(context));
                }
            });
        } catch (RejectedExecutionException ignored) {
            // Busy with fresh notifications; they flush the
            // backlog after themselves anyway.
        }
    }

    /** Flushes at most FLUSH_PER_PASS backlog pushes, stopping
     *  at the first failure (network still down: retrying the
     *  rest would just burn timeouts ahead of new pushes).
     *  Unflushed entries go back to the queue untouched;
     *  leftovers after a successful pass continue in a new
     *  task queued behind any fresh notifications. */
    private static void flushBacklog(Context context, String token,
                                     JSONArray backlog) {
        if (ControlledStore.token(context).isEmpty()) {
            // Pairing just died (401 on the new push): keep
            // the backlog for after re-pairing, don't drain
            // it into 401s.
            requeue(context, backlog, 0);
            return;
        }
        long now = System.currentTimeMillis();
        int flushed = 0;
        for (int i = 0; i < backlog.length(); i++) {
            String raw = backlog.optString(i);
            if (raw.isEmpty()
                    || ControlledStore.pendingExpired(raw, now)) {
                continue; // stale news: drop, don't flood
            }
            if (flushed >= FLUSH_PER_PASS) {
                requeue(context, backlog, i);
                scheduleFlush();
                return;
            }
            boolean settled;
            try {
                settled = deliver(context, new JSONObject(raw),
                        token, false);
            } catch (Exception e) {
                settled = false;
            }
            if (!settled) {
                requeue(context, backlog, i);
                return; // still offline: stop, keep the rest
            }
            flushed++;
        }
    }

    private static void requeue(Context context, JSONArray backlog,
                                int from) {
        java.util.List<String> rest = new java.util.ArrayList<>();
        for (int i = from; i < backlog.length(); i++) {
            String raw = backlog.optString(i);
            if (!raw.isEmpty()) rest.add(raw);
        }
        ControlledStore.queuePendingBatch(context, rest);
    }

    private static void scheduleFlush() {
        try {
            EXECUTOR.execute(Forwarder::flushPendingTask);
        } catch (RejectedExecutionException ignored) {
        }
    }

    private static void flushPendingTask() {
        Context context = appContext;
        if (context == null
                || !ControlledStore.notifyEnabled(context)) {
            return;
        }
        String token = ControlledStore.token(context);
        if (!token.isEmpty()
                && ControlledStore.pendingCount(context) > 0) {
            flushBacklog(context, token,
                    ControlledStore.takePending(context));
        }
    }

    /** Avatar names already uploaded this process (5.2): the
     *  same sender avatar rode a full base64 upload ahead of
     *  every single push, serialising on the one forwarder
     *  thread. Content-addressed name, so a hit is exact. */
    private static final java.util.Set<String> UPLOADED_AVATARS =
            java.util.Collections.synchronizedSet(
                    new java.util.LinkedHashSet<>());

    /** Uploads the avatar PNG; returns its URL, or null on any failure. */
    private static String uploadAvatar(byte[] png, String token) {
        try {
            byte[] digest = java.security.MessageDigest
                    .getInstance("SHA-256").digest(png);
            StringBuilder hex = new StringBuilder("avatar-");
            for (int i = 0; i < 8; i++) {
                hex.append(String.format("%02x", digest[i]));
            }
            String name = hex.toString();
            if (UPLOADED_AVATARS.contains(name)) {
                return ICON_BASE + name + ".png";
            }
            JSONObject payload = new JSONObject();
            payload.put("pkg", name);
            payload.put("png", android.util.Base64.encodeToString(
                    png, android.util.Base64.NO_WRAP));
            if (post(ICON_UPLOAD_ENDPOINT, payload, token) != 200) {
                return null;
            }
            synchronized (UPLOADED_AVATARS) {
                UPLOADED_AVATARS.add(name);
                while (UPLOADED_AVATARS.size() > 128) {
                    UPLOADED_AVATARS.remove(
                            UPLOADED_AVATARS.iterator().next());
                }
            }
            return ICON_BASE + name + ".png";
        } catch (Exception e) {
            return null;
        }
    }

    /** POSTs JSON and parses the JSON answer (with the HTTP
     *  status folded in as _http_status); null on any failure
     *  before an answer arrived. */
    private static JSONObject postJson(String endpoint,
                                       JSONObject payload,
                                       String token) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection)
                    new URL(endpoint).openConnection();
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Content-Type",
                    "application/json");
            conn.setRequestProperty("Authorization",
                    "Bearer " + token);
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(8000);
            conn.setDoOutput(true);
            try (OutputStream out = conn.getOutputStream()) {
                out.write(payload.toString()
                        .getBytes(StandardCharsets.UTF_8));
            }
            int status = conn.getResponseCode();
            JSONObject answer = new JSONObject();
            try {
                java.io.InputStream in = status >= 400
                        ? conn.getErrorStream()
                        : conn.getInputStream();
                if (in != null) {
                    StringBuilder body = new StringBuilder();
                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = in.read(buf)) > 0
                            && body.length() < 65536) {
                        body.append(new String(buf, 0, n,
                                StandardCharsets.UTF_8));
                    }
                    in.close();
                    if (body.length() > 0) {
                        answer = new JSONObject(body.toString());
                    }
                }
            } catch (Exception ignored) {
                // Status alone still settles the delivery.
            }
            answer.put("_http_status", status);
            return answer;
        } catch (Exception ignored) {
            return null;
        }
        // 5.2: no disconnect() — the body is fully read, so
        // the socket returns to the keep-alive pool and the
        // next push skips the TLS handshake.
    }

    /** POSTs JSON with the pairing token; returns the HTTP status code. */
    static int post(String endpoint, JSONObject payload, String token)
            throws Exception {
        HttpURLConnection conn = (HttpURLConnection)
                new URL(endpoint).openConnection();
        try {
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("Authorization", "Bearer " + token);
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(8000);
            conn.setDoOutput(true);
            try (OutputStream out = conn.getOutputStream()) {
                out.write(payload.toString().getBytes(StandardCharsets.UTF_8));
            }
            int status = conn.getResponseCode();
            drain(conn, status);
            return status;
        }
    }

    /** Read a small response body to EOF so the connection
     *  can be reused from the keep-alive pool. */
    static void drain(HttpURLConnection conn, int status) {
        try {
            java.io.InputStream in = status >= 400
                    ? conn.getErrorStream()
                    : conn.getInputStream();
            if (in == null) return;
            byte[] buf = new byte[2048];
            int total = 0;
            int n;
            while (total < 65536
                    && (n = in.read(buf)) > 0) {
                total += n;
            }
            in.close();
        } catch (Exception ignored) {
        }
    }
}
