package com.yang.controller.controlled;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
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
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.net.ssl.SSLSocketFactory;

/** Always-on standby link to the remote relay, living in the
 *  notification-listener process so the web page can start screen
 *  sharing at any time: the phone registers as standby, the owner
 *  clicks 连接 on the web, the relay sends start_share, and this
 *  pops the system capture consent (ShareConsentActivity). Agreeing
 *  starts ScreenShareService, which streams frames over this same
 *  connection; refusing answers share_denied so the web page can
 *  say so. No device password: only the logged-in owner can reach
 *  start_share, and share-link guests never trigger consent.
 *  Hand-written WebSocket client (TLS, masked frames), no deps.
 *
 *  LanServer is the second standby path (same-Wi-Fi direct
 *  connect); start() brings both up, frames fan out to both, and
 *  consent / stop decisions always consider viewers on either
 *  path so one side leaving never kills the other's session. */
final class ShareLink {
    private static final String HOST = "113.44.75.227";
    private static final int CONSENT_NOTIFICATION_ID = 42;
    /** Consent ask lifetime. If the trampoline never even came
     *  up (every background-launch route blocked, notification
     *  untapped) the ask fails at NO_SHOW; if the dialog is up
     *  but unanswered it fails at TOTAL. Either way the waiting
     *  side gets share_denied / a LAN error instead of hanging. */
    private static final long CONSENT_NO_SHOW_MS = 30000;
    private static final long CONSENT_TOTAL_MS = 60000;
    private static final AtomicBoolean STARTED = new AtomicBoolean(false);
    /** The standby loop thread, so start() can restart a dead
     *  loop instead of trusting the STARTED latch forever. */
    private static volatile Thread loopThread;

    private static volatile Context appContext;
    private static volatile Socket socket;
    private static volatile OutputStream socketOut;
    // Async latest-only writer, same shape as LanServer's: the
    // capture thread must never block on a relay socket write
    // (that stalls LAN frames too), and a slow relay path drops
    // stale frames instead of queueing them. Text/control frames
    // queue in order; binary keeps only the newest.
    private static final class OutFrame {
        final int opcode;
        final byte[] payload;
        OutFrame(int opcode, byte[] payload) {
            this.opcode = opcode;
            this.payload = payload;
        }
    }
    private static final LinkedBlockingQueue<OutFrame> CONTROL_QUEUE =
            new LinkedBlockingQueue<>(64);
    private static final Object WRITER_SIGNAL = new Object();
    private static volatile byte[] pendingBinary;
    // Writer stats for adaptive bitrate + diagnostics.
    static volatile long droppedBinary;
    static volatile long binaryFrames;
    static volatile long binaryBytes;
    static volatile long lastWriteMs;

    static JSONObject writerStatsJson() {
        JSONObject out = new JSONObject();
        try {
            out.put("dropped", droppedBinary);
            out.put("frames", binaryFrames);
            out.put("bytes", binaryBytes);
            out.put("last_write_ms", lastWriteMs);
            out.put("relay_online", relayOnline);
            out.put("viewers", relayViewers);
        } catch (Exception ignored) {
        }
        return out;
    }
    private static volatile int connectionGeneration;

    /** True while ScreenShareService is capturing. */
    static volatile boolean sharing;
    /** True while a web viewer is attached (waiting or watching). */
    static volatile boolean viewerConnected;
    /** True while the standby relay connection is up (handshake
     *  done), i.e. this phone shows online and can be reached. */
    static volatile boolean relayOnline;
    /** Relay viewers from the latest session_start: total, and
     *  the owner / share-link-guest split. The relay re-sends
     *  session_start on every viewer join/leave; session_end
     *  (and any disconnect) zeroes them. */
    static volatile int relayViewers;
    static volatile int relayOwners;
    static volatile int relayGuests;
    /** When the current relay session / owner presence / guest
     *  presence began (millis, 0 = none), for the status page. */
    static volatile long relaySince;
    static volatile long relayOwnerSince;
    static volatile long relayGuestSince;
    private static volatile boolean consentPending;
    private static volatile long consentAskedAt;
    /** Generation of the pending consent ask, so a stale ADB
     *  re-grant callback cannot pop a dialog for a newer ask. */
    private static volatile long consentToken;
    /** The pending consent was (also) asked by the relay, so a
     *  refusal must answer share_denied even if session_start
     *  has not landed yet. */
    private static volatile boolean consentFromRelay;

    private ShareLink() {
    }

    /** Idempotent; called from the listener and activity so
     *  whichever the system keeps alive holds it. */
    static void start(Context context) {
        if (context != null) appContext = context.getApplicationContext();
        // Anchor the process with the standby foreground service
        // so this link survives YANG being backgrounded/swiped.
        StandbyService.ensure(appContext, false);
        LanServer.start(appContext);
        synchronized (ShareLink.class) {
            Thread current = loopThread;
            if (current != null && current.isAlive()) return;
            STARTED.set(true);
            Thread thread = new Thread(ShareLink::loop, "yang-share-link");
            thread.setDaemon(true);
            loopThread = thread;
            thread.start();
        }
    }

    private static void loop() {
        long backoffMs = 2000;
        while (true) {
            long startedAt = System.currentTimeMillis();
            try {
                connectOnce();
            } catch (Exception ignored) {
                // Relay unreachable / dropped: retry below.
            } finally {
                closeSocket();
                relayOnline = false;
                clearRelayViewers();
            }
            // A connection that stayed up a while was healthy:
            // its drop reconnects fast instead of inheriting
            // the backoff from an earlier outage (connectOnce
            // only ever exits by throwing, so the old reset on
            // normal return never ran).
            if (System.currentTimeMillis() - startedAt > 60000) {
                backoffMs = 2000;
            }
            try {
                // Small jitter so a server restart does not get
                // every device back in the same instant.
                Thread.sleep(backoffMs
                        + (long) (Math.random() * 1000));
            } catch (InterruptedException ignored) {
                // Never let an interrupt kill the standby loop
                // for the life of the process.
            }
            backoffMs = Math.min(backoffMs * 2, 30000);
        }
    }

    private static void connectOnce() throws Exception {
        Socket tls = SSLSocketFactory.getDefault().createSocket();
        tls.setTcpNoDelay(true);
        // Small send buffer: backpressure should reach the
        // latest-only writer, not hide stale frames in the kernel.
        tls.setSendBufferSize(64 * 1024);
        tls.connect(new InetSocketAddress(HOST, 443), 10000);
        tls.setKeepAlive(true);
        tls.setSoTimeout(30000);
        socket = tls;
        OutputStream out = tls.getOutputStream();
        socketOut = out;
        InputStream in = new BufferedInputStream(tls.getInputStream());
        byte[] keyBytes = new byte[16];
        new SecureRandom().nextBytes(keyBytes);
        String request = "GET /tools/remote/ws HTTP/1.1\r\n"
                + "Host: " + HOST + "\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Key: "
                + Base64.encodeToString(keyBytes, Base64.NO_WRAP) + "\r\n"
                + "Sec-WebSocket-Version: 13\r\n\r\n";
        out.write(request.getBytes(StandardCharsets.US_ASCII));
        out.flush();
        if (!readHeaders(in).contains(" 101")) {
            throw new IOException("upgrade refused");
        }
        relayOnline = true;
        CONTROL_QUEUE.clear();
        pendingBinary = null;
        int generation = ++connectionGeneration;
        Thread writer = new Thread(
                () -> writerLoop(generation, out), "yang-relay-writer");
        writer.setDaemon(true);
        writer.start();
        sendRegister();
        readLoop(in);
    }

    private static String readHeaders(InputStream in) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        int matched = 0;
        while (buffer.size() < 16384) {
            int b = in.read();
            if (b < 0) throw new IOException("closed during handshake");
            buffer.write(b);
            matched = (b == "\r\n\r\n".charAt(matched)) ? matched + 1
                    : (b == '\r' ? 1 : 0);
            if (matched == 4) break;
        }
        return buffer.toString("US-ASCII");
    }

    /** Register (or re-register after consent / stop) in place; the
     *  relay keeps waiting viewers attached across the flip. */
    static void sendRegister() {
        Context context = appContext;
        if (context == null) return;
        try {
            DisplayMetrics metrics = new DisplayMetrics();
            WindowManager windowManager = (WindowManager)
                    context.getSystemService(Context.WINDOW_SERVICE);
            windowManager.getDefaultDisplay().getRealMetrics(metrics);
            JSONObject screen = new JSONObject();
            screen.put("w", metrics.widthPixels);
            screen.put("h", metrics.heightPixels);
            JSONObject register = new JSONObject();
            register.put("type", "register");
            register.put("device_id", ControlledStore.shareDeviceId(context));
            register.put("name", Build.MODEL);
            register.put("kind", "android");
            register.put("code", "");
            register.put("standby", !sharing);
            register.put("screen", screen);
            sendText(register.toString());
        } catch (Exception ignored) {
        }
    }

    static void sendText(String text) {
        sendFrame(0x1, text.getBytes(StandardCharsets.UTF_8));
    }

    /** Frame fan-out: LAN first (enqueue only, never blocks), then
     *  the relay, and only while a relay viewer is actually
     *  attached, so LAN-only watching costs no uplink. */
    static void sendBinary(byte[] payload) {
        LanServer.sendBinary(payload);
        if (viewerConnected) sendFrame(0x2, payload);
    }

    /** A viewer is watching on either path. */
    static boolean hasViewer() {
        return viewerConnected || LanServer.isWatching();
    }

    /** A viewer is waiting on consent (or watching) on either
     *  path; the consent trampoline uses this to tell a grant
     *  that still has an audience from one everybody left. */
    static boolean hasWaitingViewer() {
        // consentFromRelay counts: session_start can land after
        // the (ADB auto-approved) consent returns, and discarding
        // that grant as "nobody waiting" killed background shares.
        return viewerConnected || consentFromRelay
                || LanServer.hasWaitingClient();
    }

    private static void readLoop(InputStream in) throws IOException {
        ByteArrayOutputStream fragmented = null;
        while (true) {
            int first;
            try {
                first = in.read();
            } catch (SocketTimeoutException idle) {
                sendFrame(0x9, new byte[0]); // keepalive ping
                continue;
            }
            if (first < 0) throw new IOException("closed");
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
            if (length > 8 * 1024 * 1024) {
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
                    sendFrame(0xA, payload);
                    break;
                case 0x1:
                case 0x0:
                    if (fragmented == null) {
                        fragmented = new ByteArrayOutputStream();
                    }
                    fragmented.write(payload);
                    if (fin) {
                        onMessage(new String(fragmented.toByteArray(),
                                StandardCharsets.UTF_8));
                        fragmented = null;
                    }
                    break;
                default:
                    break;
            }
        }
    }

    private static void onMessage(String text) {
        try {
            JSONObject message = new JSONObject(text);
            String type = message.optString("type");
            if ("session_start".equals(type)) {
                onSessionStart(message);
                ScreenShareService.onViewerJoined();
            } else if ("session_end".equals(type)) {
                clearRelayViewers();
                if (!LanServer.hasWatchingOrWaitingClient()) {
                    consentPending = false;
                    consentToken++;
                    consentFromRelay = false;
                    dismissConsentNotification();
                    // Last viewer left: stop capturing, back to
                    // standby. The next connect asks consent again.
                    ScreenShareService.stopFromLink();
                }
                // Else a LAN viewer is watching (capture carries
                // on for it) or waiting on the consent popup
                // (popup stays up for it).
            } else if ("start_share".equals(type)) {
                requestConsent(true);
            } else if (sharing && viewerConnected) {
                // Owner input, injected via the ADB shell;
                // guests' input is dropped by the relay, and
                // AdbInput drops everything while ADB mode is
                // off or adbd is unreachable (view-only).
                AdbInput.handleInput(appContext, message, false);
            }
        } catch (Exception ignored) {
        }
    }

    /** session_start carries the viewer counts
     *  ({viewers, guests, owners}) and is re-sent whenever a
     *  viewer joins or leaves, so the counts simply replace the
     *  old ones; presence start times only move on a 0 -> >0
     *  transition. An old relay sends no counts: that means the
     *  one owner viewer the old protocol implied. */
    private static void onSessionStart(JSONObject message) {
        int viewers;
        int owners;
        int guests;
        if (message.has("viewers") || message.has("owners")
                || message.has("guests")) {
            owners = Math.max(0, message.optInt("owners", 0));
            guests = Math.max(0, message.optInt("guests", 0));
            viewers = Math.max(0, message.optInt("viewers", 0));
            // Trust the split over a smaller total.
            viewers = Math.max(viewers, owners + guests);
        } else {
            viewers = 1;
            owners = 1;
            guests = 0;
        }
        long now = System.currentTimeMillis();
        if (relayViewers == 0 && viewers > 0) relaySince = now;
        if (relayOwners == 0 && owners > 0) relayOwnerSince = now;
        if (relayGuests == 0 && guests > 0) relayGuestSince = now;
        if (viewers == 0) relaySince = 0;
        if (owners == 0) relayOwnerSince = 0;
        if (guests == 0) relayGuestSince = 0;
        relayViewers = viewers;
        relayOwners = owners;
        relayGuests = guests;
        viewerConnected = viewers > 0;
        if (viewers > 0 && appContext != null) {
            Wake.wakeAsync(appContext, "relay-session", 600000);
        }
    }

    /** No relay viewers any more (session_end, consent refused,
     *  capture stopped, relay dropped). */
    private static void clearRelayViewers() {
        viewerConnected = false;
        relayViewers = 0;
        relayOwners = 0;
        relayGuests = 0;
        relaySince = 0;
        relayOwnerSince = 0;
        relayGuestSince = 0;
    }

    /** A viewer asked to share (relay start_share, or a verified
     *  LAN client's connect): pop the system consent. A
     *  full-screen notification rides along because background
     *  activity starts are restricted; tapping it opens the same
     *  consent. One popup serves both paths: a second ask while
     *  one is pending is folded into it, and the answer is
     *  reported to whichever sides are waiting. */
    static void requestConsent(boolean fromRelay) {
        // 远程连接自动唤醒: a viewer ask on a dark screen lights
        // it first (WakeLock/ADB 224/26/turn-screen-on), and the
        // session hold keeps it bright while watched. Parallel
        // with the consent pop, whose own turn-screen-on is
        // another wake route.
        if (appContext != null) {
            Wake.wakeAsync(appContext,
                    fromRelay ? "relay-connect" : "lan-connect",
                    600000);
            // 云端/远程控制前自动补齐白名单权限（含无障碍）。
            PermissionAutoGrant.ensureAsync(appContext, true);
        }
        if (sharing) {
            sendRegister();
            return;
        }
        if (fromRelay) consentFromRelay = true;
        long now = System.currentTimeMillis();
        if (consentPending
                && now - consentAskedAt < CONSENT_TOTAL_MS) return;
        consentPending = true;
        consentAskedAt = now;
        final long token = ++consentToken;
        Context context = appContext;
        if (context == null) {
            // No context to raise anything with: fail the ask
            // now rather than leaving the viewer hanging.
            onConsentDenied();
            return;
        }
        startConsentTimeout(token);
        // ADB mode: if the PROJECT_MEDIA grant was lost, quietly
        // re-apply it first so the consent trampoline returns
        // without showing a dialog. The watchdog pops the normal
        // dialog if ADB hangs, so sharing never waits on it.
        AtomicBoolean popped = new AtomicBoolean(false);
        Runnable pop = () -> {
            if (popped.compareAndSet(false, true)
                    && consentPending && consentToken == token) {
                popConsent(context, token);
            }
        };
        AdbMode.ensureGrantBeforeShare(context, pop);
        Thread watchdog = new Thread(() -> {
            try {
                Thread.sleep(7000);
            } catch (InterruptedException ignored) {
            }
            pop.run();
        }, "yang-consent-watchdog");
        watchdog.setDaemon(true);
        watchdog.start();
    }

    /** Bounded consent wait (see CONSENT_NO_SHOW_MS): a blocked
     *  background launch fails silently on Android, so without
     *  this a viewer whose ask never surfaced waited forever.
     *  Token-checked, so an answered/superseded ask is untouched;
     *  a late grant after the timeout finds no waiting viewer
     *  and is discarded by the trampoline. */
    private static void startConsentTimeout(final long token) {
        Thread timeout = new Thread(() -> {
            try {
                Thread.sleep(CONSENT_NO_SHOW_MS);
                if (consentPending && consentToken == token
                        && !sharing
                        && !ShareConsentActivity.isActive()) {
                    onConsentDenied();
                    return;
                }
                Thread.sleep(CONSENT_TOTAL_MS - CONSENT_NO_SHOW_MS);
                if (consentPending && consentToken == token
                        && !sharing) {
                    onConsentDenied();
                }
            } catch (InterruptedException ignored) {
            }
        }, "yang-consent-timeout");
        timeout.setDaemon(true);
        timeout.start();
    }

    /** Show the system consent (or, with the ADB grant held, let
     *  it auto-approve invisibly) while YANG may be backgrounded.
     *  Background activity launch is restricted and a blocked
     *  launch fails silently (no exception), so this fires every
     *  route that can legally raise the trampoline and lets
     *  ShareConsentActivity deduplicate:
     *    1. direct startActivity — allowed while the app is
     *       foreground or via a system-bound listener (this
     *       app holds no overlay permission);
     *    2. ADB shell `am start` — the shell may launch it from
     *       the background, and re-applies the PROJECT_MEDIA
     *       grant first so it auto-approves with no dialog;
     *    3. a full-screen-intent notification, but only if
     *       neither route raised the trampoline within a few
     *       seconds — a silent ADB start must not flash a
     *       notification, and a blocked start must not strand
     *       the viewer (the old code posted no notification at
     *       all in ADB mode, so a blocked launch hung forever). */
    private static void popConsent(Context context, long token) {
        Intent consent = new Intent(context, ShareConsentActivity.class);
        consent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        try {
            context.startActivity(consent);
        } catch (Throwable ignored) {
        }
        AdbMode.launchConsentViaShell(context);
        Thread fallback = new Thread(() -> {
            try {
                Thread.sleep(2500);
            } catch (InterruptedException ignored) {
            }
            if (!consentPending || consentToken != token || sharing
                    || ShareConsentActivity.isActive()) {
                return;
            }
            // Still nobody raised it: one more direct try (the
            // standby service state may have settled), then the
            // full-screen notification for a tap. If
            // even that cannot post, the consent timeout answers
            // the viewer with an error instead of hanging.
            try {
                context.startActivity(consent);
            } catch (Throwable ignored) {
            }
            try {
                postConsentNotification(context, consent);
            } catch (Throwable ignored) {
            }
        }, "yang-consent-fallback");
        fallback.setDaemon(true);
        fallback.start();
    }

    private static void postConsentNotification(Context context,
                                                Intent consent) {
        NotificationManager manager = (NotificationManager)
                context.getSystemService(Context.NOTIFICATION_SERVICE);
        manager.createNotificationChannel(new NotificationChannel(
                "yang-share-request", "YANG 共享请求",
                NotificationManager.IMPORTANCE_HIGH));
        PendingIntent open = PendingIntent.getActivity(context, 7, consent,
                PendingIntent.FLAG_UPDATE_CURRENT
                        | PendingIntent.FLAG_IMMUTABLE);
        Notification notification = new Notification.Builder(
                context, "yang-share-request")
                .setSmallIcon(com.yang.controller.R.drawable.ic_stat_yang)
                .setColor(com.yang.controller.Ui.ACCENT)
                .setContentTitle("YANG · 共享屏幕？")
                .setContentText("有设备请求查看这台手机的屏幕，点按确认")
                .setContentIntent(open)
                .setFullScreenIntent(open, true)
                .setAutoCancel(true)
                .setTimeoutAfter(CONSENT_TOTAL_MS)
                .build();
        manager.notify(CONSENT_NOTIFICATION_ID, notification);
    }

    /** Consent dialog answered no (or was dismissed). Each
     *  waiting side hears about it on its own path; a side that
     *  was not waiting hears nothing. */
    static void onConsentDenied() {
        consentPending = false;
        consentToken++;
        dismissConsentNotification();
        if (viewerConnected || consentFromRelay) {
            clearRelayViewers();
            sendText("{\"type\":\"share_denied\"}");
        }
        consentFromRelay = false;
        LanServer.onConsentDenied();
    }

    /** Consent granted and capture is starting. */
    static void onSharingStarted() {
        if (appContext != null) Wake.hold(appContext, 600000);
        consentPending = false;
        consentToken++;
        consentFromRelay = false;
        sharing = true;
        // Warm the ADB shell connection so the viewer's first
        // tap does not pay the connect latency (no-op, and
        // view-only, when ADB mode is off).
        AdbMode.prepareInput(appContext);
        dismissConsentNotification();
        sendRegister();
        LanServer.onSharingStarted();
        // Push the freshest frame (if capture already produced
        // one) and force the next one out even if the screen is
        // still, so a LAN viewer that just flipped to watching
        // does not sit on a blank canvas.
        ScreenShareService.onViewerJoined();
    }

    /** Capture stopped on the phone (notification / system UI),
     *  or because the last viewer left. */
    static void onSharingStopped(boolean notifyRelay) {
        sharing = false;
        if (!LanServer.hasWatchingOrWaitingClient()) {
            Wake.releaseSession();
        }
        clearRelayViewers();
        consentPending = false;
        consentToken++;
        consentFromRelay = false;
        if (notifyRelay) sendText("{\"type\":\"share_stopped\"}");
        sendRegister();
        LanServer.onSharingStopped();
    }

    private static void dismissConsentNotification() {
        Context context = appContext;
        if (context == null) return;
        // Always cancel: the fallback notification may have been
        // posted before a late silent start landed.
        NotificationManager manager = (NotificationManager)
                context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager != null) manager.cancel(CONSENT_NOTIFICATION_ID);
    }

    /** Enqueue only; the writer thread owns the socket. Binary
     *  frames keep just the newest, text keeps order. Sends while
     *  disconnected are dropped, never replayed on reconnect. */
    private static void sendFrame(int opcode, byte[] payload) {
        if (socketOut == null) return;
        if (opcode == 0x2) {
            if (pendingBinary != null) droppedBinary++;
            pendingBinary = payload;
        } else if (!CONTROL_QUEUE.offer(new OutFrame(opcode, payload))) {
            closeSocket(); // peer not reading; do not pile up
            return;
        }
        synchronized (WRITER_SIGNAL) {
            WRITER_SIGNAL.notifyAll();
        }
    }

    private static void writerLoop(int generation, OutputStream out) {
        try {
            while (generation == connectionGeneration
                    && socketOut == out) {
                OutFrame frame = CONTROL_QUEUE.poll();
                if (frame != null) {
                    writeFrame(out, frame.opcode, frame.payload);
                    continue;
                }
                byte[] binary = pendingBinary;
                if (binary != null) {
                    pendingBinary = null;
                    long writeStart = System.currentTimeMillis();
                    writeFrame(out, 0x2, binary);
                    lastWriteMs = System.currentTimeMillis()
                            - writeStart;
                    binaryFrames++;
                    binaryBytes += binary.length;
                    continue;
                }
                // Re-check under the lock so an offer between the
                // checks above and the wait cannot lose its notify.
                synchronized (WRITER_SIGNAL) {
                    if (generation == connectionGeneration
                            && socketOut == out
                            && CONTROL_QUEUE.isEmpty()
                            && pendingBinary == null) {
                        WRITER_SIGNAL.wait(200);
                    }
                }
            }
        } catch (Exception ignored) {
            // Write to a vanished relay, or interrupted: the read
            // loop's reconnect owns recovery.
            if (generation == connectionGeneration) closeSocket();
        }
    }

    /** Client frames must be masked (RFC 6455). Writer thread
     *  only, so frames never interleave. One array, one write. */
    private static void writeFrame(OutputStream out, int opcode,
                                   byte[] payload) throws IOException {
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
            frame[header + 4 + i] = (byte) (payload[i] ^ mask[i % 4]);
        }
        out.write(frame);
        out.flush();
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

    private static void closeSocket() {
        Socket current = socket;
        socket = null;
        socketOut = null;
        connectionGeneration++; // retire the writer thread
        relayOnline = false;
        CONTROL_QUEUE.clear();
        pendingBinary = null;
        synchronized (WRITER_SIGNAL) {
            WRITER_SIGNAL.notifyAll();
        }
        if (current != null) {
            try {
                current.close();
            } catch (IOException ignored) {
            }
        }
    }
}
