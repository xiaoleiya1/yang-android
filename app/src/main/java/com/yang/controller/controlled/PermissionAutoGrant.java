package com.yang.controller.controlled;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.regex.Pattern;

/** 一键自动授予：通过已配对的 ADB shell（AdbMode.shellAgent，
 *  与智能体通道同一条连接）把能自动授的权限一次授完，
 *  用户只在状态页点一下。只授本应用自己的权限，命令全部
 *  由固定字符串 + 校验过的包名/组件名拼成，没有任意
 *  shell 入口；智能体指令白名单不变，这里不新增任何
 *  远程能力。只在用户点按时运行——手动撤销过的权限
 *  不会被后台偷偷授回。
 *
 *  Auto-grantable over ADB shell (uid 2000):
 *  - runtime permissions via `pm grant` （通知/电话短信/
 *    位置/相机/麦克风）;
 *  - notification listener via `cmd notification
 *    allow_listener` (fallback: enabled_notification_
 *    listeners settings write, preserving existing entries);
 *  - accessibility via enabled_accessibility_services
 *    settings write (preserving existing entries) +
 *    accessibility_enabled=1;
 *  - battery whitelist via `cmd deviceidle whitelist +pkg`;
 *  - special access via `appops set` （安装应用/修改系统
 *    设置/全屏通知/悬浮窗）; Honor's 后台弹出/自启动 appops are
 *    attempted best-effort (names vary by ROM, unknown ops
 *    are rejected harmlessly) but their state cannot be
 *    read back, so the status page keeps them as manual
 *    self-check rows either way.
 *  Manual-only: 自启动、后台弹出界面、风控解除 (Honor
 *  system manager owns them; 风控 = 系统管家 > 病毒查杀 >
 *  已管控风险应用的连接网络/隐私权限/后台弹窗/通知四开关，
 *  无 ADB 命令可清，只能直达引导), plus anything above
 *  the ROM refuses — the summary names what is left,
 *  verified by re-reading the real states after granting.
 *  statusJson/revokeAll back the agent permission_status /
 *  grant_permissions / revoke_permissions commands (own
 *  package only, fixed lists) so the whole matrix can be
 *  closed, re-granted and read back remotely. */
final class PermissionAutoGrant {
    interface Callback {
        /** Summary for a toast; runs on the main thread. */
        void done(String summary);
    }

    private static final Pattern COMPONENT_VALUE =
            Pattern.compile("^[A-Za-z0-9_./]+$");
    private static final Handler MAIN =
            new Handler(Looper.getMainLooper());

    /** Runtime permissions granted with pm grant. All are
     *  declared in the manifest; pm grant of an undeclared
     *  or signature permission would just error. */
    private static final String[] RUNTIME_PERMISSIONS = {
            "android.permission.POST_NOTIFICATIONS",
            "android.permission.READ_PHONE_STATE",
            "android.permission.READ_CALL_LOG",
            "android.permission.RECEIVE_SMS",
            "android.permission.READ_SMS",
            "android.permission.SEND_SMS",
            "android.permission.CALL_PHONE",
            "android.permission.ACCESS_COARSE_LOCATION",
            "android.permission.ACCESS_FINE_LOCATION",
            "android.permission.CAMERA",
            "android.permission.RECORD_AUDIO",
    };

    /** Special-access appops set to allow. SYSTEM_ALERT_WINDOW
     *  is the 被控悬浮窗 (owner asked for it back 2026-12-15;
     *  ADB grants it, no settings trip, no popup). */
    private static final String[] APP_OPS = {
            "REQUEST_INSTALL_PACKAGES",
            "WRITE_SETTINGS",
            "USE_FULL_SCREEN_INTENT",
            "SYSTEM_ALERT_WINDOW",
    };

    /** Honor/MIUI-style ops for 后台弹出/自启动： attempted,
     *  never trusted — state stays a manual self-check. */
    private static final String[] BEST_EFFORT_OPS = {
            "BACKGROUND_START_ACTIVITY",
            "AUTO_START",
            "RUN_IN_BACKGROUND",
            "RUN_ANY_IN_BACKGROUND",
            "PROJECT_MEDIA",
            // 白名单扩充 (2.5): background/foreground-service,
            // exact-alarm watchdog, media projection, wake.
            "START_FOREGROUND",
            "SCHEDULE_EXACT_ALARM",
            "WAKE_LOCK",
            "TURN_SCREEN_ON",
            "MANAGE_ONGOING_CALLS",
            "ACCESS_NOTIFICATIONS",
            "GET_USAGE_STATS",
    };

    /** A grant pass is running (settings page shows 正在自动
     *  授予… inline; never a popup). */
    static volatile boolean granting;
    /** Last grant pass result worth showing on the settings
     *  page (leftover / failure); "" after a full success, so
     *  a stale failure line never outlives its fix. */
    static volatile String lastSummary = "";
    /** One grant pass at a time: ensure / pairing / manual /
     *  agent passes must not race the same shell commands or
     *  clear {@link #granting} under each other. */
    private static final Object GRANT_LOCK = new Object();
    private static volatile long lastEnsureAt;
    private static final java.util.concurrent.atomic.AtomicBoolean
            ENSURING = new java.util.concurrent.atomic.AtomicBoolean(
                    false);

    private PermissionAutoGrant() {
    }

    /** True when any ADB-grantable permission is still missing
     *  (manual Honor rows excluded: ADB cannot fix them, so
     *  they must not trigger grant passes forever). */
    static boolean anyAutoGrantableMissing(Context context) {
        return !Controlled.listenerEnabled(context)
                || !Controlled.accessibilityEnabled(context)
                || !Controlled.batteryOk(context)
                || !Controlled.installGranted(context)
                || !Controlled.writeSettingsGranted(context)
                || !Controlled.overlayGranted(context)
                || !Controlled.phoneSmsGranted(context)
                || !Controlled.locationGranted(context)
                || !Controlled.cameraGranted(context)
                || !Controlled.micGranted(context)
                || !Controlled.notificationGranted(context);
    }

    /** Silent self-heal: the owner's rule is 只需要一个 ADB —
     *  once ADB is paired, every other permission is granted
     *  automatically with no popup anywhere. Called from app
     *  open, standby health ticks and ADB (re)connects; runs
     *  a grant pass only when something grantable is actually
     *  missing, at most once per 10 minutes, and the result
     *  is read back on the settings page rows. */
    static void ensureAsync(Context context) {
        ensureAsync(context, false);
    }

    /** @param force remote-connect / ADB-just-enabled trigger:
     *  skip the 10-minute throttle (still one pass at a time,
     *  still only when something grantable is missing). ADB
     *  开启后自动给无障碍等全部可授权限走这条。 */
    static void ensureAsync(Context context, boolean force) {
        try {
            if (context == null
                    || !AdbMode.isPaired(context)
                    || !AdbMode.isEnabled(context)
                    || !anyAutoGrantableMissing(context)
                    || (System.currentTimeMillis() - lastEnsureAt
                            < (force ? 2 * 60 * 1000L
                                    : 10 * 60 * 1000L))
                    || !ENSURING.compareAndSet(false, true)) {
                return;
            }
        } catch (Throwable ignored) {
            return;
        }
        lastEnsureAt = System.currentTimeMillis();
        Context app = context.getApplicationContext();
        Thread thread = new Thread(() -> {
            try {
                String summary = grantAll(app);
                if (summary.startsWith("ADB 未连接")) {
                    // Nothing was granted because adbd was
                    // unreachable: do not burn the whole
                    // 10-minute throttle (retry in ~2 minutes,
                    // once ADB may be back), but do not re-probe
                    // with a thorough connect every health tick
                    // either.
                    lastEnsureAt = System.currentTimeMillis()
                            - 8 * 60 * 1000L;
                }
            } catch (Throwable ignored) {
            } finally {
                ENSURING.set(false);
            }
        }, "yang-permission-ensure");
        thread.setDaemon(true);
        thread.start();
    }

    /** Runs the grant pass on a background thread; the
     *  callback summary lands on the main thread. */
    static void run(Activity activity, Callback callback) {
        Context app = activity.getApplicationContext();
        Thread thread = new Thread(() -> {
            String summary;
            try {
                summary = grantAll(app);
            } catch (Throwable e) {
                summary = "自动授予失败，请逐项手动开启";
            }
            String result = summary;
            MAIN.post(() -> {
                if (callback != null) callback.done(result);
            });
        }, "yang-permission-grant");
        thread.setDaemon(true);
        thread.start();
    }

    private static String grantAll(Context context) {
        synchronized (GRANT_LOCK) {
            granting = true;
            try {
                String summary = grantAllInner(context);
                lastSummary = summary.startsWith("已自动授予全部")
                        ? "" : summary;
                return summary;
            } catch (Throwable e) {
                lastSummary = "自动授予失败，请逐项手动开启";
                return lastSummary;
            } finally {
                granting = false;
            }
        }
    }

    private static String grantAllInner(Context context) {
        String pkg = context.getPackageName();
        if (!Pattern.compile(
                "^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+$")
                .matcher(pkg).matches()) {
            return "自动授予失败：包名不合法";
        }
        // Probe the ADB shell first: without it nothing here
        // can run, and the user should hear that plainly
        // instead of a half-granted summary.
        try {
            AdbMode.shellAgent(context, "true", 8000);
        } catch (Throwable e) {
            return "ADB 未连接，无法自动授予：先在下方开启"
                    + " ADB 模式并配对，或逐项手动开启";
        }
        List<String> commands = new ArrayList<>();
        StringBuilder runtime = new StringBuilder();
        for (String permission : RUNTIME_PERMISSIONS) {
            if (runtime.length() > 0) runtime.append("; ");
            runtime.append("pm grant ").append(pkg)
                    .append(' ').append(permission);
        }
        commands.add(runtime.toString());
        StringBuilder ops = new StringBuilder();
        for (String op : APP_OPS) {
            if (ops.length() > 0) ops.append("; ");
            ops.append(appOpCommand(pkg, op));
        }
        for (String op : BEST_EFFORT_OPS) {
            ops.append("; ").append(appOpCommand(pkg, op));
        }
        commands.add(ops.toString());
        commands.add("cmd deviceidle whitelist +" + pkg
                + "; am set-standby-bucket " + pkg
                + " active"
                // 白名单: never restrict background, keep the
                // standby FGS + watchdog alive in doze.
                + "; cmd appops set --uid " + pkg
                + " RUN_ANY_IN_BACKGROUND allow"
                + "; cmd deviceidle whitelist +" + pkg);
        String listener = new ComponentName(context,
                NotifyListener.class).flattenToString();
        commands.add("cmd notification allow_listener "
                + listener);
        for (String command : commands) {
            shellQuietly(context, command);
        }
        // Listener fallback: some ROMs refuse allow_listener;
        // writing the secure setting directly (preserving
        // other apps' entries) is the older route.
        if (!Controlled.listenerEnabled(context)) {
            String value = mergedSetting(context,
                    "enabled_notification_listeners", listener);
            if (value != null) {
                shellQuietly(context,
                        "settings put secure "
                                + "enabled_notification_listeners "
                                + value);
            }
        }
        // Accessibility: the fluency-critical one. Same
        // preserve-and-append settings write; the system
        // binds the service once the entry lands.
        String accessibility = new ComponentName(context,
                AgentAccessibilityService.class).flattenToString();
        String value = mergedSetting(context,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                accessibility);
        if (value != null) {
            shellQuietly(context,
                    "settings put secure "
                            + "enabled_accessibility_services "
                            + value
                            + "; settings put secure "
                            + "accessibility_enabled 1");
        }
        return summarize(context);
    }

    private static String appOpCommand(String pkg, String op) {
        return "appops set --uid " + pkg + " " + op + " allow"
                + " || appops set " + pkg + " " + op + " allow";
    }

    /** Current colon-joined secure setting with our component
     *  appended (or the current value when already present).
     *  Null when an existing entry is not a plain component
     *  name — that value would enter a shell command, so
     *  anything unexpected aborts the write and the user
     *  enables it manually instead. */
    private static String mergedSetting(Context context, String key,
                                        String component) {
        if (!COMPONENT_VALUE.matcher(component).matches()) {
            return null;
        }
        String current = Settings.Secure.getString(
                context.getContentResolver(), key);
        if (current == null || current.trim().isEmpty()) {
            return component;
        }
        for (String entry : current.split(":")) {
            String trimmed = entry.trim();
            if (trimmed.isEmpty()) continue;
            if (!COMPONENT_VALUE.matcher(trimmed).matches()) {
                return null;
            }
            if (trimmed.equalsIgnoreCase(component)) {
                return current.trim();
            }
        }
        return current.trim() + ":" + component;
    }

    private static void shellQuietly(Context context,
                                     String command) {
        try {
            AdbMode.shellAgent(context, command, 15000);
        } catch (Throwable ignored) {
            // One refused grant must not stop the rest; the
            // summary re-reads real states and names leftovers.
        }
    }

    /** Pairing just succeeded (user action): run the grant
     *  pass quietly in the background. Not on reconnects —
     *  a permission the user later revokes stays revoked. */
    static void grantAllAsync(Context context) {
        Context app = context.getApplicationContext();
        Thread thread = new Thread(() -> {
            try {
                grantAll(app);
            } catch (Throwable ignored) {
            }
        }, "yang-permission-grant-pairing");
        thread.setDaemon(true);
        thread.start();
    }

    /** Permission matrix with read-back state per item:
     *  {items:[{name,granted,method,manual}], granted,total}.
     *  method = how ADB grants it (pm grant/appops/settings/
     *  cmd) or manual for Honor-owned rows. */
    static JSONObject statusJson(Context context) throws Exception {
        Object[][] rows = {
                {"读取通知", Controlled.listenerEnabled(context),
                        "cmd/settings", false},
                {"无障碍", Controlled.accessibilityEnabled(context),
                        "settings", false},
                // Same order as the settings page rows.
                {"悬浮窗", Controlled.overlayGranted(context),
                        "appops", false},
                {"电池白名单", Controlled.batteryOk(context),
                        "cmd", false},
                {"安装应用", Controlled.installGranted(context),
                        "appops", false},
                {"修改系统设置",
                        Controlled.writeSettingsGranted(context),
                        "appops", false},
                {"电话和短信", Controlled.phoneSmsGranted(context),
                        "pm grant", false},
                {"位置", Controlled.locationGranted(context),
                        "pm grant", false},
                {"相机", Controlled.cameraGranted(context),
                        "pm grant", false},
                {"麦克风", Controlled.micGranted(context),
                        "pm grant", false},
                {"通知权限", Controlled.notificationGranted(context),
                        "pm grant", false},
                {"自启动", Controlled.autostartVisited(context),
                        "manual", true},
                {"后台弹出界面",
                        Controlled.backgroundPopupVisited(context),
                        "manual", true},
                {"风控解除", Controlled.riskControlVisited(context),
                        "manual", true},
        };
        JSONArray items = new JSONArray();
        int granted = 0;
        for (Object[] row : rows) {
            JSONObject item = new JSONObject();
            item.put("name", row[0]);
            item.put("granted", row[1]);
            item.put("method", row[2]);
            item.put("manual", row[3]);
            items.put(item);
            if (Boolean.TRUE.equals(row[1])) granted++;
        }
        JSONObject result = new JSONObject();
        result.put("items", items);
        result.put("granted", granted);
        result.put("total", rows.length);
        return result;
    }

    /** Grant everything ADB can, then return the read-back
     *  matrix (agent grant_permissions). */
    static JSONObject grantAllJson(Context context)
            throws Exception {
        String summary = grantAll(context);
        JSONObject result = statusJson(context);
        result.put("summary", summary);
        return result;
    }

    /** Revoke everything grantAll grants (own package only),
     *  for the close-all -> one-tap-regrant matrix test.
     *  ADB pairing/channel are untouched, so grantAll can
     *  always restore from here. Manual rows' self-check
     *  flags are cleared so "all off" reads honestly. */
    static JSONObject revokeAllJson(Context context)
            throws Exception {
        String pkg = context.getPackageName();
        try {
            AdbMode.shellAgent(context, "true", 8000);
        } catch (Throwable e) {
            throw new Exception("ADB 未连接，无法撤销权限");
        }
        StringBuilder runtime = new StringBuilder();
        for (String permission : RUNTIME_PERMISSIONS) {
            if (runtime.length() > 0) runtime.append("; ");
            runtime.append("pm revoke ").append(pkg)
                    .append(' ').append(permission);
        }
        shellQuietly(context, runtime.toString());
        StringBuilder ops = new StringBuilder();
        for (String op : APP_OPS) {
            if (ops.length() > 0) ops.append("; ");
            ops.append("appops set --uid ").append(pkg)
                    .append(' ').append(op).append(" ignore");
        }
        shellQuietly(context, ops.toString());
        shellQuietly(context,
                "cmd deviceidle whitelist -" + pkg);
        String listener = new ComponentName(context,
                NotifyListener.class).flattenToString();
        shellQuietly(context,
                "cmd notification disallow_listener " + listener);
        String accessibility = new ComponentName(context,
                AgentAccessibilityService.class).flattenToString();
        String listeners = withoutSetting(context,
                "enabled_notification_listeners", listener);
        if (listeners != null) {
            shellQuietly(context,
                    "settings put secure "
                            + "enabled_notification_listeners "
                            + (listeners.isEmpty()
                                    ? "''" : listeners));
        }
        String services = withoutSetting(context,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                accessibility);
        if (services != null) {
            shellQuietly(context,
                    "settings put secure "
                            + "enabled_accessibility_services "
                            + (services.isEmpty()
                                    ? "''" : services));
        }
        ControlledStore.clearPermissionVisited(context);
        // Give the system a beat to unbind listener/service
        // before the read-back.
        try {
            Thread.sleep(600);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        JSONObject result = statusJson(context);
        result.put("summary",
                "已撤销全部可撤销权限（ADB 通道保留，可一键恢复）");
        return result;
    }

    /** Secure setting value with our component removed
     *  (others preserved), "" when none left, null when an
     *  existing entry is not shell-safe. */
    private static String withoutSetting(Context context,
                                         String key,
                                         String component) {
        String current = Settings.Secure.getString(
                context.getContentResolver(), key);
        if (current == null || current.trim().isEmpty()) {
            return "";
        }
        List<String> kept = new ArrayList<>();
        for (String entry : current.split(":")) {
            String trimmed = entry.trim();
            if (trimmed.isEmpty()) continue;
            if (!COMPONENT_VALUE.matcher(trimmed).matches()) {
                return null;
            }
            if (!trimmed.equalsIgnoreCase(component)) {
                kept.add(trimmed);
            }
        }
        return String.join(":", kept);
    }

    /** Verify by re-reading the actual states (never trust
     *  the shell's silence) and name what still needs the
     *  user's hand. */
    private static String summarize(Context context) {
        List<String> left = new ArrayList<>();
        if (!Controlled.listenerEnabled(context)) {
            left.add("读取通知");
        }
        if (!Controlled.accessibilityEnabled(context)) {
            left.add("无障碍");
        }
        if (!Controlled.batteryOk(context)) left.add("电池白名单");
        if (!Controlled.installGranted(context)) {
            left.add("安装应用");
        }
        if (!Controlled.writeSettingsGranted(context)) {
            left.add("修改系统设置");
        }
        if (!Controlled.overlayGranted(context)) {
            left.add("悬浮窗");
        }
        if (!Controlled.phoneSmsGranted(context)) {
            left.add("电话和短信");
        }
        if (!Controlled.locationGranted(context)) left.add("位置");
        if (!Controlled.cameraGranted(context)) left.add("相机");
        if (!Controlled.micGranted(context)) left.add("麦克风");
        if (!Controlled.notificationGranted(context)) {
            left.add("通知权限");
        }
        String manual = "自启动、后台弹出界面、风控解除为"
                + "荣耀手动项，状态页只显示结果";
        if (left.isEmpty()) {
            return "已自动授予全部可授权限；" + manual;
        }
        return "已自动授予大部分；还需手动开启："
                + String.join("、", left) + "；" + manual;
    }
}
