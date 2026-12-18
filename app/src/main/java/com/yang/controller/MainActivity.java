package com.yang.controller;

import android.app.Activity;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.content.Context;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.net.TrafficStats;

import com.yang.controller.controlled.Controlled;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 设置界面 — one of the app's only two surfaces (the other is
 * the 被控悬浮窗）. Pure controlled side: status （在线 / 配对 /
 * 通知同步 / 被控状态）, ADB (the one thing the owner sets up),
 * permission results, version. No popup UI anywhere: pairing
 * ADB once grants every other permission silently through it,
 * and this page only shows the read-back result. The three
 * Honor-owned manual rows jump straight to their system page
 * when tapped; everything else is read-only.
 *
 * The page re-reads state every second while visible, but only
 * rebuilds when something actually changed (scroll position
 * and any typed pairing code are kept); elapsed-time labels
 * update in place.
 */
public class MainActivity extends Activity {

    private FrameLayout content;
    private ScrollView scrollView;
    private String shownSignature = "";
    /** In-place label updaters (elapsed times), rebuilt with the page. */
    private final List<Runnable> tickers = new ArrayList<>();
    private final Handler handler = new Handler(Looper.getMainLooper());
    /** Ticks since the last full state collect (5.2: idle
     *  pages collect every 2s instead of every 1s — collect()
     *  is ~25 system-service/prefs reads on the main thread;
     *  busy states below still collect every second, and the
     *  per-second tickers (traffic/elapsed) always run). */
    private int ticksSinceCollect;
    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            boolean busy = pairingInputFocused || pairWaiting
                    || granting || control.active()
                    || !adbMessage.isEmpty()
                    || !pairMessage.isEmpty();
            if (busy || ++ticksSinceCollect >= 2) {
                ticksSinceCollect = 0;
                refresh();
            } else {
                for (Runnable ticker : tickers) ticker.run();
            }
            handler.postDelayed(this, 1000);
        }
    };
    /** Inline ADB pairing code being typed (kept across rebuilds). */
    private String typedCode = "";
    /** Inline pairing-code error line ("" = none). */
    private String codeError = "";
    /** Pairing field has focus: page rebuilds are deferred
     *  while typing so the field/keyboard never drop mid-code
     *  (state flips every second would otherwise recreate it). */
    private boolean pairingInputFocused;
    /** adbMessage as last built into the page. */
    private String shownAdbMessage = "";
    /** Live pairing error label, updated without a rebuild so
     *  showing it never drops the keyboard. */
    private TextView pairingErrorView;

    // Latest state snapshot, refreshed before every (re)build.
    private boolean paired;
    private boolean tokenExpired;
    private boolean listener;
    private boolean listenerDisconnected;
    private boolean notifyEnabled = true;
    private boolean granting;
    private boolean accessibilityDisconnected;
    private int pendingPushes;
    private String grantSummary = "";
    private String pairMessage = "";
    private boolean pairWaiting;
    private String adbMessage = "";
    /** Permission read-back, order matches permissionCard rows. */
    private boolean[] permissions = new boolean[14];
    private Controlled.ControlStatus control =
            new Controlled.ControlStatus();
    private Controlled.AdbStatus adb = new Controlled.AdbStatus();
    private long statusFetchedAt;
    /** 推送模式 / 备份 read-only lines (server-set, shown only). */
    private Controlled.PushStatus push =
            new Controlled.PushStatus();
    private Controlled.BackupStatus backup =
            new Controlled.BackupStatus();
    private boolean diagExpanded;
    private boolean firstBuild = true;
    private boolean screenOn = true;
    private boolean screenLocked;
    private String channel = "";
    private String networkLine = "未连接";
    private String lanIp = "";
    private String lanClient = "";
    private int batteryPct = -1;
    private boolean batteryCharging;
    private int collectCount;
    private boolean forceCollect = true;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        applyWindowTheme();
        FrameLayout root = new FrameLayout(this);
        root.setBackground(Ui.background(this));
        content = new FrameLayout(this);
        root.addView(content, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        int statusBar = 0;
        int resId = getResources().getIdentifier(
                "status_bar_height", "dimen", "android");
        if (resId > 0) {
            statusBar = getResources().getDimensionPixelSize(resId);
        }
        content.setPadding(0, statusBar, 0, 0);
        setContentView(root);
        rebuild();
        // 5.2 startup: first frame first. Raising the standby
        // threads / rebind / app-list report / update check
        // 250ms later is invisible to the user but keeps them
        // off the cold-start critical path.
        handler.postDelayed(() -> {
            if (isFinishing() || isDestroyed()) return;
            try {
                Controlled.init(this);
            } catch (Throwable ignored) {
            }
            refresh();
            // Quiet update check: only the version row.
            UpdateChecker.checkQuietly(this, hasUpdate -> {
                if (!isFinishing() && !isDestroyed()) {
                    rebuild();
                }
            });
        }, 250);
    }

    @Override
    protected void onResume() {
        super.onResume();
        forceCollect = true;
        refresh();
        handler.removeCallbacks(tick);
        handler.postDelayed(tick, 1000);
    }

    @Override
    protected void onPause() {
        handler.removeCallbacks(tick);
        super.onPause();
    }

    // --- state --------------------------------------------------------------

    private void collect() {
        paired = state(() -> Controlled.paired(this));
        tokenExpired = !paired
                && state(() -> Controlled.tokenExpired(this));
        listener = state(() -> Controlled.listenerEnabled(this));
        listenerDisconnected = listener && !state(
                () -> Controlled.listenerConnected(this));
        try {
            notifyEnabled = Controlled.notifyEnabled(this);
        } catch (Throwable ignored) {
            notifyEnabled = true;
        }
        granting = state(() -> Controlled.grantingPermissions());
        grantSummary = Controlled.grantSummary();
        try {
            pendingPushes = Controlled.pendingPushCount(this);
        } catch (Throwable ignored) {
            pendingPushes = 0;
        }
        pairMessage = Controlled.pairMessage();
        pairWaiting = state(() -> Controlled.pairWaiting());
        adbMessage = Controlled.adbMessage();
        collectCount++;
        boolean rereadPermissions = forceCollect || granting
                || collectCount % 4 == 1;
        forceCollect = false;
        if (rereadPermissions) {
        permissions = new boolean[]{
                listener,
                state(() -> Controlled.accessibilityEnabled(this)),
                state(() -> Controlled.overlayGranted(this)),
                state(() -> Controlled.batteryOk(this)),
                state(() -> Controlled.installGranted(this)),
                state(() -> Controlled.writeSettingsGranted(this)),
                state(() -> Controlled.phoneSmsGranted(this)),
                state(() -> Controlled.locationGranted(this)),
                state(() -> Controlled.cameraGranted(this)),
                state(() -> Controlled.micGranted(this)),
                state(() -> Controlled.notificationGranted(this)),
                state(() -> Controlled.autostartVisited(this)),
                state(() -> Controlled.backgroundPopupVisited(this)),
                state(() -> Controlled.riskControlVisited(this)),
        };
        }
        // Battery: cheap property read, no sticky-intent scan
        // except charging state every 4th collect.
        try {
            android.os.BatteryManager bm = (android.os.BatteryManager)
                    getSystemService(Context.BATTERY_SERVICE);
            if (bm != null) {
                batteryPct = bm.getIntProperty(
                        android.os.BatteryManager
                                .BATTERY_PROPERTY_CAPACITY);
                if (collectCount % 4 == 1) {
                    batteryCharging = bm.isCharging();
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            control = Controlled.controlStatus();
        } catch (Throwable ignored) {
            control = new Controlled.ControlStatus();
        }
        try {
            adb = Controlled.adbStatus(this);
        } catch (Throwable ignored) {
            adb = new Controlled.AdbStatus();
        }
        try {
            push = Controlled.pushStatus(this);
        } catch (Throwable ignored) {
            push = new Controlled.PushStatus();
        }
        networkLine = readNetworkLine();
        screenOn = state(() -> Controlled.screenOn(this));
        screenLocked = state(() -> Controlled.screenLocked(this));
        try { channel = Controlled.currentChannel(); }
        catch (Throwable ignored) { channel = ""; }
        try { lanIp = Controlled.lanIp(this); }
        catch (Throwable ignored) { lanIp = ""; }
        try { lanClient = Controlled.lanClientState(); }
        catch (Throwable ignored) { lanClient = ""; }
        accessibilityDisconnected = permissions[1]
                && !state(() -> Controlled
                        .accessibilityConnected());
        if (adb.paired) {
            // Pairing landed: the typed code is spent, never
            // prefill it again if the field ever reappears.
            typedCode = "";
            codeError = "";
        }
    }

    private String signature() {
        StringBuilder sig = new StringBuilder();
        sig.append(paired).append('|').append(tokenExpired)
                .append('|').append(listener)
                .append('|').append(listenerDisconnected)
                .append('|').append(notifyEnabled)
                .append('|').append(granting)
                .append('|').append(accessibilityDisconnected)
                .append('|').append(pendingPushes)
                .append('|').append(grantSummary)
                .append('|').append(codeError)
                .append('|').append(pairMessage)
                .append('|').append(pairWaiting)
                .append('|').append(adbMessage);
        for (boolean permission : permissions) {
            sig.append('|').append(permission);
        }
        sig.append('|').append(control.relayOnline)
                .append('|').append(control.relayViewers)
                .append('|').append(control.relayOwners)
                .append('|').append(control.relayGuests)
                .append('|').append(control.relaySince)
                .append('|').append(control.relayOwnerSince)
                .append('|').append(control.relayGuestSince)
                .append('|').append(control.lanWatching)
                .append('|').append(control.lanSince)
                .append('|').append(control.agentCommand)
                .append('|').append(control.agentSince)
                .append('|').append(control.agentLastCommand)
                .append('|').append(control.agentLastAt)
                .append('|').append(control.agentWsConnected)
                .append('|').append(control.agentWsHealthy)
                .append('|').append(control.agentChannelReason)
                .append('|').append(adb.wirelessDebuggingOn)
                .append('|').append(adb.paired)
                .append('|').append(adb.enabled)
                .append('|').append(adb.connected)
                .append('|').append(adb.connecting)
                .append('|').append(adb.projectMediaAllowed)
                .append('|').append(adb.lastConnectedAt)
                .append('|').append(adb.lastFailure)
                .append('|').append(push.configuredMode)
                .append('|').append(push.androidRule)
                .append('|').append(push.lastChannel)
                .append('|').append(push.lastChannelAt)
                .append('|').append(push.iosOnline)
                .append('|').append(backup.fetched)
                .append('|').append(backup.known)
                .append('|').append(backup.count)
                .append('|').append(backup.bytes)
                .append('|').append(backup.updatedAt)
                .append('|').append(backup.queue)
                .append('|').append(backup.target)
                .append('|').append(screenOn)
                .append('|').append(screenLocked)
                .append('|').append(channel)
                .append('|').append(networkLine)
                .append('|').append(lanIp)
                .append('|').append(lanClient)
                .append('|').append(batteryPct)
                .append('|').append(batteryCharging)
                .append('|').append(diagExpanded)
                .append('|').append(UpdateChecker.hasUpdate())
                .append('|').append(UpdateChecker.statusText());
        return sig.toString();
    }

    /** Re-read state; rebuild only on change, else tick labels. */
    private void refresh() {
        collect();
        if (pairingInputFocused && !adb.paired
                && adbMessage.equals(shownAdbMessage)
                && content.getChildCount() > 0) {
            // Typing the pairing code: do not recreate the
            // field under the user's fingers for unrelated
            // state flips. The deferred rebuild lands on blur,
            // on submit, or when the ADB result line changes.
            for (Runnable ticker : tickers) ticker.run();
            return;
        }
        if (!signature().equals(shownSignature)
                || content.getChildCount() == 0) {
            rebuildPage();
        } else {
            for (Runnable ticker : tickers) ticker.run();
        }
    }

    private void rebuild() {
        collect();
        rebuildPage();
    }

    private void rebuildPage() {
        shownSignature = signature();
        shownAdbMessage = adbMessage;
        // The rebuilt page's field (if any) starts unfocused;
        // a stale true here would defer rebuilds forever.
        pairingInputFocused = false;
        int scrollY = scrollView == null ? 0 : scrollView.getScrollY();
        tickers.clear();
        content.removeAllViews();
        content.addView(page(), new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        if (scrollY > 0 && scrollView != null) {
            ScrollView target = scrollView;
            target.post(() -> target.scrollTo(0, scrollY));
        }
        for (Runnable ticker : tickers) ticker.run();
    }

    // --- page ---------------------------------------------------------------

    private View page() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setClipChildren(false);
        int pad = Ui.dp(this, 20);
        root.setPadding(pad, Ui.dp(this, 18), pad, Ui.dp(this, 28));

        LinearLayout header = row();
        TextView title = Ui.title(this, "YANG");
        title.setTextSize(26);
        header.addView(title, weight());
        View pill = headerPill();
        if (pill != null) header.addView(pill);
        root.addView(header);

        root.addView(statusCard(), cardParams(16));
        root.addView(adbCard(), cardParams(12));
        root.addView(backupCard(), cardParams(12));
        View manual = manualCard();
        if (manual != null) root.addView(manual, cardParams(12));
        root.addView(overlayCard(), cardParams(12));
        root.addView(diagnosticsCard(), cardParams(12));
        if (firstBuild) {
            firstBuild = false;
            for (int i = 0; i < root.getChildCount(); i++) {
                View child = root.getChildAt(i);
                child.setAlpha(0f);
                child.setTranslationY(Ui.dp(this, 30));
                child.setScaleX(0.96f);
                child.setScaleY(0.96f);
                child.animate().alpha(1f).translationY(0)
                        .scaleX(1f).scaleY(1f)
                        .setDuration(600)
                        .setInterpolator(new android.view.animation
                                .DecelerateInterpolator(1.6f))
                        .setStartDelay(i * 90L).start();
            }
        }

        String updateStatus = UpdateChecker.statusText();
        TextView version = Ui.sub(this, "版本 "
                + UpdateChecker.versionName(this)
                + (updateStatus.isEmpty()
                        ? " · 检查更新" : " · " + updateStatus));
        version.setGravity(Gravity.CENTER);
        if (UpdateChecker.hasUpdate()) {
            version.setTextColor(Ui.accent(this));
        }
        version.setPadding(0, Ui.dp(this, 20), 0, Ui.dp(this, 4));
        version.setClickable(true);
        version.setOnClickListener(
                v -> UpdateChecker.check(this, false));
        root.addView(version, wrap());

        scrollView = new ScrollView(this);
        scrollView.setFillViewport(true);
        scrollView.setClipChildren(false);
        scrollView.addView(root);
        return scrollView;
    }

    /** Title-row state: 正在被控 / 待设置 / 待命. */
    private View headerPill() {
        boolean active = control.active();
        // Either live channel counts: relay (投屏） or the
        // agent command channel (WS healthy; HTTP poll is the
        // fallback while WS reconnects).
        boolean connected = paired && (control.relayOnline
                || control.agentWsHealthy);
        boolean needsSetup = !connected || !adb.paired;
        // Normal connected state is not repeated here; the
        // pill only appears for active / abnormal states.
        if (connected && !active && adb.paired) return null;
        String text = active ? "正在被控"
                : connected ? "已连接"
                : !paired ? (tokenExpired ? "配对已失效" : "未配对")
                : "重连中";
        TextView pill = Ui.title(this, text);
        pill.setTextSize(13);
        pill.setTextColor(active || needsSetup
                ? Ui.accent(this) : Ui.muted(this));
        pill.setPadding(Ui.dp(this, 12), Ui.dp(this, 6),
                Ui.dp(this, 12), Ui.dp(this, 6));
        pill.setBackground(active
                ? Ui.alertSurface(this, 999f, true)
                : Ui.glass(this, 999f));
        return pill;
    }

    // --- 状态 ---------------------------------------------------------------

    /**
     * 状态卡 (5.3 精简): normal state is silent. Only
     * exceptions get a red row/chip; the two merged info
     * lines （网络+速率 / 通知同步+推送模式） stay as quiet
     * neutral rows so the freed space shows live state
     * instead of repeated green dots.
     */
    private View statusCard() {
        LinearLayout card = card();
        if (control.active()) {
            card.setBackground(Ui.alertSurface(this, 20f, true));
        }
        boolean connected = paired && (control.relayOnline
                || control.agentWsHealthy);
        card.addView(hero(connected));

        // --- exceptions only ---
        if (!paired) {
            card.addView(divider());
            card.addView(pairingRow());
        } else if (!connected) {
            card.addView(divider());
            String line = !control.agentChannelReason.isEmpty()
                    ? control.agentChannelReason
                    : control.agentWsHealthy
                            ? "指令已连接，投屏重连中"
                            : control.relayOnline
                                    ? "投屏已连接，指令重连中"
                                    : "未连接，正在重连";
            card.addView(alertRow("连接", line));
        }
        if (control.active()) {
            card.addView(divider());
            card.addView(alertRow("被控状态",
                    "正在被控 · " + channel));
        }
        View missing = missingPermissionChips();
        if (missing != null) {
            card.addView(divider());
            card.addView(missing);
        }
        if (accessibilityDisconnected) {
            card.addView(divider());
            card.addView(alertRow("无障碍", "已开启未连接"));
        }

        // --- merged info lines (neutral, red only if bad) ---
        card.addView(divider());
        card.addView(networkRateRow());
        card.addView(divider());
        card.addView(notifyRow());
        card.addView(divider());
        card.addView(deviceRow());
        fetchStatus();
        return card;
    }

    /** Red exception row: the only kind of status row that
     *  still carries a coloured dot. */
    private View alertRow(String label, String value) {
        LinearLayout row = row();
        row.setPadding(0, Ui.dp(this, 11), 0, Ui.dp(this, 11));
        row.addView(dot(false));
        TextView name = Ui.title(this, label);
        name.setTextSize(15);
        name.setPadding(Ui.dp(this, 10), 0, 0, 0);
        row.addView(name, weight());
        TextView state = Ui.sub(this, value);
        state.setTextSize(13);
        state.setTextColor(0xFFE5484D);
        row.addView(state);
        return row;
    }

    /** Quiet info row: neutral hollow dot when normal. */
    private View infoRow(String label, boolean abnormal,
                         String value) {
        LinearLayout row = row();
        row.setPadding(0, Ui.dp(this, 11), 0, Ui.dp(this, 11));
        row.addView(abnormal ? dot(false) : neutralDot());
        TextView name = Ui.title(this, label);
        name.setTextSize(15);
        name.setPadding(Ui.dp(this, 10), 0, 0, 0);
        row.addView(name, weight());
        TextView state = Ui.sub(this, value);
        state.setTextSize(13);
        if (abnormal) state.setTextColor(0xFFE5484D);
        row.addView(state);
        return row;
    }

    private View neutralDot() {
        View dot = new View(this);
        int size = Ui.dp(this, 8);
        dot.setLayoutParams(
                new LinearLayout.LayoutParams(size, size));
        GradientDrawable shape = new GradientDrawable();
        shape.setShape(GradientDrawable.OVAL);
        shape.setColor(0x00000000);
        shape.setStroke(Math.max(1, Ui.dp(this, 1)),
                Ui.withAlpha(Ui.muted(this), 0x80));
        dot.setBackground(shape);
        return dot;
    }

    /** 网络 + 速率 merged into one live line. */
    private View networkRateRow() {
        LinearLayout row = row();
        row.setPadding(0, Ui.dp(this, 11), 0, Ui.dp(this, 11));
        boolean online = networkOnline();
        row.addView(online ? neutralDot() : dot(false));
        TextView name = Ui.title(this, "网络");
        name.setTextSize(15);
        name.setPadding(Ui.dp(this, 10), 0, 0, 0);
        row.addView(name, weight());
        TextView state = Ui.sub(this, networkLine);
        state.setTextSize(13);
        if (!online) state.setTextColor(0xFFE5484D);
        row.addView(state);
        if (lastTrafficAt == 0) {
            lastRx = TrafficStats.getTotalRxBytes();
            lastTx = TrafficStats.getTotalTxBytes();
            lastTrafficAt = System.currentTimeMillis();
        }
        tickers.add(() -> {
            long now = System.currentTimeMillis();
            long rx = TrafficStats.getTotalRxBytes();
            long tx = TrafficStats.getTotalTxBytes();
            long dt = Math.max(1, now - lastTrafficAt);
            long down = rx < 0 || lastRx < 0 ? 0
                    : Math.max(0, (rx - lastRx) * 1000 / dt);
            long up = tx < 0 || lastTx < 0 ? 0
                    : Math.max(0, (tx - lastTx) * 1000 / dt);
            lastRx = rx; lastTx = tx; lastTrafficAt = now;
            state.setText(networkLine + " · ↓ "
                    + formatBytes(down) + "/s ↑ "
                    + formatBytes(up) + "/s");
        });
        return row;
    }

    /** 通知同步 + 推送模式 merged into one line. */
    private View notifyRow() {
        String mode = pushModeLabel();
        String value;
        boolean abnormal;
        if (!paired) {
            value = tokenExpired ? "配对已失效" : "未配对";
            abnormal = true;
        } else if (!notifyEnabled) {
            value = "已暂停（云端关闭）";
            abnormal = true;
        } else if (!listener) {
            value = "未开启通知使用权";
            abnormal = true;
        } else if (listenerDisconnected) {
            value = "已开启未连接，正在重连";
            abnormal = true;
        } else if (pendingPushes > 0) {
            value = "待发送 " + pendingPushes + " 条 · " + mode;
            abnormal = true;
        } else {
            value = "同步正常 · " + mode;
            abnormal = false;
        }
        return infoRow("通知", abnormal, value);
    }

    private String pushModeLabel() {
        String mode = !push.androidRule.isEmpty()
                ? push.androidRule : push.configuredMode;
        if ("off".equals(mode)
                || "off".equals(push.lastChannel)) return "已关闭";
        if ("auto".equals(mode)) return "自动推送";
        if ("yang".equals(mode)
                || "yang".equals(push.lastChannel)) return "仅软件";
        if ("bark".equals(mode)
                || "bark".equals(push.lastChannel)) return "Bark";
        return "以服务器为准";
    }

    /** Freed space shows other live state: battery / screen /
     *  channel, one quiet line. */
    private View deviceRow() {
        StringBuilder value = new StringBuilder();
        if (batteryPct >= 0) {
            value.append("电量 ").append(batteryPct).append('%');
            if (batteryCharging) value.append(" 充电中");
            value.append(" · ");
        }
        value.append(screenOn
                ? (screenLocked ? "亮屏锁屏" : "亮屏")
                : "熄屏可唤醒");
        if (!channel.isEmpty()) {
            value.append(" · ").append(channel);
        }
        boolean low = batteryPct >= 0 && batteryPct <= 15
                && !batteryCharging;
        return infoRow("设备", low, value.toString());
    }

    /** 备份单独成卡 (with target / queue / last time). */
    private View backupCard() {
        LinearLayout card = card();
        String value;
        String detail = "";
        if (!paired) {
            value = tokenExpired ? "配对已失效" : "未配对";
        } else if (!backup.fetched) {
            value = "检测中";
        } else if (!backup.known) {
            value = "待服务器返回";
        } else if (backup.count == 0) {
            value = "暂无备份";
            detail = backup.target;
        } else {
            value = "已备份 " + backup.count + " 项 · "
                    + formatBytes(backup.bytes);
            StringBuilder d = new StringBuilder(backup.target);
            if (backup.queue > 0) {
                d.append(" · 队列 ").append(backup.queue);
            }
            if (backup.updatedAt > 0) {
                long mins = Math.max(0,
                        System.currentTimeMillis() / 1000
                                - backup.updatedAt) / 60;
                d.append(mins < 1 ? " · 刚刚"
                        : mins < 60 ? " · " + mins + " 分钟前"
                        : mins < 1440
                                ? " · " + (mins / 60) + " 小时前"
                                : " · " + (mins / 1440) + " 天前");
            }
            detail = d.toString();
        }
        card.addView(cardTitle("备份", value));
        if (!detail.isEmpty()) {
            TextView sub = Ui.sub(this, detail);
            sub.setTextSize(12);
            sub.setPadding(0, Ui.dp(this, 6), 0, Ui.dp(this, 2));
            card.addView(sub);
        }
        return card;
    }

    /** 首页动态环形/液态玻璃球 + 一两行实时状态。 */
    private View hero(boolean connected) {
        LinearLayout block = new LinearLayout(this);
        block.setOrientation(LinearLayout.VERTICAL);
        block.setGravity(Gravity.CENTER_HORIZONTAL);
        OrbView orb = new OrbView(this);
        boolean needsSetup = !paired || !adb.paired;
        orb.setMode(control.active() ? OrbView.MODE_ACTIVE
                : connected && !needsSetup
                        ? OrbView.MODE_CONNECTED
                        : needsSetup ? OrbView.MODE_SETUP
                        : OrbView.MODE_OFFLINE);
        int size = Ui.dp(this, 216);
        LinearLayout.LayoutParams orbParams =
                new LinearLayout.LayoutParams(size, size);
        orbParams.gravity = Gravity.CENTER_HORIZONTAL;
        block.addView(orb, orbParams);
        String headline = control.active() ? "正在被控"
                : !paired ? (tokenExpired ? "配对已失效" : "未配对")
                : connected ? "已连接 · 待命" : "重连中";
        TextView title = Ui.title(this, headline);
        title.setTextSize(21);
        title.setGravity(Gravity.CENTER);
        block.addView(title, wrap());
        // One quiet line; granted permissions are silent.
        String sub = (granting ? "正在自动授予权限…"
                : lanIp.isEmpty() ? "流量中继 · 非局域网可控"
                        : "局域网 " + lanIp);
        TextView subView = Ui.sub(this, sub);
        subView.setTextSize(12);
        subView.setGravity(Gravity.CENTER);
        subView.setPadding(0, Ui.dp(this, 4), 0, Ui.dp(this, 12));
        block.addView(subView, wrap());
        return block;
    }

    /** Only missing permissions appear (red chips, tap to
     *  fix); granted ones are never listed. Manual Honor
     *  items keep their own card below. Null when all good. */
    private View missingPermissionChips() {
        String[] names = {"通知使用权", "无障碍", "悬浮窗", "电池",
                "安装", "修改设置", "电话短信", "位置", "相机",
                "麦克风", "通知栏"};
        int[] targets = {
                Controlled.PERM_LISTENER,
                Controlled.PERM_ACCESSIBILITY,
                Controlled.PERM_OVERLAY,
                Controlled.PERM_BATTERY,
                Controlled.PERM_INSTALL,
                Controlled.PERM_WRITE_SETTINGS,
                Controlled.PERM_APP_DETAILS,
                Controlled.PERM_APP_DETAILS,
                Controlled.PERM_APP_DETAILS,
                Controlled.PERM_APP_DETAILS,
                Controlled.PERM_NOTIFICATION};
        java.util.List<Integer> missing = new ArrayList<>();
        for (int i = 0; i < names.length; i++) {
            if (!permissions[i]) missing.add(i);
        }
        if (missing.isEmpty()) return null;
        LinearLayout block = new LinearLayout(this);
        block.setOrientation(LinearLayout.VERTICAL);
        block.setPadding(0, Ui.dp(this, 10), 0, Ui.dp(this, 10));
        TextView label = Ui.sub(this,
                "待开启权限（点按处理）");
        label.setTextSize(12);
        label.setTextColor(0xFFE5484D);
        block.addView(label);
        // Chips wrap three per row.
        for (int r = 0; r < missing.size(); r += 3) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams rowParams = wrap();
            rowParams.topMargin = Ui.dp(this, 8);
            for (int c = 0; c < 3; c++) {
                if (r + c >= missing.size()) {
                    row.addView(new View(this),
                            new LinearLayout.LayoutParams(0, 1, 1f));
                    continue;
                }
                int i = missing.get(r + c);
                TextView chip = Ui.sub(this, "● " + names[i]);
                chip.setTextSize(13);
                chip.setTextColor(0xFFE5484D);
                chip.setGravity(Gravity.CENTER);
                chip.setPadding(Ui.dp(this, 6), Ui.dp(this, 9),
                        Ui.dp(this, 6), Ui.dp(this, 9));
                GradientDrawable bg = new GradientDrawable();
                bg.setCornerRadius(Ui.dp(this, 999));
                bg.setColor(Ui.dark(this) ? 0x33E5484D
                        : 0x1AE5484D);
                bg.setStroke(Math.max(1, Ui.dp(this, 1)),
                        0x66E5484D);
                chip.setBackground(bg);
                chip.setClickable(true);
                final int target = targets[i];
                chip.setOnClickListener(v -> {
                    press(v);
                    forceCollect = true;
                    if (adb.paired && adb.enabled) {
                        try {
                            Controlled.autoGrantPermissions(
                                    this, this::refresh);
                        } catch (Throwable ignored) {
                        }
                    } else {
                        try {
                            Controlled.openPermission(this, target);
                        } catch (Throwable ignored) {
                        }
                    }
                    refresh();
                });
                LinearLayout.LayoutParams chipParams =
                        new LinearLayout.LayoutParams(0,
                                ViewGroup.LayoutParams.WRAP_CONTENT,
                                1f);
                if (c > 0) chipParams.leftMargin = Ui.dp(this, 8);
                row.addView(chip, chipParams);
            }
            block.addView(row, rowParams);
        }
        return block;
    }

    private View diagnosticsCard() {
        LinearLayout card = card();
        LinearLayout row = row();
        row.setPadding(0, Ui.dp(this, 11), 0, Ui.dp(this, 11));
        TextView name = Ui.title(this, "诊断");
        name.setTextSize(15);
        row.addView(name, weight());
        TextView state = Ui.sub(this,
                diagExpanded ? "收起" : "通道/唤醒/权限/码率");
        state.setTextSize(12);
        row.addView(state);
        card.addView(row);
        card.setClickable(true);
        card.setOnClickListener(v -> {
            press(v);
            diagExpanded = !diagExpanded;
            rebuild();
        });
        if (diagExpanded) {
            String text;
            try {
                text = Controlled.diagnosticsText(this);
            } catch (Throwable e) {
                text = "诊断读取失败";
            }
            final String diagText = text;
            TextView body = Ui.sub(this, diagText);
            body.setTextSize(12);
            body.setLineSpacing(0, 1.25f);
            body.setPadding(0, Ui.dp(this, 4), 0, Ui.dp(this, 8));
            card.addView(body);
            TextView copy = button("复制诊断", false);
            copy.setOnClickListener(v -> {
                press(v);
                try {
                    android.content.ClipboardManager clipboard =
                            (android.content.ClipboardManager)
                                    getSystemService(
                                            CLIPBOARD_SERVICE);
                    clipboard.setPrimaryClip(
                            android.content.ClipData
                                    .newPlainText("YANG 诊断", diagText));
                } catch (Throwable ignored) {
                }
            });
            card.addView(copy, wrap());
        }
        return card;
    }

    private void press(View view) {
        view.animate().scaleX(0.92f).scaleY(0.92f)
                .setDuration(110).withEndAction(() -> view.animate()
                        .scaleX(1f).scaleY(1f)
                        .setDuration(220)
                        .setInterpolator(new android.view.animation
                                .OvershootInterpolator(2.2f))
                        .start()).start();
    }

    private static String formatBytes(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) {
            return String.format(Locale.ROOT, "%.1f KB",
                    bytes / 1024.0);
        }
        if (bytes < 1024L * 1024 * 1024) {
            return String.format(Locale.ROOT, "%.1f MB",
                    bytes / 1048576.0);
        }
        return String.format(Locale.ROOT, "%.2f GB",
                bytes / 1073741824.0);
    }

    private View overlayCard() {
        LinearLayout card = card();
        boolean on = false;
        try {
            on = Controlled.overlayEnabled(this);
        } catch (Throwable ignored) {
        }
        LinearLayout row = row();
        row.setPadding(0, Ui.dp(this, 11), 0, Ui.dp(this, 11));
        TextView name = Ui.title(this, "被控悬浮窗");
        name.setTextSize(15);
        row.addView(name, weight());
        TextView state = Ui.sub(this, on ? "已开启" : "已关闭");
        state.setTextSize(13);
        if (on) state.setTextColor(Ui.accent(this));
        row.addView(state);
        card.addView(row);
        card.setClickable(true);
        final boolean next = !on;
        card.setOnClickListener(v -> {
            try {
                Controlled.setOverlayEnabled(this, next);
            } catch (Throwable ignored) {
            }
            rebuild();
        });
        return card;
    }

    private long lastRx, lastTx, lastTrafficAt;
    private boolean networkOnline() {
        return !"未连接".equals(networkLine);
    }

    /** ConnectivityManager IPC; called once per collect()
     *  (5.2) instead of 2-3x per page build. */
    private String readNetworkLine() {
        try {
            ConnectivityManager manager = (ConnectivityManager)
                    getSystemService(Context.CONNECTIVITY_SERVICE);
            if (manager == null) return "未连接";
            NetworkCapabilities caps = manager
                    .getNetworkCapabilities(manager.getActiveNetwork());
            if (caps == null) return "未连接";
            if (caps.hasTransport(
                    NetworkCapabilities.TRANSPORT_WIFI)) {
                return "Wi-Fi";
            }
            if (caps.hasTransport(
                    NetworkCapabilities.TRANSPORT_CELLULAR)) {
                return "移动数据";
            }
            return "已连接";
        } catch (Throwable e) {
            return "未连接";
        }
    }

    /** Read-only 推送模式 / 备份 status, 30s cache. No server
     *  cpu/memory/disk line on this page anymore. */
    private void fetchStatus() {
        long now = System.currentTimeMillis();
        if (now - statusFetchedAt < 30000) return;
        statusFetchedAt = now;
        new Thread(() -> {
            try {
                java.net.HttpURLConnection conn =
                        (java.net.HttpURLConnection) new java.net.URL(
                                "https://113.44.75.227/api/capsule")
                                .openConnection();
                conn.setConnectTimeout(5000);
                conn.setReadTimeout(5000);
                if (conn.getResponseCode() == 200) {
                    StringBuilder body = new StringBuilder();
                    try (java.io.InputStream in =
                            conn.getInputStream()) {
                        byte[] buf = new byte[8192];
                        int n;
                        while ((n = in.read(buf)) > 0
                                && body.length() < 262144) {
                            body.append(new String(buf, 0, n,
                                    java.nio.charset
                                            .StandardCharsets.UTF_8));
                        }
                    }
                    org.json.JSONObject capsule =
                            new org.json.JSONObject(body.toString());
                    // Push mode, when the capsule carries it.
                    Controlled.noteServerPushMode(this,
                            capsule.optString("notifications_mode",
                                    capsule.optString("push_mode", "")),
                            capsule.has("ios_online")
                                    ? capsule.optBoolean("ios_online")
                                    : null);
                }
            } catch (Throwable ignored) {
            }
            try {
                Controlled.fetchServerPushMode(this);
            } catch (Throwable ignored) {
            }
            Controlled.BackupStatus fetchedBackup = backup;
            try {
                fetchedBackup = Controlled.fetchBackupStatus(this);
            } catch (Throwable ignored) {
            }
            final Controlled.BackupStatus resultBackup =
                    fetchedBackup;
            handler.post(() -> {
                boolean changed = resultBackup != backup;
                backup = resultBackup;
                if (changed) rebuild();
            });
        }).start();
    }

    private View statusRow(String label, boolean on, String value) {
        LinearLayout row = row();
        row.setPadding(0, Ui.dp(this, 11), 0, Ui.dp(this, 11));
        row.addView(on ? neutralDot() : dot(false));
        TextView name = Ui.title(this, label);
        name.setTextSize(15);
        name.setPadding(Ui.dp(this, 10), 0, 0, 0);
        row.addView(name, weight());
        TextView state = Ui.sub(this, value);
        state.setTextSize(13);
        if (on) state.setTextColor(Ui.accent(this));
        row.addView(state);
        return row;
    }

    /** 配对 row: state, inline request/cancel, result line. */
    private View pairingRow() {
        LinearLayout block = new LinearLayout(this);
        block.setOrientation(LinearLayout.VERTICAL);
        LinearLayout row = row();
        row.setPadding(0, Ui.dp(this, 11), 0, Ui.dp(this, 11));
        row.addView(paired ? neutralDot() : dot(false));
        TextView name = Ui.title(this, "配对");
        name.setTextSize(15);
        name.setPadding(Ui.dp(this, 10), 0, 0, 0);
        row.addView(name, weight());
        if (paired) {
            TextView state = Ui.sub(this, "已配对");
            state.setTextSize(13);
            state.setTextColor(Ui.accent(this));
            row.addView(state);
        } else {
            TextView action = button(
                    pairWaiting ? "取消"
                            : tokenExpired ? "重新配对" : "请求配对",
                    true);
            action.setOnClickListener(v -> {
                try {
                    Controlled.requestPairing(this, this::refresh);
                } catch (Throwable ignored) {
                }
                refresh();
            });
            row.addView(action);
        }
        block.addView(row);
        // A 配对成功 from before the token expired must not
        // sit under the re-pair row looking current.
        String shownPairMessage = tokenExpired
                && "配对成功".equals(pairMessage)
                ? "配对已失效，请重新配对" : pairMessage;
        if (!paired && !shownPairMessage.isEmpty()) {
            TextView message = Ui.sub(this, shownPairMessage);
            message.setTextSize(12);
            message.setPadding(Ui.dp(this, 18), 0, 0, Ui.dp(this, 10));
            block.addView(message);
        }
        return block;
    }

    // --- ADB ----------------------------------------------------------------
    // The one setup step: pair ADB once, everything else
    // grants itself silently. Pairing code goes in the
    // notification bar; the inline field below only appears
    // while notifications are not granted yet (fresh install),
    // so the flow never needs a permission popup.

    private View adbCard() {
        LinearLayout card = card();
        card.addView(cardTitle("ADB", adbHeadline()));
        boolean notificationGranted = permissions[10];
        if (!adb.paired && !notificationGranted) {
            // Notification permission is a hard prerequisite:
            // without it the pairing code cannot surface in
            // the notification bar. Guide this one step first.
            TextView hint = Ui.sub(this,
                    "先开启通知权限，才能在通知栏输入 ADB 配对码");
            hint.setTextSize(12);
            hint.setPadding(0, Ui.dp(this, 6), 0, Ui.dp(this, 2));
            card.addView(hint);
            card.addView(statusRow("通知权限", false, "必须开启"));
            LinearLayout buttons = new LinearLayout(this);
            buttons.setOrientation(LinearLayout.HORIZONTAL);
            TextView open = button("开启通知权限", true);
            open.setOnClickListener(v -> {
                try {
                    Controlled.openPermission(this,
                            Controlled.PERM_NOTIFICATION);
                } catch (Throwable ignored) {
                }
            });
            buttons.addView(open, buttonParams(false));
            LinearLayout.LayoutParams params = wrap();
            params.topMargin = Ui.dp(this, 10);
            card.addView(buttons, params);
            card.addView(inlinePairing());
            return card;
        }
        if (!adbMessage.isEmpty() && !adb.connected) {
            TextView message = Ui.sub(this, adbMessage);
            message.setTextSize(12);
            message.setPadding(0, Ui.dp(this, 6), 0, Ui.dp(this, 2));
            card.addView(message);
        }
        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        if (!adb.wirelessDebuggingOn) {
            TextView open = button("打开无线调试", true);
            open.setOnClickListener(v -> {
                try {
                    Controlled.openWirelessDebugging(this);
                } catch (Throwable ignored) {
                }
            });
            buttons.addView(open, buttonParams(false));
        } else if (!adb.paired) {
            TextView pair = button("通知栏配对", true);
            pair.setOnClickListener(v -> {
                try {
                    Controlled.startAdbPairing(this);
                } catch (Throwable ignored) {
                }
                refresh();
            });
            buttons.addView(pair, buttonParams(false));
        } else if (!adb.connected) {
            TextView reconnect = button(
                    adb.connecting ? "连接中…" : "重新连接", true);
            reconnect.setClickable(!adb.connecting);
            reconnect.setOnClickListener(v -> {
                try {
                    Controlled.reconnectAdb(this, this::refresh);
                } catch (Throwable ignored) {
                }
                refresh();
            });
            buttons.addView(reconnect, buttonParams(false));
            TextView repair = button("重新配对", false);
            repair.setOnClickListener(v -> {
                try {
                    Controlled.startAdbPairing(this);
                } catch (Throwable ignored) {
                }
                refresh();
            });
            buttons.addView(repair, buttonParams(true));
        }
        if (adb.paired) {
            TextView grant = button(granting
                    ? "正在一键授权…" : "一键授权全部权限", false);
            grant.setClickable(!granting);
            grant.setOnClickListener(v -> {
                press(v);
                try {
                    Controlled.autoGrantPermissions(
                            this, this::refresh);
                } catch (Throwable ignored) {
                }
                refresh();
            });
            buttons.addView(grant, buttonParams(
                    buttons.getChildCount() > 0));
        }
        if (buttons.getChildCount() > 0) {
            LinearLayout.LayoutParams params = wrap();
            params.topMargin = Ui.dp(this, 10);
            card.addView(buttons, params);
        }
        if (!adb.paired) {
            TextView steps = Ui.sub(this,
                    "① 打开无线调试  ② 点使用配对码配对  "
                            + "③ 输入 6 位码，之后无障碍等权限自动授予");
            steps.setTextSize(11);
            steps.setPadding(Ui.dp(this, 2), Ui.dp(this, 8), 0, 0);
            card.addView(steps);
        }
        if (!grantSummary.isEmpty()) {
            TextView summary = Ui.sub(this, grantSummary);
            summary.setTextSize(11);
            summary.setPadding(Ui.dp(this, 2), Ui.dp(this, 6), 0, 0);
            card.addView(summary);
        }
        return card;
    }

    /** Fresh-install fallback: type the wireless-debugging
     *  pairing code here (the notification cannot surface
     *  before POST_NOTIFICATIONS is granted, and granting it
     *  needs ADB — this breaks the circle without a popup). */
    private View inlinePairing() {
        LinearLayout block = new LinearLayout(this);
        block.setOrientation(LinearLayout.VERTICAL);
        TextView hint = Ui.sub(this,
                "在无线调试里点「使用配对码配对设备」，把 6 位配对码填这里");
        hint.setTextSize(12);
        hint.setPadding(Ui.dp(this, 18), Ui.dp(this, 4), 0, 0);
        block.addView(hint);
        LinearLayout row = row();
        EditText input = new EditText(this);
        input.setText(typedCode);
        input.setSelection(typedCode.length());
        input.setHint("6 位配对码");
        input.setTextSize(15);
        input.setTextColor(Ui.ink(this));
        input.setHintTextColor(Ui.muted(this));
        input.setInputType(InputType.TYPE_CLASS_NUMBER);
        input.setFilters(new InputFilter[]{
                new InputFilter.LengthFilter(6)});
        input.setImeOptions(EditorInfo.IME_ACTION_DONE);
        input.setOnFocusChangeListener((v, hasFocus) -> {
            pairingInputFocused = hasFocus;
            if (!hasFocus) handler.post(this::refresh);
        });
        input.setBackground(Ui.glass(this, 12f));
        input.setPadding(Ui.dp(this, 14), Ui.dp(this, 10),
                Ui.dp(this, 14), Ui.dp(this, 10));
        input.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start,
                                          int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start,
                                      int before, int count) {
                typedCode = s.toString();
                if (typedCode.replaceAll("[^0-9]", "")
                        .length() == 6) {
                    // 输满 6 位自动配对，不用再点按钮。
                    input.post(() -> {
                        View pairButton = (View) input.getTag();
                        if (pairButton != null) {
                            pairButton.performClick();
                        }
                    });
                }
            }

            @Override
            public void afterTextChanged(Editable s) {
            }
        });
        row.addView(input, weight());
        TextView pair = button("配对", true);
        input.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                pair.performClick();
                return true;
            }
            return false;
        });
        LinearLayout.LayoutParams pairParams =
                new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
        pairParams.leftMargin = Ui.dp(this, 8);
        pair.setOnClickListener(v -> {
            String code = typedCode.replaceAll("[^0-9]", "");
            if (code.length() != 6) {
                // Never a dead tap: say what is wrong inline,
                // in place, keeping focus and keyboard.
                codeError = "配对码是 6 位数字";
                if (pairingErrorView != null) {
                    pairingErrorView.setText(codeError);
                    pairingErrorView.setVisibility(View.VISIBLE);
                }
                return;
            }
            codeError = "";
            pairingInputFocused = false;
            try {
                Controlled.pairAdbWithCode(this, code);
            } catch (Throwable ignored) {
            }
            refresh();
        });
        input.setTag(pair);
        row.addView(pair, pairParams);
        input.post(() -> {
            input.requestFocus();
            try {
                android.view.inputmethod.InputMethodManager imm =
                        (android.view.inputmethod
                                .InputMethodManager)
                                getSystemService(
                                        INPUT_METHOD_SERVICE);
                if (imm != null) {
                    imm.showSoftInput(input,
                            android.view.inputmethod
                                    .InputMethodManager
                                    .SHOW_IMPLICIT);
                }
            } catch (Throwable ignored) {
            }
        });
        LinearLayout.LayoutParams rowParams = wrap();
        rowParams.topMargin = Ui.dp(this, 10);
        block.addView(row, rowParams);
        pairingErrorView = Ui.sub(this, codeError);
        pairingErrorView.setTextSize(12);
        pairingErrorView.setTextColor(Ui.accent(this));
        pairingErrorView.setPadding(
                Ui.dp(this, 18), Ui.dp(this, 6), 0, 0);
        pairingErrorView.setVisibility(codeError.isEmpty()
                ? View.GONE : View.VISIBLE);
        block.addView(pairingErrorView);
        return block;
    }

    private String adbHeadline() {
        if (adb.connecting) return "连接中";
        // Disabled wins over a still-open shell socket: the
        // mode is off even if the connection has not dropped.
        if (adb.paired && !adb.enabled) return "已关闭";
        if (adb.connected) return "已连接";
        if (!adb.wirelessDebuggingOn) return "无线调试未开";
        if (!adb.paired) return "未配对";
        return "已配对未连接";
    }

    // --- 权限 ---------------------------------------------------------------
    // Read-only results. ADB grants everything it can silently;
    // the three Honor manual rows at the bottom only show their
    // state here and jump to their system page when tapped.

    /** Only what ADB cannot grant: Honor manual switches.
     *  Everything ADB can grant is granted silently in the
     *  background and never shown here. Card disappears once
     *  every manual item has been visited. */
    private View manualCard() {
        String[] names = {"自启动", "后台弹出界面", "风控解除"};
        int[] targets = {Controlled.PERM_AUTOSTART,
                Controlled.PERM_BACKGROUND_POPUP,
                Controlled.PERM_RISK_CONTROL};
        boolean[] done = {permissions[11], permissions[12],
                permissions[13]};
        String[] hints = {"荣耀管家 · 自启动管理",
                "荣耀管家 · 权限管理",
                "系统管家 → 病毒查杀 → 已管控风险应用，打开四个开关"};
        boolean anyLeft = false;
        for (boolean d : done) if (!d) anyLeft = true;
        if (!anyLeft) return null;
        LinearLayout card = card();
        card.addView(cardTitle("需手动开启", ""));
        boolean first = true;
        for (int i = 0; i < names.length; i++) {
            if (done[i]) continue;
            if (!first) card.addView(divider());
            first = false;
            LinearLayout row = row();
            row.setPadding(0, Ui.dp(this, 11), 0, Ui.dp(this, 11));
            row.addView(dot(false));
            LinearLayout texts = new LinearLayout(this);
            texts.setOrientation(LinearLayout.VERTICAL);
            texts.setPadding(Ui.dp(this, 10), 0, Ui.dp(this, 8), 0);
            TextView name = Ui.title(this, names[i]);
            name.setTextSize(15);
            texts.addView(name);
            TextView hint = Ui.sub(this, hints[i]);
            hint.setTextSize(11);
            hint.setPadding(0, Ui.dp(this, 2), 0, 0);
            texts.addView(hint);
            row.addView(texts, weight());
            TextView chevron = Ui.sub(this, "›");
            chevron.setTextSize(16);
            row.addView(chevron);
            final int target = targets[i];
            row.setClickable(true);
            row.setOnClickListener(v -> {
                try {
                    Controlled.openPermission(this, target);
                } catch (Throwable ignored) {
                }
                refresh();
            });
            card.addView(row);
        }
        return card;
    }

    // --- building blocks ----------------------------------------------------

    private LinearLayout card() {
        LinearLayout card = Ui.card(this, 20f);
        card.setPadding(Ui.dp(this, 18), Ui.dp(this, 16),
                Ui.dp(this, 18), Ui.dp(this, 12));
        return card;
    }

    private LinearLayout.LayoutParams cardParams(int topMarginDp) {
        LinearLayout.LayoutParams params = wrap();
        params.topMargin = Ui.dp(this, topMarginDp);
        return params;
    }

    private View cardTitle(String title, String right) {
        LinearLayout row = row();
        TextView name = Ui.title(this, title);
        name.setTextSize(15);
        row.addView(name, weight());
        if (right != null && !right.isEmpty()) {
            TextView value = Ui.sub(this, right);
            value.setTextSize(13);
            row.addView(value);
        }
        return row;
    }

    private LinearLayout row() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        return row;
    }

    /** On: soft green fill. Off: hollow ring. */
    private View dot(boolean on) {
        View dot = new View(this);
        int size = Ui.dp(this, 8);
        dot.setLayoutParams(new LinearLayout.LayoutParams(size, size));
        GradientDrawable shape = new GradientDrawable();
        shape.setShape(GradientDrawable.OVAL);
        if (on) {
            shape.setColor(0xFF2FBF71);
        } else {
            shape.setColor(0xFFE5484D);
        }
        dot.setBackground(shape);
        return dot;
    }

    private View divider() {
        View view = new View(this);
        view.setBackgroundColor(Ui.divider(this));
        LinearLayout.LayoutParams params =
                new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        Ui.dp(this, 1));
        params.leftMargin = Ui.dp(this, 18);
        view.setLayoutParams(params);
        return view;
    }

    /** Capsule button (5.3 redesign): primary is the
     *  sky->mint gradient with dark text, secondary is
     *  white glass with a hairline rim; tall touch target,
     *  ripple, no flat ink block. */
    private TextView button(String text, boolean primary) {
        TextView button = Ui.capsule(this, text, primary);
        button.setTextSize(14);
        button.setMinHeight(Ui.dp(this, 52));
        button.setPadding(Ui.dp(this, 18), Ui.dp(this, 14),
                Ui.dp(this, 18), Ui.dp(this, 14));
        return button;
    }

    private LinearLayout.LayoutParams buttonParams(boolean spaced) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        if (spaced) params.leftMargin = Ui.dp(this, 8);
        return params;
    }

    private LinearLayout.LayoutParams wrap() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private LinearLayout.LayoutParams weight() {
        return new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
    }

    // --- formatting / state helpers -----------------------------------------

    private boolean state(java.util.function.BooleanSupplier query) {
        try {
            return query.getAsBoolean();
        } catch (Throwable t) {
            return false;
        }
    }

    private void applyWindowTheme() {
        Window window = getWindow();
        int bg = Ui.bg(this);
        window.setStatusBarColor(bg);
        window.setNavigationBarColor(bg);
        int flags = window.getDecorView().getSystemUiVisibility();
        if (Ui.dark(this)) {
            flags &= ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
            flags &= ~View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
        } else {
            flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
            flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
        }
        window.getDecorView().setSystemUiVisibility(flags);
    }
}
