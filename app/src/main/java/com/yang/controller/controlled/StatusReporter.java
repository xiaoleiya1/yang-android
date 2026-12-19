package com.yang.controller.controlled;

import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.TrafficStats;
import android.os.BatteryManager;
import android.os.Build;
import android.os.PowerManager;
import org.json.JSONObject;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/** Reports backup-phone state (battery / screen / network)
 *  to the server once a minute from the health tick, so the
 *  iPhone home card + widget can show it and the server can
 *  push offline / WiFi-to-cellular / low-battery alerts. */
final class StatusReporter {
    private static final java.util.concurrent.ExecutorService
            EXECUTOR = java.util.concurrent.Executors
                    .newSingleThreadExecutor(runnable -> {
                        Thread thread = new Thread(runnable,
                                "yang-status");
                        thread.setDaemon(true);
                        return thread;
                    });
    private static volatile long lastRx = -1;
    private static volatile long lastTx = -1;
    private static volatile long lastAt = 0;

    static void report(Context context) {
        if (context == null) return;
        Context app = context.getApplicationContext();
        EXECUTOR.execute(() -> {
            try {
                String token = ControlledStore.token(app);
                if (token == null || token.isEmpty()) return;
                JSONObject body = collect(app);
                HttpURLConnection conn = (HttpURLConnection)
                        new URL("https://113.44.75.227/api/android/status")
                                .openConnection();
                conn.setRequestMethod("POST");
                conn.setConnectTimeout(8000);
                conn.setReadTimeout(8000);
                conn.setRequestProperty("Authorization",
                        "Bearer " + token);
                conn.setRequestProperty("content-type",
                        "application/json");
                conn.setDoOutput(true);
                try (OutputStream out = conn.getOutputStream()) {
                    out.write(body.toString()
                            .getBytes(StandardCharsets.UTF_8));
                }
                Forwarder.drain(conn, conn.getResponseCode());
            } catch (Throwable ignored) {
            }
        });
    }

    private static JSONObject collect(Context app) throws Exception {
        JSONObject body = new JSONObject();
        body.put("model", Build.MODEL == null ? "" : Build.MODEL);
        Intent battery = app.registerReceiver(null,
                new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (battery != null) {
            int level = battery.getIntExtra(
                    BatteryManager.EXTRA_LEVEL, -1);
            int scale = battery.getIntExtra(
                    BatteryManager.EXTRA_SCALE, 100);
            if (level >= 0 && scale > 0) {
                body.put("battery", level * 100 / scale);
            }
            int status = battery.getIntExtra(
                    BatteryManager.EXTRA_STATUS, -1);
            body.put("charging",
                    status == BatteryManager.BATTERY_STATUS_CHARGING
                    || status == BatteryManager.BATTERY_STATUS_FULL);
        }
        PowerManager power = (PowerManager)
                app.getSystemService(Context.POWER_SERVICE);
        body.put("screen_on",
                power != null && power.isInteractive());
        KeyguardManager keyguard = (KeyguardManager)
                app.getSystemService(Context.KEYGUARD_SERVICE);
        body.put("locked",
                keyguard != null && keyguard.isKeyguardLocked());
        body.put("network", networkType(app));
        body.put("channel", AdbInput.currentChannel());
        body.put("lan_ip", Diagnostics.lanIp(app));
        body.put("lan_listening", LanServer.isListening());
        body.put("lan_watching", LanServer.isWatching());
        body.put("relay_online", ShareLink.relayOnline);
        body.put("relay_viewers", ShareLink.relayViewers);
        // Paired != connected, enabled != connected: report
        // both layers from their real sources (pairing flag
        // set only after a successful pair; system
        // enabled-accessibility-services list), same sources
        // Diagnostics uses for these field names.
        body.put("adb_paired", AdbMode.isPaired(app));
        body.put("adb_connected", AdbMode.isConnected());
        body.put("accessibility_enabled",
                Controlled.accessibilityEnabled(app));
        body.put("accessibility_connected",
                AgentAccessibilityService.isConnected());
        body.put("wake_method", Wake.lastMethod);
        body.put("version", Diagnostics.versionName(app));
        long rx = TrafficStats.getTotalRxBytes();
        long tx = TrafficStats.getTotalTxBytes();
        long now = System.currentTimeMillis();
        if (lastRx >= 0 && now > lastAt && rx >= lastRx
                && tx >= lastTx) {
            double seconds = (now - lastAt) / 1000.0;
            body.put("rx_bps", (rx - lastRx) / seconds);
            body.put("tx_bps", (tx - lastTx) / seconds);
        }
        lastRx = rx; lastTx = tx; lastAt = now;
        return body;
    }

    private static String networkType(Context app) {
        try {
            ConnectivityManager cm = (ConnectivityManager)
                    app.getSystemService(
                            Context.CONNECTIVITY_SERVICE);
            if (cm == null) return "none";
            Network network = cm.getActiveNetwork();
            if (network == null) return "none";
            NetworkCapabilities caps =
                    cm.getNetworkCapabilities(network);
            if (caps == null) return "none";
            if (caps.hasTransport(
                    NetworkCapabilities.TRANSPORT_WIFI)) {
                return "wifi";
            }
            if (caps.hasTransport(
                    NetworkCapabilities.TRANSPORT_CELLULAR)) {
                return "cellular";
            }
            if (caps.hasTransport(
                    NetworkCapabilities.TRANSPORT_ETHERNET)) {
                return "ethernet";
            }
            return "other";
        } catch (Throwable e) {
            return "none";
        }
    }
}
