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
import android.content.Intent;
import android.content.IntentFilter;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.net.TrafficStats;

import com.yang.controller.controlled.Controlled;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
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
    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            refresh();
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
    /** false = 首页 (status), true = 权限二级页. */
    private boolean showPermissions;
    private String serverLine = "检测中";
    private boolean serverOnline;
    private long serverFetchedAt;
    /** 推送模式 / 备份 read-only lines (server-set, shown only). */
    private Controlled.PushStatus push =
            new Controlled.PushStatus();
    private Controlled.BackupStatus backup =
            new Controlled.BackupStatus();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        applyWindowTheme();
        try {
            Controlled.init(this);
        } catch (Throwable ignored) {
        }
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
        // Quiet update check: only the version row's status.
        UpdateChecker.checkQuietly(this, hasUpdate -> {
            if (!isFinishing() && !isDestroyed()) rebuild();
        });
    }

    @Override
    public void onBackPressed() {
        if (showPermissions) {
            showPermissions = false;
            rebuild();
            return;
        }
        super.onBackPressed();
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
        sig.append(showPermissions).append('|').append(serverLine).append('|').append(paired).append('|').append(tokenExpired)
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
                networkLine()));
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
        if (!paired) {
            card.addView(divider());
            card.addView(pairingRow());
        }
        fetchServer();
        return card;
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
            value = "自动";
            detail = "";
            on = notifyEnabled;
        }
        return detailRow("推送模式", on, value, detail);
    }

    private String iosOnlineSuffix() {
        if (push.iosOnline == 1) return " · iPhone 在线";
        if (push.iosOnline == 0) return " · iPhone 离线";
        return "";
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
            value = "正常";
            detail = "";
            on = false;
        } else if (!backup.known) {
            value = "正常";
            detail = "";
            on = false;
        } else if (backup.count == 0) {
            value = "正常";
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

    private String backupQueueText() {
        if (backup.queue >= 0) {
            return backup.queue == 0 ? "空" : backup.queue + " 项";
        }
        return pendingPushes == 0
                ? "空" : "待发送通知 " + pendingPushes + " 条";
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

    private View backRow() {
        LinearLayout row = row();
        TextView back = Ui.title(this, "‹ 权限");
        back.setTextSize(16);
        back.setPadding(0, Ui.dp(this, 6), Ui.dp(this, 12),
                Ui.dp(this, 6));
        back.setClickable(true);
        back.setOnClickListener(v -> {
            showPermissions = false;
            rebuild();
        });
        row.addView(back);
        return row;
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
        lastRx = TrafficStats.getTotalRxBytes();
        lastTx = TrafficStats.getTotalTxBytes();
        lastTrafficAt = System.currentTimeMillis();
        tickers.add(() -> {
            long now = System.currentTimeMillis();
            long rx = TrafficStats.getTotalRxBytes();
            long tx = TrafficStats.getTotalTxBytes();
            long dt = Math.max(1, now - lastTrafficAt);
            long down = Math.max(0, (rx - lastRx) * 1000 / dt);
            long up = Math.max(0, (tx - lastTx) * 1000 / dt);
            lastRx = rx; lastTx = tx; lastTrafficAt = now;
            state.setText("↓ " + formatBytes(down) + "/s  ↑ " + formatBytes(up) + "/s");
        });
        return row;
    }

    private boolean networkOnline() {
        return !"未连接".equals(networkLine());
    }

    private String networkLine() {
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

    /** Server cpu/memory/disk from /api/capsule plus the
     *  read-only 推送模式 / 备份 status, 30s cache. */
    private void fetchServer() {
        long now = System.currentTimeMillis();
        if (now - serverFetchedAt < 30000) return;
        serverFetchedAt = now;
        new Thread(() -> {
            String line = "离线，正在重试";
            boolean online = false;
            try {
                java.net.HttpURLConnection conn =
                        (java.net.HttpURLConnection) new java.net.URL(
                                "https://113.44.75.227/api/capsule")
                                .openConnection();
                conn.setConnectTimeout(5000);
                conn.setReadTimeout(5000);
                int httpStatus = conn.getResponseCode();
                if (httpStatus != 200) {
                    line = "服务器异常（" + httpStatus + "）";
                    throw new java.io.IOException("http");
                }
                StringBuilder body = new StringBuilder();
                try (java.io.InputStream in = conn.getInputStream()) {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = in.read(buf)) > 0
                            && body.length() < 262144) {
                        body.append(new String(buf, 0, n,
                                java.nio.charset.StandardCharsets.UTF_8));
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
                org.json.JSONObject server =
                        capsule.optJSONObject("server");
                if (server == null
                        || !server.optBoolean("online")) {
                    line = "服务器离线";
                }
                if (server != null && server.optBoolean("online")) {
                    online = true;
                    line = "CPU " + server.optInt("cpu_percent")
                            + "% · 内存 "
                            + server.optInt("memory_used_percent")
                            + "% · 磁盘 "
                            + server.optInt("disk_used_percent") + "%";
                }
            } catch (Throwable failure) {
                if (failure instanceof java.net.UnknownHostException
                        || failure
                                instanceof java.net.ConnectException
                        || failure instanceof java.net
                                .SocketTimeoutException) {
                    line = networkOnline()
                            ? "连不上服务器，正在重试"
                            : "无网络";
                } else if ("离线，正在重试".equals(line)) {
                    line = "检测失败，正在重试";
                }
            }
            // Read-only 推送模式 (settings, when exposed) and
            // 备份 status ride the same 30s cadence.
            try {
                Controlled.fetchServerPushMode(this);
            } catch (Throwable ignored) {
            }
            Controlled.BackupStatus fetchedBackup = backup;
            try {
                fetchedBackup = Controlled.fetchBackupStatus(this);
            } catch (Throwable ignored) {
            }
            final String result = line;
            final boolean resultOnline = online;
            final Controlled.BackupStatus resultBackup =
                    fetchedBackup;
            handler.post(() -> {
                boolean changed = !result.equals(serverLine)
                        || resultOnline != serverOnline
                        || resultBackup != backup;
                serverLine = result;
                serverOnline = resultOnline;
                backup = resultBackup;
                if (changed && !showPermissions) rebuild();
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

    private LinearLayout.LayoutParams sourceParams(boolean first) {
        LinearLayout.LayoutParams params = wrap();
        params.topMargin = Ui.dp(this, first ? 4 : 10);
        params.bottomMargin = Ui.dp(this, 6);
        return params;
    }

    /** One live source: name, detail + start + elapsed (ticks). */
    private View sourceRow(String name, String detail, long since) {
        LinearLayout row = row();
        row.setPadding(Ui.dp(this, 18), 0, 0, 0);
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView title = Ui.title(this, name);
        title.setTextSize(14);
        texts.addView(title);
        TextView sub = Ui.sub(this, detail);
        sub.setTextSize(12);
        sub.setPadding(0, Ui.dp(this, 2), 0, 0);
        texts.addView(sub);
        row.addView(texts);
        if (since > 0) {
            tickers.add(() -> sub.setText(detail + " · "
                    + clock(since) + " 开始 · 已持续 "
                    + elapsed(since)));
        }
        return row;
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
        if (buttons.getChildCount() > 0) {
            LinearLayout.LayoutParams params = wrap();
            params.topMargin = Ui.dp(this, 10);
            card.addView(buttons, params);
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
        row.addView(pair, pairParams);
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
            shape.setColor(Ui.accent(this));
        } else {
            shape.setColor(0x00000000);
            shape.setStroke(Math.max(1, Ui.dp(this, 1)),
                    Ui.withAlpha(Ui.muted(this), 0x99));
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

    private static String clock(long at) {
        return new SimpleDateFormat("HH:mm:ss", Locale.ROOT)
                .format(new Date(at));
    }

    private static String dateTime(long at) {
        return new SimpleDateFormat("MM-dd HH:mm", Locale.ROOT)
                .format(new Date(at));
    }

    private static String elapsed(long since) {
        long seconds = Math.max(0,
                (System.currentTimeMillis() - since) / 1000);
        long hours = seconds / 3600;
        long minutes = (seconds % 3600) / 60;
        long rest = seconds % 60;
        return hours > 0
                ? String.format(Locale.ROOT, "%d:%02d:%02d",
                        hours, minutes, rest)
                : String.format(Locale.ROOT, "%02d:%02d",
                        minutes, rest);
    }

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
