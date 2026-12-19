package com.yang.controller.controlled;

import com.yang.controller.Net;

import android.content.Context;
import org.json.JSONObject;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Cloud notification control, phone side: the web backend is
 *  the only editor (master switch, template, keywords, long
 *  reminders, per-app switches, icon-sync requests); this
 *  pulls GET /api/android/config down, applies it to the
 *  read-only local mirror (ControlledStore) and receipts the
 *  applied updated_at back via POST
 *  /api/android/config/applied {applied_updated_at, applied_at}
 *  with the device token, so the backend can show the config
 *  really landed on the phone. A changed
 *  icon_sync_requested_at triggers one full icon sync.
 *
 *  Fetches run on open, right after pairing, on every revival
 *  path that calls start() (listener connect, boot, standby,
 *  watchdog) and then every 60 seconds while paired — so a
 *  phone that was offline picks the config up by itself when
 *  it comes back. The status page re-reads state every second,
 *  so an applied master-switch change shows as 已暂停 without
 *  any local editing entry. */
final class RemoteConfig {
    static final String CONFIG_ENDPOINT =
            Net.BASE + "/api/android/config";
    private static final String APPLIED_ENDPOINT =
            Net.BASE + "/api/android/config/applied";

    private static final AtomicBoolean STARTED = new AtomicBoolean(false);
    /** One fetch at a time: revival paths call start() often,
     *  and overlapping fetches only pile up on the scheduler. */
    private static final AtomicBoolean FETCHING = new AtomicBoolean(false);
    /** Consecutive fetch failures, for the poll backoff. */
    private static volatile int failures;
    private static volatile long lastGrantRequestAt;
    private static final ScheduledExecutorService SCHEDULER =
            Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "yang-remote-config");
                thread.setDaemon(true);
                return thread;
            });

    private RemoteConfig() {
    }

    /** Starts the 60-second poll (idempotent) and fetches once
     *  now. Safe before pairing: unpaired fetches are no-ops,
     *  and the poll picks the token up as soon as pairing
     *  succeeds. */
    static void start(Context context) {
        if (context != null) {
            Forwarder.appContext = context.getApplicationContext();
        }
        // AgentControl's poll rides this entry point: every path
        // that revives the controlled side (app open, listener
        // connect, boot, standby service, watchdog) calls
        // start(), so agent polling recovers after process
        // death together with the rest. Idempotent.
        try {
            AgentControl.start(context);
        } catch (Throwable ignored) {
        }
        if (STARTED.compareAndSet(false, true)) {
            scheduleNext(0);
        } else {
            refreshNow();
        }
    }

    /** True while the periodic poll is armed (health tick
     *  uses this to avoid defeating the failure backoff with
     *  an immediate fetch every minute). */
    static boolean isStarted() {
        return STARTED.get();
    }

    /** One immediate fetch, e.g. on app open or after pairing.
     *  Coalesced: a fetch already in flight is not queued again. */
    static void refreshNow() {
        if (FETCHING.get()) return;
        try {
            SCHEDULER.execute(() -> fetch());
        } catch (Throwable ignored) {
        }
    }

    /** Periodic poll, self-rescheduling so failures back off
     *  (60s healthy, then 2m / 4m / 5m cap) instead of hitting
     *  a dead network every minute forever. Any revival path
     *  calling start() still fetches at once via refreshNow. */
    private static void fetchTask() {
        boolean ok;
        try {
            ok = fetch();
        } catch (Throwable ignored) {
            ok = false;
        }
        failures = ok ? 0 : Math.min(failures + 1, 3);
        long delay = failures == 0 ? 60
                : failures == 1 ? 120
                : failures == 2 ? 240 : 300;
        scheduleNext(delay);
    }

    private static void scheduleNext(long delaySeconds) {
        try {
            SCHEDULER.schedule(RemoteConfig::fetchTask,
                    delaySeconds, TimeUnit.SECONDS);
        } catch (Throwable ignored) {
            // Scheduler refused: the next start() revival
            // fetches immediately; do not wedge STARTED.
            STARTED.set(false);
        }
    }

    /** @return true when healthy (or simply unpaired: pairing
     *  triggers its own immediate fetch, no backoff needed). */
    private static boolean fetch() {
        if (!FETCHING.compareAndSet(false, true)) return true;
        try {
            Context context = Forwarder.appContext;
            if (context == null) return false;
            String token = ControlledStore.token(context);
            if (token.isEmpty()) return true;
            JSONObject config = getConfig(context, token);
            if (config == null) return false;
            ControlledStore.ApplyResult applied =
                    ControlledStore.applyRemoteConfig(context, config);
            // 云端控制权限申请自动化: backend may set
            // permission_grant_requested_at (or auto_grant:true)
            // in the config; a new timestamp runs one silent
            // whitelist grant pass (accessibility included).
            long grantAt = config.optLong(
                    "permission_grant_requested_at", 0);
            if (grantAt > 0 && grantAt != lastGrantRequestAt) {
                lastGrantRequestAt = grantAt;
                PermissionAutoGrant.grantAllAsync(context);
            } else if (config.optBoolean("auto_grant", false)) {
                PermissionAutoGrant.ensureAsync(context, true);
            }
            if (applied.iconSyncRequested) {
                // Cloud asked for a one-tap icon sync: full
                // upload of the original launcher icons.
                try {
                    Controlled.syncIconsFromCloud(context);
                } catch (Throwable ignored) {
                }
            }
            ackIfNeeded(context, token);
            return true;
        } catch (Throwable ignored) {
            // Offline or server hiccup: the poll backs off and
            // retries, last applied config keeps forwarding.
            return false;
        } finally {
            FETCHING.set(false);
        }
    }

    /** @return the config body, or null on any failure (401
     *  also clears the dead token, surfacing 未配对). */
    private static JSONObject getConfig(Context context, String token) {
        try {
            Net.Resp resp = Net.get(CONFIG_ENDPOINT, token,
                    10000, 10000);
            if (resp.status == 401) {
                ControlledStore.clearTokenExpired(context);
                return null;
            }
            if (resp.status != 200) return null;
            return resp.json();
        } catch (Exception ignored) {
            return null;
        }
    }

    /** Receipt the applied updated_at once per config version.
     *  Runs after every successful fetch (not only when the
     *  config just changed), so an ack lost to a network blip
     *  is retried on the next poll instead of never landing. */
    private static void ackIfNeeded(Context context, String token) {
        long appliedUpdatedAt =
                ControlledStore.configUpdatedAt(context);
        if (appliedUpdatedAt <= 0
                || appliedUpdatedAt
                        == ControlledStore.configAckedUpdatedAt(
                                context)) {
            return;
        }
        try {
            JSONObject payload = new JSONObject();
            payload.put("applied_updated_at", appliedUpdatedAt);
            payload.put("applied_at", System.currentTimeMillis());
            Net.Resp resp = Net.post(APPLIED_ENDPOINT, token,
                    payload, 10000, 10000);
            if (resp.status == 200) {
                ControlledStore.setConfigAckedUpdatedAt(
                        context, appliedUpdatedAt);
            } else if (resp.status == 401) {
                ControlledStore.clearTokenExpired(context);
            }
        } catch (Exception ignored) {
        }
    }

}
