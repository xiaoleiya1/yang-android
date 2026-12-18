package com.yang.controller.controlled;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;

import com.yang.controller.UpdateChecker;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Always-on standby foreground service: the process anchor that
 * keeps the relay standby link (ShareLink), the LAN direct server
 * and notification forwarding alive while YANG is in the
 * background, so a viewer can start screen sharing / remote
 * control at any time without the app being open.
 *
 * Before this, the standby threads lived in a plain process held
 * only by the notification-listener binding: swipe the app away
 * or let the OEM (Honor) reclaim it and the standby socket died
 * with the process — remote control then only worked with YANG
 * in the foreground.
 *
 * Started (idempotently, best effort) from every entry point that
 * can legally start a foreground service: app open, pairing,
 * notification-listener connect, BOOT_COMPLETED /
 * MY_PACKAGE_REPLACED, and a persisted periodic watchdog job.
 * Background starts that Android 12+ forbids throw and are
 * swallowed; the next legal entry point retries (app open,
 * boot, watchdog, listener bind).
 *
 * Only runs once the controlled side is in use (paired, listener
 * enabled, or ADB mode on) so a controller-only install never
 * shows the standby notification.
 */
public class StandbyService extends Service {
    private static final int NOTIFICATION_ID = 43;
    private static final int WATCHDOG_JOB_ID = 4401;
    private static final AtomicBoolean RUNNING = new AtomicBoolean(false);
    private static final AtomicBoolean STARTING = new AtomicBoolean(false);
    /** Last failed background start attempt (elapsedRealtime). */
    private static volatile long lastFailAt;
    /** When the in-flight start began (elapsedRealtime); a start
     *  that never lands must not wedge STARTING forever. */
    private static volatile long startingAt;
    /** ~1/min self-heal while the service is up (see
     *  healthTick); removed in onDestroy. */
    private final Handler healthHandler =
            new Handler(Looper.getMainLooper());
    /** Health work runs here, not on the main thread (5.2):
     *  the tick touches Settings/prefs/PackageManager-adjacent
     *  checks every minute for the life of the process, and
     *  every piece it raises is already thread-safe /
     *  posts to main itself (OverlayStatus.ensure). */
    private static final java.util.concurrent.ExecutorService
            HEALTH_EXECUTOR = java.util.concurrent.Executors
                    .newSingleThreadExecutor(runnable -> {
                        Thread thread = new Thread(runnable,
                                "yang-health");
                        thread.setDaemon(true);
                        return thread;
                    });
    private final Runnable healthRunnable = new Runnable() {
        @Override
        public void run() {
            HEALTH_EXECUTOR.execute(
                    () -> healthTick(StandbyService.this));
            healthHandler.postDelayed(this, 60000);
        }
    };

    /** One self-heal pass: restart any standby thread that
     *  died, rebind a dropped notification listener, and
     *  reconnect a dropped ADB shell. Every piece is
     *  idempotent and throttled internally, so running this
     *  every minute (service) and every watchdog job is
     *  cheap; nothing here fetches or discovers while the
     *  relevant feature is off. */
    static void healthTick(Context context) {
        if (context == null) return;
        Context app = context.getApplicationContext();
        Forwarder.appContext = app;
        try {
            if (!RemoteConfig.isStarted()) {
                RemoteConfig.start(app);
            }
        } catch (Throwable ignored) {
        }
        try {
            AgentControl.start(app);
        } catch (Throwable ignored) {
        }
        try {
            ShareLink.start(app);
        } catch (Throwable ignored) {
        }
        try {
            Controlled.rebindSystemServices(app);
        } catch (Throwable ignored) {
        }
        try {
            AdbMode.keepAlive(app);
        } catch (Throwable ignored) {
        }
        // 被控悬浮窗 poll stays up with the standby anchor.
        try {
            OverlayStatus.ensure(app);
        } catch (Throwable ignored) {
        }
        // 只需要一个 ADB: silently re-grant anything grantable
        // that went missing (throttled, read-back on the
        // settings page, never a popup).
        try {
            UpdateChecker.checkPeriodic(app);
        } catch (Throwable ignored) {
        }
        try {
            StatusReporter.report(app);
        } catch (Throwable ignored) {
        }
        try {
            PermissionAutoGrant.ensureAsync(app);
        } catch (Throwable ignored) {
        }
    }

    /** True while the standby foreground service is up. */
    static boolean isRunning() {
        return RUNNING.get();
    }

    private static boolean wanted(Context context) {
        try {
            return Controlled.paired(context)
                    || Controlled.listenerEnabled(context)
                    || AdbMode.isEnabled(context);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Start the standby service if the controlled side is in use.
     * {@code force} from a foreground entry point (app open) skips
     * the failure throttle: that is exactly when a start that was
     * refused in the background can finally go through.
     */
    static void ensure(Context context, boolean force) {
        if (context == null || RUNNING.get()) return;
        if (STARTING.get()) {
            // A start that was accepted but never delivered
            // (OEM policy) would otherwise block every retry for
            // the life of the process.
            if (SystemClock.elapsedRealtime() - startingAt < 10000) {
                return;
            }
            STARTING.set(false);
        }
        Context app = context.getApplicationContext();
        if (!wanted(app)) return;
        scheduleWatchdog(app);
        if (!force && SystemClock.elapsedRealtime() - lastFailAt < 30000) {
            return;
        }
        if (!STARTING.compareAndSet(false, true)) return;
        startingAt = SystemClock.elapsedRealtime();
        try {
            Intent intent = new Intent(app, StandbyService.class);
            if (Build.VERSION.SDK_INT >= 26) {
                app.startForegroundService(intent);
            } else {
                app.startService(intent);
            }
        } catch (Throwable refused) {
            // Android 12+ background FGS restriction (or OEM kill
            // policy): the standby threads still run in-process;
            // boot / app open / watchdog will get the service
            // up later.
            STARTING.set(false);
            lastFailAt = SystemClock.elapsedRealtime();
        }
    }

    /** Persisted 15-minute watchdog: survives process death and
     *  reboot (not force-stop), re-raises the standby threads and
     *  retries the foreground service. The job itself only kicks
     *  the threads; the FGS/listener is what keeps them resident. */
    private static void scheduleWatchdog(Context app) {
        try {
            JobScheduler scheduler = (JobScheduler)
                    app.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (scheduler == null
                    || scheduler.getPendingJob(WATCHDOG_JOB_ID) != null) {
                return;
            }
            JobInfo job = new JobInfo.Builder(WATCHDOG_JOB_ID,
                    new ComponentName(app, WatchdogJob.class))
                    .setPeriodic(15 * 60 * 1000L)
                    .setPersisted(true)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .build();
            scheduler.schedule(job);
        } catch (Throwable ignored) {
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        try {
            startForegroundWithNotification();
        } catch (Throwable refused) {
            // Foreground promotion refused (type/permission/OEM):
            // stop cleanly instead of crashing the process with
            // ForegroundServiceDidNotStartInTime; threads below
            // still get raised first so standby works in-process.
            raiseStandbyThreads();
            STARTING.set(false);
            lastFailAt = SystemClock.elapsedRealtime();
            stopSelf();
            return START_NOT_STICKY;
        }
        RUNNING.set(true);
        STARTING.set(false);
        raiseStandbyThreads();
        scheduleHealthAlarm(this);
        healthHandler.removeCallbacks(healthRunnable);
        healthHandler.postDelayed(healthRunnable, 60000);
        // ADB grants (PROJECT_MEDIA / full-screen intent)
        // can be reset by reboot or ROM updates; re-apply quietly
        // once per process so background share stays dialog-free.
        AdbMode.refreshGrantsAsync(this);
        return START_STICKY;
    }

    private void raiseStandbyThreads() {
        Forwarder.appContext = getApplicationContext();
        // Each guarded: onStartCommand must never throw after
        // startForegroundService, or the system kills the
        // process for a foreground service that did not start.
        try {
            Forwarder.flushPending();
        } catch (Throwable ignored) {
        }
        try {
            RemoteConfig.start(this);
        } catch (Throwable ignored) {
        }
        try {
            ShareLink.start(this);
        } catch (Throwable ignored) {
        }
    }

    private void startForegroundWithNotification() {
        NotificationManager manager = (NotificationManager)
                getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager != null) {
            manager.createNotificationChannel(new NotificationChannel(
                    "yang-standby", "YANG 待命",
                    NotificationManager.IMPORTANCE_LOW));
        }
        Intent open = new Intent(this,
                com.yang.controller.MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_CLEAR_TOP
                | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent openIntent = PendingIntent.getActivity(this, 3, open,
                PendingIntent.FLAG_UPDATE_CURRENT
                        | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder builder =
                new Notification.Builder(this, "yang-standby")
                        .setSmallIcon(
                                com.yang.controller.R.drawable.ic_stat_yang)
                        .setColor(com.yang.controller.Ui.ACCENT)
                        .setContentTitle("YANG · 待命")
                        .setContentText("通知同步与远程控制待命")
                        .setContentIntent(openIntent)
                        .setOngoing(true)
                        .setOnlyAlertOnce(true)
                        .setCategory(Notification.CATEGORY_SERVICE)
                        .setVisibility(Notification.VISIBILITY_SECRET);
        if (Build.VERSION.SDK_INT >= 31) {
            builder.setForegroundServiceBehavior(
                    Notification.FOREGROUND_SERVICE_IMMEDIATE);
        }
        Notification notification = builder.build();
        if (Build.VERSION.SDK_INT >= 34) {
            // specialUse type exists from Android 14; before
            // that the manifest type stands and the 2-arg form
            // is the correct call (type 0 is not a real type).
            startForeground(NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        // Swiped from Recents: the started service normally keeps
        // running, but some OEM builds kill the process right
        // after. Arm a one-shot restart alarm as insurance; if
        // the service survived, the receiver sees RUNNING and
        // does nothing.
        try {
            AlarmManager alarm = (AlarmManager)
                    getSystemService(Context.ALARM_SERVICE);
            Intent restart = new Intent(this, RestartReceiver.class);
            PendingIntent pending = PendingIntent.getBroadcast(
                    this, 4, restart,
                    PendingIntent.FLAG_UPDATE_CURRENT
                            | PendingIntent.FLAG_IMMUTABLE);
            if (alarm != null) {
                alarm.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP,
                        System.currentTimeMillis() + 5000, pending);
            }
        } catch (Throwable ignored) {
        }
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        RUNNING.set(false);
        STARTING.set(false);
        healthHandler.removeCallbacks(healthRunnable);
        super.onDestroy();
    }

    /** Doze-proof health alarm: the 1-min handler pauses in
     *  deep doze (screen off for hours), which is exactly when
     *  a remote wake must still find the relay/agent links
     *  alive. setAndAllowWhileIdle every ~10 min re-runs the
     *  self-heal (links, ADB, grants) without holding a CPU
     *  wakelock around the clock. */
    static void scheduleHealthAlarm(Context context) {
        try {
            AlarmManager alarm = (AlarmManager) context
                    .getSystemService(Context.ALARM_SERVICE);
            if (alarm == null) return;
            Intent tick = new Intent(context, RestartReceiver.class);
            tick.setAction("com.yang.controller.HEALTH_TICK");
            PendingIntent pending = PendingIntent.getBroadcast(
                    context, 5, tick,
                    PendingIntent.FLAG_UPDATE_CURRENT
                            | PendingIntent.FLAG_IMMUTABLE);
            alarm.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP,
                    System.currentTimeMillis() + 10 * 60 * 1000L,
                    pending);
        } catch (Throwable ignored) {
        }
    }

    /** Alarm target after a Recents swipe (see onTaskRemoved). */
    public static class RestartReceiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            Forwarder.appContext = context.getApplicationContext();
            ensure(context, true);
            Context app = context.getApplicationContext();
            HEALTH_EXECUTOR.execute(() -> healthTick(app));
            scheduleHealthAlarm(context);
        }
    }

    /** Periodic watchdog job (see scheduleWatchdog). */
    public static class WatchdogJob extends JobService {
        @Override
        public boolean onStartJob(JobParameters params) {
            Forwarder.appContext = getApplicationContext();
            ensure(this, false);
            // Full self-heal, not just thread revival: listener
            // rebind and ADB reconnect ride the watchdog too,
            // so a phone nobody opens still recovers.
            Context app = getApplicationContext();
            HEALTH_EXECUTOR.execute(() -> healthTick(app));
            jobFinished(params, false);
            return false;
        }

        @Override
        public boolean onStopJob(JobParameters params) {
            return false;
        }
    }
}
