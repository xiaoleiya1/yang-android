package com.yang.controller.controlled;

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

    private AdbInput() {
    }

    /** Entry point from ShareLink's WS read loop and LanServer.
     *  Each caller gates on its own viewer state first (relay:
     *  viewerConnected; LAN: verified and watching); the sharing
     *  + viewer + ADB gates are rechecked here. */
    static void handleInput(Context context, JSONObject message) {
        if (context == null || message == null) return;
        if (!ShareLink.sharing || !ShareLink.hasViewer()
                // ADB off: view-only.
                || !AdbMode.isEnabled(context)) {
            // Forget any half-finished mouse press so a stray
            // mouse_up in a later session cannot tap.
            synchronized (AdbInput.class) {
                mouseDown = false;
            }
            return;
        }
        Context app = context.getApplicationContext();
        try {
            String command;
            long timeoutMs;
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
                // stopped (or ADB been turned off) while queued.
                if (!ShareLink.sharing || !ShareLink.hasViewer()) {
                    return;
                }
                AdbMode.shellInput(app, command, timeoutMs);
            });
        } catch (RejectedExecutionException ignored) {
            // Queue full: the viewer is sending faster than the
            // shell can inject; drop instead of building latency.
        } catch (Exception ignored) {
            // A malformed input event must not kill the WS loop.
        }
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
