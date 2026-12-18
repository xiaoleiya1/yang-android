package com.yang.controller.controlled;

import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.os.PowerManager;
import org.json.JSONObject;
import java.util.concurrent.atomic.AtomicBoolean;

/** 熄屏唤醒 (2.5): a remote session / agent command must be
 *  able to light a fully dark screen, not only work while it
 *  is already on. Routes, in order, each verified by reading
 *  PowerManager.isInteractive() back — never assumed:
 *    1. SCREEN_BRIGHT WakeLock + ACQUIRE_CAUSES_WAKEUP
 *       (also holds the screen bright for the session, so it
 *       cannot time out mid-control);
 *    2. ADB `input keyevent 224` (KEYCODE_WAKEUP);
 *    3. ADB `input keyevent 26` (power) — only after the
 *       screen is re-verified still off, so it can never
 *       toggle a lit screen dark;
 *    4. WakeActivity (setTurnScreenOn / setShowWhenLocked),
 *       the system-sanctioned way for an app to light the
 *       display over the keyguard.
 *  A secure keyguard is never bypassed here: waking lands on
 *  the lock screen, and the existing unlock flow (agent
 *  unlock / remote input) takes it from there. Swipe-only
 *  locks are dismissed by WakeActivity/consent.
 *  Blocking calls run off the main thread (wakeAsync for
 *  link/input paths); the last attempt is kept for
 *  diagnostics so a failure says which route got how far. */
final class Wake {
    static volatile String lastMethod = "";
    static volatile String lastReason = "";
    static volatile long lastAt;
    static volatile long lastOkAt;
    static volatile boolean lastOk;

    private static PowerManager.WakeLock sessionLock;
    private static long sessionUntil;
    private static final AtomicBoolean ASYNC_RUNNING =
            new AtomicBoolean(false);

    private Wake() {
    }

    static boolean screenOn(Context context) {
        try {
            PowerManager power = (PowerManager) context
                    .getSystemService(Context.POWER_SERVICE);
            return power == null || power.isInteractive();
        } catch (Throwable e) {
            return true;
        }
    }

    static boolean locked(Context context) {
        try {
            KeyguardManager keyguard = (KeyguardManager) context
                    .getSystemService(Context.KEYGUARD_SERVICE);
            return keyguard != null && keyguard.isKeyguardLocked();
        } catch (Throwable e) {
            return false;
        }
    }

    static boolean keyguardSecure(Context context) {
        try {
            KeyguardManager keyguard = (KeyguardManager) context
                    .getSystemService(Context.KEYGUARD_SERVICE);
            return keyguard != null && keyguard.isKeyguardSecure();
        } catch (Throwable e) {
            return true;
        }
    }

    /** Hold the screen bright for holdMs (renewable). A fresh
     *  lock replaces the old one so the timeout truly extends
     *  (re-acquiring a held lock does not reliably do so). */
    static synchronized void hold(Context context, long holdMs) {
        if (context == null || holdMs <= 0) return;
        try {
            PowerManager power = (PowerManager) context
                    .getSystemService(Context.POWER_SERVICE);
            if (power == null) return;
            @SuppressWarnings("deprecation")
            PowerManager.WakeLock lock = power.newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK
                            | PowerManager.ACQUIRE_CAUSES_WAKEUP,
                    "yang:remote-session");
            lock.setReferenceCounted(false);
            lock.acquire(holdMs);
            PowerManager.WakeLock old = sessionLock;
            sessionLock = lock;
            sessionUntil = System.currentTimeMillis() + holdMs;
            if (old != null && old != lock) {
                try {
                    if (old.isHeld()) old.release();
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
    }

    static synchronized void releaseSession() {
        PowerManager.WakeLock old = sessionLock;
        sessionLock = null;
        sessionUntil = 0;
        if (old != null) {
            try {
                if (old.isHeld()) old.release();
            } catch (Throwable ignored) {
            }
        }
    }

    static synchronized boolean holding() {
        return sessionLock != null && sessionLock.isHeld()
                && System.currentTimeMillis() < sessionUntil;
    }

    /** Fire-and-forget wake for link/input threads; coalesced
     *  so a burst of input events spawns one attempt. */
    static void wakeAsync(Context context, String reason,
                          long holdMs) {
        if (context == null) return;
        Context app = context.getApplicationContext();
        if (screenOn(app)) {
            hold(app, holdMs);
            return;
        }
        if (!ASYNC_RUNNING.compareAndSet(false, true)) return;
        Thread thread = new Thread(() -> {
            try {
                wake(app, reason, holdMs);
            } catch (Throwable ignored) {
            } finally {
                ASYNC_RUNNING.set(false);
            }
        }, "yang-wake");
        thread.setDaemon(true);
        thread.start();
    }

    /** Blocking multi-route wake. @return screen verified on. */
    static boolean wake(Context context, String reason,
                        long holdMs) {
        Context app = context.getApplicationContext();
        lastReason = reason == null ? "" : reason;
        lastAt = System.currentTimeMillis();
        if (screenOn(app)) {
            hold(app, holdMs);
            return record("already-on", true);
        }
        // 1) WakeLock with ACQUIRE_CAUSES_WAKEUP.
        hold(app, Math.max(holdMs, 60000));
        if (waitOn(app, 1500)) return record("wakelock", true);
        // 2) ADB KEYCODE_WAKEUP.
        if (adbKey(app, 224) && waitOn(app, 1800)) {
            hold(app, Math.max(holdMs, 60000));
            return record("adb-224", true);
        }
        // 3) ADB power key, only while verified still off.
        if (!screenOn(app) && adbKey(app, 26)
                && waitOn(app, 1800)) {
            hold(app, Math.max(holdMs, 60000));
            return record("adb-26", true);
        }
        // 4) Turn-screen-on trampoline activity.
        try {
            Intent intent = new Intent(app, WakeActivity.class);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_CLEAR_TOP
                    | Intent.FLAG_ACTIVITY_NO_ANIMATION);
            app.startActivity(intent);
        } catch (Throwable ignored) {
        }
        if (waitOn(app, 2000)) {
            hold(app, Math.max(holdMs, 60000));
            return record("wake-activity", true);
        }
        // Last retry of the cheapest route before giving up:
        // adbd may have only just come back with the display.
        if (!screenOn(app) && adbKey(app, 224)
                && waitOn(app, 1500)) {
            hold(app, Math.max(holdMs, 60000));
            return record("adb-224-retry", true);
        }
        return record("failed", screenOn(app));
    }

    private static boolean record(String method, boolean ok) {
        lastMethod = method;
        lastOk = ok;
        if (ok) lastOkAt = System.currentTimeMillis();
        return ok;
    }

    private static boolean adbKey(Context app, int code) {
        try {
            AdbMode.shellAgent(app, "input keyevent " + code,
                    5000);
            return true;
        } catch (Throwable e) {
            return false;
        }
    }

    private static boolean waitOn(Context app, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (screenOn(app)) {
                // Let the display/keyguard settle: a capture
                // in the first frames can come back black.
                try {
                    Thread.sleep(300);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return true;
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return screenOn(app);
            }
        }
        return screenOn(app);
    }

    static JSONObject json(Context context) {
        JSONObject out = new JSONObject();
        try {
            out.put("screen_on", screenOn(context));
            out.put("locked", locked(context));
            out.put("keyguard_secure", keyguardSecure(context));
            out.put("holding_bright", holding());
            out.put("last_method", lastMethod);
            out.put("last_reason", lastReason);
            out.put("last_ok", lastOk);
            out.put("last_at", lastAt);
            out.put("last_ok_at", lastOkAt);
        } catch (Exception ignored) {
        }
        return out;
    }
}
