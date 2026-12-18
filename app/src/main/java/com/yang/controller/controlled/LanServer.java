package com.yang.controller.controlled;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.util.Base64;
import android.util.DisplayMetrics;
import android.view.WindowManager;
import org.json.JSONObject;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;

/** LAN direct-connect server: the same screen sharing as the relay
 *  path, but the viewer (iPhone app / Windows client / web page on
 *  the same Wi-Fi) talks straight to this phone, so frames and
 *  input never leave the LAN. Started alongside ShareLink's relay
 *  standby; both paths can watch at once and share one capture.
 *
 *  Discovery: NSD/mDNS "_yang._tcp" on port 8770, service name
 *  "YANG-<MODEL>", TXT kind=android, device_id, name=<MODEL>, v=1.
 *  Broadcast even before pairing; unpaired phones refuse connects.
 *
 *  Protocol (plain ws://, hand-written, no deps):
 *    client -> {type:"lan_hello", ticket:"..."}
 *    The ticket is checked with the server (POST /api/lan/verify,
 *    Bearer = this phone's pairing token, body {ticket}); the
 *    pairing token itself never goes to the LAN client.
 *    ok   -> {type:"device",device_id,name,kind:"android",
 *             screen:{w,h}}, then wait for {type:"connect"}
 *    fail -> {type:"error",message:"身份校验失败"} and disconnect
 *    client -> {type:"connect"}
 *    Already sharing: {type:"connected",device:{...}} + latest
 *    frame at once. Otherwise the same system consent popup as
 *    the relay path (ShareLink.requestConsent); agreeing answers
 *    "connected" and frames follow, refusing answers
 *    {type:"error",message:"共享被拒绝"} (socket stays open, the
 *    client may send "connect" again). If sharing is stopped on
 *    the phone, a watching/waiting client gets
 *    {type:"error",message:"共享已停止"} and may reconnect the
 *    same way. Binary messages are JPEG frames, phone -> client
 *    only. Input messages (tap/swipe/global/key, mouse and
 *    wheel, same shapes as the relay path) go to AdbInput
 *    (ADB shell injection; view-only while ADB mode is off or
 *    adbd is unreachable), only from the verified client while
 *    it is watching.
 *
 *  Single client: at most one verified client. A new connection
 *  is only a candidate until its ticket verifies; only then does
 *  it kick the previous verified client (closed immediately, no
 *  farewell frame). A failed candidate never disturbs the
 *  current client. One candidate at a time: a newer candidate
 *  kicks an older one that has not sent lan_hello yet; while a
 *  candidate is verifying, further connections are closed at
 *  once. Verify failures cool the source IP down: 5 failures ->
 *  5 minutes refused (same error, no verify call); a success
 *  clears the count. */
final class LanServer {
    static final int PORT = 8770;
    private static final String SERVICE_TYPE = "_yang._tcp";
    private static final String VERIFY_ENDPOINT =
            "https://113.44.75.227/api/lan/verify";
    private static final String WS_GUID =
            "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";

    private static final int HANDSHAKE_TIMEOUT_MS = 10000;
    private static final int HELLO_TIMEOUT_MS = 10000;
    private static final int IDLE_TIMEOUT_MS = 20000;
    private static final long DEAD_AFTER_MS = 50000;
    private static final int MAX_PAYLOAD = 64 * 1024;
    private static final int MAX_TICKET_LENGTH = 512;
    private static final int MAX_FAILURES = 5;
    private static final long COOLDOWN_MS = 5 * 60 * 1000;
    private static final int MAX_INPUT_PER_SECOND = 240;

    private static final AtomicBoolean STARTED = new AtomicBoolean(false);
    /** Guards current/candidate and every client's state flips.
     *  Never held across socket or HTTP I/O. */
    private static final Object LOCK = new Object();
    private static volatile Context appContext;
    private static Client current;
    private static Client candidate;

    /** Per-IP verify failures: ip -> {count, cooldownUntil,
     *  lastFailureAt}. Guarded by LOCK. */
    private static final Map<String, long[]> FAILURES = new HashMap<>();

    private static volatile boolean nsdRegistered;
    private static volatile boolean nsdRegistering;
    private static WifiManager.MulticastLock multicastLock;

    private enum State { CANDIDATE, VERIFIED, WAITING, WATCHING, CLOSED }

    private LanServer() {
    }

    /** Idempotent; called from ShareLink.start so whichever
     *  component the system keeps alive holds both standby paths. */
    static void start(Context context) {
        if (context != null) appContext = context.getApplicationContext();
        if (appContext == null) return;
        registerNsd();
        if (STARTED.compareAndSet(false, true)) {
            Thread thread = new Thread(LanServer::acceptLoop,
                    "yang-lan-server");
            thread.setDaemon(true);
            thread.start();
        }
    }

    // ------------------------------------------------------------ NSD

    private static synchronized void registerNsd() {
        Context context = appContext;
        if (context == null || nsdRegistered || nsdRegistering) return;
        try {
            // Some OEM builds (Honor included) drop mDNS multicast
            // unless the app holds a MulticastLock. Best effort:
            // failing here must not block NSD registration itself.
            try {
                WifiManager wifi = (WifiManager) context
                        .getApplicationContext()
                        .getSystemService(Context.WIFI_SERVICE);
                if (wifi != null) {
                    if (multicastLock == null) {
                        multicastLock =
                                wifi.createMulticastLock("yang-lan");
                        multicastLock.setReferenceCounted(false);
                    }
                    if (!multicastLock.isHeld()) multicastLock.acquire();
                }
            } catch (Exception ignored) {
            }
            NsdManager nsd = (NsdManager)
                    context.getSystemService(Context.NSD_SERVICE);
            if (nsd == null) return;
            String model = model();
            NsdServiceInfo info = new NsdServiceInfo();
            info.setServiceName("YANG-" + sanitizeServiceName(model));
            info.setServiceType(SERVICE_TYPE);
            info.setPort(PORT);
            info.setAttribute("kind", "android");
            info.setAttribute("device_id", ControlledStore.shareDeviceId(context));
            info.setAttribute("name", model);
            info.setAttribute("v", "1");
            nsdRegistering = true;
            nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD,
                    new NsdManager.RegistrationListener() {
                        @Override
                        public void onServiceRegistered(
                                NsdServiceInfo serviceInfo) {
                            nsdRegistering = false;
                            nsdRegistered = true;
                        }

                        @Override
                        public void onRegistrationFailed(
                                NsdServiceInfo serviceInfo, int errorCode) {
                            // Retried on the next ShareLink.start.
                            nsdRegistering = false;
                            nsdRegistered = false;
                        }

                        @Override
                        public void onServiceUnregistered(
                                NsdServiceInfo serviceInfo) {
                            nsdRegistered = false;
                        }

                        @Override
                        public void onUnregistrationFailed(
                                NsdServiceInfo serviceInfo, int errorCode) {
                        }
                    });
        } catch (Exception ignored) {
            nsdRegistering = false;
        }
    }

    private static String model() {
        return Build.MODEL == null || Build.MODEL.trim().isEmpty()
                ? "Android" : Build.MODEL;
    }

    /** mDNS instance names are happiest plain; the raw model still
     *  rides in the TXT record. */
    private static String sanitizeServiceName(String model) {
        String safe = model.replaceAll("[^A-Za-z0-9 _\\-]", "-").trim();
        if (safe.isEmpty()) safe = "Android";
        if (safe.length() > 40) safe = safe.substring(0, 40).trim();
        return safe.isEmpty() ? "Android" : safe;
    }

    // ------------------------------------------------------------ accept

    private static void acceptLoop() {
        while (true) {
            ServerSocket server = null;
            try {
                server = new ServerSocket();
                server.setReuseAddress(true);
                server.bind(new InetSocketAddress(PORT));
                long lastAcceptAt = 0;
                while (true) {
                    Socket socket = server.accept();
                    // Bound connection churn (thread per candidate)
                    // under a LAN flood; the backlog absorbs bursts.
                    long now = System.currentTimeMillis();
                    if (now - lastAcceptAt < 50) {
                        try {
                            Thread.sleep(50 - (now - lastAcceptAt));
                        } catch (InterruptedException ignored) {
                        }
                    }
                    lastAcceptAt = System.currentTimeMillis();
                    onAccept(socket);
                }
            } catch (Exception ignored) {
                // Port busy / Wi-Fi stack hiccup: rebind shortly.
            } finally {
                if (server != null) {
                    try {
                        server.close();
                    } catch (IOException ignored) {
                    }
                }
            }
            try {
                Thread.sleep(5000);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private static void onAccept(Socket socket) {
        try {
            socket.setTcpNoDelay(true);
            socket.setKeepAlive(true);
            // Small send buffer: a slow viewer should make the
            // writer block (and pendingBinary drop to the latest
            // frame), not let stale JPEGs pile up in the kernel.
            socket.setSendBufferSize(64 * 1024);
        } catch (Exception ignored) {
        }
        Client client = new Client(socket);
        Client kicked = null;
        boolean reject;
        synchronized (LOCK) {
            if (candidate != null && candidate.verifying) {
                // A ticket check is in flight; do not let a newer
                // connection race it. The newcomer retries.
                reject = true;
            } else {
                reject = false;
                kicked = candidate;
                if (kicked != null) kicked.state = State.CLOSED;
                candidate = client;
            }
        }
        if (reject) {
            client.closeSocket();
            return;
        }
        if (kicked != null) kicked.closeSocket();
        Thread thread = new Thread(client::run, "yang-lan-client");
        thread.setDaemon(true);
        thread.start();
    }

    // ------------------------------------------------- shared with relay

    /** Frame fan-out from ShareLink.sendBinary: latest frame only,
     *  a slow LAN client drops stale frames instead of stalling
     *  capture (or the relay copy). */
    static void sendBinary(byte[] payload) {
        Client client;
        synchronized (LOCK) {
            client = current;
        }
        if (client != null) client.offerBinary(payload);
    }

    static boolean isListening() {
        return STARTED.get();
    }

    static boolean nsdRegistered() {
        return nsdRegistered;
    }

    /** 局域网客户端实时状态 for the home page. */
    static String clientState() {
        synchronized (LOCK) {
            if (current == null) {
                return candidate != null ? "连接验证中" : "无客户端";
            }
            switch (current.state) {
                case WATCHING: return "观看中 " + current.ip;
                case WAITING: return "等待共享 " + current.ip;
                case VERIFIED: return "已连接 " + current.ip;
                default: return "连接中 " + current.ip;
            }
        }
    }

    static volatile long droppedFrames;

    static boolean isWatching() {
        synchronized (LOCK) {
            return current != null && current.state == State.WATCHING;
        }
    }

    /** When the current LAN client started watching (millis),
     *  0 when nobody is watching. */
    static long watchingSince() {
        synchronized (LOCK) {
            return current != null && current.state == State.WATCHING
                    ? current.watchingSince : 0;
        }
    }

    static boolean hasWaitingClient() {
        synchronized (LOCK) {
            return current != null && current.state == State.WAITING;
        }
    }

    static boolean hasWatchingOrWaitingClient() {
        synchronized (LOCK) {
            return current != null && (current.state == State.WATCHING
                    || current.state == State.WAITING);
        }
    }

    /** Consent granted (either path asked): a waiting LAN client
     *  starts watching. Connected goes out before the state flip
     *  so no frame can overtake it. */
    static void onSharingStarted() {
        synchronized (LOCK) {
            if (current != null && current.state == State.WAITING) {
                current.enqueueText(connectedJson());
                current.state = State.WATCHING;
                current.watchingSince = System.currentTimeMillis();
            }
        }
    }

    static void onConsentDenied() {
        synchronized (LOCK) {
            if (current != null && current.state == State.WAITING) {
                current.state = State.VERIFIED;
                current.enqueueText(errorJson("共享被拒绝"));
            }
        }
    }

    /** Capture stopped (phone notification / system UI / last
     *  viewer left). A verified-but-idle client is left alone. */
    static void onSharingStopped() {
        synchronized (LOCK) {
            if (current != null && (current.state == State.WATCHING
                    || current.state == State.WAITING)) {
                current.state = State.VERIFIED;
                current.watchingSince = 0;
                current.enqueueText(errorJson("共享已停止"));
            }
        }
    }

    // ------------------------------------------------------------ verify

    /** Asks the server whether this ticket may control this phone.
     *  200 means yes, unless the body explicitly says otherwise
     *  (ok/valid/success = false). Anything else, including the
     *  server being unreachable, means no. */
    private static boolean verifyTicket(String token, String ticket) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection)
                    new URL(VERIFY_ENDPOINT).openConnection();
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Authorization", "Bearer " + token);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(6000);
            conn.setDoOutput(true);
            JSONObject body = new JSONObject();
            body.put("ticket", ticket);
            OutputStream out = conn.getOutputStream();
            out.write(body.toString().getBytes(StandardCharsets.UTF_8));
            out.close();
            if (conn.getResponseCode() != 200) return false;
            String response = readCapped(conn.getInputStream(), 4096);
            if (response.trim().isEmpty()) return true;
            try {
                JSONObject json = new JSONObject(response);
                for (String key : new String[]{"ok", "valid", "success"}) {
                    if (json.has(key) && !json.optBoolean(key, false)) {
                        return false;
                    }
                }
                return true;
            } catch (Exception notJson) {
                return true; // Status was 200; body shape is not ours.
            }
        } catch (Exception e) {
            return false;
        }
        // 5.2: body fully read; no disconnect() so the socket
        // returns to the keep-alive pool (no TLS handshake
        // on the next request).
    }

    private static String readCapped(InputStream in, int cap)
            throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[1024];
        int read;
        while (buffer.size() < cap
                && (read = in.read(chunk, 0,
                        Math.min(chunk.length, cap - buffer.size()))) >= 0) {
            buffer.write(chunk, 0, read);
        }
        return buffer.toString("UTF-8");
    }

    private static boolean isCoolingDown(String ip) {
        synchronized (LOCK) {
            long[] entry = FAILURES.get(ip);
            return entry != null
                    && System.currentTimeMillis() < entry[1];
        }
    }

    private static void recordFailure(String ip) {
        synchronized (LOCK) {
            long now = System.currentTimeMillis();
            pruneFailures(now);
            long[] entry = FAILURES.get(ip);
            if (entry == null) {
                if (FAILURES.size() >= 128) return;
                entry = new long[]{0, 0, now};
                FAILURES.put(ip, entry);
            }
            if (now < entry[1]) return; // already cooling; do not extend
            entry[0]++;
            entry[2] = now;
            if (entry[0] >= MAX_FAILURES) {
                entry[0] = 0;
                entry[1] = now + COOLDOWN_MS;
            }
        }
    }

    private static void recordSuccess(String ip) {
        synchronized (LOCK) {
            FAILURES.remove(ip);
        }
    }

    private static void pruneFailures(long now) {
        Iterator<Map.Entry<String, long[]>> it =
                FAILURES.entrySet().iterator();
        while (it.hasNext()) {
            long[] entry = it.next().getValue();
            if (now >= entry[1] && now - entry[2] > 10 * 60 * 1000) {
                it.remove();
            }
        }
    }

    // ------------------------------------------------------------ json

    private static JSONObject deviceObject() {
        JSONObject device = new JSONObject();
        try {
            Context context = appContext;
            int width = 0;
            int height = 0;
            if (context != null) {
                DisplayMetrics metrics = new DisplayMetrics();
                WindowManager windowManager = (WindowManager)
                        context.getSystemService(Context.WINDOW_SERVICE);
                windowManager.getDefaultDisplay().getRealMetrics(metrics);
                width = metrics.widthPixels;
                height = metrics.heightPixels;
            }
            JSONObject screen = new JSONObject();
            screen.put("w", width);
            screen.put("h", height);
            device.put("device_id",
                    context == null ? "" : ControlledStore.shareDeviceId(context));
            device.put("name", model());
            device.put("kind", "android");
            device.put("screen", screen);
        } catch (Exception ignored) {
        }
        return device;
    }

    private static String deviceJson() {
        try {
            JSONObject device = deviceObject();
            device.put("type", "device");
            return device.toString();
        } catch (Exception e) {
            return "{\"type\":\"device\",\"kind\":\"android\"}";
        }
    }

    private static String connectedJson() {
        try {
            JSONObject connected = new JSONObject();
            connected.put("type", "connected");
            connected.put("device", deviceObject());
            return connected.toString();
        } catch (Exception e) {
            return "{\"type\":\"connected\"}";
        }
    }

    private static String errorJson(String message) {
        try {
            JSONObject error = new JSONObject();
            error.put("type", "error");
            error.put("message", message);
            return error.toString();
        } catch (Exception e) {
            return "{\"type\":\"error\"}";
        }
    }

    // ------------------------------------------------------------ client

    private static final class Frame {
        final int opcode;
        final byte[] payload;

        Frame(int opcode, byte[] payload) {
            this.opcode = opcode;
            this.payload = payload;
        }
    }

    private static final class Client {
        private final Socket socket;
        private final String ip;
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private final LinkedBlockingQueue<Frame> controlQueue =
                new LinkedBlockingQueue<>(64);
        private final Object signal = new Object();
        private volatile State state = State.CANDIDATE;
        private volatile boolean verifying;
        private volatile boolean closeAfterDrain;
        private volatile byte[] pendingBinary;
        private volatile long lastSeenAt = System.currentTimeMillis();
        /** When this client entered WATCHING (millis, 0 = not
         *  watching), for the status page. */
        private volatile long watchingSince;
        private InputStream in;
        private OutputStream out;
        private Thread writerThread;
        // Input rate limit (reader thread only).
        private long inputWindowStart;
        private int inputWindowCount;

        Client(Socket socket) {
            this.socket = socket;
            this.ip = socket.getInetAddress() == null ? ""
                    : socket.getInetAddress().getHostAddress();
        }

        void run() {
            try {
                socket.setSoTimeout(HELLO_TIMEOUT_MS);
                in = new BufferedInputStream(socket.getInputStream());
                out = socket.getOutputStream();
                if (!handshake()) return;
                writerThread = new Thread(this::writerLoop,
                        "yang-lan-writer");
                writerThread.setDaemon(true);
                writerThread.start();
                readLoop();
            } catch (Exception ignored) {
                // Dropped / refused / timed out: cleanup below.
            } finally {
                cleanup();
            }
        }

        // ------------------------------------------------ handshake

        private boolean handshake() throws IOException {
            long deadline = System.currentTimeMillis()
                    + HANDSHAKE_TIMEOUT_MS;
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            int matched = 0;
            while (buffer.size() < 16384) {
                if (System.currentTimeMillis() > deadline) return false;
                int b = in.read();
                if (b < 0) return false;
                buffer.write(b);
                matched = (b == "\r\n\r\n".charAt(matched)) ? matched + 1
                        : (b == '\r' ? 1 : 0);
                if (matched == 4) break;
            }
            if (matched != 4) return false; // oversized / truncated
            String key = null;
            for (String line : buffer.toString("US-ASCII").split("\r\n")) {
                int colon = line.indexOf(':');
                if (colon > 0 && "sec-websocket-key".equalsIgnoreCase(
                        line.substring(0, colon).trim())) {
                    key = line.substring(colon + 1).trim();
                }
            }
            if (key == null || key.isEmpty()) {
                out.write(("HTTP/1.1 400 Bad Request\r\n"
                        + "Connection: close\r\n\r\n")
                        .getBytes(StandardCharsets.US_ASCII));
                out.flush();
                return false;
            }
            String accept;
            try {
                MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
                accept = Base64.encodeToString(sha1.digest(
                        (key + WS_GUID).getBytes(StandardCharsets.US_ASCII)),
                        Base64.NO_WRAP);
            } catch (Exception e) {
                return false;
            }
            // Any path is accepted and no subprotocol is echoed:
            // clients must not require one (browsers fail the
            // connection if they asked for a protocol we omit).
            out.write(("HTTP/1.1 101 Switching Protocols\r\n"
                    + "Upgrade: websocket\r\n"
                    + "Connection: Upgrade\r\n"
                    + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            out.flush();
            return true;
        }

        // ------------------------------------------------ read loop

        private void readLoop() throws IOException {
            ByteArrayOutputStream fragmented = null;
            int fragmentedOpcode = -1;
            while (!closed.get() && state != State.CLOSED) {
                int first;
                try {
                    first = in.read();
                } catch (SocketTimeoutException idle) {
                    if (onIdleTimeout()) continue;
                    return;
                }
                if (first < 0) return;
                boolean fin = (first & 0x80) != 0;
                int opcode = first & 0x0F;
                int second = readByte();
                boolean masked = (second & 0x80) != 0;
                long length = second & 0x7F;
                if (length == 126) {
                    length = (readByte() << 8) | readByte();
                } else if (length == 127) {
                    length = 0;
                    for (int i = 0; i < 8; i++) {
                        length = (length << 8) | readByte();
                    }
                }
                if (length < 0 || length > MAX_PAYLOAD) return;
                // Client frames should be masked (browsers and WS
                // libraries do); unmasked ones are accepted too,
                // the ticket is the actual gate.
                byte[] mask = masked ? readExact(4) : null;
                byte[] payload = readExact((int) length);
                if (mask != null) {
                    for (int i = 0; i < payload.length; i++) {
                        payload[i] ^= mask[i % 4];
                    }
                }
                lastSeenAt = System.currentTimeMillis();
                switch (opcode) {
                    case 0x8: // close: echo, flush, hang up
                        enqueueControl(0x8, payload.length <= 125
                                ? payload : new byte[0]);
                        closeAfterDrain = true;
                        signalWriter();
                        return;
                    case 0x9: // ping -> pong, even mid-fragment
                        enqueueControl(0xA, payload);
                        break;
                    case 0xA: // pong: lastSeenAt already updated
                        break;
                    case 0x1:
                    case 0x2:
                        if (fragmented != null) return; // interleaved
                        if (fin) {
                            onMessage(opcode, payload);
                        } else {
                            fragmented = new ByteArrayOutputStream();
                            fragmented.write(payload);
                            fragmentedOpcode = opcode;
                        }
                        break;
                    case 0x0:
                        if (fragmented == null) return;
                        fragmented.write(payload);
                        if (fragmented.size() > MAX_PAYLOAD) return;
                        if (fin) {
                            onMessage(fragmentedOpcode,
                                    fragmented.toByteArray());
                            fragmented = null;
                            fragmentedOpcode = -1;
                        }
                        break;
                    default:
                        return; // unknown opcode
                }
                if (closeAfterDrain) return;
            }
        }

        /** @return true to keep reading. */
        private boolean onIdleTimeout() {
            if (state == State.CANDIDATE) return false; // no hello
            if (System.currentTimeMillis() - lastSeenAt > DEAD_AFTER_MS) {
                return false; // pings went unanswered: half-open
            }
            enqueueControl(0x9, new byte[0]);
            return true;
        }

        private void onMessage(int opcode, byte[] payload) {
            if (opcode != 0x1) return; // binary is phone -> client
            JSONObject message;
            try {
                message = new JSONObject(
                        new String(payload, StandardCharsets.UTF_8));
            } catch (Exception e) {
                if (state == State.CANDIDATE) {
                    recordFailure(ip);
                    sendErrorAndClose("身份校验失败");
                }
                return;
            }
            String type = message.optString("type");
            if ("lan_hello".equals(type)) {
                if (state == State.CANDIDATE) {
                    handleHello(message.optString("ticket", ""));
                }
            } else if ("connect".equals(type)) {
                handleConnect();
            } else {
                handleInput(message);
            }
        }

        private void handleHello(String ticket) {
            synchronized (LOCK) {
                if (state != State.CANDIDATE || candidate != this) return;
                verifying = true;
            }
            try {
                Context context = appContext;
                String token = context == null ? "" : ControlledStore.token(context);
                if (isCoolingDown(ip) || token.isEmpty()) {
                    // Cooling down, or this phone is not paired:
                    // refuse without a verify call. Neither counts
                    // as a fresh failure.
                    sendErrorAndClose("身份校验失败");
                    return;
                }
                if (ticket == null || ticket.isEmpty()
                        || ticket.length() > MAX_TICKET_LENGTH
                        || !verifyTicket(token, ticket)) {
                    recordFailure(ip);
                    sendErrorAndClose("身份校验失败");
                    return;
                }
                recordSuccess(ip);
                Client kicked;
                synchronized (LOCK) {
                    if (state != State.CANDIDATE || candidate != this) {
                        return; // displaced while verifying
                    }
                    candidate = null;
                    kicked = current;
                    if (kicked != null) kicked.state = State.CLOSED;
                    current = this;
                    state = State.VERIFIED;
                }
                if (kicked != null) kicked.closeSocket();
                try {
                    socket.setSoTimeout(IDLE_TIMEOUT_MS);
                } catch (Exception ignored) {
                }
                lastSeenAt = System.currentTimeMillis();
                enqueueText(deviceJson());
            } finally {
                verifying = false;
            }
        }

        private void handleConnect() {
            boolean sendLatest = false;
            boolean askConsent = false;
            synchronized (LOCK) {
                if (current != this) return;
                if (state == State.WATCHING) {
                    enqueueText(connectedJson());
                    sendLatest = true;
                } else if (state == State.VERIFIED) {
                    if (ShareLink.sharing) {
                        enqueueText(connectedJson());
                        state = State.WATCHING;
                        watchingSince = System.currentTimeMillis();
                        sendLatest = true;
                    } else {
                        state = State.WAITING;
                        askConsent = true;
                    }
                } else if (state == State.WAITING) {
                    // Connect again while waiting: requestConsent
                    // dedupes inside its window and re-pops the
                    // consent after it, so a client retry is how a
                    // missed popup gets asked again.
                    askConsent = true;
                }
                // CANDIDATE: connect before hello is ignored; the
                // hello timeout hangs up on it.
            }
            if (sendLatest) {
                ScreenShareService.onViewerJoined();
            } else if (askConsent) {
                ShareLink.requestConsent(false);
                // Consent may have been granted (relay path) in
                // the gap: then no onSharingStarted is coming.
                synchronized (LOCK) {
                    if (current == this && state == State.WAITING
                            && ShareLink.sharing) {
                        enqueueText(connectedJson());
                        state = State.WATCHING;
                        watchingSince = System.currentTimeMillis();
                        sendLatest = true;
                    }
                }
                if (sendLatest) ScreenShareService.onViewerJoined();
            }
        }

        private void handleInput(JSONObject message) {
            synchronized (LOCK) {
                if (current != this || state != State.WATCHING
                        || !ShareLink.sharing) {
                    return;
                }
            }
            long now = System.currentTimeMillis();
            if (now - inputWindowStart >= 1000) {
                inputWindowStart = now;
                inputWindowCount = 0;
            }
            if (++inputWindowCount > MAX_INPUT_PER_SECOND) return;
            AdbInput.handleInput(appContext, message, true);
        }

        // ------------------------------------------------ write side

        void offerBinary(byte[] payload) {
            if (closed.get() || state != State.WATCHING) return;
            if (pendingBinary != null) droppedFrames++;
            pendingBinary = payload; // latest wins, stale dropped
            signalWriter();
        }

        private void enqueueText(String text) {
            enqueueControl(0x1, text.getBytes(StandardCharsets.UTF_8));
        }

        private void enqueueControl(int opcode, byte[] payload) {
            if (closed.get()) return;
            if (!controlQueue.offer(new Frame(opcode, payload))) {
                closeSocket(); // client not reading; do not pile up
                return;
            }
            signalWriter();
        }

        private void sendErrorAndClose(String message) {
            enqueueText(errorJson(message));
            closeAfterDrain = true;
            signalWriter();
        }

        private void signalWriter() {
            synchronized (signal) {
                signal.notifyAll();
            }
        }

        private void writerLoop() {
            try {
                while (!closed.get()) {
                    Frame frame = controlQueue.poll();
                    if (frame != null) {
                        writeFrame(frame.opcode, frame.payload);
                        continue;
                    }
                    // Closing: drop any queued frame rather than
                    // let a live capture starve the hang-up.
                    if (closeAfterDrain) break;
                    byte[] binary = pendingBinary;
                    if (binary != null) {
                        pendingBinary = null;
                        writeFrame(0x2, binary);
                        continue;
                    }
                    // Re-check under the lock: a frame offered
                    // between the checks above and this wait would
                    // otherwise lose its notify and sit out the
                    // full 200ms — pure added LAN latency.
                    synchronized (signal) {
                        if (!closed.get() && !closeAfterDrain
                                && controlQueue.isEmpty()
                                && pendingBinary == null) {
                            signal.wait(200);
                        }
                    }
                }
            } catch (Exception ignored) {
                // Write to a vanished client, or interrupted.
            } finally {
                closeSocket();
            }
        }

        /** Server frames are never masked (RFC 6455). Writer
         *  thread only, so frames never interleave. */
        private void writeFrame(int opcode, byte[] payload)
                throws IOException {
            // One array, one write: header + payload together so
            // TCP_NODELAY cannot split them into two segments.
            int header = payload.length < 126 ? 2
                    : payload.length < 65536 ? 4 : 10;
            byte[] frame = new byte[header + payload.length];
            frame[0] = (byte) (0x80 | opcode);
            if (header == 2) {
                frame[1] = (byte) payload.length;
            } else if (header == 4) {
                frame[1] = 126;
                frame[2] = (byte) (payload.length >> 8);
                frame[3] = (byte) payload.length;
            } else {
                frame[1] = 127;
                for (int i = 0; i < 8; i++) {
                    frame[2 + i] = (byte) ((long) payload.length
                            >> (8 * (7 - i)));
                }
            }
            System.arraycopy(payload, 0, frame, header,
                    payload.length);
            out.write(frame);
            out.flush();
        }

        // ------------------------------------------------ teardown

        private void cleanup() {
            boolean wasCurrent;
            synchronized (LOCK) {
                if (candidate == this) candidate = null;
                wasCurrent = current == this;
                if (wasCurrent) current = null;
                state = State.CLOSED;
                watchingSince = 0;
            }
            if (closeAfterDrain && writerThread != null) {
                // Let the error/close frame flush before hanging
                // up, but never wait long on a dead client.
                try {
                    writerThread.join(2000);
                } catch (InterruptedException ignored) {
                }
            }
            closeSocket();
            // The verified client is gone. stopFromLink rechecks
            // both paths and only stops capture when nobody is
            // watching or waiting any more, so a relay viewer (or
            // a LAN client that just replaced this one) keeps the
            // capture, while a kicked watcher's replacement dying
            // before it ever watched does not leak a capture with
            // no viewer at all.
            if (wasCurrent) ScreenShareService.stopFromLink();
        }

        void closeSocket() {
            if (closed.compareAndSet(false, true)) {
                signalWriter();
                try {
                    socket.close();
                } catch (IOException ignored) {
                }
            }
        }

        private int readByte() throws IOException {
            int b = in.read();
            if (b < 0) throw new IOException("closed");
            return b;
        }

        private byte[] readExact(int count) throws IOException {
            byte[] data = new byte[count];
            int offset = 0;
            while (offset < count) {
                int read = in.read(data, offset, count - offset);
                if (read < 0) throw new IOException("closed");
                offset += read;
            }
            return data;
        }
    }
}
