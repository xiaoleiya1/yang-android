package com.yang.controller.controlled;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.yang.controller.MainActivity;
import com.yang.controller.Ui;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 被控悬浮窗： the second and only other surface besides the
 * settings page. While someone is controlling / watching this
 * phone it floats a small pill naming who and what — 主人远程
 * 观看 / 分享访客 / 局域网直连 / 智能体 First + the running
 * command — with start time and elapsed duration ticking once
 * a second. Hidden the moment nobody is controlling. Drag to
 * move (position remembered), tap to open the settings page.
 *
 * The overlay permission is granted silently through the
 * paired ADB shell (appops SYSTEM_ALERT_WINDOW, see
 * PermissionAutoGrant); without it this simply never shows
 * and the settings page permission row says so. The poll loop
 * is started from every resident entry point (app open,
 * standby service, health tick) and is idempotent; it only
 * reads the same ControlStatus the settings page shows.
 */
final class OverlayStatus {
    private static final Handler MAIN =
            new Handler(Looper.getMainLooper());
    private static boolean loopStarted;
    private static Context app;
    private static WindowManager windowManager;
    private static LinearLayout pill;
    private static TextView titleView;
    private static TextView detailView;
    private static WindowManager.LayoutParams params;
    private static boolean shown;
    private static String shownText = "";
    /** Dark mode the pill was built with; a system dark-mode
     *  toggle while the pill exists must rebuild its colors
     *  (the settings page recreates, the overlay does not). */
    private static boolean builtDark;

    private static final Runnable TICK = new Runnable() {
        @Override
        public void run() {
            boolean active = false;
            try {
                active = refresh();
            } catch (Throwable ignored) {
            }
            // 5.2: 1s only while the pill is up (elapsed
            // timer); idle standby polls every 2.5s — this
            // loop runs for the life of the process on the
            // main thread. Worst case the pill appears 2.5s
            // into a control session.
            MAIN.postDelayed(this, active ? 1000 : 2500);
        }
    };

    private OverlayStatus() {
    }

    /** Start the 1s poll (idempotent). Safe from any thread. */
    static void ensure(Context context) {
        if (context == null) return;
        app = context.getApplicationContext();
        if (Looper.myLooper() != Looper.getMainLooper()) {
            MAIN.post(() -> ensure(app));
            return;
        }
        if (loopStarted) return;
        loopStarted = true;
        MAIN.post(TICK);
    }

    /** Overlay permission held right now (read-back state for
     *  the permission card / matrix). */
    static boolean enabled(Context context) {
        try {
            return context.getSharedPreferences(
                    "yang", Context.MODE_PRIVATE)
                    .getBoolean("overlay_enabled", true);
        } catch (Throwable e) {
            return true;
        }
    }

    static void setEnabled(Context context, boolean on) {
        try {
            context.getSharedPreferences(
                    "yang", Context.MODE_PRIVATE).edit()
                    .putBoolean("overlay_enabled", on).apply();
        } catch (Throwable ignored) {
        }
        if (!on) {
            MAIN.post(OverlayStatus::hide);
        } else {
            ensure(context);
        }
    }

    static boolean granted(Context context) {
        try {
            return Settings.canDrawOverlays(context);
        } catch (Throwable e) {
            return false;
        }
    }

    /** @return true while the pill is (or should be) up. */
    private static boolean refresh() {
        if (app == null) return false;
        Controlled.ControlStatus status = Controlled.controlStatus();
        // Cheap volatile check first: granted()/enabled()
        // (Settings + prefs) only run while someone is
        // actually controlling.
        if (!status.active()) {
            hide();
            return false;
        }
        if (!granted(app) || !enabled(app)) {
            hide();
            return true;
        }
        List<String> sources = new ArrayList<>();
        long since = 0;
        if (status.relayOwners > 0) {
            sources.add("主人远程观看"
                    + (status.relayOwners > 1
                            ? " " + status.relayOwners + " 人" : ""));
            since = earliest(since, status.relayOwnerSince);
        }
        if (status.relayGuests > 0) {
            sources.add("分享访客 " + status.relayGuests + " 人");
            since = earliest(since, status.relayGuestSince);
        }
        if (status.relayViewers > 0 && status.relayOwners == 0
                && status.relayGuests == 0) {
            sources.add("远程观看 " + status.relayViewers + " 人");
            since = earliest(since, status.relaySince);
        }
        if (status.lanWatching) {
            sources.add("局域网直连");
            since = earliest(since, status.lanSince);
        }
        if (!status.agentCommand.isEmpty()) {
            sources.add("智能体 First · " + status.agentCommand);
            since = earliest(since, status.agentSince);
        }
        // 左上角透明小字 (2.5): one small line — who + channel
        // + elapsed. No card, no close button, not touchable,
        // so it never eats a remote tap in the corner.
        String title = "被控中 · " + String.join(" · ", sources)
                + " · " + AdbInput.currentChannel()
                + (since > 0 ? " · " + elapsed(since) : "");
        show(title, "");
        return true;
    }

    private static long earliest(long current, long candidate) {
        if (candidate <= 0) return current;
        return current <= 0 ? candidate
                : Math.min(current, candidate);
    }

    private static void show(String title, String detail) {
        String text = title + "\n" + detail;
        if (pill != null && builtDark != Ui.dark(app)) {
            int x = params.x;
            int y = params.y;
            hide();
            pill = null;
            shownText = "";
            build();
            params.x = x;
            params.y = y;
        }
        if (pill == null) build();
        clampPosition();
        if (!text.equals(shownText)) {
            shownText = text;
            titleView.setText(title);
            detailView.setText(detail);
            detailView.setVisibility(
                    detail.isEmpty() ? View.GONE : View.VISIBLE);
        }
        if (shown) return;
        try {
            windowManager.addView(pill, params);
            shown = true;
        } catch (Throwable ignored) {
            // Permission revoked between check and add, or the
            // OEM refused: stay hidden, next tick retries.
            shown = false;
        }
    }

    private static void hide() {
        if (!shown || pill == null) return;
        try {
            windowManager.removeView(pill);
        } catch (Throwable ignored) {
        }
        shown = false;
        shownText = "";
    }

    /** Keep the whole pill on screen: a drag (or a stored
     *  position from a wider/rotated screen) must never park
     *  it off-screen where it can neither be seen nor tapped
     *  back. Width falls back to an estimate before measure. */
    private static void clampPosition() {
        if (params == null || pill == null) return;
        int screenW = app.getResources()
                .getDisplayMetrics().widthPixels;
        int screenH = app.getResources()
                .getDisplayMetrics().heightPixels;
        int pillW = pill.getWidth() > 0
                ? pill.getWidth() : Ui.dp(app, 240);
        int pillH = pill.getHeight() > 0
                ? pill.getHeight() : Ui.dp(app, 56);
        params.x = Math.max(0,
                Math.min(params.x, Math.max(0, screenW - pillW)));
        params.y = Math.max(0,
                Math.min(params.y, Math.max(0, screenH - pillH)));
    }

    private static void build() {
        builtDark = Ui.dark(app);
        windowManager = (WindowManager)
                app.getSystemService(Context.WINDOW_SERVICE);
        pill = new LinearLayout(app);
        pill.setOrientation(LinearLayout.VERTICAL);
        pill.setPadding(Ui.dp(app, 8), Ui.dp(app, 3),
                Ui.dp(app, 8), Ui.dp(app, 3));
        // Transparent: faint dark wash only, so the small text
        // stays readable over any app without a floating card.
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0x2E10202A);
        bg.setCornerRadius(Ui.dp(app, 8));
        pill.setBackground(bg);
        pill.setElevation(0);

        LinearLayout titleRow = new LinearLayout(app);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        View dot = new View(app);
        int dotSize = Ui.dp(app, 5);
        dot.setLayoutParams(
                new LinearLayout.LayoutParams(dotSize, dotSize));
        GradientDrawable dotShape = new GradientDrawable();
        dotShape.setShape(GradientDrawable.OVAL);
        dotShape.setColor(Ui.accent(app));
        dot.setBackground(dotShape);
        titleRow.addView(dot);
        titleView = new TextView(app);
        titleView.setTextSize(10);
        titleView.setTypeface(Typeface.create(
                "sans-serif-medium", Typeface.NORMAL));
        titleView.setTextColor(0xE6FFFFFF);
        titleView.setPadding(Ui.dp(app, 7), 0, 0, 0);
        titleView.setSingleLine(true);
        // A long agent command must not stretch the pill past
        // the screen edge.
        int maxTextW = app.getResources()
                .getDisplayMetrics().widthPixels - Ui.dp(app, 64);
        titleView.setMaxWidth(Math.max(Ui.dp(app, 120), maxTextW));
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        titleRow.addView(titleView);
        // No close button: the pill is not touchable (below);
        // the settings-page toggle owns on/off.
        pill.addView(titleRow);

        detailView = new TextView(app);
        detailView.setTextSize(11);
        detailView.setTextColor(Ui.muted(app));
        detailView.setPadding(Ui.dp(app, 14), Ui.dp(app, 2), 0, 0);
        detailView.setSingleLine(true);
        detailView.setMaxWidth(Math.max(Ui.dp(app, 120),
                app.getResources().getDisplayMetrics().widthPixels
                        - Ui.dp(app, 64)));
        detailView.setEllipsize(TextUtils.TruncateAt.END);
        pill.addView(detailView);

        params = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                Build.VERSION.SDK_INT >= 26
                        ? WindowManager.LayoutParams
                                .TYPE_APPLICATION_OVERLAY
                        : WindowManager.LayoutParams.TYPE_PHONE,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams
                                .FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams
                                .FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.TOP | Gravity.START;
        // Fixed top-left, just under the status bar.
        int statusBar = 0;
        int resId = app.getResources().getIdentifier(
                "status_bar_height", "dimen", "android");
        if (resId > 0) {
            statusBar = app.getResources()
                    .getDimensionPixelSize(resId);
        }
        params.x = Ui.dp(app, 8);
        params.y = statusBar + Ui.dp(app, 6);
        clampPosition();
    }

    private static SharedPreferences prefs() {
        return app.getSharedPreferences(
                "yang", Context.MODE_PRIVATE);
    }

    /** Drag to move (remembered); a tap without movement opens
     *  the settings page. Small movement threshold so taps on
     *  the app underneath near the pill are not eaten by
     *  accidental drags. */
    private static final class DragListener
            implements View.OnTouchListener {
        private float downRawX;
        private float downRawY;
        private int startX;
        private int startY;
        private boolean moved;

        @Override
        public boolean onTouch(View view, MotionEvent event) {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downRawX = event.getRawX();
                    downRawY = event.getRawY();
                    startX = params.x;
                    startY = params.y;
                    moved = false;
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    int dx = Math.round(event.getRawX() - downRawX);
                    int dy = Math.round(event.getRawY() - downRawY);
                    if (Math.abs(dx) > Ui.dp(app, 6)
                            || Math.abs(dy) > Ui.dp(app, 6)) {
                        moved = true;
                    }
                    if (moved && shown) {
                        params.x = startX + dx;
                        params.y = startY + dy;
                        clampPosition();
                        try {
                            windowManager.updateViewLayout(
                                    pill, params);
                        } catch (Throwable ignored) {
                        }
                    }
                    return true;
                }
                case MotionEvent.ACTION_CANCEL:
                    // Gesture taken away mid-drag: keep the
                    // dragged-to spot, never treat as a tap.
                    if (moved) {
                        prefs().edit()
                                .putInt("overlay_x", params.x)
                                .putInt("overlay_y", params.y)
                                .apply();
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                    if (moved) {
                        prefs().edit()
                                .putInt("overlay_x", params.x)
                                .putInt("overlay_y", params.y)
                                .apply();
                    } else {
                        try {
                            Intent open = new Intent(
                                    app, MainActivity.class);
                            open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                                    | Intent.FLAG_ACTIVITY_CLEAR_TOP
                                    | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                            app.startActivity(open);
                        } catch (Throwable ignored) {
                        }
                    }
                    return true;
                default:
                    return true;
            }
        }
    }

    private static String clock(long at) {
        return new SimpleDateFormat("HH:mm:ss", Locale.ROOT)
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
}
