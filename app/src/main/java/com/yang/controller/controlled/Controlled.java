package com.yang.controller.controlled;

import android.Manifest;
import android.app.Activity;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Facade for the controlled side (the whole app now):
 * notification/call/SMS forwarding, icon sync, screen share +
 * ADB mode/control, LAN direct and pairing by request. The
 * app has exactly two surfaces — the settings page and the
 * 被控悬浮窗 (OverlayStatus) — and no popup UI anywhere: the
 * owner pairs ADB once and every other permission is granted
 * silently through it, results read back on the settings
 * page. Ported from the standalone controlled shell
 * (com.yang.notify); everything lives
 * in this subpackage and keeps its pairing token in the "yang"
 * preferences. Controlling happens from the iPhone; this app
 * only shows status （在线/配对/通知同步/ADB, who is controlling
 * it right now), permissions and ADB mode. Notification
 * templates and other settings live in the web backend, never
 * here, and forwarded notifications are not listed on-phone.
 *
 * UI entry points take the host Activity; status queries take any
 * Context. Nothing here throws into the shell.
 */
public final class Controlled {

    private static final Handler MAIN =
            new Handler(Looper.getMainLooper());
    private static final AtomicBoolean SYNCING_ICONS =
            new AtomicBoolean(false);
    private static final AtomicBoolean PAIR_POLLING =
            new AtomicBoolean(false);

    /** Inline pairing state for the settings page (no dialog):
     *  "" idle, else a small failure line under the pairing
     *  row (failures retry by themselves; there is no button). */
    static volatile String pairMessage = "";
    /** Current 4-digit pairing code from pair-request, shown
     *  small on the pairing row while unpaired; "" while a
     *  fresh code is being fetched or once paired. */
    static volatile String pairCode = "";
    /** Last ADB action result line for the ADB card. */
    static volatile String adbMessage = "";

    private Controlled() {}

    // ------------------------------------------------------------ lifecycle

    /**
     * Start the controlled side from the shell: standby
     * share link (+ LAN direct), remote-config poll, pending-push
     * flush, silent app-list report. Idempotent; safe unpaired
     * (each piece no-ops or waits until a token exists). The
     * notification listener also raises these, so whichever the
     * system keeps alive holds them.
     */
    public static void init(Activity activity) {
        Context app = activity.getApplicationContext();
        Forwarder.appContext = app;
        // 1.8 dropped the on-phone notification list: clear the
        // old local copy once (no-op after that).
        ControlledStore.purgeLegacyRecords(app);
        Forwarder.flushPending();
        RemoteConfig.start(app);
        ShareLink.start(app);
        // App open is a foreground entry point: force the standby
        // foreground service up now, skipping the throttle a
        // refused background start left behind.
        StandbyService.ensure(app, true);
        // After a reinstall-over update the listener may need a
        // rebind nudge (see rebindSystemServices).
        rebindSystemServices(app);
        // Icon sync is cloud-triggered now (icon_sync_requested_at
        // in the remote config); opening the app no longer
        // uploads icons by itself. The app list still reports
        // so the cloud per-app switches have something to show.
        reportApps(app);
        // 被控悬浮窗 poll + silent permission self-heal: ADB
        // paired means everything else grants itself, no
        // popup, results on the page below.
        OverlayStatus.ensure(app);
        PermissionAutoGrant.ensureAsync(app);
        // Unpaired: fetch a 4-digit pairing code right away
        // (no button); it refreshes itself on expiry.
        ensurePairCode(app);
    }

    // ------------------------------------------------------------ status

    /**
     * Software pairing state — the single source of truth for
     * both the status display and the automatic 4-digit code
     * request, so the two can never disagree. Deliberately
     * independent of ADB: ADB is the system-control channel
     * (its paired/enabled/connected state lives in AdbStatus
     * and is never gated on this), so "ADB 已配对但软件未配对"
     * and "软件已配对但 ADB 未配对" are both real, distinct
     * states. A present token wins over a stale expiry flag;
     * expiry is only what a server 401 recorded (token
     * cleared + flag set, atomically in ControlledStore).
     */
    public enum PairState { PAIRED, UNPAIRED, EXPIRED }

    public static PairState pairState(Context context) {
        return ControlledStore.pairState(context);
    }

    /** Controlled pairing done (own token, not the controller's). */
    public static boolean paired(Context context) {
        return pairState(context) == PairState.PAIRED;
    }

    public static boolean listenerEnabled(Context context) {
        String enabled = Settings.Secure.getString(
                context.getContentResolver(),
                "enabled_notification_listeners");
        if (enabled == null) return false;
        for (String flattened : enabled.split(":")) {
            ComponentName component =
                    ComponentName.unflattenFromString(flattened);
            if (component != null && context.getPackageName()
                    .equals(component.getPackageName())) {
                return true;
            }
        }
        return false;
    }

    public static boolean phoneSmsGranted(Context context) {
        return granted(context, Manifest.permission.READ_PHONE_STATE)
                && granted(context, Manifest.permission.READ_CALL_LOG)
                && granted(context, Manifest.permission.RECEIVE_SMS)
                && granted(context, Manifest.permission.READ_SMS)
                && granted(context, Manifest.permission.SEND_SMS)
                && granted(context, Manifest.permission.CALL_PHONE);
    }

    public static boolean locationGranted(Context context) {
        return granted(context,
                Manifest.permission.ACCESS_FINE_LOCATION)
                || granted(context,
                        Manifest.permission.ACCESS_COARSE_LOCATION);
    }

    public static boolean cameraGranted(Context context) {
        return granted(context, Manifest.permission.CAMERA);
    }

    public static boolean micGranted(Context context) {
        return granted(context, Manifest.permission.RECORD_AUDIO);
    }

    /** 安装应用 (unknown-sources special access). */
    public static boolean installGranted(Context context) {
        try {
            return context.getPackageManager()
                    .canRequestPackageInstalls();
        } catch (Throwable e) {
            return false;
        }
    }

    /** 修改系统设置 (WRITE_SETTINGS special access). */
    public static boolean writeSettingsGranted(Context context) {
        try {
            return Settings.System.canWrite(context);
        } catch (Throwable e) {
            return false;
        }
    }

    public static boolean backgroundPopupVisited(Context context) {
        return ControlledStore.backgroundPopupVisited(context);
    }

    public static boolean riskControlVisited(Context context) {
        return ControlledStore.riskControlVisited(context);
    }

    /** Re-run the silent auto-grant pass through the paired
     *  ADB shell (see PermissionAutoGrant). No popup: the
     *  permission rows read back the result; onDone refreshes
     *  the page. Automatic passes also run on ADB pairing,
     *  app open and standby health ticks. */
    public static void autoGrantPermissions(Activity activity,
                                            Runnable onDone) {
        PermissionAutoGrant.run(activity, summary -> {
            if (onDone != null) onDone.run();
        });
    }

    /** A silent grant pass is running right now. */
    public static boolean grantingPermissions() {
        return PermissionAutoGrant.granting;
    }

    /** 无障碍 service actually bound right now (settings entry
     *  present but unbound = agent falls back to slow ADB;
     *  the permission row says 已开启未连接 for that). */
    public static boolean accessibilityConnected() {
        try {
            return AgentAccessibilityService.isConnected();
        } catch (Throwable e) {
            return false;
        }
    }

    /** Offline notification pushes still queued to send. */
    public static int pendingPushCount(Context context) {
        return ControlledStore.pendingCount(context);
    }

    /** Last auto-grant leftover/failure line ("" = all granted
     *  or no pass yet), for the permission card. */
    public static String grantSummary() {
        return PermissionAutoGrant.lastSummary;
    }

    /** 悬浮窗 (SYSTEM_ALERT_WINDOW, ADB appops-granted). */
    public static boolean overlayGranted(Context context) {
        return OverlayStatus.granted(context);
    }

    public static boolean overlayEnabled(Context context) {
        return OverlayStatus.enabled(context);
    }

    public static void setOverlayEnabled(Context context,
                                         boolean on) {
        OverlayStatus.setEnabled(context, on);
    }

    public static boolean batteryOk(Context context) {
        PowerManager power = (PowerManager)
                context.getSystemService(Context.POWER_SERVICE);
        return power != null && power.isIgnoringBatteryOptimizations(
                context.getPackageName());
    }

    public static boolean autostartVisited(Context context) {
        return ControlledStore.autostartVisited(context);
    }

    /** 无障碍（智能体操作） enabled in system settings. The
     *  agent channel executes through the live service
     *  (gestures/keys/text/screenshot/node tree) and falls
     *  back to ADB/uiautomator dump otherwise — required
     *  for fluent control, so the status page guides hard. */
    public static boolean accessibilityEnabled(Context context) {
        try {
            String enabled = Settings.Secure.getString(
                    context.getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (enabled == null) return false;
            String wanted = new ComponentName(context,
                    AgentAccessibilityService.class)
                    .flattenToString();
            String wantedShort = new ComponentName(context,
                    AgentAccessibilityService.class)
                    .flattenToShortString();
            for (String flattened : enabled.split(":")) {
                if (flattened.equalsIgnoreCase(wanted)
                        || flattened.equalsIgnoreCase(wantedShort)) {
                    return true;
                }
            }
            return AgentAccessibilityService.isConnected();
        } catch (Throwable e) {
            return false;
        }
    }

    /** Cloud master switch for notification forwarding
     *  (read-only here; edited in the web backend). False =
     *  已暂停 on the status page, standby/control unaffected. */
    public static boolean notifyEnabled(Context context) {
        return ControlledStore.notifyEnabled(context);
    }

    /** 推送模式 read-only snapshot for the status page. The
     *  mode is set on the server / iPhone only; this phone
     *  displays the mirrored configured mode when the server
     *  exposes it, else the effective channel of the most
     *  recent dispatch (from the /api/push/send answer). */
    public static final class PushStatus {
        /** "auto"/"yang"/"bark", "" = server does not expose. */
        public String configuredMode = "";
        /** Per-source rule for this phone, "" = none. */
        public String androidRule = "";
        /** Last effective channel: "yang"/"bark"/"off"/"". */
        public String lastChannel = "";
        public long lastChannelAt;
        /** 1 iPhone online, 0 offline, -1 unknown. */
        public int iosOnline = -1;
    }

    public static PushStatus pushStatus(Context context) {
        PushStatus status = new PushStatus();
        try {
            status.configuredMode =
                    ControlledStore.pushModeConfigured(context);
            status.androidRule =
                    ControlledStore.pushRuleAndroid(context);
            status.lastChannel =
                    ControlledStore.pushChannelLast(context);
            status.lastChannelAt =
                    ControlledStore.pushChannelAt(context);
            status.iosOnline =
                    ControlledStore.iosOnlineLast(context);
        } catch (Throwable ignored) {
        }
        return status;
    }

    /** Mirrors a configured push mode read from a server
     *  config body (settings/capsule); read-only display. */
    public static void noteServerPushMode(Context context,
                                          String mode,
                                          Boolean iosOnline) {
        ControlledStore.notePushConfig(context, mode, iosOnline);
    }

    /** Reads the configured push mode from GET /api/settings
     *  when the server exposes it to this token (older servers
     *  return only the brand to non-iOS tokens; then nothing is
     *  mirrored and the last-dispatch channel stands).
     *  Synchronous; call off the main thread. Never throws. */
    public static void fetchServerPushMode(Context context) {
        String token = ControlledStore.token(context);
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(
                    "https://113.44.75.227/api/settings")
                    .openConnection();
            if (!token.isEmpty()) {
                conn.setRequestProperty("Authorization",
                        "Bearer " + token);
            }
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(5000);
            if (conn.getResponseCode() != 200) return;
            StringBuilder body = new StringBuilder();
            try (InputStream in = conn.getInputStream()) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0
                        && body.length() < 262144) {
                    body.append(new String(buf, 0, n,
                            StandardCharsets.UTF_8));
                }
            }
            JSONObject settings = new JSONObject(body.toString());
            String mode = settings.optString("notifications_mode",
                    settings.optString("push_mode", ""));
            Boolean iosOnline = settings.has("ios_online")
                    ? settings.optBoolean("ios_online") : null;
            ControlledStore.notePushConfig(context, mode, iosOnline);
            JSONObject rules = settings.optJSONObject("push_rules");
            JSONObject androidRule = rules == null ? null
                    : rules.optJSONObject("android");
            if (androidRule != null) {
                String rule = androidRule.optBoolean("enabled", true)
                        ? androidRule.optString("channel", "auto")
                        : "off";
                if (ControlledStore.validPushMode(rule)
                        || "off".equals(rule)) {
                    ControlledStore.prefs(context).edit()
                            .putString("push_rule_android", rule)
                            .apply();
                }
            }
        } catch (Throwable ignored) {
        }
        // 5.2: body fully read; no disconnect() so the socket
        // returns to the keep-alive pool (no TLS handshake
        // on the next request).
    }

    /** 备份 read-only snapshot: this phone's album backup on
     *  the server drive (GET /api/drive/backup/status, the
     *  Android token may read its own device entry). */
    public static final class BackupStatus {
        /** A fetch finished (success or failure). */
        public boolean fetched;
        /** Server answered 200 with this device's entry. */
        public boolean known;
        public long count;
        public long bytes;
        /** Last backup write, epoch seconds (0 = never). */
        public long updatedAt;
        /** Server-side queue length, -1 = not reported. */
        public long queue = -1;
        /** Storage target label; server-reported when present,
         *  else the drive's 相册备份/安卓 folder. */
        public String target = "服务器网盘 · 相册备份/安卓";
    }

    /** Synchronous; call off the main thread. Never throws. */
    public static BackupStatus fetchBackupStatus(Context context) {
        BackupStatus status = new BackupStatus();
        status.fetched = true;
        String token = ControlledStore.token(context);
        if (token.isEmpty()) return status;
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(
                    "https://113.44.75.227/api/drive/backup/status")
                    .openConnection();
            conn.setRequestProperty("Authorization",
                    "Bearer " + token);
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(5000);
            if (conn.getResponseCode() != 200) return status;
            StringBuilder body = new StringBuilder();
            try (InputStream in = conn.getInputStream()) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0
                        && body.length() < 262144) {
                    body.append(new String(buf, 0, n,
                            StandardCharsets.UTF_8));
                }
            }
            JSONObject root = new JSONObject(body.toString());
            JSONObject devices = root.optJSONObject("devices");
            JSONObject android = devices == null ? null
                    : devices.optJSONObject("android");
            if (android == null) return status;
            status.known = true;
            status.count = Math.max(0, android.optLong("count", 0));
            status.bytes = Math.max(0, android.optLong("bytes", 0));
            status.updatedAt = Math.max(0,
                    android.optLong("updated_at", 0));
            // Optional fields, used when the server reports
            // them; absent keeps the defaults above.
            if (root.has("queue")) {
                status.queue = Math.max(0, root.optLong("queue", 0));
            } else if (android.has("queue")) {
                status.queue =
                        Math.max(0, android.optLong("queue", 0));
            } else if (android.has("pending")) {
                status.queue =
                        Math.max(0, android.optLong("pending", 0));
            }
            String target = root.optString("storage_target",
                    root.optString("target",
                            android.optString("storage_target",
                                    android.optString("target", ""))));
            if (!target.trim().isEmpty()) {
                status.target = target.trim();
            }
        } catch (Throwable ignored) {
            // Offline / older server: known stays false and the
            // status page says so instead of inventing numbers.
        }
        // 5.2: body fully read; no disconnect() so the socket
        // returns to the keep-alive pool (no TLS handshake
        // on the next request).
        return status;
    }

    /** Listener toggle on AND actually bound by the system.
     *  Enabled-but-unbound forwards nothing, so the status
     *  page treats it as its own fixable state. */
    public static boolean listenerConnected(Context context) {
        return listenerEnabled(context) && NotifyListener.connected;
    }

    /** Pairing existed but the server rejected the token
     *  (401): the phone needs re-pairing, not first pairing. */
    public static boolean tokenExpired(Context context) {
        return pairState(context) == PairState.EXPIRED;
    }

    public static boolean accessibilityHintDismissed(
            Context context) {
        return ControlledStore
                .accessibilityHintDismissed(context);
    }

    public static void dismissAccessibilityHint(Context context) {
        ControlledStore.dismissAccessibilityHint(context);
    }

    /** Straight to developer options, where the wireless
     *  debugging switch lives (no API can flip it for us). */
    public static void openWirelessDebugging(Activity activity) {
        safeStart(activity, new Intent(Settings
                .ACTION_APPLICATION_DEVELOPMENT_SETTINGS));
    }

    private static volatile long lastRebindAt;

    /** After a reinstall-over update / reboot, or when the
     *  system dropped the binding, nudge it to rebind the
     *  notification listener if it is still enabled but not
     *  connected. Throttled: health ticks and disconnect
     *  callbacks must not spam requestRebind. Accessibility
     *  cannot be enabled or rebound from the app — when
     *  enabled the system rebinds it by itself, and the
     *  permission row shows the state either way. */
    public static void rebindSystemServices(Context context) {
        rebindSystemServices(context, false);
    }

    /** {@code force} for the user's own tap on the status
     *  page: that one must never be swallowed by the throttle. */
    public static void rebindSystemServices(Context context,
                                            boolean force) {
        try {
            if (context == null || NotifyListener.connected
                    || !listenerEnabled(context)) {
                return;
            }
            long now = System.currentTimeMillis();
            if (!force && now - lastRebindAt < 60000) return;
            lastRebindAt = now;
            android.service.notification
                    .NotificationListenerService.requestRebind(
                            new ComponentName(context,
                                    NotifyListener.class));
        } catch (Throwable ignored) {
        }
    }

    /** ADB shell connection up right now (auto-update gate). */
    public static boolean adbConnected() {
        return AdbMode.isConnected();
    }

    /** Warm the ADB shell connection in the background. */
    public static void prepareAdbInput(Context context) {
        AdbMode.prepareInput(context);
    }

    /** Silent-install an already-downloaded, already-verified
     *  update APK through the connected ADB shell.
     *  @return shell output, or null on failure. On success
     *  this process is usually replaced mid-call and the shell
     *  relaunches the app, so no return is also success. */
    public static String silentInstallUpdate(Context context,
                                             java.io.File apk) {
        try {
            return AdbMode.installApk(context, apk);
        } catch (Throwable e) {
            return null;
        }
    }

    /** Notifications can actually surface: POST_NOTIFICATIONS
     *  held (always true before Android 13), the app-level
     *  notification switch on, and the ADB-pairing channel not
     *  blocked. The permission alone lied when Honor's 风控
     *  通知 switch (or the user) turned notifications off at
     *  app/channel level: the row said 已开启 while the
     *  pairing notification never appeared. */
    public static boolean notificationGranted(Context context) {
        try {
            if (Build.VERSION.SDK_INT >= 33 && !granted(context,
                    Manifest.permission.POST_NOTIFICATIONS)) {
                return false;
            }
            NotificationManager manager = (NotificationManager)
                    context.getSystemService(
                            Context.NOTIFICATION_SERVICE);
            if (manager == null
                    || !manager.areNotificationsEnabled()) {
                return false;
            }
            NotificationChannel pairing =
                    manager.getNotificationChannel("yang-adb-pair");
            return pairing == null || pairing.getImportance()
                    != NotificationManager.IMPORTANCE_NONE;
        } catch (Throwable e) {
            return false;
        }
    }

    public static boolean adbPaired(Context context) {
        return AdbMode.isPaired(context);
    }

    public static boolean adbEnabled(Context context) {
        return AdbMode.isEnabled(context);
    }

    private static boolean granted(Context context, String permission) {
        return context.checkSelfPermission(permission)
                == PackageManager.PERMISSION_GRANTED;
    }

    // ------------------------------------------------------------ status

    /** Who is controlling / watching this phone right now, for
     *  the 正在被控 card. Sources combine: relay owner viewers,
     *  share-link guests, the LAN direct client and an agent
     *  command executing. Times are millis, 0 = absent. */
    public static final class ControlStatus {
        public boolean relayOnline;
        public int relayViewers;
        public int relayOwners;
        public int relayGuests;
        public long relaySince;
        public long relayOwnerSince;
        public long relayGuestSince;
        public boolean lanWatching;
        public long lanSince;
        /** Chinese agent command name while one executes, else "". */
        public String agentCommand = "";
        public long agentSince;
        public String agentLastCommand = "";
        public long agentLastAt;
        /** Agent WebSocket channel live (else HTTP long poll
         *  alone carries commands). */
        public boolean agentWsConnected;
        /** WS healthy = connected + heartbeat inbound fresh;
         *  a half-open socket reads connected but not healthy
         *  (HTTP polling has taken over). */
        public boolean agentWsHealthy;
        /** Why the command channel is down/reconnecting
         *  ("" = healthy), for an honest status line. */
        public String agentChannelReason = "";

        /** Any source active (else the card shows 待命）. */
        public boolean active() {
            return relayViewers > 0 || lanWatching
                    || !agentCommand.isEmpty();
        }

        /** People watching: relay total (owners + guests) plus
         *  the single LAN client. The agent is not a viewer. */
        public int watcherCount() {
            return relayViewers + (lanWatching ? 1 : 0);
        }
    }

    public static ControlStatus controlStatus() {
        ControlStatus status = new ControlStatus();
        status.relayOnline = ShareLink.relayOnline;
        status.relayViewers = ShareLink.relayViewers;
        status.relayOwners = ShareLink.relayOwners;
        status.relayGuests = ShareLink.relayGuests;
        status.relaySince = ShareLink.relaySince;
        status.relayOwnerSince = ShareLink.relayOwnerSince;
        status.relayGuestSince = ShareLink.relayGuestSince;
        status.lanWatching = LanServer.isWatching();
        status.lanSince = LanServer.watchingSince();
        String executing = AgentControl.executingType;
        status.agentCommand = executing == null || executing.isEmpty()
                ? "" : AgentControl.typeLabel(executing);
        status.agentSince = AgentControl.executingSince;
        String last = AgentControl.lastType;
        status.agentLastCommand = last == null || last.isEmpty()
                ? "" : AgentControl.typeLabel(last);
        status.agentLastAt = AgentControl.lastExecutedAt;
        status.agentWsConnected = AgentWsClient.connected;
        status.agentWsHealthy = AgentWsClient.isHealthy();
        // Prefer the WS reason; when WS has been down a while
        // the poll reason is the fresher diagnosis. Either
        // beats a bare 未连接.
        status.agentChannelReason = status.agentWsHealthy ? ""
                : !AgentControl.lastPollReason.isEmpty()
                        && !status.agentWsConnected
                        ? AgentControl.lastPollReason
                        : AgentWsClient.lastDisconnectReason;
        return status;
    }

    /** ADB mode in depth, for the ADB card. */
    public static final class AdbStatus {
        public boolean wirelessDebuggingOn;
        public boolean paired;
        public boolean enabled;
        public boolean connected;
        public boolean connecting;
        public boolean projectMediaAllowed;
        public long lastConnectedAt;
        /** Most recent failure, real reason; "" when none / since
         *  connected. */
        public String lastFailure = "";
    }

    public static AdbStatus adbStatus(Context context) {
        AdbStatus status = new AdbStatus();
        status.wirelessDebuggingOn =
                AdbMode.wirelessDebuggingOn(context);
        status.enabled = AdbMode.isEnabled(context);
        status.connected = AdbMode.isConnected();
        // ADB-first pairing recognition: a live/enabled ADB
        // channel proves pairing even if the stored paired
        // flag was lost (reinstall/restore) — never send the
        // user back through pairing while ADB already works.
        status.paired = AdbMode.isPaired(context)
                || status.enabled || status.connected;
        status.connecting = AdbMode.isConnecting();
        status.projectMediaAllowed =
                AdbMode.projectMediaAllowed(context);
        status.lastConnectedAt =
                ControlledStore.adbLastConnectedAt(context);
        String error = AdbMode.lastError();
        String detail = AdbMode.lastConnectDetail();
        status.lastFailure = error != null && !error.isEmpty()
                ? error : detail == null ? "" : detail;
        return status;
    }
    // ------------------------------------------------------------ permissions
    // No permission popups, ever: ADB grants everything it can
    // silently (PermissionAutoGrant) and the settings page only
    // shows the read-back result. The three Honor-owned rows
    // below are the only manual ones; tapping one jumps
    // straight to its system page (user-initiated navigation,
    // no guide dialog, no toast).

    public static final int PERM_AUTOSTART = 3;
    public static final int PERM_BACKGROUND_POPUP = 7;
    public static final int PERM_RISK_CONTROL = 13;
    public static final int PERM_NOTIFICATION = 14;
    // 首页权限红点直达 (2.5): every dot has a system page.
    public static final int PERM_LISTENER = 20;
    public static final int PERM_ACCESSIBILITY = 21;
    public static final int PERM_OVERLAY = 22;
    public static final int PERM_BATTERY = 23;
    public static final int PERM_INSTALL = 24;
    public static final int PERM_WRITE_SETTINGS = 25;
    public static final int PERM_APP_DETAILS = 26;

    // --- 实时状态 (home page / diagnostics) -------------------
    public static boolean screenOn(Context context) {
        return Wake.screenOn(context);
    }

    public static boolean screenLocked(Context context) {
        return Wake.locked(context);
    }

    public static String currentChannel() {
        return AdbInput.currentChannel();
    }

    public static String lanIp(Context context) {
        return Diagnostics.lanIp(context);
    }

    public static int lanPort() {
        return LanServer.PORT;
    }

    public static boolean lanListening() {
        return LanServer.isListening();
    }

    public static String lanClientState() {
        return LanServer.clientState();
    }

    public static String diagnosticsText(Context context) {
        return Diagnostics.text(context);
    }

    /** Jump straight to the system page for a manual Honor
     *  permission. Only the three manual rows call this. */
    public static void openPermission(Activity activity, int which) {
        switch (which) {
            case PERM_NOTIFICATION: {
                // Hard prerequisite for ADB pairing: the code
                // is entered in the notification bar.
                Intent intent = new Intent(Settings
                        .ACTION_APP_NOTIFICATION_SETTINGS);
                intent.putExtra(Settings.EXTRA_APP_PACKAGE,
                        activity.getPackageName());
                if (!tryStart(activity, intent)) {
                    Intent details = new Intent(Settings
                            .ACTION_APPLICATION_DETAILS_SETTINGS);
                    details.setData(Uri.parse("package:"
                            + activity.getPackageName()));
                    tryStart(activity, details);
                }
                break;
            }
            case PERM_BACKGROUND_POPUP: {
                Intent intent = new Intent();
                intent.setComponent(new ComponentName(
                        "com.hihonor.systemmanager",
                        "com.hihonor.systemmanager.permission.ui"
                                + ".activity"
                                + ".PermissionSettingActivity"));
                boolean started = tryStart(activity, intent);
                if (!started) {
                    Intent details = new Intent(Settings
                            .ACTION_APPLICATION_DETAILS_SETTINGS);
                    details.setData(Uri.parse("package:"
                            + activity.getPackageName()));
                    started = tryStart(activity, details);
                }
                // Self-check flag only once a page really
                // opened; a dead tap must not flip the row to
                // 已开启（自查）.
                if (started) {
                    ControlledStore
                            .setBackgroundPopupVisited(activity);
                }
                break;
            }
            case PERM_AUTOSTART: {
                Intent intent = new Intent();
                intent.setComponent(new ComponentName(
                        "com.hihonor.systemmanager",
                        "com.hihonor.systemmanager.startupmgr.ui"
                                + ".StartupNormalAppListActivity"));
                boolean started = tryStart(activity, intent);
                if (!started) {
                    // No Honor startup manager on this ROM:
                    // app details is the closest real page
                    // (the tap used to do nothing at all).
                    Intent details = new Intent(Settings
                            .ACTION_APPLICATION_DETAILS_SETTINGS);
                    details.setData(Uri.parse("package:"
                            + activity.getPackageName()));
                    started = tryStart(activity, details);
                }
                if (started) {
                    ControlledStore.setAutostartVisited(activity);
                }
                break;
            }
            case PERM_RISK_CONTROL: {
                // Honor 风控 lives in 系统管家 > 病毒查杀 >
                // 已管控风险应用 (four switches: 连接网络 /
                // 隐私权限 / 后台弹窗 / 通知). No ADB command
                // clears it; jump as close as the ROM allows.
                // The settings row itself carries the path text.
                String[][] components = {
                        {"com.hihonor.systemmanager",
                                "com.hihonor.systemmanager"
                                        + ".virus.ui.activity"
                                        + ".VirusMainActivity"},
                        {"com.hihonor.systemmanager",
                                "com.hihonor.systemmanager"
                                        + ".main.MainActivity"},
                        {"com.hihonor.systemmanager",
                                "com.hihonor.systemmanager"
                                        + ".activity.MainActivity"},
                };
                boolean started = false;
                for (String[] component : components) {
                    Intent intent = new Intent();
                    intent.setComponent(new ComponentName(
                            component[0], component[1]));
                    if (tryStart(activity, intent)) {
                        started = true;
                        break;
                    }
                }
                if (!started) {
                    Intent launch = activity.getPackageManager()
                            .getLaunchIntentForPackage(
                                    "com.hihonor.systemmanager");
                    started = launch != null
                            && tryStart(activity, launch);
                    if (!started) {
                        started = tryStart(activity, new Intent(
                                Settings.ACTION_SECURITY_SETTINGS));
                    }
                }
                if (started) {
                    ControlledStore.setRiskControlVisited(activity);
                }
                break;
            }
            case PERM_LISTENER: {
                if (!tryStart(activity, new Intent(
                        Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))) {
                    openAppDetails(activity);
                }
                break;
            }
            case PERM_ACCESSIBILITY: {
                if (!tryStart(activity, new Intent(
                        Settings.ACTION_ACCESSIBILITY_SETTINGS))) {
                    openAppDetails(activity);
                }
                break;
            }
            case PERM_OVERLAY: {
                Intent intent = new Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:"
                                + activity.getPackageName()));
                if (!tryStart(activity, intent)) {
                    openAppDetails(activity);
                }
                break;
            }
            case PERM_BATTERY: {
                Intent intent = new Intent(
                        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:"
                                + activity.getPackageName()));
                if (!tryStart(activity, intent)
                        && !tryStart(activity, new Intent(
                                Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))) {
                    openAppDetails(activity);
                }
                break;
            }
            case PERM_INSTALL: {
                Intent intent = new Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:"
                                + activity.getPackageName()));
                if (!tryStart(activity, intent)) {
                    openAppDetails(activity);
                }
                break;
            }
            case PERM_WRITE_SETTINGS: {
                Intent intent = new Intent(
                        Settings.ACTION_MANAGE_WRITE_SETTINGS,
                        Uri.parse("package:"
                                + activity.getPackageName()));
                if (!tryStart(activity, intent)) {
                    openAppDetails(activity);
                }
                break;
            }
            case PERM_APP_DETAILS: {
                openAppDetails(activity);
                break;
            }
            default:
                break;
        }
    }

    private static void openAppDetails(Activity activity) {
        Intent details = new Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
        details.setData(Uri.parse("package:"
                + activity.getPackageName()));
        tryStart(activity, details);
    }

    /** Some ROMs lack these settings screens; never crash. */
    private static void safeStart(Activity activity, Intent intent) {
        try {
            activity.startActivity(intent);
        } catch (Exception ignored) {
        }
    }

    /** @return true when the intent actually started. */
    private static boolean tryStart(Activity activity,
                                    Intent intent) {
        try {
            activity.startActivity(intent);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    // ------------------------------------------------------------ actions

    /**
     * ADB pairing happens in the notification bar: post the
     * pairing notification (RemoteInput for the 6-digit code,
     * body tap opens wireless debugging, pairing port matched
     * by mDNS). No permission prompt first: if notifications
     * are not granted yet (fresh install, ADB not paired so
     * nothing could auto-grant them), the settings page shows
     * an inline code field instead — still no popup.
     */
    public static void startAdbPairing(Activity activity) {
        // Notification carries the code input; jump straight
        // to wireless debugging so the system pairing dialog
        // is one tap away. The page itself shows no code
        // field or code instructions.
        adbMessage = "在通知栏输入配对码完成配对";
        AdbPairing.start(activity);
        openWirelessDebugging(activity);
    }

    /** Inline fallback pairing with a typed 6-digit code
     *  (settings page field, shown only while the pairing
     *  notification cannot surface). Result lands in
     *  adbMessage + the ADB card state. */
    public static void pairAdbWithCode(Activity activity,
                                       String code) {
        adbMessage = "正在配对…";
        AdbMode.pairAndEnable(activity, code, (ok, message) -> {
            adbMessage = message;
        });
    }

    /** Inline ADB action result line ("" = none). */
    public static String adbMessage() {
        return adbMessage;
    }

    /** 重新连接： thorough reconnect to adbd + re-apply grants
     *  (the same path as 直接授权 in the pairing notification),
     *  then a silent full permission pass. Result is the ADB
     *  card state + adbMessage; {@code onDone} refreshes. */
    public static void reconnectAdb(Activity activity,
                                    Runnable onDone) {
        // Immediate line: the thorough reconnect can take a
        // minute, the card must not sit silent until it ends.
        adbMessage = "正在重新连接…";
        AdbMode.reauthorize(activity, (ok, message) -> MAIN.post(
                () -> {
                    adbMessage = message;
                    if (ok) {
                        PermissionAutoGrant.grantAllAsync(activity);
                    }
                    if (onDone != null) onDone.run();
                }));
    }

    /** 关闭 ADB: consent dialog comes back, input view-only. */
    public static void disableAdb(Activity activity,
                                  Runnable onDone) {
        adbMessage = "正在关闭…";
        AdbMode.disable(activity, (ok, message) -> MAIN.post(
                () -> {
                    adbMessage = message;
                    if (onDone != null) onDone.run();
                }));
    }

    /** Full icon sync, triggered only by the cloud config
     *  (icon_sync_requested_at changed). There is deliberately
     *  no on-phone button for this any more. */
    static void syncIconsFromCloud(Context context) {
        if (!paired(context)) return;
        syncIcons(context, true, true);
    }

    // ------------------------------------------------------------ pairing

    /** Inline pairing failure line for the settings page. */
    public static String pairMessage() {
        return pairMessage;
    }

    /** Current 4-digit pairing code ("" = fetching / paired). */
    public static String pairCode() {
        return pairCode;
    }

    public static boolean pairWaiting() {
        return PAIR_POLLING.get();
    }

    /**
     * Pairing by 4-digit code, fully automatic (5.5, no
     * button): while unpaired, POST pair-request, show the
     * returned code small on the pairing row, and poll
     * pair-request/status for approval (the owner types the
     * code on the iPhone remote page's + entry). On expiry
     * (status expired or expires_in elapsed) a fresh code is
     * requested automatically; rejection and network/rate
     * failures likewise retry by themselves with a pause, so
     * the page never needs a manual retry. Idempotent: one
     * loop at a time, and it stops as soon as a token exists.
     * The settings page picks code/state changes up on its
     * per-second tick, so no callback is held here.
     */
    public static void ensurePairCode(Context context) {
        if (paired(context)) {
            pairCode = "";
            return;
        }
        if (!PAIR_POLLING.compareAndSet(false, true)) return;
        // Never show a stale code from an earlier round.
        pairCode = "";
        Context app = context.getApplicationContext();
        new Thread(() -> {
            try {
                while (!paired(app)) {
                    if (!requestAndPollPairCode(app)) break;
                }
            } finally {
                PAIR_POLLING.set(false);
                if (paired(app)) {
                    pairCode = "";
                    pairMessage = "";
                }
            }
        }).start();
    }

    /**
     * One pairing round: request a code, poll until approved
     * / rejected / expired / failed.
     *
     * @return true to immediately start the next round (code
     *         expired or was rejected/refreshed), false when
     *         pairing completed or the loop should stop.
     *         Failures pause inside before returning true.
     */
    private static boolean requestAndPollPairCode(Context app) {
        JSONObject created;
        try {
            JSONObject payload = new JSONObject();
            String deviceName = Settings.Global.getString(
                    app.getContentResolver(),
                    Settings.Global.DEVICE_NAME);
            payload.put("name",
                    deviceName == null ? "" : deviceName);
            payload.put("model", Build.MODEL);
            created = postJson(
                    "https://113.44.75.227/api/device/pair-request",
                    payload, null);
        } catch (Exception e) {
            pairCode = "";
            pairMessage = "网络异常，自动重试中";
            return sleepQuietly(15000);
        }
        String id = created.optString("id");
        String secret = created.optString("secret");
        if (id.isEmpty() || secret.isEmpty()) {
            pairCode = "";
            String error = created.optString("error");
            pairMessage = error.isEmpty()
                    ? "配对码获取失败，自动重试中" : error;
            // Rate-limited: back off longer so the automatic
            // retry does not keep the cap saturated.
            return sleepQuietly(
                    error.contains("频繁") ? 60000 : 15000);
        }
        pairCode = normalizePairCode(created.optString("code"));
        pairMessage = "";
        long expiresIn = created.optLong("expires_in", 300);
        if (expiresIn <= 0) expiresIn = 300;
        long deadline = System.currentTimeMillis()
                + expiresIn * 1000L;
        while (!paired(app)
                && System.currentTimeMillis() < deadline) {
            if (!sleepQuietly(2000)) return false;
            JSONObject status;
            try {
                JSONObject statusPayload = new JSONObject();
                statusPayload.put("id", id);
                statusPayload.put("secret", secret);
                status = postJson(
                        "https://113.44.75.227"
                                + "/api/device/pair-request/status",
                        statusPayload, null);
            } catch (Exception e) {
                // Transient: keep showing the same code (the
                // owner may be typing it) and keep polling
                // until the code's own expiry.
                pairMessage = "网络异常，自动重试中";
                continue;
            }
            pairMessage = "";
            String state = status.optString("state");
            if ("approved".equals(state)) {
                String token = status.optString("token");
                if (token.isEmpty()) break;
                ControlledStore.saveToken(app, token);
                pairCode = "";
                pairMessage = "";
                MAIN.post(() -> {
                    reportApps(app);
                    RemoteConfig.refreshNow();
                    ShareLink.start(app);
                    StandbyService.ensure(app, true);
                });
                return false;
            }
            if ("rejected".equals(state)) {
                pairCode = "";
                pairMessage = "配对被拒绝，正在刷新配对码";
                return sleepQuietly(3000);
            }
            if ("expired".equals(state)) break;
        }
        // Expired (or approved without a token): drop the old
        // code and fetch a fresh one right away.
        pairCode = "";
        return !paired(app);
    }

    /** Server code as a 4-digit string: a JSON number loses
     *  its leading zero (0123 -> 123), so pad digits back. */
    private static String normalizePairCode(String code) {
        String trimmed = code == null ? "" : code.trim();
        if (trimmed.matches("\\d{1,4}")) {
            return ("0000" + trimmed)
                    .substring(trimmed.length());
        }
        return trimmed;
    }

    /** @return false when interrupted (loop should stop). */
    private static boolean sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static JSONObject postJson(String url, JSONObject payload,
                                       String token) throws Exception {
        HttpURLConnection conn = (HttpURLConnection)
                new URL(url).openConnection();
        conn.setRequestMethod("POST");
        conn.setRequestProperty("Content-Type", "application/json");
        if (token != null) {
            conn.setRequestProperty("Authorization",
                    "Bearer " + token);
        }
        conn.setConnectTimeout(10000);
        conn.setReadTimeout(10000);
        conn.setDoOutput(true);
        try (OutputStream out = conn.getOutputStream()) {
            out.write(payload.toString()
                    .getBytes(StandardCharsets.UTF_8));
        }
        InputStream in = conn.getResponseCode() < 400
                ? conn.getInputStream() : conn.getErrorStream();
        // 5.2: body fully read, no disconnect — keep-alive pool.
        return new JSONObject(in == null ? "{}" : readFully(in));
    }

    private static String readFully(InputStream in) throws Exception {
        try (InputStream stream = in;
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = stream.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
            return out.toString("UTF-8");
        }
    }

    // ------------------------------------------------------------ icon / app sync

    /** Report launcher apps so the controller can offer per-app
     *  forwarding switches. Runs on open and after pairing. */
    private static volatile long lastReportAppsAt;

    private static void reportApps(Context context) {
        String token = ControlledStore.token(context);
        if (token.isEmpty()) return;
        // 5.2: at most once per 6h per process — this queried
        // every launcher app + loaded every label + POSTed on
        // every single app open. The cloud per-app switches
        // only need the list refreshed occasionally; icon
        // sync stays cloud-triggered separately.
        long now = System.currentTimeMillis();
        if (now - lastReportAppsAt < 6 * 60 * 60 * 1000L) {
            return;
        }
        lastReportAppsAt = now;
        Context app = context.getApplicationContext();
        new Thread(() -> {
            try {
                PackageManager pm = app.getPackageManager();
                Intent launcher = new Intent(Intent.ACTION_MAIN);
                launcher.addCategory(Intent.CATEGORY_LAUNCHER);
                JSONArray apps = new JSONArray();
                Set<String> seen = new HashSet<>();
                for (ResolveInfo info
                        : pm.queryIntentActivities(launcher, 0)) {
                    String pkg = info.activityInfo.packageName;
                    if (pkg.equals(app.getPackageName())
                            || !seen.add(pkg)) {
                        continue;
                    }
                    int flags = info.activityInfo.applicationInfo.flags;
                    JSONObject entry = new JSONObject();
                    entry.put("pkg", pkg);
                    entry.put("name", info.loadLabel(pm).toString());
                    entry.put("system", (flags
                            & (ApplicationInfo.FLAG_SYSTEM
                                    | ApplicationInfo
                                            .FLAG_UPDATED_SYSTEM_APP)) != 0);
                    apps.put(entry);
                }
                JSONObject payload = new JSONObject();
                payload.put("apps", apps);
                postJson("https://113.44.75.227/api/android/apps",
                        payload, token);
            } catch (Exception ignored) {
            }
        }).start();
    }

    /** Upload every launcher icon so iPhone notifications can show
     *  the real app icon. Automatic after pairing and on open;
     *  silent runs never toast; unpaired is a no-op. */
    private static void syncIcons(Context context, boolean silent,
                                  boolean force) {
        String token = ControlledStore.token(context);
        if (token.isEmpty()) return;
        if (!SYNCING_ICONS.compareAndSet(false, true)) return;
        Context app = context.getApplicationContext();
        new Thread(() -> {
            int done = 0;
            try {
                PackageManager pm = app.getPackageManager();
                Intent launcher = new Intent(Intent.ACTION_MAIN);
                launcher.addCategory(Intent.CATEGORY_LAUNCHER);
                Set<String> seen = new HashSet<>();
                for (ResolveInfo info
                        : pm.queryIntentActivities(launcher, 0)) {
                    String pkg = info.activityInfo.packageName;
                    if (!seen.add(pkg)) continue;
                    Bitmap bitmap = null;
                    try {
                        Drawable drawable = info.loadIcon(pm);
                        bitmap = Bitmap.createBitmap(144, 144,
                                Bitmap.Config.ARGB_8888);
                        Canvas canvas = new Canvas(bitmap);
                        drawable.setBounds(0, 0, 144, 144);
                        drawable.draw(canvas);
                        ByteArrayOutputStream png =
                                new ByteArrayOutputStream();
                        bitmap.compress(Bitmap.CompressFormat.PNG,
                                100, png);
                        byte[] bytes = png.toByteArray();
                        // Only upload icons that changed since the
                        // last sync; re-uploading every icon on
                        // every open hammered the little server.
                        String hash = sha256Hex(bytes);
                        if (!force && hash.equals(
                                ControlledStore.iconHash(app, pkg))) {
                            done++;
                            continue;
                        }
                        JSONObject payload = new JSONObject();
                        payload.put("pkg", pkg);
                        payload.put("png", Base64.encodeToString(
                                bytes, Base64.NO_WRAP));
                        // One app failing must not abort the rest.
                        int status = Forwarder.post(
                                Forwarder.ICON_UPLOAD_ENDPOINT,
                                payload, token);
                        if (status == 200) {
                            ControlledStore.setIconHash(app, pkg, hash);
                            done++;
                        } else if (status == 401) {
                            // Pairing replaced server-side; surface
                            // it as 配对已失效 instead of failing
                            // silently.
                            ControlledStore
                                    .clearTokenExpired(app);
                            break;
                        }
                    } catch (Exception ignored) {
                    } finally {
                        if (bitmap != null) bitmap.recycle();
                    }
                }
            } finally {
                SYNCING_ICONS.set(false);
            }
        }).start();
    }

    private static String sha256Hex(byte[] bytes) throws Exception {
        byte[] digest = java.security.MessageDigest
                .getInstance("SHA-256").digest(bytes);
        StringBuilder hex = new StringBuilder();
        for (byte b : digest) hex.append(String.format("%02x", b));
        return hex.toString();
    }
}
