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
            if (busy || ++ticksSinceCollect >= 4) {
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
    /** Current 4-digit software pairing code ("" = fetching
     *  or paired; only shown while unpaired). */
    private String pairCode = "";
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
    /** Cold-start jump to notification settings done. */
    private static boolean autoOpenedNotify;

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
            // 打开软件直接进通知设置 (once per cold start,
            // only while notification access is still off):
            // user enables it, comes back, pairs; after ADB
            // pairing every other permission grants itself.
            if (!autoOpenedNotify
                    && !state(() -> Controlled
                            .listenerEnabled(this))) {
                autoOpenedNotify = true;
                try {
                    Controlled.openPermission(this,
                            Controlled.PERM_LISTENER);
                } catch (Throwable ignored) {
                }
            }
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
        // One pairing-state snapshot drives both the display
        // and the automatic code request, so they cannot
        // disagree (e.g. 已配对 shown while a code is being
        // fetched, or a code shown for an expired pairing
        // labelled 未配对). ADB state is read separately
        // below and never feeds this: ADB 已配对 does not
        // make the software paired, and vice versa.
        Controlled.PairState pairState;
        try {
            pairState = Controlled.pairState(this);
        } catch (Throwable ignored) {
            pairState = Controlled.PairState.UNPAIRED;
        }
        paired = pairState == Controlled.PairState.PAIRED;
        tokenExpired = pairState == Controlled.PairState.EXPIRED;
        if (!paired) {
            // Automatic, non-blocking: fetch/refresh the
            // 4-digit code (idempotent while a round runs).
            try {
                Controlled.ensurePairCode(this);
            } catch (Throwable ignored) {
            }
        }
        pairCode = paired ? "" : Controlled.pairCode();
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
        // 5.4 perf: page no longer shows permissions/battery/
        // network/screen, so collect() stops reading them
        // (~20 system-service IPCs per collect on the main
        // thread — a real source of the reported 卡顿).
        // Only the notification-permission bit the ADB card
        // needs is read, every 4th collect.
        if (forceCollect || collectCount % 4 == 1) {
            permissions[10] = state(
                    () -> Controlled.notificationGranted(this));
        }
        forceCollect = false;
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
        if (adb.paired) {
            // Pairing landed: the typed code is spent, never
            // prefill it again if the field ever reappears.
            typedCode = "";
            codeError = "";
        }
    }

    private String signature() {
        return paired + "|" + tokenExpired + "|" + listener
                + "|" + granting + "|" + codeError
                + "|" + pairMessage + "|" + pairWaiting
                + "|" + pairCode
                + "|" + adbMessage + "|" + permissions[10]
                + "|" + control.active()
                + "|" + control.relayOnline
                + "|" + control.agentWsHealthy
                + "|" + adb.wirelessDebuggingOn
                + "|" + adb.paired + "|" + adb.enabled
                + "|" + adb.connected + "|" + adb.connecting
                + "|" + UpdateChecker.hasUpdate()
                + "|" + UpdateChecker.statusText();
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

        // 5.4 精简: only animation + 配对 + ADB. Everything
        // else (backup/manual/overlay/diagnostics/network/
        // notify/device rows) is gone from the page; the
        // underlying services keep running untouched.
        root.addView(statusCard(), cardParams(16));
        root.addView(adbCard(), cardParams(12));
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
                : !paired ? (tokenExpired ? "软件配对已失效" : "软件未配对")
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
        card.addView(divider());
        card.addView(pairingRow());
        return card;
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
                : !paired ? (tokenExpired ? "软件配对已失效" : "软件未配对")
                : connected ? "已连接 · 待命" : "重连中";
        TextView title = Ui.title(this, headline);
        title.setTextSize(21);
        title.setGravity(Gravity.CENTER);
        block.addView(title, wrap());
        // One quiet line; granted permissions are silent.
        String sub = granting ? "权限自动授予中…"
                : adb.connected ? "ADB 正常"
                : adb.paired ? "ADB 待重新连接" : "";
        TextView subView = Ui.sub(this, sub);
        subView.setTextSize(12);
        subView.setGravity(Gravity.CENTER);
        subView.setPadding(0, Ui.dp(this, 4), 0, Ui.dp(this, 12));
        block.addView(subView, wrap());
        return block;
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

    /**
     * 软件配对 row: 已配对, or the automatic 4-digit code in
     * small muted text on the right (no button — the code is
     * fetched/refreshed by itself while unpaired, expired
     * included) with the iPhone entry hint below. This is the
     * software pairing only; ADB pairing has its own card.
     */
    private View pairingRow() {
        LinearLayout block = new LinearLayout(this);
        block.setOrientation(LinearLayout.VERTICAL);
        LinearLayout row = row();
        row.setPadding(0, Ui.dp(this, 11), 0, Ui.dp(this, 11));
        row.addView(paired ? neutralDot() : dot(false));
        TextView name = Ui.title(this, "软件配对");
        name.setTextSize(15);
        name.setPadding(Ui.dp(this, 10), 0, 0, 0);
        row.addView(name, weight());
        if (paired) {
            TextView state = Ui.sub(this, "已配对");
            state.setTextSize(13);
            state.setTextColor(Ui.accent(this));
            row.addView(state);
        } else {
            TextView code = Ui.sub(this, "配对码 "
                    + (pairCode.isEmpty() ? "----" : pairCode));
            code.setTextSize(12);
            code.setTextColor(Ui.muted(this));
            row.addView(code);
        }
        block.addView(row);
        if (!paired) {
            TextView hint = Ui.sub(this,
                    "在 iPhone 远程点 + 输入");
            hint.setTextSize(11);
            hint.setTextColor(Ui.muted(this));
            hint.setPadding(Ui.dp(this, 18), 0, 0,
                    pairMessage.isEmpty() ? Ui.dp(this, 10) : 0);
            block.addView(hint);
            if (!pairMessage.isEmpty()) {
                TextView message = Ui.sub(this, pairMessage);
                message.setTextSize(12);
                message.setPadding(Ui.dp(this, 18), Ui.dp(this, 2),
                        0, Ui.dp(this, 10));
                block.addView(message);
            }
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
        if (!adb.paired && !listener) {
            // The one manual entry: notification access.
            // Opening the app jumps here automatically (once
            // per cold start); this button is the way back.
            TextView hint = Ui.sub(this,
                    "先开启通知使用权，然后回来配对；其余权限配对后自动全部授予");
            hint.setTextSize(12);
            hint.setPadding(0, Ui.dp(this, 6), 0, Ui.dp(this, 2));
            card.addView(hint);
            LinearLayout buttons = new LinearLayout(this);
            buttons.setOrientation(LinearLayout.HORIZONTAL);
            TextView open = button("打开通知设置", true);
            open.setOnClickListener(v -> {
                try {
                    Controlled.openPermission(this,
                            Controlled.PERM_LISTENER);
                } catch (Throwable ignored) {
                }
            });
            buttons.addView(open, buttonParams(false));
            LinearLayout.LayoutParams params = wrap();
            params.topMargin = Ui.dp(this, 10);
            card.addView(buttons, params);
            if (!notificationGranted) card.addView(inlinePairing());
            return card;
        }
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
        } else {
            // 已配对: only 重新连接, nothing else.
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
        if (adb.connected) return "正常";
        if (!adb.wirelessDebuggingOn) return "无线调试未开";
        if (!adb.paired) return "未配对";
        return "已配对未连接";
    }

    // --- 权限 ---------------------------------------------------------------
    // Read-only results. ADB grants everything it can silently;
    // the three Honor manual rows at the bottom only show their
    // state here and jump to their system page when tapped.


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
