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
        header.addView(headerPill());
        root.addView(header);

        root.addView(statusCard(), cardParams(16));
        root.addView(adbCard(), cardParams(12));
        View manual = manualCard();
        if (manual != null) root.addView(manual, cardParams(12));
        root.addView(overlayCard(), cardParams(12));
        root.addView(diagnosticsCard(), cardParams(12));
        if (firstBuild) {
            firstBuild = false;
            for (int i = 0; i < root.getChildCount(); i++) {
                View child = root.getChildAt(i);
                child.setAlpha(0f);
                child.setTranslationY(Ui.dp(this, 14));
                child.animate().alpha(1f).translationY(0)
                        .setDuration(420)
                        .setStartDelay(i * 70L).start();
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

    private View statusCard() {
        LinearLayout card = card();
        if (control.active()) {
            card.setBackground(Ui.alertSurface(this, 20f, true));
        }
        boolean connected = paired && (control.relayOnline
                || control.agentWsHealthy);
        card.addView(hero(connected));
        card.addView(permissionDots());
        card.addView(divider());
        String connectionLine;
        if (!paired) {
            connectionLine = tokenExpired
                    ? "配对已失效，请重新配对" : "未配对";
        } else if (control.relayOnline
                && control.agentWsHealthy) {
            connectionLine = "已连接";
        } else if (control.agentWsHealthy) {
            connectionLine = "指令已连接，投屏重连中";
        } else if (control.relayOnline) {
            connectionLine = "投屏已连接，指令重连中";
        } else if (!control.agentChannelReason.isEmpty()) {
            connectionLine = control.agentChannelReason;
        } else {
            connectionLine = "未连接，正在重连";
        }
        card.addView(statusRow("连接", connected,
                connectionLine));
        card.addView(divider());
        card.addView(statusRow("网络", networkOnline(),
                networkLine));
        card.addView(divider());
        card.addView(trafficRow());
        card.addView(divider());
        boolean syncing = listener && !listenerDisconnected
                && paired && notifyEnabled && pendingPushes == 0;
        String notifyLine;
        if (!paired) {
            notifyLine = tokenExpired
                    ? "配对已失效，请重新配对" : "未配对";
        } else if (!notifyEnabled) {
            notifyLine = "已暂停（云端关闭）";
        } else if (!listener) {
            notifyLine = "未开启通知使用权";
        } else if (listenerDisconnected) {
            notifyLine = "已开启未连接，正在重连";
        } else if (pendingPushes > 0) {
            notifyLine = "待发送 " + pendingPushes + " 条";
        } else {
            notifyLine = "正常";
        }
        card.addView(statusRow("通知同步", syncing, notifyLine));
        card.addView(divider());
        card.addView(pushModeRow());
        card.addView(divider());
        card.addView(backupRow());
        card.addView(divider());
        card.addView(statusRow("被控状态", control.active(),
                control.active() ? "正在被控" : "待命"));
        card.addView(divider());
        card.addView(statusRow("控制通道", control.active(),
                channel));
        card.addView(divider());
        card.addView(statusRow("局域网", !lanIp.isEmpty(),
                lanIp.isEmpty() ? "未连 Wi-Fi"
                        : lanIp + ":" + Controlled.lanPort()
                                + " · " + lanClient));
        card.addView(divider());
        card.addView(statusRow("流量远程",
                control.relayOnline,
                control.relayOnline
                        ? (control.relayViewers > 0
                                ? "中继观看中 " + control.relayViewers
                                        + " 人"
                                : "中继在线，非局域网可控")
                        : "中继重连中"));
        card.addView(divider());
        card.addView(statusRow("屏幕", screenOn,
                screenOn ? (screenLocked ? "亮屏 · 锁屏" : "亮屏")
                        : "熄屏 · 远程可唤醒"));
        if (!paired) {
            card.addView(divider());
            card.addView(pairingRow());
        }
        fetchStatus();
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
        int size = Ui.dp(this, 168);
        LinearLayout.LayoutParams orbParams =
                new LinearLayout.LayoutParams(size, size);
        orbParams.gravity = Gravity.CENTER_HORIZONTAL;
        block.addView(orb, orbParams);
        String headline = control.active() ? "正在被控"
                : !paired ? (tokenExpired ? "配对已失效" : "未配对")
                : connected ? "已连接 · 待命" : "重连中";
        TextView title = Ui.title(this, headline);
        title.setTextSize(19);
        title.setGravity(Gravity.CENTER);
        block.addView(title, wrap());
        int granted = 0;
        for (boolean permission : permissions) {
            if (permission) granted++;
        }
        String sub = channel + " · 权限 " + granted + "/"
                + permissions.length
                + (granting ? " · 正在自动授予…" : "")
                + (lanIp.isEmpty() ? " · 流量中继"
                        : " · 局域网 " + lanIp);
        TextView subView = Ui.sub(this, sub);
        subView.setTextSize(12);
        subView.setGravity(Gravity.CENTER);
        subView.setPadding(0, Ui.dp(this, 4), 0, Ui.dp(this, 12));
        block.addView(subView, wrap());
        return block;
    }

    /** 权限红绿圆点：绿=已开，红=未开，点红直达
     *  （可自动授且 ADB 已配对时一键授权，否则直达系统页）。 */
    private View permissionDots() {
        String[] names = {"通知", "无障碍", "悬浮", "电池",
                "安装", "设置", "电话", "位置", "相机", "麦克",
                "通知栏", "自启", "后台", "风控"};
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
                Controlled.PERM_NOTIFICATION,
                Controlled.PERM_AUTOSTART,
                Controlled.PERM_BACKGROUND_POPUP,
                Controlled.PERM_RISK_CONTROL};
        LinearLayout block = new LinearLayout(this);
        block.setOrientation(LinearLayout.VERTICAL);
        block.setPadding(0, Ui.dp(this, 2), 0, Ui.dp(this, 10));
        for (int rowIndex = 0; rowIndex < 2; rowIndex++) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            for (int col = 0; col < 7; col++) {
                int i = rowIndex * 7 + col;
                LinearLayout cell = new LinearLayout(this);
                cell.setOrientation(LinearLayout.VERTICAL);
                cell.setGravity(Gravity.CENTER_HORIZONTAL);
                cell.setPadding(0, Ui.dp(this, 4), 0,
                        Ui.dp(this, 4));
                View dot = dot(permissions[i]);
                LinearLayout.LayoutParams dotParams =
                        new LinearLayout.LayoutParams(
                                Ui.dp(this, 11), Ui.dp(this, 11));
                dotParams.gravity = Gravity.CENTER_HORIZONTAL;
                cell.addView(dot, dotParams);
                TextView label = Ui.sub(this, names[i]);
                label.setTextSize(10);
                label.setGravity(Gravity.CENTER);
                label.setPadding(0, Ui.dp(this, 3), 0, 0);
                cell.addView(label, wrap());
                final int index = i;
                final int target = targets[i];
                cell.setClickable(true);
                cell.setOnClickListener(v -> {
                    press(v);
                    if (permissions[index]) return;
                    boolean manual = index >= 11;
                    if (!manual && adb.paired && adb.enabled) {
                        // ADB 一键授权（含无障碍）。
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
                row.addView(cell, new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            }
            block.addView(row, wrap());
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
        view.animate().scaleX(0.96f).scaleY(0.96f)
                .setDuration(90).withEndAction(() -> view.animate()
                        .scaleX(1f).scaleY(1f)
                        .setDuration(140).start()).start();
    }

    /** 推送模式 (read-only): 自动 / 仅软件 / 仅 Bark as set on
     *  the server / iPhone. When the server does not expose the
     *  configured mode to this phone, the effective channel of
     *  the most recent dispatch is shown instead — never a
     *  guessed mode. No tap target: nothing to edit here. */
    private View pushModeRow() {
        String mode = !push.androidRule.isEmpty()
                ? push.androidRule : push.configuredMode;
        String value;
        String detail;
        boolean on;
        if (!paired) {
            value = tokenExpired ? "配对已失效" : "未配对";
            detail = "";
            on = false;
        } else if ("off".equals(mode)) {
            value = "已关闭";
            detail = "";
            on = false;
        } else if ("auto".equals(mode)) {
            value = "自动";
            detail = "";
            on = true;
        } else if ("yang".equals(mode)) {
            value = "仅软件";
            detail = "";
            on = true;
        } else if ("bark".equals(mode)) {
            value = "仅 Bark";
            detail = "";
            on = true;
        } else if ("bark".equals(push.lastChannel)) {
            value = "Bark";
            detail = "";
            on = true;
        } else if ("yang".equals(push.lastChannel)) {
            value = "软件";
            detail = "";
            on = true;
        } else if ("off".equals(push.lastChannel)) {
            value = "已关闭";
            detail = "";
            on = false;
        } else {
            // Server has not exposed the mode and no dispatch
            // yet: say so instead of guessing 自动.
            value = "以服务器为准";
            detail = "";
            on = notifyEnabled;
        }
        return detailRow("推送模式", on, value, detail);
    }

    /** 备份 (read-only): this phone's album backup on the
     *  server drive — storage target, backed-up count/size,
     *  last backup time and queue. This client uploads no
     *  backup itself, so its local queue is the pending-push
     *  count already shown above; a server-reported queue is
     *  shown when the status answer carries one. */
    private View backupRow() {
        String value;
        String detail;
        boolean on;
        if (!paired) {
            value = tokenExpired ? "配对已失效" : "未配对";
            detail = "";
            on = false;
        } else if (!backup.fetched) {
            value = "检测中";
            detail = "";
            on = false;
        } else if (!backup.known) {
            // No server answer yet (endpoint absent/offline):
            // never claim 正常 without evidence.
            value = "待服务器返回";
            detail = "";
            on = false;
        } else if (backup.count == 0) {
            value = "暂无备份";
            detail = "";
            on = false;
        } else {
            value = "已备份 " + backup.count + " 项 · "
                    + formatBytes(backup.bytes);
            detail = "";
            on = true;
        }
        return detailRow("备份", on, value, detail);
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

    /** Status row with a quiet detail line under it. */
    private View detailRow(String label, boolean on,
                           String value, String detail) {
        LinearLayout block = new LinearLayout(this);
        block.setOrientation(LinearLayout.VERTICAL);
        block.addView(statusRow(label, on, value));
        if (detail != null && !detail.isEmpty()) {
            TextView sub = Ui.sub(this, detail);
            sub.setTextSize(12);
            sub.setPadding(Ui.dp(this, 18), 0, 0, Ui.dp(this, 10));
            block.addView(sub);
        }
        return block;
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
    private View trafficRow() {
        LinearLayout row = row();
        row.setPadding(0, Ui.dp(this, 11), 0, Ui.dp(this, 11));
        row.addView(dot(networkOnline()));
        TextView name = Ui.title(this, "速率");
        name.setTextSize(15);
        name.setPadding(Ui.dp(this, 10), 0, 0, 0);
        row.addView(name, weight());
        TextView state = Ui.sub(this, "↓ 0 B/s  ↑ 0 B/s");
        state.setTextSize(13);
        state.setTextColor(Ui.accent(this));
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
            state.setText("↓ " + formatBytes(down) + "/s  ↑ " + formatBytes(up) + "/s");
        });
        return row;
    }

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
        row.addView(dot(on));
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
        row.addView(dot(paired));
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

    /** Quiet small button, radius 12 (not a big capsule):
     *  primary is ink-filled, secondary blue-green glass. */
    private TextView button(String text, boolean primary) {
        TextView button = new TextView(this);
        button.setText(text);
        button.setTextSize(13);
        button.setTypeface(Typeface.create(
                "sans-serif-medium", Typeface.NORMAL));
        button.setGravity(Gravity.CENTER);
        button.setPadding(Ui.dp(this, 16), Ui.dp(this, 9),
                Ui.dp(this, 16), Ui.dp(this, 9));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(Ui.dp(this, 12));
        if (primary) {
            bg.setColor(Ui.ink(this));
            button.setTextColor(Ui.bg(this));
        } else {
            bg.setColor(Ui.dark(this) ? 0xFF1E2A26 : 0xFFF2F8F4);
            button.setTextColor(Ui.ink(this));
        }
        button.setBackground(bg);
        button.setClickable(true);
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
