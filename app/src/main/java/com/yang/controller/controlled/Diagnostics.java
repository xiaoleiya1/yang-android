package com.yang.controller.controlled;

import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.wifi.WifiManager;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Environment;
import android.os.StatFs;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.net.Inet4Address;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/** 诊断 (2.5, expanded): one structured snapshot for the
 *  agent `diagnostics` command and the home 诊断 card —
 *  version, screen/wake, channels （局域网 ADB / 远程无障碍 /
 *  relay), ADB, permissions, sharing bitrate adaptation,
 *  battery/network/storage/memory, cloud config mirror and
 *  installed-app count. Never includes tokens or credentials. */
final class Diagnostics {
    private Diagnostics() {
    }

    static JSONObject json(Context context) {
        Context app = context.getApplicationContext();
        JSONObject out = new JSONObject();
        try {
            out.put("version", versionName(app));
            out.put("version_code", versionCode(app));
            out.put("model", Build.MODEL == null ? "" : Build.MODEL);
            out.put("android", Build.VERSION.RELEASE);
            out.put("sdk", Build.VERSION.SDK_INT);
            out.put("paired", Controlled.paired(app));
            out.put("token_expired", Controlled.tokenExpired(app));
            out.put("wake", Wake.json(app));
            out.put("standby_service", StandbyService.isRunning());
            out.put("listener_enabled",
                    Controlled.listenerEnabled(app));
            out.put("listener_connected",
                    Controlled.listenerConnected(app));
            out.put("accessibility_enabled",
                    Controlled.accessibilityEnabled(app));
            out.put("accessibility_connected",
                    Controlled.accessibilityConnected());
            out.put("notify_enabled", Controlled.notifyEnabled(app));
            out.put("pending_pushes",
                    Controlled.pendingPushCount(app));
            out.put("overlay_enabled", Controlled.overlayEnabled(app));
            out.put("overlay_granted", Controlled.overlayGranted(app));
            out.put("granting", Controlled.grantingPermissions());
            out.put("grant_summary", Controlled.grantSummary());
            out.put("permissions",
                    PermissionAutoGrant.statusJson(app));
            Controlled.AdbStatus adb = Controlled.adbStatus(app);
            JSONObject adbJson = new JSONObject();
            adbJson.put("wireless_debugging", adb.wirelessDebuggingOn);
            adbJson.put("paired", adb.paired);
            adbJson.put("enabled", adb.enabled);
            adbJson.put("connected", adb.connected);
            adbJson.put("connecting", adb.connecting);
            adbJson.put("project_media", adb.projectMediaAllowed);
            adbJson.put("last_connected_at", adb.lastConnectedAt);
            adbJson.put("last_failure", adb.lastFailure);
            out.put("adb", adbJson);
            Controlled.ControlStatus control =
                    Controlled.controlStatus();
            JSONObject channels = new JSONObject();
            channels.put("current", AdbInput.currentChannel());
            channels.put("rule",
                    "局域网=ADB，非局域网=无障碍（不可用时 ADB 兜底）");
            channels.put("lan_ip", lanIp(app));
            channels.put("lan_port", LanServer.PORT);
            channels.put("lan_listening", LanServer.isListening());
            channels.put("lan_nsd", LanServer.nsdRegistered());
            channels.put("lan_watching", control.lanWatching);
            channels.put("lan_client", LanServer.clientState());
            channels.put("relay_online", control.relayOnline);
            channels.put("relay_viewers", control.relayViewers);
            channels.put("relay_owners", control.relayOwners);
            channels.put("relay_guests", control.relayGuests);
            channels.put("agent_ws_connected",
                    control.agentWsConnected);
            channels.put("agent_ws_healthy", control.agentWsHealthy);
            channels.put("agent_channel_reason",
                    control.agentChannelReason);
            channels.put("agent_command", control.agentCommand);
            channels.put("agent_last_command",
                    control.agentLastCommand);
            channels.put("agent_last_at", control.agentLastAt);
            channels.put("input_counts", AdbInput.countsJson());
            out.put("channels", channels);
            out.put("sharing", ScreenShareService.statsJson());
            out.put("relay_writer", ShareLink.writerStatsJson());
            out.put("network", networkType(app));
            out.put("battery", batteryJson(app));
            out.put("storage", storageJson());
            out.put("memory", memoryJson(app));
            out.put("config", configJson(app));
            out.put("apps_count", installedApps(app).size());
            out.put("foreground_package",
                    AgentAccessibilityService.foregroundPackage());
        } catch (Exception ignored) {
        }
        return out;
    }

    /** Cloud config mirror (read-only values, no token). */
    static JSONObject configJson(Context app) {
        JSONObject out = new JSONObject();
        try {
            out.put("notify_enabled", Controlled.notifyEnabled(app));
            out.put("template", ControlledStore.template(app));
            out.put("keyword_mode", ControlledStore.keywordMode(app));
            out.put("keywords",
                    new JSONArray(ControlledStore.keywords(app)));
            out.put("long_keywords", new JSONArray(
                    ControlledStore.longKeywords(app)));
            out.put("disabled_apps", new JSONArray(
                    new ArrayList<>(ControlledStore.disabledApps(app))));
            out.put("push_mode_configured",
                    ControlledStore.pushModeConfigured(app));
            out.put("push_rule_android",
                    ControlledStore.pushRuleAndroid(app));
            out.put("push_last_channel",
                    ControlledStore.pushChannelLast(app));
            out.put("config_updated_at",
                    ControlledStore.configUpdatedAt(app));
            out.put("config_acked_at",
                    ControlledStore.configAckedUpdatedAt(app));
            out.put("icon_sync_requested_at",
                    ControlledStore.iconSyncRequestedAt(app));
            out.put("overlay_enabled", Controlled.overlayEnabled(app));
            out.put("adb_enabled", AdbMode.isEnabled(app));
            out.put("adb_paired", AdbMode.isPaired(app));
            out.put("version", versionName(app));
        } catch (Exception ignored) {
        }
        return out;
    }

    /** Every installed app (system included): label, package,
     *  version, system/launcher/enabled flags. */
    static JSONArray listAppsJson(Context app) {
        JSONArray out = new JSONArray();
        try {
            List<JSONObject> rows = new ArrayList<>();
            for (ApplicationInfo info : installedApps(app)) {
                JSONObject row = new JSONObject();
                row.put("package", info.packageName);
                row.put("label", String.valueOf(
                        info.loadLabel(app.getPackageManager())));
                row.put("system", (info.flags
                        & ApplicationInfo.FLAG_SYSTEM) != 0);
                row.put("enabled", info.enabled);
                row.put("launcher", app.getPackageManager()
                        .getLaunchIntentForPackage(
                                info.packageName) != null);
                try {
                    PackageInfo pkg = app.getPackageManager()
                            .getPackageInfo(info.packageName, 0);
                    row.put("version", pkg.versionName == null
                            ? "" : pkg.versionName);
                } catch (Exception ignored) {
                    row.put("version", "");
                }
                rows.add(row);
            }
            rows.sort((a, b) -> a.optString("label")
                    .compareToIgnoreCase(b.optString("label")));
            for (JSONObject row : rows) out.put(row);
        } catch (Exception ignored) {
        }
        return out;
    }

    static List<ApplicationInfo> installedApps(Context app) {
        try {
            return app.getPackageManager()
                    .getInstalledApplications(0);
        } catch (Throwable e) {
            return new ArrayList<>();
        }
    }

    private static volatile String cachedLanIp = "";
    private static volatile long cachedLanIpAt;

    /** LAN IPv4 (Wi-Fi first), "" when not on a LAN.
     *  5.2: 2s cache — the status page asked every second and
     *  the fallback enumerates every network interface; a
     *  Wi-Fi drop still shows within one collect cycle. */
    static String lanIp(Context app) {
        long now = System.currentTimeMillis();
        if (now - cachedLanIpAt < 2000) return cachedLanIp;
        String ip = lanIpUncached(app);
        cachedLanIp = ip;
        cachedLanIpAt = now;
        return ip;
    }

    private static String lanIpUncached(Context app) {
        try {
            WifiManager wifi = (WifiManager) app
                    .getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            if (wifi != null && wifi.getConnectionInfo() != null) {
                int ip = wifi.getConnectionInfo().getIpAddress();
                if (ip != 0) {
                    return String.format(Locale.ROOT,
                            "%d.%d.%d.%d", ip & 0xff,
                            (ip >> 8) & 0xff, (ip >> 16) & 0xff,
                            (ip >> 24) & 0xff);
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            for (NetworkInterface iface : Collections.list(
                    NetworkInterface.getNetworkInterfaces())) {
                if (!iface.isUp() || iface.isLoopback()) continue;
                for (java.net.InetAddress addr : Collections.list(
                        iface.getInetAddresses())) {
                    if (addr instanceof Inet4Address
                            && addr.isSiteLocalAddress()) {
                        return addr.getHostAddress();
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    static String networkType(Context app) {
        try {
            ConnectivityManager cm = (ConnectivityManager) app
                    .getSystemService(Context.CONNECTIVITY_SERVICE);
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

    private static JSONObject batteryJson(Context app) {
        JSONObject out = new JSONObject();
        try {
            Intent battery = app.registerReceiver(null,
                    new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (battery != null) {
                int level = battery.getIntExtra(
                        BatteryManager.EXTRA_LEVEL, -1);
                int scale = battery.getIntExtra(
                        BatteryManager.EXTRA_SCALE, 100);
                if (level >= 0 && scale > 0) {
                    out.put("level", level * 100 / scale);
                }
                int status = battery.getIntExtra(
                        BatteryManager.EXTRA_STATUS, -1);
                out.put("charging", status
                        == BatteryManager.BATTERY_STATUS_CHARGING
                        || status
                        == BatteryManager.BATTERY_STATUS_FULL);
                out.put("temperature_c", battery.getIntExtra(
                        BatteryManager.EXTRA_TEMPERATURE, 0) / 10.0);
            }
            out.put("ignoring_battery_optimizations",
                    Controlled.batteryOk(app));
        } catch (Exception ignored) {
        }
        return out;
    }

    private static JSONObject storageJson() {
        JSONObject out = new JSONObject();
        try {
            File dir = Environment.getDataDirectory();
            StatFs stat = new StatFs(dir.getPath());
            out.put("free_bytes", stat.getAvailableBytes());
            out.put("total_bytes", stat.getTotalBytes());
        } catch (Exception ignored) {
        }
        return out;
    }

    private static JSONObject memoryJson(Context app) {
        JSONObject out = new JSONObject();
        try {
            ActivityManager manager = (ActivityManager) app
                    .getSystemService(Context.ACTIVITY_SERVICE);
            if (manager != null) {
                ActivityManager.MemoryInfo info =
                        new ActivityManager.MemoryInfo();
                manager.getMemoryInfo(info);
                out.put("avail_bytes", info.availMem);
                out.put("total_bytes", info.totalMem);
                out.put("low_memory", info.lowMemory);
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    static String versionName(Context app) {
        try {
            PackageInfo info = app.getPackageManager()
                    .getPackageInfo(app.getPackageName(), 0);
            return info.versionName == null ? "" : info.versionName;
        } catch (Exception e) {
            return "";
        }
    }

    private static long versionCode(Context app) {
        try {
            PackageInfo info = app.getPackageManager()
                    .getPackageInfo(app.getPackageName(), 0);
            return Build.VERSION.SDK_INT >= 28
                    ? info.getLongVersionCode() : info.versionCode;
        } catch (Exception e) {
            return 0;
        }
    }

    /** Plain-text summary for the home 诊断 card / clipboard. */
    static String text(Context app) {
        JSONObject d = json(app);
        JSONObject wake = d.optJSONObject("wake");
        JSONObject ch = d.optJSONObject("channels");
        JSONObject adb = d.optJSONObject("adb");
        JSONObject perm = d.optJSONObject("permissions");
        JSONObject share = d.optJSONObject("sharing");
        StringBuilder sb = new StringBuilder();
        sb.append("YANG ").append(d.optString("version"))
                .append(" · ").append(d.optString("model"))
                .append(" · Android ").append(d.optString("android"))
                .append('\n');
        sb.append("配对 ").append(d.optBoolean("paired") ? "已配对" : "未配对")
                .append(" · 待命服务 ")
                .append(d.optBoolean("standby_service") ? "运行中" : "未运行")
                .append(" · 待发送 ").append(d.optInt("pending_pushes"))
                .append('\n');
        if (wake != null) {
            sb.append("屏幕 ").append(wake.optBoolean("screen_on")
                            ? "亮屏" : "熄屏")
                    .append(wake.optBoolean("locked") ? " · 锁屏" : " · 未锁")
                    .append(" · 上次唤醒 ")
                    .append(wake.optString("last_method", "无"))
                    .append(wake.optBoolean("last_ok") ? " 成功" : "")
                    .append('\n');
        }
        if (ch != null) {
            sb.append("通道 ").append(ch.optString("current"))
                    .append("（").append(ch.optString("rule"))
                    .append("）\n");
            sb.append("局域网 ").append(ch.optString("lan_ip", "无"))
                    .append(':').append(ch.optInt("lan_port"))
                    .append(ch.optBoolean("lan_listening")
                            ? " 监听中" : " 未监听")
                    .append(" · 客户端 ")
                    .append(ch.optString("lan_client"))
                    .append('\n');
            sb.append("远程 relay ")
                    .append(ch.optBoolean("relay_online")
                            ? "在线" : "离线")
                    .append(" · 观看 ").append(ch.optInt("relay_viewers"))
                    .append(" · 指令通道 ")
                    .append(ch.optBoolean("agent_ws_healthy")
                            ? "健康" : "重连中")
                    .append('\n');
        }
        if (adb != null) {
            sb.append("ADB ").append(adb.optBoolean("connected")
                            ? "已连接" : adb.optBoolean("paired")
                            ? "已配对未连接" : "未配对")
                    .append(" · 无障碍 ")
                    .append(d.optBoolean("accessibility_connected")
                            ? "已连接" : d.optBoolean(
                                    "accessibility_enabled")
                            ? "已开启未连接" : "未开启")
                    .append('\n');
            if (!adb.optString("last_failure").isEmpty()) {
                sb.append("ADB 最近失败 ")
                        .append(adb.optString("last_failure"))
                        .append('\n');
            }
        }
        if (perm != null) {
            sb.append("权限 ").append(perm.optInt("granted"))
                    .append('/').append(perm.optInt("total"))
                    .append(" · 软件 ").append(d.optInt("apps_count"))
                    .append(" 个\n");
        }
        if (share != null && share.optBoolean("running")) {
            sb.append("投屏 ").append(share.optInt("width"))
                    .append('x').append(share.optInt("height"))
                    .append(" · 质量 ").append(share.optInt("quality"))
                    .append(" · 间隔 ").append(share.optInt("interval_ms"))
                    .append("ms · 丢帧 ").append(share.optLong("dropped"))
                    .append('\n');
        }
        JSONObject battery = d.optJSONObject("battery");
        if (battery != null) {
            sb.append("电量 ").append(battery.optInt("level"))
                    .append('%')
                    .append(battery.optBoolean("charging")
                            ? " 充电中" : "")
                    .append(" · 网络 ").append(d.optString("network"));
        }
        return sb.toString();
    }
}
