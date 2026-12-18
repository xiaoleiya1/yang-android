package com.yang.controller.controlled;

import android.app.Notification;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.Icon;
import android.os.Bundle;
import android.os.Parcelable;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import java.io.ByteArrayOutputStream;

/** Forwards every Android notification (except our own and ongoing
 *  system ones) to the iPhone through the workbench server. */
public class NotifyListener extends NotificationListenerService {
    /** True while the system actually has us bound. The
     *  settings toggle can say enabled while the binding is
     *  dead (ROM kill, update) — the status page and the
     *  health tick use this to tell the two apart. */
    static volatile boolean connected;
    // Last forwarded content per notification key. Apps re-post the
    // same notification as it updates (progress, unread counts);
    // forwarding every re-post spams the iPhone with duplicates.
    private static final java.util.Map<String, String> LAST_SENT =
            new java.util.HashMap<>();
    private static final java.util.Map<String, Long> LAST_SENT_AT =
            new java.util.HashMap<>();
    /** Original tap intents by forwarded id, so tapping the
     *  Bark notice on the iPhone replays the real notification
     *  tap here and lands in the app/chat (2026-12-18). */
    private static final java.util.Map<String, PendingIntent>
            TAP_INTENTS = new java.util.LinkedHashMap<>();
    private static final java.util.Map<String, String>
            TAP_PACKAGES = new java.util.HashMap<>();
    /** App labels by package (5.2): PackageManager IPC +
     *  label load on every notification, on the main thread. */
    private static final java.util.Map<String, String> APP_NAMES =
            new java.util.concurrent.ConcurrentHashMap<>();
    /** Post-filter work (app label, keyword render, avatar
     *  PNG encode) off the main thread, in arrival order.
     *  Bounded: on overflow the notification still forwards,
     *  just without an avatar, inline. */
    private static final java.util.concurrent.ThreadPoolExecutor
            WORKER = new java.util.concurrent.ThreadPoolExecutor(
                    1, 1, 0L,
                    java.util.concurrent.TimeUnit.MILLISECONDS,
                    new java.util.concurrent.ArrayBlockingQueue<>(64),
                    runnable -> {
                        Thread thread = new Thread(runnable,
                                "yang-notify-worker");
                        thread.setDaemon(true);
                        return thread;
                    },
                    new java.util.concurrent.ThreadPoolExecutor
                            .AbortPolicy());

    static String registerTap(String key, String pkg,
                              PendingIntent intent) {
        if (intent == null) return null;
        String nid = Integer.toHexString(
                (key + "|" + System.currentTimeMillis()).hashCode());
        synchronized (TAP_INTENTS) {
            TAP_INTENTS.put(nid, intent);
            TAP_PACKAGES.put(nid, pkg);
            while (TAP_INTENTS.size() > 50) {
                String first = TAP_INTENTS.keySet()
                        .iterator().next();
                TAP_INTENTS.remove(first);
                TAP_PACKAGES.remove(first);
            }
        }
        return nid;
    }

    static String tapNotification(Context context, String nid,
                                  String pkg) throws Exception {
        PendingIntent intent;
        String storedPkg;
        synchronized (TAP_INTENTS) {
            intent = TAP_INTENTS.get(nid);
            storedPkg = TAP_PACKAGES.get(nid);
        }
        if (intent != null) {
            intent.send();
            return "已模拟点通知";
        }
        String target = pkg == null || pkg.isEmpty()
                ? storedPkg : pkg;
        if (target != null && !target.isEmpty()) {
            Intent launch = context.getPackageManager()
                    .getLaunchIntentForPackage(target);
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                context.startActivity(launch);
                return "通知已过期，已打开软件";
            }
        }
        throw new Exception("通知已过期");
    }
    @Override
    public void onListenerConnected() {
        super.onListenerConnected();
        connected = true;
        Forwarder.appContext = getApplicationContext();
        // Keep remote settings syncing even when the activity has
        // never been opened in this process.
        RemoteConfig.start(this);
        // Standby link for web-initiated screen sharing; this
        // system-bound service keeps the process (and socket) alive.
        ShareLink.start(this);
        StandbyService.ensure(this, false);
    }

    @Override
    public void onListenerDisconnected() {
        connected = false;
        super.onListenerDisconnected();
        // System dropped the binding (ROM kill / update) while
        // the toggle may still say enabled: ask for a rebind
        // right away (throttled in Controlled) instead of
        // silently stopping notification forwarding until the
        // user happens to open the app.
        try {
            Controlled.rebindSystemServices(this);
        } catch (Throwable ignored) {
        }
        try {
            StandbyService.ensure(this, false);
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        Forwarder.appContext = getApplicationContext();
        // Cloud master switch off: paused. The listener stays
        // bound (standby/agent unaffected); forwarding resumes
        // by itself when the cloud switches it back on.
        if (!ControlledStore.notifyEnabled(this)) return;
        if (sbn == null || sbn.getPackageName() == null) return;
        if (sbn.getPackageName().equals(getPackageName())) return;
        if (ControlledStore.disabledApps(this).contains(sbn.getPackageName())) return;
        Notification notification = sbn.getNotification();
        if (notification == null) return;
        if ((notification.flags & Notification.FLAG_ONGOING_EVENT) != 0) return;
        Bundle extras = notification.extras;
        if (extras == null) return;
        CharSequence titleText = extras.getCharSequence(Notification.EXTRA_TITLE);
        String title = titleText == null ? "" : titleText.toString();
        CharSequence text = extras.getCharSequence(Notification.EXTRA_TEXT);
        if (text == null) text = extras.getCharSequence(Notification.EXTRA_BIG_TEXT);
        if (text == null) text = extras.getCharSequence(Notification.EXTRA_SUB_TEXT);
        if (text == null) {
            // InboxStyle (mail digests etc.): join the lines.
            CharSequence[] lines =
                    extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES);
            if (lines != null && lines.length > 0) {
                StringBuilder joined = new StringBuilder();
                for (CharSequence line : lines) {
                    if (line == null) continue;
                    if (joined.length() > 0) joined.append(" · ");
                    joined.append(line);
                }
                text = joined.toString();
            }
        }
        String body = text == null ? "" : text.toString();
        // MessagingStyle (WeChat etc.): latest message from extras.
        try {
            Parcelable[] messages =
                    extras.getParcelableArray(Notification.EXTRA_MESSAGES);
            if (messages != null && messages.length > 0
                    && messages[messages.length - 1] instanceof Bundle) {
                Bundle last = (Bundle) messages[messages.length - 1];
                CharSequence msgText = last.getCharSequence("text");
                if (msgText != null) body = msgText.toString();
                String sender = senderName(last);
                if (title.isEmpty() && !sender.isEmpty()) {
                    title = sender;
                } else if (!sender.isEmpty() && !sender.equals(title)
                        && !body.startsWith(sender)) {
                    // Group chat: title is the group, keep who spoke.
                    body = sender + "：" + body;
                }
            }
        } catch (Exception ignored) {
        }
        // Group summaries carry no text; the child notifications do.
        if ((notification.flags & Notification.FLAG_GROUP_SUMMARY) != 0
                && body.isEmpty()) return;
        if (title.isEmpty() && body.isEmpty()) return;
        // Skip an identical re-post of the same notification within
        // two minutes; a changed body (new message) still forwards.
        String key = sbn.getKey() == null
                ? sbn.getPackageName() + "/" + sbn.getId() : sbn.getKey();
        String fingerprint = title + "\n" + body;
        long now = System.currentTimeMillis();
        synchronized (LAST_SENT) {
            Long at = LAST_SENT_AT.get(key);
            if (fingerprint.equals(LAST_SENT.get(key)) && at != null
                    && now - at < 120_000) {
                return;
            }
            if (LAST_SENT.size() > 200) {
                LAST_SENT.clear();
                LAST_SENT_AT.clear();
            }
            LAST_SENT.put(key, fingerprint);
            LAST_SENT_AT.put(key, now);
        }
        // 5.2: everything below (PackageManager label, prefs
        // keyword/template reads, 144x144 avatar PNG encode)
        // used to run inline in this main-thread callback.
        // The cheap filter + dedup above stays; the rest runs
        // on the worker, preserving arrival order.
        final String pkg = sbn.getPackageName();
        final String finalTitle = title;
        final String finalBody = body;
        final Notification finalNotification = notification;
        final String finalKey = key;
        Runnable work = () -> {
            String app = appName(pkg);
            // Keyword mode: only-forward / never-forward
            // containing words. The app name is part of the
            // haystack so a keyword like 微信 matches every
            // WeChat notification.
            if (!ControlledStore.shouldForward(this,
                    app + " " + finalTitle, finalBody)) {
                return;
            }
            String rendered = ControlledStore.template(this)
                    .replace("{软件}", app)
                    .replace("{标题}", finalTitle)
                    .replace("{内容}", finalBody)
                    .replace("{app}", app)
                    .replace("{title}", finalTitle)
                    .replace("{body}", finalBody);
            String nid = registerTap(finalKey, pkg,
                    finalNotification.contentIntent);
            Forwarder.send(rendered, finalBody, pkg,
                    avatarPng(finalNotification),
                    ControlledStore.isLong(this,
                            app + " " + finalTitle, finalBody),
                    nid);
        };
        try {
            WORKER.execute(work);
        } catch (java.util.concurrent
                .RejectedExecutionException storm) {
            // Worker saturated: forward without avatar rather
            // than dropping or stalling the main thread on a
            // PNG encode.
            String app = appName(pkg);
            if (ControlledStore.shouldForward(this,
                    app + " " + finalTitle, finalBody)) {
                String rendered = ControlledStore.template(this)
                        .replace("{软件}", app)
                        .replace("{标题}", finalTitle)
                        .replace("{内容}", finalBody)
                        .replace("{app}", app)
                        .replace("{title}", finalTitle)
                        .replace("{body}", finalBody);
                String nid = registerTap(finalKey, pkg,
                        finalNotification.contentIntent);
                Forwarder.send(rendered, finalBody, pkg, null,
                        ControlledStore.isLong(this,
                                app + " " + finalTitle,
                                finalBody),
                        nid);
            }
        }
    }

    /** MessagingStyle sender: CharSequence on older Android, a
     *  Person parcelable on newer; read whichever is present. */
    private static String senderName(Bundle message) {
        CharSequence sender = message.getCharSequence("sender");
        if (sender != null) return sender.toString();
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            Object person = message.getParcelable("sender_person");
            if (person instanceof android.app.Person) {
                CharSequence name = ((android.app.Person) person).getName();
                if (name != null) return name.toString();
            }
        }
        return "";
    }

    /** Sender avatar = notification large icon, as PNG bytes. */
    private byte[] avatarPng(Notification notification) {
        Bitmap bitmap = null;
        try {
            Icon icon = notification.getLargeIcon();
            if (icon == null) return null;
            Drawable drawable = icon.loadDrawable(this);
            if (drawable == null) return null;
            bitmap = Bitmap.createBitmap(144, 144, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bitmap);
            drawable.setBounds(0, 0, 144, 144);
            drawable.draw(canvas);
            ByteArrayOutputStream out =
                    new ByteArrayOutputStream(16 * 1024);
            bitmap.compress(Bitmap.CompressFormat.PNG, 90, out);
            return out.toByteArray();
        } catch (Exception e) {
            return null;
        } finally {
            if (bitmap != null) bitmap.recycle();
        }
    }

    private String appName(String pkg) {
        String cached = APP_NAMES.get(pkg);
        if (cached != null) return cached;
        try {
            PackageManager pm = getPackageManager();
            ApplicationInfo info = pm.getApplicationInfo(pkg, 0);
            String name = pm.getApplicationLabel(info).toString();
            if (APP_NAMES.size() > 256) APP_NAMES.clear();
            APP_NAMES.put(pkg, name);
            return name;
        } catch (Exception e) {
            return pkg;
        }
    }
}
