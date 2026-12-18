package com.yang.controller;

import android.app.Activity;
import android.app.DownloadManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.Settings;

import com.yang.controller.controlled.Controlled;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * Update check against GET /api/update/android-controller
 * ({version, url, notes}); package/file name unchanged from the
 * merged era, so the channel keeps working. Only URLs on our
 * own server are accepted.
 *
 * Auto-update first: when a newer version is found and the ADB
 * shell is connected (or connects within a short warm-up), the
 * APK downloads straight to the app's external files dir as
 * the fixed yang-update.apk, is verified (size, archive
 * package name == ours, archive version == advertised and
 * newer than installed), then silently installed through the
 * shell (`cp` to /data/local/tmp, `pm install -r`, relaunch —
 * see AdbMode.installApk). The attempt (version + time) is
 * recorded before downloading, so a failing version is not
 * re-downloaded on every launch: auto-retry cools down for
 * {@link #AUTO_COOLDOWN_MS}, manual update stays available.
 *
 * No popup UI: the version row carries the status inline.
 * Tapping it re-checks and forces an auto-update attempt;
 * when that has already failed, tapping downloads via
 * DownloadManager into the system installer (user-initiated,
 * needs REQUEST_INSTALL_PACKAGES).
 *
 * Host integration: quiet check at launch records the result
 * for the version row (已是最新 / 正在更新 / 有新版本…) and
 * kicks off auto-update when possible; tapping the version
 * row calls check(activity, false).
 */
public final class UpdateChecker {

    private static final String BASE = "https://113.44.75.227";
    private static final String UPDATE_FILE = "yang-update.apk";
    private static final long AUTO_COOLDOWN_MS = 6 * 60 * 60 * 1000L;
    private static final long PERIODIC_MS = 6 * 60 * 60 * 1000L;
    private static final int UPDATE_NOTIFICATION_ID = 4402;
    private static final long MIN_APK_BYTES = 100 * 1024L;
    private static final long MAX_APK_BYTES = 200 * 1024 * 1024L;

    private static boolean checking;
    /** Manual DownloadManager download in flight; repeated
     *  taps on the version row must not enqueue duplicates. */
    private static volatile boolean downloading;
    private static long downloadId = -1;
    private static BroadcastReceiver receiver;
    /** Latest version newer than the installed one, "" if none. */
    private static volatile String latestAvailable = "";
    private static volatile String latestUrl = "";
    /** Version-row status: "" before the first check lands. */
    private static volatile String statusText = "";
    private static volatile boolean updating;
    /** Last auto-update attempt failed after downloading /
     *  verifying / installing (manual update is the way in);
     *  the status page banner reads this. Cleared when a
     *  check finds nothing newer or a new attempt starts. */
    private static volatile boolean autoUpdateFailed;
    /** Quiet-check listeners waiting on an in-flight check. */
    private static final java.util.List<
            java.util.function.Consumer<Boolean>> dotListeners =
            new java.util.ArrayList<>();

    private UpdateChecker() {}

    private static volatile String cachedVersionName;

    public static String versionName(Context ctx) {
        String cached = cachedVersionName;
        if (cached != null) return cached;
        try {
            PackageInfo info = ctx.getPackageManager()
                    .getPackageInfo(ctx.getPackageName(), 0);
            cached = info.versionName == null
                    ? "0" : info.versionName;
        } catch (Exception e) {
            cached = "0";
        }
        cachedVersionName = cached;
        return cached;
    }

    /** True when the last check found a newer version. */
    public static boolean hasUpdate() {
        return !latestAvailable.isEmpty();
    }

    /** Newer version found by the last check, "" if none. */
    public static String latestVersion() {
        return latestAvailable;
    }

    /** Version-row status text ("" = not checked yet). */
    public static String statusText() {
        return statusText;
    }

    public static boolean isUpdating() {
        return updating;
    }

    /** True when auto-update tried and failed (see field). */
    public static boolean autoUpdateFailed() {
        return autoUpdateFailed && hasUpdate() && !updating;
    }

    /**
     * Periodic background check (called ~1/min from the standby
     * health tick, throttled to PERIODIC_MS via prefs so it
     * survives process death): when a newer version appears,
     * push a system notification and start the silent ADB
     * auto-update; tapping the notification opens YANG where
     * the version row can finish a manual update.
     */
    public static void checkPeriodic(Context context) {
        if (context == null || checking || updating) return;
        Context app = context.getApplicationContext();
        SharedPreferences prefs = updatePrefs(app);
        long now = System.currentTimeMillis();
        if (now - prefs.getLong("periodic_checked_at", 0) < PERIODIC_MS) {
            return;
        }
        prefs.edit().putLong("periodic_checked_at", now).apply();
        checking = true;
        new Thread(() -> {
            JSONObject result = null;
            try {
                HttpURLConnection conn = (HttpURLConnection)
                        new URL(BASE + "/api/update/android-controller")
                                .openConnection();
                conn.setConnectTimeout(8000);
                conn.setReadTimeout(8000);
                try (InputStream in = conn.getInputStream()) {
                    result = new JSONObject(new String(in.readAllBytes(),
                            java.nio.charset.StandardCharsets.UTF_8));
                }
            } catch (Exception ignored) {
            }
            checking = false;
            if (result == null) return;
            String latest = result.optString("version");
            String url = result.optString("url");
            if (latest.isEmpty() || url.isEmpty()
                    || compareVersions(latest, versionName(app)) <= 0) {
                latestAvailable = "";
                latestUrl = "";
                return;
            }
            latestAvailable = latest;
            latestUrl = url;
            statusText = "有新版本 " + latest + " · 点按更新";
            notifyUpdate(app, latest);
            // Silent install when ADB is available (cooldown in
            // tryAutoUpdateContext prevents re-download loops).
            tryAutoUpdateContext(app, latest, url);
        }, "yang-periodic-update").start();
    }

    private static void notifyUpdate(Context app, String latest) {
        try {
            NotificationManager manager = (NotificationManager)
                    app.getSystemService(Context.NOTIFICATION_SERVICE);
            if (manager == null) return;
            if (Build.VERSION.SDK_INT >= 26) {
                manager.createNotificationChannel(new NotificationChannel(
                        "yang_update", "YANG 更新",
                        NotificationManager.IMPORTANCE_DEFAULT));
            }
            Intent open = new Intent(app, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                            | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            PendingIntent pending = PendingIntent.getActivity(app, 4402,
                    open, PendingIntent.FLAG_UPDATE_CURRENT
                            | PendingIntent.FLAG_IMMUTABLE);
            Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(app, "yang_update")
                    : new Notification.Builder(app);
            manager.notify(UPDATE_NOTIFICATION_ID, builder
                    .setSmallIcon(R.drawable.ic_stat_yang)
                    .setContentTitle("YANG 有新版本 " + latest)
                    .setContentText("点按打开 YANG 更新")
                    .setContentIntent(pending)
                    .setAutoCancel(true)
                    .build());
        } catch (Throwable ignored) {
        }
    }

    private static boolean tryAutoUpdateContext(Context app,
            String latest, String url) {
        if (updating || !url.startsWith(BASE + "/")) return false;
        SharedPreferences prefs = updatePrefs(app);
        if (latest.equals(prefs.getString("attempted_version", ""))
                && System.currentTimeMillis()
                        - prefs.getLong("attempted_at", 0)
                        < AUTO_COOLDOWN_MS) {
            return false;
        }
        updating = true;
        autoUpdateFailed = false;
        statusText = "正在更新到 " + latest + "…";
        new Thread(() -> autoUpdate(app, null, latest, url, true),
                "yang-auto-update").start();
        return true;
    }

    /**
     * Quiet auto-check at launch: records the result for the
     * version row and starts auto-update when a newer version
     * exists. Safe to call while another check is in flight —
     * the listener then rides that check.
     */
    public static void checkQuietly(Activity activity,
            java.util.function.Consumer<Boolean> onResult) {
        if (checking) {
            if (onResult != null) dotListeners.add(onResult);
            return;
        }
        checkInternal(activity, true, onResult);
    }

    public static void check(Activity activity, boolean silent) {
        if (updating) return;
        if (checking) {
            // A quiet launch check is already running: a tap
            // still gets its 正在检查… feedback instead of
            // looking dead (the running check reports as usual).
            if (!silent) statusText = "正在检查…";
            return;
        }
        // Manual tap after auto-update already failed: go
        // straight to download + system installer, no dialog.
        if (!silent && autoUpdateFailed() && !latestUrl.isEmpty()) {
            download(activity, latestAvailable, latestUrl);
            return;
        }
        checkInternal(activity, silent, null);
    }

    private static void checkInternal(Activity activity, boolean silent,
            java.util.function.Consumer<Boolean> onResult) {
        checking = true;
        if (onResult != null) dotListeners.add(onResult);
        if (!silent) statusText = "正在检查…";
        new Thread(() -> {
            JSONObject json = null;
            try {
                HttpURLConnection conn = (HttpURLConnection)
                        new URL(BASE + "/api/update/android-controller")
                                .openConnection();
                conn.setConnectTimeout(8000);
                conn.setReadTimeout(8000);
                try (InputStream in = conn.getInputStream()) {
                    String body = new String(in.readAllBytes(),
                            java.nio.charset.StandardCharsets.UTF_8);
                    json = new JSONObject(body);
                }
            } catch (Exception ignored) {
            }
            final JSONObject result = json;
            activity.runOnUiThread(() -> {
                checking = false;
                if (result == null) {
                    notifyDotListeners();
                    // Also when a manual tap rode this quiet
                    // check and set 正在检查…: never leave that
                    // spinning forever.
                    if (!silent || "正在检查…".equals(statusText)) {
                        statusText = "检查失败，稍后再试";
                    }
                    return;
                }
                String latest = result.optString("version");
                String url = result.optString("url");
                if (latest.isEmpty() || url.isEmpty()) {
                    notifyDotListeners();
                    if (!silent || "正在检查…".equals(statusText)) {
                        statusText = "检查失败，稍后再试";
                    }
                    return;
                }
                boolean newer = compareVersions(latest,
                        versionName(activity)) > 0;
                latestAvailable = newer ? latest : "";
                latestUrl = newer ? url : "";
                if (!newer) {
                    autoUpdateFailed = false;
                    statusText = "已是最新";
                    notifyDotListeners();
                    return;
                }
                notifyDotListeners();
                // Auto-update first (a manual tap bypasses the
                // cooldown); failure lands in the version row,
                // next tap downloads manually. No dialog.
                if (tryAutoUpdate(activity, latest, url, silent,
                        !silent)) {
                    return;
                }
                statusText = "有新版本 " + latest + " · 点按更新";
            });
        }).start();
    }

    // ------------------------------------------------------------ auto update

    /** @return true when an auto-update attempt started (its
     *  failure path falls back to the manual prompt). */
    private static boolean tryAutoUpdate(Activity activity,
                                         String latest, String url,
                                         boolean silent,
                                         boolean force) {
        if (updating || !url.startsWith(BASE + "/")) return false;
        SharedPreferences prefs = updatePrefs(activity);
        String attempted = prefs.getString("attempted_version", "");
        long attemptedAt = prefs.getLong("attempted_at", 0);
        if (!force && latest.equals(attempted)
                && System.currentTimeMillis() - attemptedAt
                        < AUTO_COOLDOWN_MS) {
            // Same version already tried recently: do not
            // re-download it on every launch. A manual tap on
            // the version row forces a fresh attempt.
            return false;
        }
        updating = true;
        autoUpdateFailed = false;
        statusText = "正在更新到 " + latest + "…";
        Context app = activity.getApplicationContext();
        new Thread(() -> autoUpdate(app, activity, latest, url,
                silent), "yang-auto-update").start();
        return true;
    }

    private static void autoUpdate(Context app, Activity activity,
                                   String latest, String url,
                                   boolean silent) {
        try {
            // Only through an already-connected shell; give the
            // warm-up connect a short chance first (the agent
            // long-poll loop is warming it in parallel).
            long deadline = System.currentTimeMillis() + 15000;
            while (!Controlled.adbConnected()) {
                if (System.currentTimeMillis() >= deadline) {
                    autoFailed(app, activity, latest, url, silent,
                            false);
                    return;
                }
                Controlled.prepareAdbInput(app);
                Thread.sleep(500);
            }
            // Record the attempt before downloading (commit:
            // the install may kill this process, and the record
            // is what stops a re-download loop on relaunch).
            updatePrefs(app).edit()
                    .putString("attempted_version", latest)
                    .putLong("attempted_at",
                            System.currentTimeMillis())
                    .commit();
            File apk = downloadApk(app, url);
            if (apk == null || !verifyApk(app, apk, latest)) {
                autoFailed(app, activity, latest, url, silent, true);
                return;
            }
            statusText = "正在安装 " + latest + "…";
            String output = Controlled.silentInstallUpdate(app, apk);
            if (output != null && output.contains("Success")) {
                // Normally unreachable: replacing the package
                // kills this process and the shell relaunches
                // the new version into standby by itself.
                statusText = "更新完成";
                updating = false;
                latestAvailable = "";
                return;
            }
            autoFailed(app, activity, latest, url, silent, true);
        } catch (Throwable e) {
            autoFailed(app, activity, latest, url, silent, true);
        }
    }

    /** Auto path gave up: the version row shows the manual
     *  way in (next tap downloads). {@code recorded} false
     *  (ADB never connected) leaves no attempt record, so the
     *  next launch can auto-try again once ADB is back —
     *  nothing was downloaded. */
    private static void autoFailed(Context app, Activity activity,
                                   String latest, String url,
                                   boolean silent,
                                   boolean recorded) {
        updating = false;
        autoUpdateFailed = recorded;
        statusText = recorded
                ? "自动更新失败 · 点按下载安装"
                : "有新版本 " + latest + " · 点按更新";
    }

    /** Download to the app's external files dir (the ADB shell
     *  can read it; it cannot read private internal storage)
     *  under the fixed update name, via a .part temp file so a
     *  half-download is never installed. @return the APK file
     *  or null. */
    private static File downloadApk(Context app, String url) {
        File dir = app.getExternalFilesDir(null);
        if (dir == null) return null;
        File part = new File(dir, UPDATE_FILE + ".part");
        File apk = new File(dir, UPDATE_FILE);
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(30000);
            if (conn.getResponseCode() != 200) return null;
            // Redirects must stay on our own server.
            if (!conn.getURL().toString().startsWith(BASE + "/")) {
                return null;
            }
            long expected = conn.getContentLengthLong();
            long total = 0;
            try (InputStream in = conn.getInputStream();
                 FileOutputStream out = new FileOutputStream(part)) {
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = in.read(buffer)) >= 0) {
                    total += read;
                    if (total > MAX_APK_BYTES) return null;
                    out.write(buffer, 0, read);
                }
            }
            if (total < MIN_APK_BYTES
                    || (expected > 0 && total != expected)) {
                return null;
            }
            if (apk.exists() && !apk.delete()) return null;
            return part.renameTo(apk) ? apk : null;
        } catch (Exception e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
            if (part.exists()) {
                // Leftover only on failure paths above.
                try {
                    part.delete();
                } catch (Exception ignored) {
                }
            }
        }
    }

    /** Only ever silently install our own package, at exactly
     *  the advertised (newer) version. */
    @SuppressWarnings("deprecation") // versionCode: fine pre/post 28
    private static boolean verifyApk(Context app, File apk,
                                     String latest) {
        try {
            if (apk.length() < MIN_APK_BYTES
                    || apk.length() > MAX_APK_BYTES) {
                return false;
            }
            PackageInfo archive = app.getPackageManager()
                    .getPackageArchiveInfo(apk.getAbsolutePath(), 0);
            if (archive == null
                    || !app.getPackageName()
                            .equals(archive.packageName)
                    || archive.versionName == null
                    || compareVersions(archive.versionName, latest)
                            != 0
                    || compareVersions(archive.versionName,
                            versionName(app)) <= 0) {
                return false;
            }
            PackageInfo installed = app.getPackageManager()
                    .getPackageInfo(app.getPackageName(), 0);
            return archive.versionCode > installed.versionCode;
        } catch (Exception e) {
            return false;
        }
    }

    private static SharedPreferences updatePrefs(Context context) {
        return context.getSharedPreferences(
                "yang_update", Context.MODE_PRIVATE);
    }

    // ------------------------------------------------------------ manual update

    private static void notifyDotListeners() {
        java.util.List<java.util.function.Consumer<Boolean>> pending =
                new java.util.ArrayList<>(dotListeners);
        dotListeners.clear();
        for (java.util.function.Consumer<Boolean> listener : pending) {
            listener.accept(hasUpdate());
        }
    }

    private static void download(Activity activity, String latest,
                                 String url) {
        if (downloading) {
            statusText = "正在下载 " + latest + "…";
            return;
        }
        if (!url.startsWith(BASE + "/")) {
            statusText = "更新地址异常";
            return;
        }
        DownloadManager manager = (DownloadManager)
                activity.getSystemService(Context.DOWNLOAD_SERVICE);
        if (manager == null) {
            statusText = "下载失败 · 点按重试";
            return;
        }
        String fileName = "Yang-" + latest + ".apk";
        DownloadManager.Request request =
                new DownloadManager.Request(Uri.parse(url));
        request.setTitle("YANG " + latest);
        request.setDescription("正在下载更新");
        request.setNotificationVisibility(
                DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
        request.setDestinationInExternalPublicDir(
                Environment.DIRECTORY_DOWNLOADS, fileName);
        request.setMimeType("application/vnd.android.package-archive");
        try {
            downloadId = manager.enqueue(request);
        } catch (Exception e) {
            statusText = "下载失败 · 点按重试";
            return;
        }
        downloading = true;
        statusText = "正在下载 " + latest + "…";
        registerReceiver(activity, manager);
    }

    private static void registerReceiver(Activity activity,
                                         DownloadManager manager) {
        unregisterReceiver(activity);
        receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context ctx, Intent intent) {
                long id = intent.getLongExtra(
                        DownloadManager.EXTRA_DOWNLOAD_ID, -1);
                if (id != downloadId) return;
                downloading = false;
                unregisterReceiver(activity);
                Uri uri = downloadedUri(manager, id);
                if (uri == null) {
                    statusText = "下载更新失败 · 点按重试";
                    return;
                }
                install(activity, uri);
            }
        };
        IntentFilter filter = new IntentFilter(
                DownloadManager.ACTION_DOWNLOAD_COMPLETE);
        if (Build.VERSION.SDK_INT >= 33) {
            activity.registerReceiver(receiver, filter,
                    Context.RECEIVER_EXPORTED);
        } else {
            activity.registerReceiver(receiver, filter);
        }
    }

    private static void unregisterReceiver(Activity activity) {
        if (receiver == null) return;
        try {
            activity.unregisterReceiver(receiver);
        } catch (Exception ignored) {
        }
        receiver = null;
    }

    private static Uri downloadedUri(DownloadManager manager, long id) {
        DownloadManager.Query query =
                new DownloadManager.Query().setFilterById(id);
        try (Cursor cursor = manager.query(query)) {
            if (cursor != null && cursor.moveToFirst()) {
                int status = cursor.getInt(cursor.getColumnIndexOrThrow(
                        DownloadManager.COLUMN_STATUS));
                if (status == DownloadManager.STATUS_SUCCESSFUL) {
                    return manager.getUriForDownloadedFile(id);
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static void install(Activity activity, Uri uri) {
        if (Build.VERSION.SDK_INT >= 26
                && !activity.getPackageManager()
                        .canRequestPackageInstalls()) {
            statusText = "请允许安装应用后重新点按更新";
            try {
                activity.startActivity(new Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:"
                                + activity.getPackageName())));
            } catch (Exception ignored) {
            }
            return;
        }
        Intent intent = new Intent(Intent.ACTION_VIEW);
        intent.setDataAndType(uri,
                "application/vnd.android.package-archive");
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            activity.startActivity(intent);
        } catch (Exception e) {
            statusText = "无法打开系统安装器";
        }
    }

    /** Numeric dotted compare, so 3.10 > 3.9 (mirrors notify app). */
    static int compareVersions(String a, String b) {
        String[] left = a.split("\\.");
        String[] right = b.split("\\.");
        for (int i = 0; i < Math.max(left.length, right.length); i++) {
            int l = i < left.length ? parsePart(left[i]) : 0;
            int r = i < right.length ? parsePart(right[i]) : 0;
            if (l != r) return Integer.compare(l, r);
        }
        return 0;
    }

    private static int parsePart(String part) {
        try {
            return Integer.parseInt(part.replaceAll("[^0-9].*$", ""));
        } catch (Exception e) {
            return 0;
        }
    }
}
