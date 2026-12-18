package com.yang.controller.controlled;

import android.content.Context;
import android.util.Base64;
import org.json.JSONObject;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLSocketFactory;

/** 智能体指令的 WebSocket 常驻通道：wss://113.44.75.227
 *  /api/agent/ws，握手带 Authorization: Bearer <安卓设备
 *  token>（ControlledStore 的 token，与 HTTP 长轮询同一个）。
 *  服务器推 {"type":"command","id":...,"command":{...}}，
 *  安卓执行后回 {"type":"result","id":...,"ok":bool,
 *  "result":...,"error":...,"image_base64":...}；每 25 秒
 *  空闲发一帧 WS ping + {"type":"ping","accessibility":bool}，
 *  服务器的 ping（帧或 JSON）都回 pong。半开连接（NAT/网络
 *  切换后写得进、读不到）靠入站判定：55 秒没收到任何帧
 *  （含 pong）就主动断开重连，期间 HTTP 长轮询接管，不再
 *  被一个假活的 connected 抑制。断线指数退避重连
 *  （2s→30s 上限 + 抖动），连接活过 60 秒后退避重置。
 *
 *  与 HTTP 长轮询并存：两条通道拿到同一指令 id 时，
 *  AgentControl.executeCommand 的串行锁 + 结果缓存保证
 *  只执行一次，另一条直接回缓存结果。服务器还没上线
 *  这个端点时（404/拒绝升级）只是退避重试，长轮询照常
 *  工作；401 按长轮询的方式清 token 等重新配对。
 *
 *  Hand-written client (TLS, masked frames), same pattern
 *  as ShareLink, no dependencies. Commands execute on a
 *  single-thread executor so the read loop keeps answering
 *  pings during a long batch; results may therefore be
 *  sent from the executor thread while pongs go out from
 *  the reader — frame writes are serialized per connection. */
final class AgentWsClient {
    private static final String HOST = "113.44.75.227";
    private static final String PATH = "/api/agent/ws";
    private static final int HEARTBEAT_MS = 25000;
    /** No inbound frame (pong included) for this long = the
     *  socket is half-open: two heartbeats went unanswered.
     *  Drop it and let HTTP polling take over meanwhile. */
    private static final int INBOUND_TIMEOUT_MS = 55000;
    private static final int MAX_FRAME_BYTES = 1024 * 1024;
    /** Pending commands cap (plus one running). Beyond it the
     *  caller gets an immediate 队列已满 result instead of an
     *  unbounded backlog executing stale taps minutes later. */
    private static final int MAX_QUEUED_COMMANDS = 8;

    private static volatile Thread loopThread;
    /** Live connection state, for status/diagnostics. */
    static volatile boolean connected;
    static volatile long connectedSince;
    /** Last inbound frame time: the half-open detector. */
    static volatile long lastInboundAt;
    /** Human reason the channel is down / reconnecting (""
     *  while healthy), for the status page. */
    static volatile String lastDisconnectReason = "";

    /** Healthy = connected AND inbound traffic is fresh. The
     *  HTTP poll suppresses itself only for a healthy WS; a
     *  half-open socket must not block the fallback. */
    static boolean isHealthy() {
        return connected
                && System.currentTimeMillis() - lastInboundAt
                        < INBOUND_TIMEOUT_MS;
    }

    /** Serial command execution off the read loop, bounded:
     *  1 running + MAX_QUEUED_COMMANDS waiting, then reject
     *  with an immediate error result (see onMessage). */
    private static final ThreadPoolExecutor EXECUTOR =
            new ThreadPoolExecutor(1, 1, 0L,
                    TimeUnit.MILLISECONDS,
                    new ArrayBlockingQueue<>(MAX_QUEUED_COMMANDS),
                    runnable -> {
                        Thread thread = new Thread(runnable,
                                "yang-agent-ws-exec");
                        thread.setDaemon(true);
                        return thread;
                    },
                    new ThreadPoolExecutor.AbortPolicy());

    /** Unlock coalescing: while one unlock is queued/running,
     *  further unlocks merge into it and each merged id gets
     *  its own copy of the result — no repeated PIN entry. */
    private static final Object UNLOCK_LOCK = new Object();
    private static boolean unlockPending;
    private static final List<Object> mergedUnlockIds =
            new ArrayList<>();

    private AgentWsClient() {
    }

    /** Starts the reconnect loop (idempotent, restarts a dead
     *  loop). Called from AgentControl.start, which every
     *  revival path already calls. Safe before pairing: the
     *  loop waits and picks the token up once paired. */
    static synchronized void start(Context context) {
        try {
            if (context == null) return;
            Forwarder.appContext =
                    context.getApplicationContext();
            Thread current = loopThread;
            if (current != null && current.isAlive()) return;
            Thread thread = new Thread(AgentWsClient::loop,
                    "yang-agent-ws");
            thread.setDaemon(true);
            loopThread = thread;
            thread.start();
        } catch (Throwable ignored) {
        }
    }

    private static void loop() {
        long backoffMs = 2000;
        while (true) {
            Context context = Forwarder.appContext;
            String token = context == null ? ""
                    : ControlledStore.token(context);
            if (token.isEmpty()) {
                // Unpaired (or token just cleared on 401):
                // wait for pairing instead of hammering.
                sleepQuietly(5000);
                backoffMs = 2000;
                continue;
            }
            long startedAt = System.currentTimeMillis();
            try {
                connectOnce(context, token);
                lastDisconnectReason = "连接已断开，正在重连";
            } catch (Throwable failure) {
                // Endpoint down / not deployed yet / dropped:
                // back off below; HTTP long poll still works.
                // Keep the real reason for the status page
                // instead of a bare 未连接.
                lastDisconnectReason = reasonOf(failure);
            } finally {
                connected = false;
                connectedSince = 0;
            }
            if (System.currentTimeMillis() - startedAt > 60000) {
                backoffMs = 2000;
            }
            sleepQuietly(backoffMs
                    + (long) (Math.random() * 1000));
            backoffMs = Math.min(backoffMs * 2, 30000);
        }
    }

    /** One connection's lifetime; returns/throws when it ends. */
    private static void connectOnce(Context context, String token)
            throws Exception {
        Socket tls = SSLSocketFactory.getDefault().createSocket();
        try {
            tls.setTcpNoDelay(true);
            tls.connect(new InetSocketAddress(HOST, 443), 10000);
            tls.setKeepAlive(true);
            tls.setSoTimeout(HEARTBEAT_MS);
            OutputStream out = tls.getOutputStream();
            InputStream in = new BufferedInputStream(
                    tls.getInputStream());
            byte[] keyBytes = new byte[16];
            new SecureRandom().nextBytes(keyBytes);
            String request = "GET " + PATH + " HTTP/1.1\r\n"
                    + "Host: " + HOST + "\r\n"
                    + "Upgrade: websocket\r\n"
                    + "Connection: Upgrade\r\n"
                    + "Authorization: Bearer " + token + "\r\n"
                    + "Sec-WebSocket-Key: "
                    + Base64.encodeToString(keyBytes,
                            Base64.NO_WRAP) + "\r\n"
                    + "Sec-WebSocket-Version: 13\r\n\r\n";
            out.write(request.getBytes(StandardCharsets.US_ASCII));
            out.flush();
            String headers = readHeaders(in);
            if (!headers.contains(" 101")) {
                if (headers.contains(" 401")) {
                    // Dead pairing: same handling as the poll.
                    ControlledStore.clearTokenExpired(context);
                }
                throw new IOException("upgrade refused");
            }
            Connection connection = new Connection(out);
            connected = true;
            connectedSince = System.currentTimeMillis();
            lastInboundAt = connectedSince;
            lastDisconnectReason = "";
            readLoop(context, token, in, connection);
        } finally {
            try {
                tls.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static String readHeaders(InputStream in)
            throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        int matched = 0;
        while (buffer.size() < 16384) {
            int b = in.read();
            if (b < 0) throw new IOException("closed in handshake");
            buffer.write(b);
            matched = (b == "\r\n\r\n".charAt(matched))
                    ? matched + 1 : (b == '\r' ? 1 : 0);
            if (matched == 4) break;
        }
        return buffer.toString("US-ASCII");
    }

    private static void readLoop(Context context, String token,
                                 InputStream in,
                                 Connection connection)
            throws IOException {
        ByteArrayOutputStream fragmented = null;
        while (true) {
            int first;
            try {
                first = in.read();
            } catch (SocketTimeoutException idle) {
                // Half-open check first: heartbeats sent but
                // nothing (not even a pong) came back for
                // INBOUND_TIMEOUT_MS — the peer/NAT entry is
                // gone even though writes still succeed.
                // Drop the socket; reconnect + HTTP takeover
                // beat a zombie channel that swallows commands.
                if (System.currentTimeMillis() - lastInboundAt
                        >= INBOUND_TIMEOUT_MS) {
                    throw new IOException("heartbeat timeout");
                }
                // 25s idle: heartbeat both ways (WS ping frame
                // for the transport, JSON ping carrying the
                // accessibility state for the server), and
                // re-auth if the pairing token changed under us.
                if (!token.equals(
                        ControlledStore.token(context))) {
                    throw new IOException("token changed");
                }
                connection.sendFrame(0x9, new byte[0]);
                connection.sendText(heartbeatJson());
                continue;
            }
            if (first < 0) throw new IOException("closed");
            lastInboundAt = System.currentTimeMillis();
            boolean fin = (first & 0x80) != 0;
            int opcode = first & 0x0F;
            int second = readByte(in);
            boolean masked = (second & 0x80) != 0;
            long length = second & 0x7F;
            if (length == 126) {
                length = (readByte(in) << 8) | readByte(in);
            } else if (length == 127) {
                length = 0;
                for (int i = 0; i < 8; i++) {
                    length = (length << 8) | readByte(in);
                }
            }
            if (length > MAX_FRAME_BYTES) {
                throw new IOException("frame too large");
            }
            byte[] mask = masked ? readExact(in, 4) : null;
            byte[] payload = readExact(in, (int) length);
            if (mask != null) {
                for (int i = 0; i < payload.length; i++) {
                    payload[i] ^= mask[i % 4];
                }
            }
            switch (opcode) {
                case 0x8:
                    throw new IOException("close frame");
                case 0x9:
                    connection.sendFrame(0xA, payload);
                    break;
                case 0x1:
                case 0x0:
                    if (fragmented == null) {
                        fragmented = new ByteArrayOutputStream();
                    }
                    fragmented.write(payload);
                    if (fragmented.size() > MAX_FRAME_BYTES) {
                        throw new IOException("message too large");
                    }
                    if (fin) {
                        onMessage(context, connection,
                                new String(
                                        fragmented.toByteArray(),
                                        StandardCharsets.UTF_8));
                        fragmented = null;
                    }
                    break;
                default:
                    break; // pong / binary: nothing to do
            }
        }
    }

    private static String heartbeatJson() {
        try {
            JSONObject ping = new JSONObject();
            ping.put("type", "ping");
            ping.put("accessibility",
                    AgentAccessibilityService.isConnected());
            return ping.toString();
        } catch (Exception e) {
            return "{\"type\":\"ping\"}";
        }
    }

    private static void onMessage(Context context,
                                  Connection connection,
                                  String text) {
        try {
            JSONObject message = new JSONObject(text);
            String type = message.optString("type");
            if ("ping".equals(type)) {
                connection.sendText("{\"type\":\"pong\"}");
                return;
            }
            // result_ack / hello / ready / error are channel
            // bookkeeping, never commands. 1.12 fell through to
            // the bare-command path below, replayed the cached
            // result for the ack's id, got acked again, and
            // every command left a self-sustaining ack/result
            // loop on this executor (the 2-3s latency).
            if ("pong".equals(type)
                    || "result_ack".equals(type)
                    || "hello".equals(type)
                    || "ready".equals(type)
                    || "error".equals(type)) {
                return;
            }
            // Command frames: {"type":"command","id":...,
            // "command":{...}} per protocol; tolerate a bare
            // command object {"id":...,"type":"tap",...} too.
            JSONObject command = message.optJSONObject("command");
            Object id;
            if (command != null) {
                id = message.opt("id");
                if (id == null || id == JSONObject.NULL) {
                    id = command.opt("id");
                }
            } else if ("command".equals(type)) {
                return; // command frame without a command
            } else if (isCommandType(type)) {
                command = message;
                id = message.opt("id");
            } else {
                return; // unknown frame: never execute it
            }
            if (id == null || id == JSONObject.NULL) return;
            final JSONObject toRun = command;
            final Object commandId = id;
            final long receivedAt = System.currentTimeMillis();
            final boolean unlock = isUnlock(toRun);
            if (unlock) {
                synchronized (UNLOCK_LOCK) {
                    if (unlockPending) {
                        // Merge into the unlock already queued/
                        // running; its result is copied to this
                        // id too (see finishUnlock).
                        if (mergedUnlockIds.size()
                                < MAX_QUEUED_COMMANDS) {
                            mergedUnlockIds.add(commandId);
                        } else {
                            sendError(connection, commandId,
                                    "解锁请求过多，请稍后重试");
                        }
                        return;
                    }
                    unlockPending = true;
                }
            }
            try {
                EXECUTOR.execute(() -> {
                    JSONObject payload = null;
                    try {
                        // Shared serial executor + id dedup with
                        // the HTTP poll: same id never runs
                        // twice. Queue-wait expiry lives in
                        // executeCommand (receivedAt).
                        payload = AgentControl.executeCommand(
                                context, toRun, commandId,
                                receivedAt);
                        sendResult(connection, payload);
                    } catch (Throwable ignored) {
                        // Send failure: the socket is dying and
                        // the read loop's reconnect owns
                        // recovery; the result stays in
                        // AgentControl's cache, so a redelivery
                        // replays it without re-running.
                    } finally {
                        if (unlock) {
                            finishUnlock(connection, payload);
                        }
                    }
                });
            } catch (RejectedExecutionException full) {
                // Queue cap hit: answer now, never silently
                // drop or backlog stale commands.
                if (unlock) finishUnlock(connection, null);
                sendError(connection, commandId,
                        "指令队列已满，请稍后重试");
            }
        } catch (Throwable ignored) {
            // One malformed frame must not kill the channel.
        }
    }

    private static boolean isUnlock(JSONObject command) {
        String type = command.optString("type");
        if ("unlock".equals(type)) return true;
        return "key".equals(type) && "unlock".equals(
                command.optString("key").trim()
                        .toLowerCase(java.util.Locale.ROOT));
    }

    private static void sendResult(Connection connection,
                                   JSONObject payload)
            throws Exception {
        JSONObject frame = new JSONObject(payload.toString());
        frame.put("type", "result");
        connection.sendText(frame.toString());
    }

    /** Immediate failure result (queue full / merged cap):
     *  same shape as an executed command's payload. */
    private static void sendError(Connection connection, Object id,
                                  String error) {
        try {
            JSONObject frame = new JSONObject();
            frame.put("type", "result");
            frame.put("id", id);
            frame.put("ok", false);
            frame.put("result", "");
            frame.put("error", error);
            frame.put("image_base64", "");
            connection.sendText(frame.toString());
        } catch (Throwable ignored) {
            // Socket dying; reconnect owns recovery.
        }
    }

    /** The primary unlock finished (or never ran, payload
     *  null): release the merge slot and copy its result to
     *  every merged id, caching each so a redelivery on
     *  either channel replays instead of re-unlocking. */
    private static void finishUnlock(Connection connection,
                                     JSONObject payload) {
        List<Object> merged;
        synchronized (UNLOCK_LOCK) {
            unlockPending = false;
            merged = new ArrayList<>(mergedUnlockIds);
            mergedUnlockIds.clear();
        }
        for (Object mergedId : merged) {
            if (payload == null) {
                sendError(connection, mergedId,
                        "指令队列已满，请稍后重试");
                continue;
            }
            try {
                JSONObject copy = new JSONObject(
                        payload.toString());
                copy.put("id", mergedId);
                AgentControl.cacheResult(mergedId, copy);
                sendResult(connection, copy);
            } catch (Throwable ignored) {
                // Cached above; redelivery replays it.
            }
        }
    }

    /** Human disconnect reason for the status page. */
    private static String reasonOf(Throwable failure) {
        String message = failure == null ? ""
                : String.valueOf(failure.getMessage());
        if (message.contains("heartbeat timeout")) {
            return "心跳超时，正在重连";
        }
        if (message.contains("token changed")) {
            return "配对已更新，正在重连";
        }
        if (message.contains("upgrade refused")) {
            return "服务器拒绝连接，正在重试";
        }
        if (failure instanceof java.net.UnknownHostException
                || failure instanceof java.net.ConnectException
                || failure instanceof SocketTimeoutException) {
            return "网络不可达，正在重连";
        }
        return "连接已断开，正在重连";
    }

    /** Bare (unwrapped) frames are only honoured for real
     *  command types; anything else is channel noise. */
    private static boolean isCommandType(String type) {
        switch (type == null ? "" : type) {
            case "screenshot": case "tap": case "double_tap":
            case "long_press": case "swipe": case "fling":
            case "drag": case "draw": case "pinch":
            case "key": case "brightness": case "unlock":
            case "text": case "open_app": case "install_app":
            case "uninstall_app": case "ui_tree":
            case "tap_text": case "wait_text": case "wait":
            case "wait_package": case "wait_app": case "batch":
            case "permission_status": case "grant_permissions":
            case "revoke_permissions":
                return true;
            default:
                return false;
        }
    }

    private static int readByte(InputStream in) throws IOException {
        int b = in.read();
        if (b < 0) throw new IOException("closed");
        return b;
    }

    private static byte[] readExact(InputStream in, int count)
            throws IOException {
        byte[] data = new byte[count];
        int offset = 0;
        while (offset < count) {
            int read = in.read(data, offset, count - offset);
            if (read < 0) throw new IOException("closed");
            offset += read;
        }
        return data;
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
            // The loop is the agent channel: an interrupt must
            // not kill it.
        }
    }

    /** One connection's writer: frame writes serialized so
     *  results (executor thread) and pongs (reader thread)
     *  never interleave on the wire. */
    private static final class Connection {
        private final OutputStream out;
        private final Object writeLock = new Object();

        Connection(OutputStream out) {
            this.out = out;
        }

        void sendText(String text) throws IOException {
            sendFrame(0x1, text.getBytes(StandardCharsets.UTF_8));
        }

        /** Client frames must be masked (RFC 6455). One array,
         *  one write, under the lock. */
        void sendFrame(int opcode, byte[] payload)
                throws IOException {
            byte[] mask = new byte[4];
            new SecureRandom().nextBytes(mask);
            int header = payload.length < 126 ? 2
                    : payload.length < 65536 ? 4 : 10;
            byte[] frame = new byte[header + 4 + payload.length];
            frame[0] = (byte) (0x80 | opcode);
            if (header == 2) {
                frame[1] = (byte) (0x80 | payload.length);
            } else if (header == 4) {
                frame[1] = (byte) (0x80 | 126);
                frame[2] = (byte) (payload.length >> 8);
                frame[3] = (byte) payload.length;
            } else {
                frame[1] = (byte) (0x80 | 127);
                for (int i = 0; i < 8; i++) {
                    frame[2 + i] = (byte) ((long) payload.length
                            >> (8 * (7 - i)));
                }
            }
            System.arraycopy(mask, 0, frame, header, 4);
            for (int i = 0; i < payload.length; i++) {
                frame[header + 4 + i] =
                        (byte) (payload[i] ^ mask[i % 4]);
            }
            synchronized (writeLock) {
                out.write(frame);
                out.flush();
            }
        }
    }
}
