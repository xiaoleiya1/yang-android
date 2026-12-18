package com.yang.controller.controlled;

import android.accessibilityservice.AccessibilityService;
import android.content.Context;
import android.util.DisplayMetrics;
import android.view.WindowManager;
import org.json.JSONObject;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Remote input via the ADB shell (`input tap/swipe/keyevent`),
 *  replacing the old accessibility gestures. Input arrives over
 *  ShareLink's standby WebSocket (the relay forwards the owner's
 *  controller messages verbatim; share-link guests' input is
 *  dropped by the relay, so guests stay view-only) or straight
 *  from the verified LAN client (LanServer). Both send normalized
 *  0-1 coordinates:
 *    touch:  {type:"tap", x, y}
 *            {type:"swipe", x1, y1, x2, y2, duration}
 *    mouse:  {type:"mouse_move"|"mouse_down"|"mouse_up", button, x, y}
 *            {type:"wheel", delta, x, y}
 *    keys:   {type:"key", key:"Escape"|...}
 *            {type:"global", action:"back"|"home"|"recents"|...}
 *  Mouse down/up pairs become tap (short, still), long-press
 *  (held still, or right button), or swipe (moved).
 *
 *  Hard gates, same as before plus ADB: no sharing, no viewer,
 *  ADB mode off, or adbd unreachable means view-only — the event
 *  is dropped, never queued for later. Commands are built only
 *  from clamped integers and fixed strings, so nothing a viewer
 *  sends can smuggle extra shell syntax. Execution is serial on
 *  one thread (order preserved); a full queue or a command that
 *  waited too long behind a slow connect is dropped rather than
 *  replayed stale. */
final class AdbInput {
    // Small queue + short stale window: each `input` command
    // takes tens-to-hundreds of ms to inject, so a deep backlog
    // only replays old intent seconds later. Dropping is the
    // low-latency choice; the viewer sees the result and re-taps.
    private static final int MAX_QUEUED = 8;
    private static final long MAX_AGE_MS = 2000;

    private static final ThreadPoolExecutor EXECUTOR =
            new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
                    new ArrayBlockingQueue<>(MAX_QUEUED),
                    runnable -> {
                        Thread thread = new Thread(runnable,
                                "yang-adb-input");
                        thread.setDaemon(true);
                        return thread;
                    });

    // Mouse press tracking (caller threads; guarded by the class
    // lock in handleInput, as both input paths share it).
    private static boolean mouseDown;
    private static double downX;
    private static double downY;
    private static long downAt;
    private static int downButton;

    // Current input channel for the home page / diagnostics:
    // 局域网走 ADB，非局域网（relay）走无障碍，自动切换，
    // 无障碍不可用时 relay 临时 ADB 兜底并如实显示。
    static volatile String channelLabel = "待命";
    static volatile long channelAt;
    static volatile long lanAdbCount;
    static volatile long relayAccessibilityCount;
    static volatile long relayAdbFallbackCount;

    static String currentChannel() {
        // Stale label after the session ends reads as standby,
        // but keep the last real channel while sharing.
        if (!ShareLink.sharing && !LanServer.isWatching()) {
            return "待命（局域网 ADB / 远程无障碍）";
        }
        return channelLabel;
    }

    static org.json.JSONObject countsJson() {
        org.json.JSONObject out = new org.json.JSONObject();
        try {
            out.put("current", currentChannel());
            out.put("lan_adb", lanAdbCount);
            out.put("relay_accessibility",
                    relayAccessibilityCount);
            out.put("relay_adb_fallback",
                    relayAdbFallbackCount);
            out.put("last_input_at", channelAt);
        } catch (Exception ignored) {
        }
        return out;
    }

    private static void noteChannel(String label) {
        channelLabel = label;
        channelAt = System.currentTimeMillis();
    }

    private AdbInput() {
    }

    /** Entry point from ShareLink's WS read loop and LanServer.
     *  Each caller gates on its own viewer state first (relay:
     *  viewerConnected; LAN: verified and watching); the sharing
     *  + viewer + ADB gates are rechecked here. */
    static void handleInput(Context context, JSONObject message) {
        handleInput(context, message, false);
    }

    /** @param viaLan true = LAN direct client (ADB channel);
     *  false = relay / non-LAN (accessibility channel, ADB
     *  only as fallback when accessibility is unavailable). */
    static void handleInput(Context context, JSONObject message,
                            boolean viaLan) {
        if (context == null || message == null) return;
        boolean accessibility = !viaLan
                && AgentAccessibilityService.isConnected();
        if (!ShareLink.sharing || !ShareLink.hasViewer()
                // LAN needs ADB; relay needs accessibility or
                // ADB fallback. Neither: view-only.
                || (!accessibility
                        && !AdbMode.isEnabled(context))) {
            // Forget any half-finished mouse press so a stray
            // mouse_up in a later session cannot tap.
            synchronized (AdbInput.class) {
                mouseDown = false;
            }
            return;
        }
        Context app = context.getApplicationContext();
        // 熄屏时先唤醒再注入（远程连接自动唤醒的一环）。
        if (!Wake.screenOn(app)) {
            Wake.wakeAsync(app, viaLan ? "lan-input"
                    : "relay-input", 600000);
        } else {
            Wake.hold(app, 600000);
        }
        try {
            String command;
            long timeoutMs;
            // Mouse press state is shared; build under the lock
            // for both channels so mouse_up pairs correctly.
            synchronized (AdbInput.class) {
                String[] built = buildCommand(app, message);
                if (built == null) return;
                command = built[0];
                timeoutMs = Long.parseLong(built[1]);
            }
            long queuedAt = System.currentTimeMillis();
            EXECUTOR.execute(() -> {
                if (System.currentTimeMillis() - queuedAt
                        > MAX_AGE_MS) {
                    return; // stale tap/swipe: drop, don't replay
                }
                // Re-gate at execution time: sharing may have
                // stopped while queued.
                if (!ShareLink.sharing || !ShareLink.hasViewer()) {
                    return;
                }
                if (viaLan) {
                    noteChannel("局域网 · ADB");
                    lanAdbCount++;
                    AdbMode.shellInput(app, command, timeoutMs);
                } else if (AgentAccessibilityService
                        .isConnected()
                        && executeAccessibility(app, message, command)) {
                    noteChannel("远程 · 无障碍");
                    relayAccessibilityCount++;
                } else if (AdbMode.isEnabled(app)) {
                    // Accessibility off/refused: ADB fallback so
                    // non-LAN control never just dies; the home
                    // page shows the real channel.
                    noteChannel("远程 · ADB 兜底");
                    relayAdbFallbackCount++;
                    AdbMode.shellInput(app, command, timeoutMs);
                }
            });
        } catch (RejectedExecutionException ignored) {
            // Queue full: the viewer is sending faster than the
            // shell can inject; drop instead of building latency.
        } catch (Exception ignored) {
            // A malformed input event must not kill the WS loop.
        }
    }

    /** Relay (non-LAN) execution through accessibility:
     *  gestures for tap/swipe/mouse/wheel, global actions for
     *  back/home/recents/notifications/quick-settings/lock.
     *  @return false when the event has no accessibility form
     *  (caller falls back to ADB for that one event). */
    private static boolean executeAccessibility(
            Context app, JSONObject message, String adbCommand) {
        String type = message.optString("type");
        try {
            switch (type) {
                case "tap":
                case "click": {
                    int[] p = toPixels(app,
                            message.optDouble("x"),
                            message.optDouble("y"));
                    return AgentAccessibilityService.tapAt(p[0], p[1]);
                }
                case "swipe": {
                    int[] a = toPixels(app,
                            message.optDouble("x1"),
                            message.optDouble("y1"));
                    int[] b = toPixels(app,
                            message.optDouble("x2"),
                            message.optDouble("y2"));
                    return AgentAccessibilityService.swipeAt(
                            a[0], a[1], b[0], b[1],
                            clampDuration(message.optLong(
                                    "duration", 300)));
                }
                case "mouse_up": {
                    // buildCommand already turned the press pair
                    // into a concrete tap/swipe; replay that
                    // exact gesture through accessibility.
                    return replayBuiltGesture(adbCommand);
                }
                case "wheel": {
                    double x = message.optDouble("x", 0.5);
                    double y = message.optDouble("y", 0.5);
                    double shift = message.optInt("delta", 0) < 0
                            ? -0.18 : 0.18;
                    int[] a = toPixels(app, x, clamp01(y - shift));
                    int[] b = toPixels(app, x, clamp01(y + shift));
                    return AgentAccessibilityService.swipeAt(
                            a[0], a[1], b[0], b[1], 220);
                }
                case "global":
                    return globalAccessibility(
                            message.optString("action"));
                case "key": {
                    String key = message.optString("key");
                    if ("Escape".equals(key) || "Back".equals(key)
                            || "BrowserBack".equals(key)
                            || "GoBack".equals(key)) {
                        return AgentAccessibilityService
                                .globalAction(AccessibilityService
                                        .GLOBAL_ACTION_BACK);
                    }
                    if ("Home".equals(key)
                            || "BrowserHome".equals(key)) {
                        return AgentAccessibilityService
                                .globalAction(AccessibilityService
                                        .GLOBAL_ACTION_HOME);
                    }
                    return false;
                }
                case "input": {
                    String action = message.optString("action");
                    if ("tap".equals(action)
                            || "click".equals(action)) {
                        int[] p = toPixels(app,
                                message.optDouble("x"),
                                message.optDouble("y"));
                        return AgentAccessibilityService
                                .tapAt(p[0], p[1]);
                    }
                    if ("swipe".equals(action)) {
                        int[] a = toPixels(app,
                                message.optDouble("x1"),
                                message.optDouble("y1"));
                        int[] b = toPixels(app,
                                message.optDouble("x2"),
                                message.optDouble("y2"));
                        return AgentAccessibilityService.swipeAt(
                                a[0], a[1], b[0], b[1],
                                clampDuration(message.optLong(
                                        "duration", 300)));
                    }
                    if ("long_press".equals(action)
                            || "longpress".equals(action)) {
                        int[] p = toPixels(app,
                                message.optDouble("x"),
                                message.optDouble("y"));
                        return AgentAccessibilityService.swipeAt(
                                p[0], p[1], p[0], p[1], 600);
                    }
                    return globalAccessibility(action);
                }
                default:
                    return false;
            }
        } catch (Throwable e) {
            return false;
        }
    }

    /** Parse our own fixed `input tap/swipe ...` command back
     *  into an accessibility gesture (mouse pairs only). */
    private static boolean replayBuiltGesture(String command) {
        if (command == null) return false;
        String[] parts = command.trim().split("\\s+");
        try {
            if (parts.length == 4 && "tap".equals(parts[1])) {
                return AgentAccessibilityService.tapAt(
                        Integer.parseInt(parts[2]),
                        Integer.parseInt(parts[3]));
            }
            if (parts.length == 7 && "swipe".equals(parts[1])) {
                return AgentAccessibilityService.swipeAt(
                        Integer.parseInt(parts[2]),
                        Integer.parseInt(parts[3]),
                        Integer.parseInt(parts[4]),
                        Integer.parseInt(parts[5]),
                        clampDuration(Long.parseLong(parts[6])));
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static boolean globalAccessibility(String action) {
        int global;
        switch (action == null ? "" : action.toLowerCase()) {
            case "back":
                global = AccessibilityService.GLOBAL_ACTION_BACK;
                break;
            case "home":
                global = AccessibilityService.GLOBAL_ACTION_HOME;
                break;
            case "recents":
            case "recent":
            case "recent_apps":
                global = AccessibilityService
                        .GLOBAL_ACTION_RECENTS;
                break;
            case "notifications":
            case "notification":
                global = AccessibilityService
                        .GLOBAL_ACTION_NOTIFICATIONS;
                break;
            case "quick_settings":
                global = AccessibilityService
                        .GLOBAL_ACTION_QUICK_SETTINGS;
                break;
            case "lock":
            case "lock_screen":
                global = AccessibilityService
                        .GLOBAL_ACTION_LOCK_SCREEN;
                break;
            default:
                return false;
        }
        return AgentAccessibilityService.globalAction(global);
    }

    /** @return {shell command, timeout ms} or null for events
     *  with no injection (mouse_move, unknown types/keys). */
    private static String[] buildCommand(Context app,
                                         JSONObject message) {
        String type = message.optString("type");
        switch (type) {
            case "tap":
                return tap(app, message.optDouble("x"),
                        message.optDouble("y"), 0);
            case "swipe":
                return swipe(app, message.optDouble("x1"),
                        message.optDouble("y1"),
                        message.optDouble("x2"),
                        message.optDouble("y2"),
                        clampDuration(message.optLong("duration", 300)));
            case "mouse_down":
                mouseDown = true;
                downX = message.optDouble("x");
                downY = message.optDouble("y");
                downAt = System.currentTimeMillis();
                downButton = message.optInt("button", 0);
                return null;
            case "mouse_move":
                // Hover has no touch equivalent; drags are resolved
                // from the down/up pair on mouse_up.
                return null;
            case "mouse_up": {
                if (!mouseDown) return null;
                mouseDown = false;
                double x = message.optDouble("x", downX);
                double y = message.optDouble("y", downY);
                long held = System.currentTimeMillis() - downAt;
                double moved = Math.hypot(x - downX, y - downY);
                if (downButton == 2) {
                    return tap(app, x, y, 600); // right = long press
                } else if (moved < 0.02 && held >= 500) {
                    return tap(app, x, y, 600); // held = long press
                } else if (moved < 0.02) {
                    return tap(app, x, y, 0);
                }
                return swipe(app, downX, downY, x, y,
                        clampDuration(held));
            }
            case "wheel": {
                // Page sends delta -120 for scroll-down (Windows
                // convention); on Android that is a swipe up.
                double x = message.optDouble("x", 0.5);
                double y = message.optDouble("y", 0.5);
                double shift = message.optInt("delta", 0) < 0
                        ? -0.18 : 0.18;
                return swipe(app, x, clamp01(y - shift), x,
                        clamp01(y + shift), 220);
            }
            case "global":
                return global(message.optString("action"));
            case "key":
                return key(message.optString("key"));
            case "input":
                // Generic form, in case another client sends it.
                return buildInputAction(app, message);
            default:
                return null;
        }
    }

    private static String[] buildInputAction(Context app,
                                             JSONObject message) {
        String action = message.optString("action");
        switch (action) {
            case "tap":
            case "click":
                return tap(app, message.optDouble("x"),
                        message.optDouble("y"), 0);
            case "long_press":
            case "longpress":
                return tap(app, message.optDouble("x"),
                        message.optDouble("y"), 600);
            case "swipe":
                return swipe(app, message.optDouble("x1"),
                        message.optDouble("y1"),
                        message.optDouble("x2"),
                        message.optDouble("y2"),
                        clampDuration(message.optLong("duration", 300)));
            default:
                return global(action);
        }
    }

    private static String[] global(String action) {
        switch (action == null ? "" : action.toLowerCase()) {
            case "back":
                return keyevent(4); // KEYCODE_BACK
            case "home":
                return keyevent(3); // KEYCODE_HOME
            case "recents":
            case "recent":
            case "recent_apps":
                return keyevent(187); // KEYCODE_APP_SWITCH
            case "notifications":
            case "notification":
                return command("cmd statusbar expand-notifications");
            case "quick_settings":
                return command("cmd statusbar expand-settings");
            case "lock":
            case "lock_screen":
                return keyevent(26); // KEYCODE_POWER
            default:
                return null;
        }
    }

    private static String[] key(String key) {
        if (key == null) return null;
        switch (key) {
            case "Escape":
            case "BrowserBack":
            case "GoBack":
            case "Back":
                return keyevent(4);
            case "Home":
            case "BrowserHome":
                return keyevent(3);
            default:
                // Text entry is not supported; the phone's own
                // keyboard stays the way to type.
                return null;
        }
    }

    // ------------------------------------------------------------ commands

    /** holdMs 0 is a plain tap; a held tap is a same-point swipe,
     *  which is how `input` expresses a long press. */
    private static String[] tap(Context app, double nx, double ny,
                                long holdMs) {
        int[] point = toPixels(app, nx, ny);
        if (holdMs <= 0) {
            return command("input tap " + point[0] + " " + point[1]);
        }
        return new String[]{"input swipe " + point[0] + " " + point[1]
                + " " + point[0] + " " + point[1] + " " + holdMs,
                String.valueOf(holdMs + 2000)};
    }

    private static String[] swipe(Context app, double nx1, double ny1,
                                  double nx2, double ny2,
                                  long durationMs) {
        int[] from = toPixels(app, nx1, ny1);
        int[] to = toPixels(app, nx2, ny2);
        return new String[]{"input swipe " + from[0] + " " + from[1]
                + " " + to[0] + " " + to[1] + " " + durationMs,
                String.valueOf(durationMs + 2000)};
    }

    private static String[] keyevent(int code) {
        return command("input keyevent " + code);
    }

    private static String[] command(String command) {
        return new String[]{command, "2000"};
    }

    // Display size cache: getRealMetrics is a binder round trip
    // and toPixels runs per event (twice per swipe). 1s TTL still
    // picks up rotation promptly. Guarded by the class lock
    // inside toPixels (reentrant for handleInput, which already
    // holds it) so AgentControl's poll thread can share it.
    private static int cachedWidth;
    private static int cachedHeight;
    private static long cachedAt;

    /** Normalized 0-1 (viewer canvas) to real display pixels.
     *  Also used by AgentControl for agent tap/swipe. */
    static int[] toPixels(Context app, double nx, double ny) {
        synchronized (AdbInput.class) {
            long now = System.currentTimeMillis();
            if (cachedWidth <= 0 || now - cachedAt > 1000) {
                DisplayMetrics metrics = new DisplayMetrics();
                WindowManager windowManager = (WindowManager)
                        app.getSystemService(Context.WINDOW_SERVICE);
                windowManager.getDefaultDisplay()
                        .getRealMetrics(metrics);
                cachedWidth = Math.max(1, metrics.widthPixels);
                cachedHeight = Math.max(1, metrics.heightPixels);
                cachedAt = now;
            }
            int width = cachedWidth;
            int height = cachedHeight;
            return new int[]{
                    Math.min(width - 1,
                            (int) Math.round(clamp01(nx) * width)),
                    Math.min(height - 1,
                            (int) Math.round(clamp01(ny) * height))};
        }
    }

    private static double clamp01(double value) {
        if (Double.isNaN(value)) return 0;
        return Math.max(0, Math.min(1, value));
    }

    static long clampDuration(long ms) {
        return Math.max(80, Math.min(2000, ms));
    }
}
