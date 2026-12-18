package com.yang.controller.controlled;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.graphics.drawable.Icon;
import android.os.Bundle;
import android.provider.Settings;
import java.util.concurrent.atomic.AtomicBoolean;

/** Notification-bar ADB pairing. Tapping the ADB step on the
 *  permissions page posts a notification with a RemoteInput
 *  action; tapping the notification body opens developer options
 *  so the user can turn on wireless debugging and open
 *  「使用配对码配对设备」, then pull the shade down and type the
 *  6-digit code straight into the notification. The pairing port
 *  is matched automatically by mDNS (AdbMode), so nothing else
 *  has to be read off the settings screen and no split-screen /
 *  small-window entry is needed.
 *
 *  The same notification carries the follow-ups that used to
 *  live in the pairing dialog: 直接授权 when this phone is
 *  already paired but the grant was lost, and 关闭 ADB 模式
 *  when ADB mode is on. Progress, failure (with a fresh
 *  RemoteInput to retry, plus an 打开无线调试 action) and
 *  success all reuse the one notification id. */
public final class AdbPairing {
    private static final String CHANNEL_ID = "yang-adb-pair";
    // 44, not 43: 43 is StandbyService's foreground-service
    // notification; sharing the id made the pairing notice
    // replace the standby notice (and vice versa).
    private static final int NOTIFICATION_ID = 44;
    private static final String KEY_CODE = "adb_pair_code";
    private static final String ACTION_SUBMIT_CODE =
            "com.yang.controller.controlled.ADB_PAIR_SUBMIT";
    private static final String ACTION_REAUTHORIZE =
            "com.yang.controller.controlled.ADB_PAIR_REAUTHORIZE";
    private static final String ACTION_DISABLE =
            "com.yang.controller.controlled.ADB_PAIR_DISABLE";

    /** One pairing / reauthorize / disable at a time; a second
     *  submit while one is running just re-posts the progress
     *  notification instead of racing AdbMode. */
    private static final AtomicBoolean IN_FLIGHT =
            new AtomicBoolean(false);

    private AdbPairing() {
    }

    /** Entry point from the permissions page ADB step. */
    static void start(Context context) {
        Context app = context.getApplicationContext();
        boolean enabled = AdbMode.isEnabled(app);
        boolean paired = AdbMode.isPaired(app);
        String text = enabled
                ? "已开启。重新配对：点按打开开发者选项 → 无线调试"
                        + " → 使用配对码配对设备，再下拉通知栏"
                        + "在这里输入 6 位配对码（端口自动匹配）。"
                : paired
                        ? "已配对。点「直接授权」即可；若授权失败，"
                                + "点按打开无线调试 → 使用配对码配对设备，"
                                + "再下拉通知栏在这里输入 6 位配对码"
                                + "重新配对（端口自动匹配）。"
                        : "点按打开开发者选项 → 无线调试（先打开无线调试）"
                                + " → 使用配对码配对设备，再下拉通知栏"
                                + "在这里输入 6 位配对码（端口自动匹配）。";
        showNotice(app, "ADB 模式配对", text, true, false);
    }

    // ------------------------------------------------------------ actions

    public static class Receiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (context == null || intent == null) return;
            Context app = context.getApplicationContext();
            String action = intent.getAction();
            if (ACTION_SUBMIT_CODE.equals(action)) {
                Bundle results =
                        RemoteInput.getResultsFromIntent(intent);
                CharSequence raw = results == null ? null
                        : results.getCharSequence(KEY_CODE);
                String code = raw == null ? ""
                        : raw.toString().replaceAll("[^0-9]", "");
                if (code.length() != 6) {
                    Controlled.adbMessage =
                            "配对码不对：是 6 位数字，重新输入";
                    showNotice(app, "配对码不对",
                            "配对码是 6 位数字，确认无线调试的"
                                    + "配对码弹窗还开着，再重新输入。",
                            true, true);
                    return;
                }
                pair(app, code);
            } else if (ACTION_REAUTHORIZE.equals(action)) {
                reauthorize(app);
            } else if (ACTION_DISABLE.equals(action)) {
                disable(app);
            }
        }
    }

    private static void pair(Context app, String code) {
        if (!IN_FLIGHT.compareAndSet(false, true)) {
            progress(app, "正在配对，请稍候…");
            return;
        }
        progress(app, "正在自动寻找配对端口并配对（最长约一分钟），"
                + "请保持无线调试的配对码弹窗打开…");
        AdbMode.pairAndEnable(app, code, (ok, message) -> {
            IN_FLIGHT.set(false);
            // Settings page ADB card reads this; without it the
            // card kept showing the stale 已发通知 line forever.
            Controlled.adbMessage = message;
            if (ok) {
                success(app, message);
            } else {
                failure(app, message);
            }
        });
    }

    private static void reauthorize(Context app) {
        if (!IN_FLIGHT.compareAndSet(false, true)) {
            progress(app, "正在授权，请稍候…");
            return;
        }
        progress(app, "正在连接无线调试并授权…");
        AdbMode.reauthorize(app, (ok, message) -> {
            IN_FLIGHT.set(false);
            Controlled.adbMessage = message;
            if (ok) {
                success(app, "ADB 模式已开启，共享不再弹授权，"
                        + "远程控制可用");
            } else {
                failure(app, message
                        + "。也可以重新输入配对码配对一次。");
            }
        });
    }

    private static void disable(Context app) {
        if (!IN_FLIGHT.compareAndSet(false, true)) {
            progress(app, "正在处理，请稍候…");
            return;
        }
        AdbMode.disable(app, (ok, message) -> {
            IN_FLIGHT.set(false);
            Controlled.adbMessage = message;
            showNotice(app, "ADB 模式已关闭",
                    "共享恢复系统授权弹窗，远程控制不可用（只看）。",
                    false, false);
        });
    }

    // ------------------------------------------------------------ posting

    private static void progress(Context app, String text) {
        try {
            NotificationManager manager = manager(app);
            if (manager == null) return;
            Notification notification = builder(app, "ADB 模式", text)
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
                    .build();
            manager.notify(NOTIFICATION_ID, notification);
        } catch (Throwable ignored) {
            // No notification permission etc.: pairing still runs.
        }
    }

    private static void success(Context app, String message) {
        try {
            NotificationManager manager = manager(app);
            if (manager == null) return;
            Intent open = new Intent(app, com.yang.controller.MainActivity.class);
            open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            PendingIntent openIntent = PendingIntent.getActivity(
                    app, 14, open,
                    PendingIntent.FLAG_UPDATE_CURRENT
                            | PendingIntent.FLAG_IMMUTABLE);
            Notification notification = builder(app,
                    "ADB 模式已开启", message)
                    .setContentIntent(openIntent)
                    .setAutoCancel(true)
                    .build();
            manager.notify(NOTIFICATION_ID, notification);
        } catch (Throwable ignored) {
        }
    }

    /** Failure keeps the RemoteInput so retrying is just typing
     *  the (possibly new) code again, and an explicit
     *  打开无线调试 action next to it. */
    private static void failure(Context app, String message) {
        showNotice(app, "ADB 配对失败",
                message + "。确认无线调试已开启、配对码弹窗还开着"
                        + "（关了就重新点「使用配对码配对设备」），"
                        + "再重新输入配对码重试。",
                true, true);
    }

    /** The input notification. Body tap opens developer options
     *  (wireless debugging lives there); the RemoteInput action
     *  takes the code. withSettingsAction adds an explicit
     *  打开无线调试 button (failure / retry state). */
    private static void showNotice(Context app, String title, String text,
                               boolean withInput,
                               boolean withSettingsAction) {
        try {
            NotificationManager manager = manager(app);
            if (manager == null) return;
            Notification.Builder builder = builder(app, title, text)
                    .setAutoCancel(!withInput);
            if (withInput) {
                builder.setContentIntent(settingsIntent(app));
            }
            if (withInput) {
                RemoteInput input = new RemoteInput.Builder(KEY_CODE)
                        .setLabel("6 位配对码")
                        .build();
                Intent submit = new Intent(app, Receiver.class);
                submit.setAction(ACTION_SUBMIT_CODE);
                // Mutable: the system fills the typed code into
                // this PendingIntent before sending it.
                PendingIntent submitIntent = PendingIntent.getBroadcast(
                        app, 10, submit,
                        PendingIntent.FLAG_UPDATE_CURRENT
                                | PendingIntent.FLAG_MUTABLE);
                builder.addAction(new Notification.Action.Builder(
                        Icon.createWithResource(app,
                                com.yang.controller.R.drawable.ic_stat_yang),
                        "输入配对码", submitIntent)
                        .addRemoteInput(input)
                        .build());
            }
            if (withSettingsAction) {
                builder.addAction(new Notification.Action.Builder(
                        Icon.createWithResource(app,
                                com.yang.controller.R.drawable.ic_stat_yang),
                        "打开无线调试", settingsIntent(app)).build());
            }
            if (!withInput) {
                // Plain result notification (e.g. ADB turned off):
                // no follow-up actions.
            } else if (AdbMode.isEnabled(app)
                    && !withSettingsAction) {
                Intent disable = new Intent(app, Receiver.class);
                disable.setAction(ACTION_DISABLE);
                PendingIntent disableIntent = PendingIntent.getBroadcast(
                        app, 12, disable,
                        PendingIntent.FLAG_UPDATE_CURRENT
                                | PendingIntent.FLAG_IMMUTABLE);
                builder.addAction(new Notification.Action.Builder(
                        Icon.createWithResource(app,
                                com.yang.controller.R.drawable.ic_stat_yang),
                        "关闭 ADB 模式", disableIntent).build());
            } else if (AdbMode.isPaired(app)
                    && !AdbMode.isEnabled(app)) {
                Intent reauthorize = new Intent(app, Receiver.class);
                reauthorize.setAction(ACTION_REAUTHORIZE);
                PendingIntent reauthorizeIntent =
                        PendingIntent.getBroadcast(app, 13, reauthorize,
                                PendingIntent.FLAG_UPDATE_CURRENT
                                        | PendingIntent.FLAG_IMMUTABLE);
                builder.addAction(new Notification.Action.Builder(
                        Icon.createWithResource(app,
                                com.yang.controller.R.drawable.ic_stat_yang),
                        "直接授权", reauthorizeIntent).build());
            }
            manager.notify(NOTIFICATION_ID, builder.build());
        } catch (Throwable ignored) {
            // No notification permission etc.: the permissions
            // page asks for it before posting (MainActivity).
        }
    }

    private static PendingIntent settingsIntent(Context app) {
        Intent settings = new Intent(
                Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS);
        settings.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        return PendingIntent.getActivity(app, 11, settings,
                PendingIntent.FLAG_UPDATE_CURRENT
                        | PendingIntent.FLAG_IMMUTABLE);
    }

    private static Notification.Builder builder(Context app,
                                                String title,
                                                String text) {
        return new Notification.Builder(app, CHANNEL_ID)
                .setSmallIcon(com.yang.controller.R.drawable.ic_stat_yang)
                .setColor(com.yang.controller.Ui.ACCENT)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle()
                        .bigText(text));
    }

    private static NotificationManager manager(Context app) {
        NotificationManager manager = (NotificationManager)
                app.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager == null) return null;
        // High importance: the pairing prompt has to be visible
        // in the shade while the user is in system settings.
        manager.createNotificationChannel(new NotificationChannel(
                CHANNEL_ID, "YANG · ADB 配对",
                NotificationManager.IMPORTANCE_HIGH));
        return manager;
    }
}
