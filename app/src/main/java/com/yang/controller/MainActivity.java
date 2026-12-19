package com.yang.controller;

import android.app.Activity;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.EditText;
import android.widget.TextView;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.provider.Settings;
import android.view.inputmethod.InputMethodManager;
import android.net.NetworkCapabilities;
import android.net.TrafficStats;

import com.yang.controller.controlled.Controlled;
import com.yang.controller.ime.VoiceModelManager;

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
            boolean busy = pairWaiting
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
    /** Persistent orb: reused across page rebuilds so its
     *  cached gradients/animation survive (recreating it on
     *  every state flip was part of the 首页卡顿）. */
    private OrbView orbView;
    private VoiceModelManager voiceModels;
    private String actionMessage = "";
    /** YANG 输入法 enabled in system settings / currently
     *  selected (read every 4th collect, like notifications). */
    private boolean imeEnabled;
    private boolean imeSelected;
    private String imeTryText = "";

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
        if (orbView != null) orbView.setRunning(true);
        forceCollect = true;
        refresh();
        handler.removeCallbacks(tick);
        handler.postDelayed(tick, 1000);
    }

    @Override
    protected void onPause() {
        if (orbView != null) orbView.setRunning(false);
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
        if (forceCollect || collectCount % 4 == 1) {
            readImeState();
        }
        forceCollect = false;
    }

    private String signature() {
        return paired + "|" + tokenExpired + "|" + listener
                + "|" + granting + "|" + imeEnabled
                + "|" + imeSelected
                + "|" + pairMessage + "|" + pairWaiting
                + "|" + pairCode
                + "|" + adbMessage + "|" + permissions[10]
                + "|" + control.active()
                + "|" + control.relayOnline
                + "|" + control.agentWsHealthy
                + "|" + adb.wirelessDebuggingOn
                + "|" + adb.paired + "|" + adb.enabled
                + "|" + adb.connected + "|" + adb.connecting
                + "|" + actionMessage + "|" + granting
                + "|" + grantSummary + "|" + pendingPushes
                + "|" + listenerDisconnected
                + "|" + UpdateChecker.hasUpdate()
                + "|" + UpdateChecker.statusText();
    }

    /** Re-read state; rebuild only on change, else tick labels. */
    private void refresh() {
        collect();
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
        root.setPadding(pad, Ui.dp(this, 10), pad, Ui.dp(this, 28));

        // No top title / status pill: the orb + headline in
        // the status card already say everything.
        // 5.4 精简: only animation + 配对 + ADB. Everything
        // else (backup/manual/overlay/diagnostics/network/
        // notify/device rows) is gone from the page; the
        // underlying services keep running untouched.
        root.addView(statusCard(), cardParams(6));
        root.addView(adbCard(), cardParams(12));
        root.addView(imeCard(), cardParams(12));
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
        version.setPadding(0, Ui.dp(this, 20), 0, Ui.dp(this, 16));
        version.setMinHeight(Ui.dp(this, 48));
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
        if (orbView == null) orbView = new OrbView(this);
        OrbView orb = orbView;
        if (orb.getParent() instanceof ViewGroup) {
            ((ViewGroup) orb.getParent()).removeView(orb);
        }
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
        String sub = !actionMessage.isEmpty() ? actionMessage
                : granting ? "权限自动授予中…"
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
            code.setLetterSpacing(0.18f);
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
    // grants itself silently. The system pairing code lives
    // in the notification bar only (AdbPairing RemoteInput).

    /**
     * Smart step, one button, ADB state first:
     *  ADB 已配对 (incl. enabled/connected, see
     *  Controlled.adbStatus) -> only 重新连接, whatever the
     *  notification switches say. Else notification access /
     *  permission off -> 打开通知设置. Else wireless debugging
     *  off -> 打开无线调试. Else -> 无线调试配对, which posts
     *  the pairing notification and opens wireless debugging;
     *  the system pairing code is typed in the notification
     *  bar only — this page never shows a code field or
     *  step-by-step code instructions.
     */
    private View adbCard() {
        LinearLayout card = card();
        card.addView(cardTitle("ADB", adbHeadline()));
        if (!adbMessage.isEmpty() && !adb.connected) {
            TextView message = Ui.sub(this, adbMessage);
            message.setTextSize(12);
            message.setPadding(0, Ui.dp(this, 6), 0, Ui.dp(this, 2));
            card.addView(message);
        }
        LinearLayout buttons = buttonRow();
        TextView action;
        if (adb.paired) {
            action = button(
                    adb.connecting ? "连接中…" : "重新连接", true);
            action.setClickable(!adb.connecting);
            action.setOnClickListener(v -> {
                try {
                    Controlled.reconnectAdb(this, this::refresh);
                } catch (Throwable e) {
                    actionMessage = "重新连接失败，再点一次";
                }
                refresh();
            });
        } else if (!listener || !permissions[10]) {
            action = button("打开通知设置", true);
            action.setOnClickListener(v -> {
                try {
                    // Listener first (the forwarding grant),
                    // then the app notification switch.
                    Controlled.openPermission(this, !listener
                            ? Controlled.PERM_LISTENER
                            : Controlled.PERM_NOTIFICATION);
                } catch (Throwable ignored) {
                }
            });
        } else if (!adb.wirelessDebuggingOn) {
            action = button("打开无线调试", true);
            action.setOnClickListener(v -> {
                try {
                    Controlled.openWirelessDebugging(this);
                } catch (Throwable ignored) {
                }
            });
        } else {
            action = button("无线调试配对", true);
            action.setOnClickListener(v -> {
                try {
                    Controlled.startAdbPairing(this);
                } catch (Throwable ignored) {
                }
                refresh();
            });
        }
        buttons.addView(action, buttonParams(false));
        LinearLayout.LayoutParams params = wrap();
        params.topMargin = Ui.dp(this, 10);
        card.addView(buttons, params);
        return card;
    }

    // --- 输入法 -------------------------------------------------------------

    private void readImeState() {
        try {
            String enabled = Settings.Secure.getString(
                    getContentResolver(),
                    Settings.Secure.ENABLED_INPUT_METHODS);
            imeEnabled = enabled != null
                    && enabled.contains(getPackageName());
            String current = Settings.Secure.getString(
                    getContentResolver(),
                    Settings.Secure.DEFAULT_INPUT_METHOD);
            imeSelected = current != null && ComponentName
                    .unflattenFromString(current) != null
                    && getPackageName().equals(ComponentName
                            .unflattenFromString(current)
                            .getPackageName());
        } catch (Throwable ignored) {
            imeEnabled = false;
            imeSelected = false;
        }
    }

    /** YANG 输入法: enable in system settings, then switch. */
    private View imeCard() {
        LinearLayout card = card();
        card.addView(cardTitle("YANG 输入法",
                imeSelected ? "使用中" : imeEnabled ? "已启用" : "未启用"));
        // 7.2 精简：只推一个推荐语音模型，不写启动步骤/
        // 授权说明（权限用到时系统弹窗）。保留试打框。
        try {
            if (voiceModels == null) {
                voiceModels = new VoiceModelManager(this);
            }
            TextView voiceLine = Ui.sub(this,
                    "语音模型：Zipformer 极速（推荐）· "
                            + voiceModels.stateText(
                                    VoiceModelManager
                                            .ID_ZIPFORMER));
            voiceLine.setTextSize(12);
            voiceLine.setPadding(0, Ui.dp(this, 6), 0, 0);
            card.addView(voiceLine);
        } catch (Throwable ignored) {
        }
        EditText tryField = new EditText(this);
        tryField.setHint("试打一下");
        tryField.setText(imeTryText);
        tryField.setSelection(imeTryText.length());
        tryField.setTextSize(15);
        tryField.setTextColor(Ui.ink(this));
        tryField.setHintTextColor(Ui.muted(this));
        tryField.setSingleLine(true);
        tryField.setPadding(Ui.dp(this, 14), Ui.dp(this, 10),
                Ui.dp(this, 14), Ui.dp(this, 10));
        GradientDrawable tryBg = new GradientDrawable();
        tryBg.setCornerRadius(Ui.dp(this, 14));
        tryBg.setColor(Ui.withAlpha(Ui.ink(this), 0x0D));
        tryField.setBackground(tryBg);
        tryField.addTextChangedListener(
                new android.text.TextWatcher() {
                    @Override
                    public void beforeTextChanged(
                            CharSequence s, int a, int b,
                            int c) {
                    }

                    @Override
                    public void onTextChanged(CharSequence s,
                                              int a, int b,
                                              int c) {
                        imeTryText = s.toString();
                    }

                    @Override
                    public void afterTextChanged(
                            android.text.Editable s) {
                    }
                });
        LinearLayout.LayoutParams tryParams = wrap();
        tryParams.topMargin = Ui.dp(this, 10);
        card.addView(tryField, tryParams);
        LinearLayout buttons = buttonRow();
        if (!imeEnabled) {
            TextView enable = button("启用输入法", true);
            enable.setOnClickListener(v -> {
                try {
                    startActivity(new Intent(
                            Settings.ACTION_INPUT_METHOD_SETTINGS));
                } catch (Throwable ignored) {
                }
            });
            buttons.addView(enable, buttonParams(false));
        } else if (!imeSelected) {
            TextView pick = button("切换到 YANG 输入法", true);
            pick.setOnClickListener(v -> {
                try {
                    InputMethodManager imm =
                            (InputMethodManager) getSystemService(
                                    INPUT_METHOD_SERVICE);
                    if (imm != null) imm.showInputMethodPicker();
                } catch (Throwable ignored) {
                }
            });
            buttons.addView(pick, buttonParams(false));
        }
        if (buttons.getChildCount() > 0) {
            LinearLayout.LayoutParams params = wrap();
            params.topMargin = Ui.dp(this, 10);
            card.addView(buttons, params);
        }
        return card;
    }

    private String adbHeadline() {
        if (adb.connecting) return "连接中";
        // Disabled wins over a still-open shell socket: the
        // mode is off even if the connection has not dropped.
        if (adb.paired && !adb.enabled) return "已关闭";
        if (adb.connected) return "正常";
        // ADB-first: paired wins over the wireless switch.
        if (adb.paired) return "已配对未连接";
        if (!adb.wirelessDebuggingOn) return "无线调试未开";
        return "未配对";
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
    /** Small, quiet capsule: wrap-content, centred by its
     *  row — never a full-width block. */
    private TextView button(String text, boolean primary) {
        TextView button = Ui.capsule(this, text, primary);
        button.setTextSize(13);
        button.setMinHeight(Ui.dp(this, 38));
        button.setPadding(Ui.dp(this, 20), Ui.dp(this, 8),
                Ui.dp(this, 20), Ui.dp(this, 8));
        return button;
    }

    private LinearLayout.LayoutParams buttonParams(boolean spaced) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        if (spaced) params.leftMargin = Ui.dp(this, 8);
        return params;
    }

    /** Centred button row for the smart-step cards. */
    private LinearLayout buttonRow() {
        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        buttons.setGravity(Gravity.CENTER_HORIZONTAL);
        return buttons;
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
