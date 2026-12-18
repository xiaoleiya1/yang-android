package com.yang.controller.controlled;

import android.app.AppOpsManager;
import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Process;
import android.provider.Settings;
import io.github.muntashirakon.adb.AdbStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** ADB mode: pair once with this phone's own wireless-debugging
 *  adbd (SPAKE2 + TLS via libadb-android), then use the shell to
 *  grant this app the PROJECT_MEDIA app-op and to inject remote
 *  input (`input tap/swipe/keyevent`, see AdbInput). With that
 *  op allowed, createScreenCaptureIntent() returns RESULT_OK
 *  immediately, so screen sharing starts with no system consent
 *  dialog while the capture itself stays on the existing
 *  VirtualDisplay pipeline (screenrecord would re-encode H.264
 *  and add latency, screencap is slower still). If the grant is
 *  ever lost (reboot on some ROMs, wireless debugging off),
 *  sharing falls back to the normal consent dialog unchanged,
 *  and input is view-only until adbd is reachable again.
 *
 *  Pairing needs only the 6-digit code (typed into the
 *  notification, see AdbPairing): the pairing port is matched
 *  automatically by mDNS discovery of _adb-tls-pairing._tcp.
 *
 *  Every entry point catches Throwable: a broken native library
 *  or protocol change must degrade to "ADB mode unavailable",
 *  never crash the shell app. All work runs on caller threads;
 *  nothing here touches the UI. */
final class AdbMode {
    interface Callback {
        void onResult(boolean ok, String message);
    }

    private static volatile AdbManager manager;
    private static volatile String lastError = "";
    /** Last failed connect on the input path; shellInput drops
     *  events for a few seconds after it instead of running
     *  mDNS discovery behind every tap while adbd is off. */
    private static volatile long lastInputConnectFailAt;
    /** Consecutive warm-up/input connect failures: the retry
     *  cooldown grows with them (10s -> 5m cap) so a dead adbd
     *  does not trigger mDNS discovery all day, and resets on
     *  the first successful connect. Manual 重新连接 bypasses
     *  the cooldown entirely. */
    private static volatile int inputConnectFailures;

    private static long inputCooldownMs() {
        int failures = inputConnectFailures;
        if (failures <= 1) return 10000;
        if (failures == 2) return 30000;
        if (failures == 3) return 60000;
        if (failures == 4) return 120000;
        return 300000;
    }

    private static void noteInputConnectFailure() {
        lastInputConnectFailAt = System.currentTimeMillis();
        inputConnectFailures =
                Math.min(inputConnectFailures + 1, 6);
    }
    /** Serializes connect attempts (pairing, pre-share grant,
     *  input warm-up, input reconnect) so two threads never call
     *  libadb connect/autoConnect on the same manager at once. */
    private static final Object CONNECT_LOCK = new Object();
    /** Background grant refresh: latched only once it succeeds
     *  (a boot-time attempt while adbd is still off must not
     *  disable it for the whole process), retried at most once
     *  a minute, never two at once. */
    private static final AtomicBoolean GRANTS_REFRESHED =
            new AtomicBoolean(false);
    private static final AtomicBoolean GRANTS_REFRESHING =
            new AtomicBoolean(false);
    private static volatile long lastGrantsAttemptAt;
    /** Stage-by-stage detail of the last failed connect, so the
     *  agent path can report the real reason (stale cached port /
     *  mDNS found nothing, possibly VPN-filtered / autoConnect
     *  timeout) instead of blaming wireless debugging being off. */
    private static volatile String lastConnectDetail = "";
    /** Connect attempts in flight or queued on CONNECT_LOCK;
     *  >0 means "连接中" on the status page. Counted, not a
     *  boolean, so a queued second attempt cannot clear the
     *  flag while the first is still running (or vice versa). */
    private static final AtomicInteger CONNECTING =
            new AtomicInteger(0);
    /** One warm-up connect at a time: prepareInput is called
     *  every agent long-poll round, and without this guard a
     *  dead adbd would pile up threads queued on CONNECT_LOCK. */
    private static final AtomicBoolean PREPARING =
            new AtomicBoolean(false);

    private AdbMode() {
    }

    static boolean isEnabled(Context context) {
        return context != null && ControlledStore.adbEnabled(context);
    }

    static boolean isPaired(Context context) {
        return context != null && ControlledStore.adbPaired(context);
    }

    static String lastError() {
        return lastError;
    }

    /** Stage detail of the last failed connect ("" after a
     *  success), for the status page's 最近失败 line. */
    static String lastConnectDetail() {
        return lastConnectDetail;
    }

    static boolean isConnecting() {
        return CONNECTING.get() > 0;
    }

    /** System wireless-debugging switch (adb_wifi_enabled). */
    static boolean wirelessDebuggingOn(Context context) {
        try {
            return context != null && Settings.Global.getInt(
                    context.getContentResolver(),
                    "adb_wifi_enabled", 0) == 1;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** True when the PROJECT_MEDIA op is already allowed, i.e. the
     *  next share will start without a consent dialog. */
    static boolean projectMediaAllowed(Context context) {
        try {
            AppOpsManager ops = (AppOpsManager)
                    context.getSystemService(Context.APP_OPS_SERVICE);
            if (ops == null) return false;
            int mode = ops.checkOpNoThrow("android:project_media",
                    Process.myUid(), context.getPackageName());
            return mode == AppOpsManager.MODE_ALLOWED;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Pair with the 6-digit code from the wireless-debugging
     *  dialog; the pairing port is found by mDNS discovery of
     *  _adb-tls-pairing._tcp (MulticastLock held, retried), so
     *  the user never reads or types a port. Then connect and
     *  apply the grants. Async. */
    static void pairAndEnable(Context context, String code,
                              Callback callback) {
        Context app = context.getApplicationContext();
        new Thread(() -> {
            try {
                int port = discoverAdbPort(app,
                        "_adb-tls-pairing._tcp", 3, 10000);
                if (port <= 0) {
                    fail(callback, "没找到配对端口：确认无线调试"
                            + "已开启，并已点「使用配对码配对设备」"
                            + "让配对码弹窗保持打开");
                    return;
                }
                AdbManager adb = manager(app);
                boolean paired = adb.pair("127.0.0.1", port,
                        code.trim());
                if (!paired) {
                    fail(callback, "配对码不对或已过期，重新点"
                            + "「使用配对码配对设备」获取新码");
                    return;
                }
                ControlledStore.setAdbPaired(app, true);
                String error = connectAndGrant(app, true);
                if (error != null) {
                    fail(callback, "配对成功，但授权失败：" + error);
                    return;
                }
                ControlledStore.setAdbEnabled(app, true);
                lastError = "";
                // Pairing is the user's one manual step: now
                // ADB grants every other permission silently
                // (pm grant/appops/settings, read-back in the
                // permission card, no popup). Manual Honor
                // rows （自启动/后台弹出/风控） only show state.
                PermissionAutoGrant.grantAllAsync(app);
                callback.onResult(true, "ADB 模式已开启，正在自动"
                        + "授予全部可授权限，远程控制可用");
            } catch (Throwable e) {
                fail(callback, "配对失败：" + describe(e));
            }
        }, "yang-adb-pair").start();
    }

    /** Reconnect and re-apply grants (after reboot / grant reset).
     *  Async; safe to call when already granted. */
    static void reauthorize(Context context, Callback callback) {
        Context app = context.getApplicationContext();
        new Thread(() -> {
            try {
                String error = connectAndGrant(app, true);
                if (error != null) {
                    fail(callback, "授权失败：" + error);
                    return;
                }
                ControlledStore.setAdbEnabled(app, true);
                lastError = "";
                // Reconnect is also a silent full grant pass:
                // 只需要一个 ADB, the rest grants itself.
                PermissionAutoGrant.grantAllAsync(app);
                callback.onResult(true, "已重新连接，正在自动"
                        + "授予全部可授权限");
            } catch (Throwable e) {
                fail(callback, "授权失败：" + describe(e));
            }
        }, "yang-adb-reauth").start();
    }

    /** Turn ADB mode off: restore the app-op to default (consent
     *  dialog comes back) and clear the flags. Best effort. */
    static void disable(Context context, Callback callback) {
        Context app = context.getApplicationContext();
        ControlledStore.setAdbEnabled(app, false);
        new Thread(() -> {
            try {
                AdbManager adb = manager(app);
                if (connect(adb, app, false)) {
                    shell(adb, "cmd appops set --uid "
                            + app.getPackageName()
                            + " PROJECT_MEDIA default");
                }
            } catch (Throwable ignored) {
            }
            callback.onResult(true, "ADB 模式已关闭");
        }, "yang-adb-disable").start();
    }

    /** Before a share starts: if ADB mode is on but the grant was
     *  lost, quietly re-apply it, then run done either way so the
     *  consent trampoline proceeds (dialog-free when the grant
     *  holds, normal dialog when it does not). Runs done
     *  immediately when there is nothing to do. */
    static void ensureGrantBeforeShare(Context context, Runnable done) {
        try {
            if (context == null || !isEnabled(context)) {
                done.run();
                return;
            }
            if (projectMediaAllowed(context)) {
                // Share proceeds at once; still re-apply the
                // background-start grants quietly in case a
                // reboot/ROM update reset them.
                refreshGrantsAsync(context);
                done.run();
                return;
            }
        } catch (Throwable ignored) {
            done.run();
            return;
        }
        Context app = context.getApplicationContext();
        new Thread(() -> {
            try {
                // Short budget: the share watchdog pops the consent
                // dialog after 7s regardless.
                connectAndGrant(app, false);
            } catch (Throwable ignored) {
            }
            done.run();
        }, "yang-adb-ensure").start();
    }

    /** Quietly reconnect and re-apply every grant (PROJECT_MEDIA,
     *  full-screen intent, battery whitelist). Called
     *  when the standby service comes up and on the share fast
     *  path; never blocks the caller, and a dead adbd just
     *  leaves the manual permission rows. Success latches for
     *  the process; failure retries on a later call (throttled),
     *  so adbd being off at boot does not lose the grants. */
    static void refreshGrantsAsync(Context context) {
        try {
            if (context == null || !isEnabled(context)
                    // Latched success only stands while the
                    // grant actually holds; a later reset
                    // (reboot/ROM) re-arms the refresh.
                    || (GRANTS_REFRESHED.get()
                            && projectMediaAllowed(context))
                    || System.currentTimeMillis()
                            - lastGrantsAttemptAt < 60000
                    || !GRANTS_REFRESHING.compareAndSet(false, true)) {
                return;
            }
        } catch (Throwable ignored) {
            return;
        }
        lastGrantsAttemptAt = System.currentTimeMillis();
        Context app = context.getApplicationContext();
        new Thread(() -> {
            try {
                if (connectAndGrant(app, false) == null) {
                    GRANTS_REFRESHED.set(true);
                }
            } catch (Throwable ignored) {
            } finally {
                GRANTS_REFRESHING.set(false);
            }
        }, "yang-adb-refresh-grants").start();
    }

    /** Raise the consent trampoline from the ADB shell: the shell
     *  may start an activity while YANG is backgrounded where the
     *  app itself is blocked (background activity launch / OEM
     *  后台弹出界面 policy). Re-applies PROJECT_MEDIA first so the
     *  trampoline auto-approves with no dialog. Async, best
     *  effort; ShareConsentActivity deduplicates against the
     *  direct launch. No-op while ADB mode is off. */
    static void launchConsentViaShell(Context context) {
        try {
            if (context == null || !isEnabled(context)) return;
        } catch (Throwable ignored) {
            return;
        }
        Context app = context.getApplicationContext();
        new Thread(() -> {
            try {
                AdbManager adb = manager(app);
                if (!connect(adb, app, false)) return;
                String pkg = app.getPackageName();
                shell(adb, "cmd appops set --uid " + pkg
                        + " PROJECT_MEDIA allow");
                // If this shell launch is still blocked (OEM
                // 后台弹出界面), ShareLink's full-screen-intent
                // notification is the fallback route.
                // FLAG_ACTIVITY_NEW_TASK | FLAG_ACTIVITY_CLEAR_TOP.
                // The activity is exported: the shell (uid 2000)
                // cannot launch a non-exported one.
                shell(adb, "am start --user 0 -n " + pkg
                        + "/com.yang.controller.controlled"
                        + ".ShareConsentActivity -f 335544320");
            } catch (Throwable ignored) {
            }
        }, "yang-adb-launch-consent").start();
    }

    /** True while the shell connection to adbd is up, i.e.
     *  remote input can be injected right now. */
    static boolean isConnected() {
        AdbManager current = manager;
        try {
            return current != null && current.isConnected();
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** When sharing starts: quietly connect to adbd in the
     *  background so the viewer's first tap does not pay the
     *  connect latency. No-op when ADB mode is off (view-only)
     *  or already connected; failures are silent and retried,
     *  with a cooldown, by shellInput. */
    static void prepareInput(Context context) {
        try {
            if (context == null || !isEnabled(context)
                    || !isPaired(context)
                    // Wireless debugging off: discovery can
                    // only fail, so do not even try (the
                    // status page banner is the fix path).
                    || !wirelessDebuggingOn(context)
                    || isConnected() || isConnecting()
                    // Recent failure: do not re-run discovery
                    // behind every poll round while adbd is
                    // unreachable; cooldown grows per failure.
                    || System.currentTimeMillis()
                            - lastInputConnectFailAt
                            < inputCooldownMs()
                    || !PREPARING.compareAndSet(false, true)) {
                return;
            }
        } catch (Throwable ignored) {
            return;
        }
        try {
            Context app = context.getApplicationContext();
            new Thread(() -> {
                try {
                    if (!connect(manager(app), app, false)) {
                        noteInputConnectFailure();
                    }
                } catch (Throwable ignored) {
                    noteInputConnectFailure();
                } finally {
                    PREPARING.set(false);
                }
            }, "yang-adb-prepare-input").start();
        } catch (Throwable ignored) {
            PREPARING.set(false);
        }
    }

    /** Periodic self-heal, called by the standby health tick
     *  (~1/min) and the watchdog job: reconnect a dropped ADB
     *  shell before anyone needs it, and re-apply grants if
     *  they were reset. All the throttles above apply, so a
     *  dead adbd costs at most one discovery round per
     *  cooldown window, and nothing while wireless debugging
     *  is off or ADB mode was never enabled. */
    static void keepAlive(Context context) {
        try {
            if (context == null || !isEnabled(context)
                    || !isPaired(context)
                    || !wirelessDebuggingOn(context)) {
                return;
            }
            if (!projectMediaAllowed(context)) {
                // Connect + grant in one path (throttled).
                refreshGrantsAsync(context);
            }
            if (!isConnected()) {
                prepareInput(context);
            } else if (!Controlled.accessibilityEnabled(context)
                    || PermissionAutoGrant
                            .anyAutoGrantableMissing(context)) {
                // ADB 已开启/已连接：自动补齐无障碍等全部
                // 可授权限（节流在 ensureAsync 内）。
                PermissionAutoGrant.ensureAsync(context, true);
            }
        } catch (Throwable ignored) {
        }
    }

    /** Run one `input ...` / statusbar command for AdbInput.
     *  Blocking; call from the input executor only. ADB mode
     *  off, adbd unreachable, or a recent connect failure inside
     *  the cooldown all mean view-only: drop the event instead
     *  of queueing discovery behind every tap. */
    static void shellInput(Context context, String command,
                           long timeoutMs) {
        try {
            if (context == null || !isEnabled(context)) return;
            Context app = context.getApplicationContext();
            AdbManager adb = manager(app);
            if (!adb.isConnected()) {
                if (System.currentTimeMillis()
                        - lastInputConnectFailAt
                        < inputCooldownMs()) {
                    return;
                }
                if (!connect(adb, app, false)) {
                    noteInputConnectFailure();
                    return;
                }
            }
            shell(adb, command, timeoutMs);
        } catch (Throwable ignored) {
            noteInputConnectFailure();
        }
    }

    /** Agent-command failure with a user-facing Chinese reason
     *  (ADB off / unpaired / unreachable / timeout), so
     *  AgentControl can report it instead of failing silently. */
    static final class AgentException extends Exception {
        AgentException(String message) {
            super(message);
        }
    }

    /** Run one shell command for AgentControl and return its
     *  output. Unlike shellInput there is no cooldown drop and
     *  no silent failure: agent commands are one-shot requests
     *  whose result is reported back, so every failure throws
     *  AgentException with the reason. Blocking; call from the
     *  agent poll thread only. */
    static String shellAgent(Context context, String command,
                             long timeoutMs) throws AgentException {
        AdbManager adb = agentManager(context);
        try {
            byte[] output = shellBytes(adb, command, timeoutMs,
                    32 * 1024 * 1024);
            return new String(output, StandardCharsets.UTF_8);
        } catch (AgentException e) {
            throw e;
        } catch (Throwable e) {
            throw new AgentException(
                    "ADB 命令执行失败，请确认无线调试已开启后重试");
        }
    }

    /** Silent-install our own downloaded update APK through
     *  the already-connected shell: copy the fixed-name file
     *  from the app's external files dir to /data/local/tmp,
     *  `pm install -r`, then relaunch the app so standby /
     *  agent / listener revive without anyone touching the
     *  phone. The chain runs in the shell, so it completes
     *  even though replacing the package kills this process
     *  mid-install. Only the fixed update file name under a
     *  shell-inert path is accepted — the caller has already
     *  verified the archive's package and version. Blocking;
     *  call from a background thread only.
     *  @return shell output ("Success" on a clean install
     *  that somehow left this process alive). */
    static String installApk(Context context, java.io.File apk)
            throws AgentException {
        if (context == null || apk == null || !isConnected()) {
            throw new AgentException("ADB 未连接，无法静默安装");
        }
        String path = apk.getAbsolutePath();
        if (!path.endsWith("/yang-update.apk")
                || !path.matches("[A-Za-z0-9/._-]+")) {
            throw new AgentException("更新包路径不合法");
        }
        String pkg = context.getPackageName();
        if (!pkg.matches("[a-zA-Z][a-zA-Z0-9_]*"
                + "(\\.[a-zA-Z][a-zA-Z0-9_]*)+")) {
            throw new AgentException("包名不合法");
        }
        AdbManager adb = agentManager(context);
        try {
            byte[] output = shellBytes(adb,
                    "cp " + path
                            + " /data/local/tmp/yang-update.apk"
                            + " && pm install -r"
                            + " /data/local/tmp/yang-update.apk"
                            + " && am start -n " + pkg
                            + "/.MainActivity"
                            + "; rm -f"
                            + " /data/local/tmp/yang-update.apk",
                    120000, 1024 * 1024);
            return new String(output, StandardCharsets.UTF_8);
        } catch (AgentException e) {
            throw e;
        } catch (Throwable e) {
            throw new AgentException("静默安装失败");
        }
    }

    /** Silent-install an agent-downloaded APK (install_app)
     *  through the ADB shell, same shape as installApk but
     *  for any package: fixed yang-install.apk name under a
     *  shell-inert path only, caller verified the archive
     *  parses (and matches the requested package, if any).
     *  When the APK is our own package the install kills
     *  this process mid-call, so the chain relaunches the
     *  app in-shell like the self-update path; the agent
     *  result for that command is then lost and the caller
     *  sees the channel reconnect instead. Blocking; agent
     *  thread only.
     *  @return shell output ("Success" on a clean install). */
    static String installPackageApk(Context context,
                                    java.io.File apk,
                                    boolean ownPackage)
            throws AgentException {
        if (context == null || apk == null) {
            throw new AgentException("安装包不存在");
        }
        String path = apk.getAbsolutePath();
        if (!path.endsWith("/yang-install.apk")
                || !path.matches("[A-Za-z0-9/._-]+")) {
            throw new AgentException("安装包路径不合法");
        }
        String command = "cp " + path
                + " /data/local/tmp/yang-install.apk"
                + " && pm install -r"
                + " /data/local/tmp/yang-install.apk";
        if (ownPackage) {
            String pkg = context.getPackageName();
            if (!pkg.matches("[a-zA-Z][a-zA-Z0-9_]*"
                    + "(\\.[a-zA-Z][a-zA-Z0-9_]*)+")) {
                throw new AgentException("包名不合法");
            }
            command += " && am start -n " + pkg + "/.MainActivity";
        }
        command += "; rm -f /data/local/tmp/yang-install.apk";
        AdbManager adb = agentManager(context);
        try {
            byte[] output = shellBytes(adb, command,
                    180000, 1024 * 1024);
            return new String(output, StandardCharsets.UTF_8);
        } catch (AgentException e) {
            throw e;
        } catch (Throwable e) {
            throw new AgentException("静默安装失败");
        }
    }

    /** Connected manager for an agent command, or the reason
     *  there is none. Reuses the same connect path (cached
     *  port, then mDNS discovery, then autoConnect) as input. */
    private static AdbManager agentManager(Context context)
            throws AgentException {
        if (context == null || !isEnabled(context)) {
            throw new AgentException("ADB 模式未开启");
        }
        if (!isPaired(context)) {
            throw new AgentException(
                    "ADB 还没配对，请先在 YANG 里完成 ADB 配对");
        }
        Context app = context.getApplicationContext();
        try {
            AdbManager adb = manager(app);
            // Agent commands are one-shot user requests, not
            // per-tap input: use the thorough budget (repeated
            // mDNS rounds + longer autoConnect). The short budget
            // timed out on the real device while wireless
            // debugging was on and paired.
            if (!adb.isConnected() && !connect(adb, app, true)) {
                throw new AgentException(connectFailureMessage(app));
            }
            return adb;
        } catch (AgentException e) {
            throw e;
        } catch (Throwable e) {
            throw new AgentException(connectFailureMessage(app));
        }
    }

    /** Honest connect-failure reason for the agent path: whether
     *  the system says wireless debugging is on, plus which
     *  stages failed. A timeout alone never proves it is off. */
    private static String connectFailureMessage(Context app) {
        boolean wifiOn = wirelessDebuggingOn(app);
        String detail = lastConnectDetail;
        StringBuilder msg = new StringBuilder("连不上无线调试");
        msg.append(wifiOn ? "（系统显示无线调试已开启）"
                : "（系统显示无线调试未开启，请先打开）");
        if (detail != null && !detail.isEmpty()) {
            msg.append("：").append(detail);
        }
        if (wifiOn) {
            msg.append("。若开着 VPN，mDNS 发现可能被拦截，"
                    + "可关 VPN 后重试一次");
        }
        return msg.toString();
    }

    // ------------------------------------------------------------ internals

    private static AdbManager manager(Context app) throws Exception {
        AdbManager current = manager;
        if (current == null) {
            synchronized (AdbMode.class) {
                current = manager;
                if (current == null) {
                    current = new AdbManager(app);
                    manager = current;
                }
            }
        }
        return current;
    }

    /** Connect to this phone's adbd. The last known connect port
     *  is tried first, direct on 127.0.0.1. Otherwise mDNS
     *  discovery of _adb-tls-connect._tcp gives the port and we
     *  still connect on loopback (libadb's autoConnect resolves
     *  the advertised host instead, which on Honor routinely
     *  timed out with "Timed out while trying to find a valid
     *  host address"); autoConnect stays as the last fallback.
     *  thorough=false keeps the pre-share / input paths short. */
    private static boolean connect(AdbManager adb, Context app,
                                   boolean thorough) throws Exception {
        CONNECTING.incrementAndGet();
        try {
            boolean ok;
            synchronized (CONNECT_LOCK) {
                ok = connectLocked(adb, app, thorough);
            }
            if (ok) {
                // A live connection retires any older failure
                // text and the retry cooldown, and stamps
                // 上次连接 for the status page.
                lastError = "";
                lastConnectDetail = "";
                inputConnectFailures = 0;
                lastInputConnectFailAt = 0;
                ControlledStore.setAdbLastConnectedAt(app,
                        System.currentTimeMillis());
            }
            return ok;
        } finally {
            CONNECTING.decrementAndGet();
        }
    }

    private static boolean connectLocked(AdbManager adb, Context app,
                                         boolean thorough)
            throws Exception {
        if (adb.isConnected()) return true;
        StringBuilder detail = new StringBuilder();
        int port = ControlledStore.adbConnectPort(app);
        if (port > 0) {
            if (tryConnect(adb, app, port, null)) {
                lastConnectDetail = "";
                return true;
            }
            // Port rotates when wireless debugging restarts or the
            // network changes; fall through to discovery.
            detail.append("已保存端口 ").append(port)
                    .append(" 连接失败");
        } else {
            detail.append("无已保存端口");
        }
        Endpoint discovered = discoverAdbEndpoint(app,
                "_adb-tls-connect._tcp",
                thorough ? 3 : 1, thorough ? 10000 : 5000);
        if (discovered != null && discovered.port > 0) {
            if (tryConnect(adb, app, discovered.port,
                    discovered.hosts)) {
                ControlledStore.setAdbConnectPort(app,
                        discovered.port);
                lastConnectDetail = "";
                return true;
            }
            detail.append("；mDNS 发现端口 ").append(discovered.port)
                    .append(" 但连接被拒/超时");
        } else {
            detail.append("；mDNS 未发现无线调试服务");
        }
        WifiManager.MulticastLock lock = acquireMulticastLock(app);
        try {
            int attempts = thorough ? 2 : 1;
            long timeout = thorough ? 15000 : 5000;
            Throwable last = null;
            for (int i = 0; i < attempts; i++) {
                try {
                    if (adb.autoConnect(app, timeout)) {
                        lastConnectDetail = "";
                        return true;
                    }
                } catch (Throwable e) {
                    last = e;
                }
            }
            detail.append("；autoConnect ")
                    .append(last == null ? "未连上" : "超时/失败");
            lastConnectDetail = detail.toString();
            return false;
        } finally {
            releaseMulticastLock(lock);
        }
    }

    /** Try one adbd port on loopback, then on the mDNS-advertised
     *  hosts, then on this device's own IPv4 addresses. adbd does
     *  not always answer on 127.0.0.1 (it may bind the WiFi
     *  interface only, and a VPN changes routing), so loopback
     *  alone is not enough. */
    private static boolean tryConnect(AdbManager adb, Context app,
                                      int port, List<String> hosts) {
        List<String> candidates = new ArrayList<>();
        candidates.add("127.0.0.1");
        if (hosts != null) {
            for (String host : hosts) {
                if (host != null && !host.isEmpty()
                        && !candidates.contains(host)) {
                    candidates.add(host);
                }
            }
        }
        for (String ip : ownIpv4Addresses()) {
            if (!candidates.contains(ip)) candidates.add(ip);
        }
        for (String host : candidates) {
            try {
                if (adb.connect(host, port)) return true;
            } catch (Throwable ignored) {
                // Next candidate address.
            }
        }
        return false;
    }

    private static List<String> ownIpv4Addresses() {
        List<String> wlan = new ArrayList<>();
        List<String> others = new ArrayList<>();
        try {
            for (NetworkInterface iface : Collections.list(
                    NetworkInterface.getNetworkInterfaces())) {
                if (!iface.isUp() || iface.isLoopback()) continue;
                for (InetAddress addr : Collections.list(
                        iface.getInetAddresses())) {
                    if (!(addr instanceof Inet4Address)) continue;
                    String ip = addr.getHostAddress();
                    if (ip == null || ip.startsWith("169.254.")) {
                        continue;
                    }
                    if (iface.getName().startsWith("wlan")) {
                        wlan.add(ip);
                    } else {
                        others.add(ip);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        wlan.addAll(others);
        return wlan;
    }

    private static final class Endpoint {
        final int port;
        final List<String> hosts;

        Endpoint(int port, List<String> hosts) {
            this.port = port;
            this.hosts = hosts;
        }
    }

    /** mDNS discovery of an adbd service (_adb-tls-pairing._tcp
     *  while the pairing dialog is open, _adb-tls-connect._tcp
     *  while wireless debugging is on), returning its port or 0.
     *  A MulticastLock is held throughout (some ROMs, Honor
     *  included, drop multicast without one) and each attempt
     *  gets a fresh discovery round: the first round after the
     *  pairing dialog opens routinely finds nothing. Blocking;
     *  call from a background thread only. */
    @SuppressWarnings("deprecation") // resolveService: pre-34 path
    private static int discoverAdbPort(Context app, String serviceType,
                                       int attempts, long timeoutMs) {
        Endpoint endpoint = discoverAdbEndpoint(app, serviceType,
                attempts, timeoutMs);
        return endpoint == null ? 0 : endpoint.port;
    }

    private static Endpoint discoverAdbEndpoint(Context app,
                                                String serviceType,
                                                int attempts,
                                                long timeoutMs) {
        NsdManager nsd = (NsdManager)
                app.getSystemService(Context.NSD_SERVICE);
        if (nsd == null) return null;
        WifiManager.MulticastLock lock = acquireMulticastLock(app);
        try {
            for (int attempt = 0; attempt < attempts; attempt++) {
                AtomicInteger foundPort = new AtomicInteger(0);
                List<String> foundHosts =
                        Collections.synchronizedList(new ArrayList<>());
                AtomicBoolean resolving = new AtomicBoolean(false);
                CountDownLatch done = new CountDownLatch(1);
                NsdManager.DiscoveryListener listener =
                        new NsdManager.DiscoveryListener() {
                    @Override
                    public void onDiscoveryStarted(String type) {
                    }

                    @Override
                    public void onServiceFound(NsdServiceInfo info) {
                        if (foundPort.get() > 0
                                || !resolving.compareAndSet(
                                        false, true)) {
                            return;
                        }
                        try {
                            nsd.resolveService(info,
                                    new NsdManager.ResolveListener() {
                                @Override
                                public void onServiceResolved(
                                        NsdServiceInfo resolved) {
                                    if (resolved.getPort() > 0) {
                                        try {
                                            if (android.os.Build.VERSION
                                                    .SDK_INT >= 34) {
                                                for (InetAddress addr
                                                        : resolved
                                                        .getHostAddresses()) {
                                                    if (addr instanceof
                                                            Inet4Address) {
                                                        foundHosts.add(addr
                                                                .getHostAddress());
                                                    }
                                                }
                                            }
                                            InetAddress host =
                                                    resolved.getHost();
                                            if (host instanceof
                                                    Inet4Address) {
                                                String ip = host
                                                        .getHostAddress();
                                                if (!foundHosts
                                                        .contains(ip)) {
                                                    foundHosts.add(ip);
                                                }
                                            }
                                        } catch (Throwable ignored) {
                                        }
                                        foundPort.set(
                                                resolved.getPort());
                                        done.countDown();
                                    } else {
                                        resolving.set(false);
                                    }
                                }

                                @Override
                                public void onResolveFailed(
                                        NsdServiceInfo info,
                                        int errorCode) {
                                    // Let the next found service
                                    // (or the retry round) resolve.
                                    resolving.set(false);
                                }
                            });
                        } catch (Throwable ignored) {
                            resolving.set(false);
                        }
                    }

                    @Override
                    public void onServiceLost(NsdServiceInfo info) {
                    }

                    @Override
                    public void onDiscoveryStopped(String type) {
                    }

                    @Override
                    public void onStartDiscoveryFailed(String type,
                                                       int errorCode) {
                        done.countDown();
                    }

                    @Override
                    public void onStopDiscoveryFailed(String type,
                                                      int errorCode) {
                    }
                };
                try {
                    nsd.discoverServices(serviceType,
                            NsdManager.PROTOCOL_DNS_SD, listener);
                    done.await(timeoutMs, TimeUnit.MILLISECONDS);
                } catch (Throwable ignored) {
                    // Interrupted / discovery refused: retry round.
                } finally {
                    try {
                        nsd.stopServiceDiscovery(listener);
                    } catch (Throwable ignored) {
                    }
                }
                if (foundPort.get() > 0) {
                    return new Endpoint(foundPort.get(),
                            new ArrayList<>(foundHosts));
                }
            }
            return null;
        } finally {
            releaseMulticastLock(lock);
        }
    }

    private static WifiManager.MulticastLock acquireMulticastLock(
            Context app) {
        try {
            WifiManager wifi = (WifiManager) app.getSystemService(
                    Context.WIFI_SERVICE);
            if (wifi == null) return null;
            WifiManager.MulticastLock lock =
                    wifi.createMulticastLock("yang-adb-mdns");
            lock.setReferenceCounted(false);
            lock.acquire();
            return lock;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void releaseMulticastLock(
            WifiManager.MulticastLock lock) {
        if (lock == null) return;
        try {
            lock.release();
        } catch (Throwable ignored) {
        }
    }

    /** @return null on success, otherwise a short error. */
    private static String connectAndGrant(Context app, boolean thorough) {
        try {
            AdbManager adb = manager(app);
            if (!connect(adb, app, thorough)) {
                return "连不上无线调试：确认无线调试已开启后重试";
            }
            String pkg = app.getPackageName();
            shell(adb, "cmd appops set --uid " + pkg
                    + " PROJECT_MEDIA allow");
            if (!projectMediaAllowed(app)) {
                shell(adb, "appops set " + pkg
                        + " android:project_media allow");
            }
            // Best-effort extras; none gate the share path.
            // Full-screen intent is what lets a share ask raise
            // the consent trampoline (via notification) while
            // YANG is backgrounded; granting it here means ADB
            // pairing alone is enough for anytime control, no
            // settings trip. SYSTEM_ALERT_WINDOW here too so
            // the 被控悬浮窗 appears without a settings trip;
            // the full permission pass (PermissionAutoGrant)
            // covers the rest after pairing/reconnect.
            String[] extras = {
                    "cmd appops set --uid " + pkg
                            + " USE_FULL_SCREEN_INTENT allow",
                    "cmd appops set --uid " + pkg
                            + " SYSTEM_ALERT_WINDOW allow",
                    "pm grant " + pkg
                            + " android.permission.POST_NOTIFICATIONS",
                    "cmd deviceidle whitelist +" + pkg,
            };
            for (String extra : extras) {
                try {
                    shell(adb, extra);
                } catch (Throwable ignored) {
                }
            }
            if (!projectMediaAllowed(app)) {
                String state = shell(adb,
                        "cmd appops get " + pkg + " PROJECT_MEDIA");
                if (state == null || !state.contains("allow")) {
                    return "系统未接受 PROJECT_MEDIA 授权";
                }
            }
            return null;
        } catch (Throwable e) {
            return describe(e);
        }
    }

    /** Run one shell command, return its output ("" on timeout).
     *  The read runs on a side thread so a stuck command can never
     *  wedge the caller; closing the stream unblocks it. */
    private static String shell(AdbManager adb, String command)
            throws Exception {
        return shell(adb, command, 8000);
    }

    private static String shell(AdbManager adb, String command,
                                long timeoutMs) throws Exception {
        AdbStream stream = adb.openStream("shell:" + command);
        try {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            Thread reader = new Thread(() -> {
                try (InputStream in = stream.openInputStream()) {
                    byte[] chunk = new byte[4096];
                    int read;
                    while ((read = in.read(chunk)) >= 0) {
                        synchronized (buffer) {
                            buffer.write(chunk, 0, read);
                        }
                    }
                } catch (Throwable ignored) {
                }
            }, "yang-adb-shell");
            reader.setDaemon(true);
            reader.start();
            reader.join(timeoutMs);
            synchronized (buffer) {
                return buffer.toString(StandardCharsets.UTF_8.name());
            }
        } finally {
            try {
                stream.close();
            } catch (Throwable ignored) {
            }
        }
    }

    /** Like shell(), but byte-exact with a size cap and a real
     *  timeout signal (shell() returns partial output instead,
     *  which the grant/input paths prefer). For AgentControl,
     *  where a stuck or runaway command must surface as an
     *  error result. Closing the stream unblocks the reader. */
    private static byte[] shellBytes(AdbManager adb, String command,
                                     long timeoutMs, int maxBytes)
            throws Exception {
        AdbStream stream = adb.openStream("shell:" + command);
        try {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            AtomicBoolean overflow = new AtomicBoolean(false);
            Thread reader = new Thread(() -> {
                try (InputStream in = stream.openInputStream()) {
                    byte[] chunk = new byte[8192];
                    int read;
                    while ((read = in.read(chunk)) >= 0) {
                        synchronized (buffer) {
                            if (buffer.size() + read > maxBytes) {
                                overflow.set(true);
                            } else {
                                buffer.write(chunk, 0, read);
                            }
                        }
                    }
                } catch (Throwable ignored) {
                }
            }, "yang-adb-agent-shell");
            reader.setDaemon(true);
            reader.start();
            reader.join(timeoutMs);
            if (reader.isAlive()) {
                throw new AgentException("ADB 命令执行超时");
            }
            if (overflow.get()) {
                throw new AgentException("ADB 命令输出过大");
            }
            synchronized (buffer) {
                return buffer.toByteArray();
            }
        } finally {
            try {
                stream.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static void fail(Callback callback, String message) {
        lastError = message;
        callback.onResult(false, message);
    }

    /** User-facing Chinese for the failures we can recognise;
     *  raw English library messages never reach the toast. */
    private static String describe(Throwable e) {
        String message = e.getMessage();
        String lower = message == null ? ""
                : message.toLowerCase(java.util.Locale.ROOT);
        String name = e.getClass().getSimpleName();
        if (lower.contains("valid host address")
                || lower.contains("timed out")
                || lower.contains("timeout")
                || name.contains("Timeout")) {
            return "连接无线调试超时（不代表没开启，"
                    + "可能是 VPN 拦截发现或端口已变化），请重试";
        }
        if (name.contains("PairingRequired")
                || lower.contains("pairing required")
                || lower.contains("unauthori")) {
            return "还没配对成功，请重新配对一次";
        }
        if (lower.contains("connection refused")
                || lower.contains("failed to connect")) {
            return "连不上无线调试，确认它已开启后重试";
        }
        if (lower.contains("spake") || lower.contains("pairing")) {
            return "配对码不对或已过期，重新点「使用配对码配对设备」获取新码";
        }
        return "请确认无线调试已开启后重试";
    }
}
