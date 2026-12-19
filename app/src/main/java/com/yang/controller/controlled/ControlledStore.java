package com.yang.controller.controlled;

import android.content.Context;
import android.content.SharedPreferences;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Read-only local mirror of the cloud notification config
 *  (master switch, per-app switches, template, keywords, long
 *  reminders) plus small device state. Notification control
 *  lives entirely in the cloud backend: nothing on this phone
 *  edits these values — applyRemoteConfig is the only writer,
 *  so forwarding keeps working offline with the last applied
 *  copy. Forwarded notifications are not recorded locally
 *  (1.8 removed the on-phone list; the server keeps its own
 *  records and the offline queue below is separate). */
final class ControlledStore {
    static final String DEFAULT_TEMPLATE = "{软件} · {标题}";

    static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("yang", Context.MODE_PRIVATE);
    }

    static String token(Context context) {
        try {
            String token = prefs(context).getString("token", "");
            return token == null ? "" : token;
        } catch (ClassCastException e) {
            return "";
        }
    }

    /**
     * Software pairing state in one synchronized snapshot:
     * token present = PAIRED (a stale expiry flag left by an
     * older build never overrides a live token), no token +
     * expiry flag = EXPIRED (server 401'd the old token), no
     * token + no flag = UNPAIRED (never paired / fresh
     * install). Synchronized with saveToken/clearTokenExpired
     * so a reader can never catch the token and the flag
     * mid-transition and misreport the state.
     */
    static synchronized Controlled.PairState pairState(
            Context context) {
        try {
            SharedPreferences prefs = prefs(context);
            String token = prefs.getString("token", "");
            if (token != null && !token.isEmpty()) {
                return Controlled.PairState.PAIRED;
            }
            return prefs.getBoolean("token_expired", false)
                    ? Controlled.PairState.EXPIRED
                    : Controlled.PairState.UNPAIRED;
        } catch (Throwable ignored) {
            return Controlled.PairState.UNPAIRED;
        }
    }

    /** Fresh pairing landed: store the token and clear any
     *  old expiry note in the same edit, atomically. */
    static synchronized void saveToken(Context context,
                                       String token) {
        try {
            prefs(context).edit().putString("token", token)
                    .putBoolean("token_expired", false).apply();
        } catch (Throwable ignored) {
        }
    }

    /** Drop a dead pairing token (server said 401). Remember
     *  that it expired, so the status page can say 配对已失效
     *  instead of looking like a never-paired phone. */
    static synchronized void clearTokenExpired(Context context) {
        try {
            prefs(context).edit().remove("token")
                    .putBoolean("token_expired", true).apply();
        } catch (Throwable ignored) {
        }
    }

    static boolean tokenExpired(Context context) {
        return pairState(context)
                == Controlled.PairState.EXPIRED;
    }

    /** The optional accessibility hint on the status page can
     *  be dismissed for good; the permission row still shows
     *  the state, so nothing is hidden by dismissing. */
    static boolean accessibilityHintDismissed(Context context) {
        try {
            return prefs(context).getBoolean(
                    "accessibility_hint_dismissed", false);
        } catch (Throwable ignored) {
            return false;
        }
    }

    static void dismissAccessibilityHint(Context context) {
        try {
            prefs(context).edit().putBoolean(
                    "accessibility_hint_dismissed", true).apply();
        } catch (Throwable ignored) {
        }
    }

    /** Server updated_at of the remote config last applied. The
     *  web page is the only editor now (no local settings UI), so
     *  any different server copy is authoritative. */
    static long configUpdatedAt(Context context) {
        try {
            return prefs(context).getLong("config_updated_at", 0);
        } catch (ClassCastException e) {
            return 0;
        }
    }

    /** Outcome of applying one fetched cloud config. */
    static final class ApplyResult {
        /** updated_at (or the master switch) actually changed. */
        boolean changed;
        /** icon_sync_requested_at moved: run a full icon sync. */
        boolean iconSyncRequested;
        /** Effective applied updated_at, for the ack receipt. */
        long updatedAt;
    }

    /** Cloud master switch for notification forwarding
     *  (config field "enabled", default on). Off pauses
     *  forwarding only — standby, remote control and the agent
     *  channel keep running. Read-only on this phone. */
    static boolean notifyEnabled(Context context) {
        try {
            return prefs(context).getBoolean("notify_enabled", true);
        } catch (ClassCastException e) {
            return true;
        }
    }

    /** Last icon_sync_requested_at already acted on, so one
     *  cloud request triggers exactly one sync. */
    static long iconSyncRequestedAt(Context context) {
        try {
            return prefs(context)
                    .getLong("icon_sync_requested_at", 0);
        } catch (ClassCastException e) {
            return 0;
        }
    }

    /** updated_at last acknowledged to the server via
     *  POST /api/android/config/applied (0 = never). */
    static long configAckedUpdatedAt(Context context) {
        try {
            return prefs(context)
                    .getLong("config_acked_updated_at", 0);
        } catch (ClassCastException e) {
            return 0;
        }
    }

    static void setConfigAckedUpdatedAt(Context context, long at) {
        prefs(context).edit()
                .putLong("config_acked_updated_at", at).apply();
    }

    // --- 推送模式 (read-only mirror) -------------------------------------
    // The mode itself is edited only on the server / iPhone
    // (auto = iPhone online -> in-app queue, offline -> Bark;
    // yang = software only; bark = Bark only). This phone only
    // displays it: the configured mode is mirrored whenever a
    // server config body carries it (android config / settings /
    // capsule), and the effective channel of the most recent
    // /api/push/send dispatch is recorded from its response, so
    // the status page still tells the truth on servers that do
    // not expose the configured mode to the Android token.

    /** Configured mode: "auto"/"yang"/"bark", "" = not exposed. */
    static String pushModeConfigured(Context context) {
        try {
            String mode = prefs(context)
                    .getString("push_mode_configured", "");
            return validPushMode(mode) ? mode : "";
        } catch (ClassCastException e) {
            return "";
        }
    }

    /** Per-source rule for this phone: "auto"/"yang"/"bark"/
     *  "off", "" = no rule mirrored. */
    static String pushRuleAndroid(Context context) {
        try {
            String rule = prefs(context)
                    .getString("push_rule_android", "");
            return validPushMode(rule) || "off".equals(rule)
                    ? rule : "";
        } catch (ClassCastException e) {
            return "";
        }
    }

    /** Effective channel of the last dispatch the server
     *  answered: "yang"/"bark"/"off", "" = none yet. */
    static String pushChannelLast(Context context) {
        try {
            String channel = prefs(context)
                    .getString("push_channel_last", "");
            return "yang".equals(channel) || "bark".equals(channel)
                    || "off".equals(channel) ? channel : "";
        } catch (ClassCastException e) {
            return "";
        }
    }

    static long pushChannelAt(Context context) {
        try {
            return prefs(context).getLong("push_channel_at", 0);
        } catch (ClassCastException e) {
            return 0;
        }
    }

    /** Last iPhone presence the server reported: 1 online,
     *  0 offline, -1 never reported. */
    static int iosOnlineLast(Context context) {
        try {
            return prefs(context).getInt("ios_online_last", -1);
        } catch (ClassCastException e) {
            return -1;
        }
    }

    static boolean validPushMode(String mode) {
        return "auto".equals(mode) || "yang".equals(mode)
                || "bark".equals(mode);
    }

    /** Mirrors a configured mode (+ optional iPhone presence)
     *  read from any server config body. Absent/invalid values
     *  keep the last mirrored copy. */
    static void notePushConfig(Context context, String mode,
                               Boolean iosOnline) {
        if (context == null) return;
        try {
            SharedPreferences.Editor editor = prefs(context).edit();
            boolean dirty = false;
            if (validPushMode(mode)) {
                editor.putString("push_mode_configured", mode);
                dirty = true;
            }
            if (iosOnline != null) {
                editor.putInt("ios_online_last", iosOnline ? 1 : 0);
                dirty = true;
            }
            if (dirty) editor.apply();
        } catch (Throwable ignored) {
        }
    }

    /** Records one /api/push/send answer: the channel the
     *  server actually used for this phone's notification. */
    static void recordDispatch(Context context, String channel,
                               Boolean iosOnline) {
        if (context == null) return;
        try {
            SharedPreferences.Editor editor = prefs(context).edit();
            if ("yang".equals(channel) || "bark".equals(channel)
                    || "off".equals(channel)) {
                editor.putString("push_channel_last", channel)
                        .putLong("push_channel_at",
                                System.currentTimeMillis());
            }
            if (iosOnline != null) {
                editor.putInt("ios_online_last", iosOnline ? 1 : 0);
            }
            editor.apply();
        } catch (Throwable ignored) {
        }
    }

    /** Applies a fetched /api/android/config body — the cloud
     *  is the only editor of notification control: master
     *  switch (enabled), template, keyword mode/lists, long
     *  reminders and per-app switches (disabled_apps). Fields
     *  are applied idempotently on every fetch so a change to
     *  enabled / icon_sync_requested_at lands even if the
     *  server did not bump updated_at for it. Absent
     *  enabled/icon_sync_requested_at keep their last applied
     *  values; the rest is a full-config overwrite. */
    static synchronized ApplyResult applyRemoteConfig(
            Context context, JSONObject config) {
        ApplyResult result = new ApplyResult();
        if (config == null) return result;
        long storedUpdatedAt = configUpdatedAt(context);
        long updatedAt = config.optLong("updated_at", 0);
        result.updatedAt = updatedAt > 0
                ? updatedAt : storedUpdatedAt;
        boolean storedEnabled = notifyEnabled(context);
        boolean enabled = config.has("enabled")
                ? parseEnabled(config.opt("enabled"), true)
                : storedEnabled;
        long storedIconSync = iconSyncRequestedAt(context);
        long iconSync = config.has("icon_sync_requested_at")
                ? config.optLong("icon_sync_requested_at",
                        storedIconSync)
                : storedIconSync;
        result.iconSyncRequested = iconSync != 0
                && iconSync != storedIconSync;
        result.changed = result.updatedAt != storedUpdatedAt
                || enabled != storedEnabled
                || result.iconSyncRequested;
        String template = config.optString("template", "").trim();
        // Optional push-mode fields, mirrored read-only when the
        // server includes them in this config body (older servers
        // omit them; the last mirrored copy then stands).
        String pushMode = config.optString("notifications_mode",
                config.optString("push_mode",
                        config.optString("mode", "")));
        String pushRule = "";
        JSONObject rules = config.optJSONObject("push_rules");
        JSONObject androidRule = rules == null ? null
                : rules.optJSONObject("android");
        if (androidRule != null) {
            pushRule = androidRule.optBoolean("enabled", true)
                    ? androidRule.optString("channel", "auto")
                    : "off";
            if (!validPushMode(pushRule)
                    && !"off".equals(pushRule)) {
                pushRule = "";
            }
        }
        SharedPreferences.Editor editor = prefs(context).edit();
        if (validPushMode(pushMode)) {
            editor.putString("push_mode_configured", pushMode);
        }
        if (!pushRule.isEmpty()) {
            editor.putString("push_rule_android", pushRule);
        }
        if (config.has("ios_online")) {
            editor.putInt("ios_online_last",
                    config.optBoolean("ios_online") ? 1 : 0);
        }
        editor
                .putBoolean("notify_enabled", enabled)
                .putString("template", template.isEmpty()
                        ? DEFAULT_TEMPLATE : template)
                .putString("keyword_mode",
                        MODE_ALLOW.equals(config.optString("keyword_mode"))
                                ? MODE_ALLOW : MODE_BLOCK)
                .putString("keywords",
                        cleanList(config.optJSONArray("keywords")).toString())
                .putString("long_keywords",
                        cleanList(config.optJSONArray("long_keywords"))
                                .toString())
                .putStringSet("disabled", new HashSet<>(
                        cleanListStrings(config.optJSONArray("disabled_apps"))))
                .putLong("icon_sync_requested_at", iconSync)
                .putLong("config_updated_at", result.updatedAt)
                .apply();
        return result;
    }

    /** enabled may arrive as a boolean, 0/1 or "true"/"false"
     *  depending on the backend's JSON habits. */
    private static boolean parseEnabled(Object raw,
                                        boolean fallback) {
        if (raw instanceof Boolean) return (Boolean) raw;
        if (raw instanceof Number) {
            return ((Number) raw).longValue() != 0;
        }
        if (raw instanceof String) {
            String value = ((String) raw).trim();
            if ("true".equalsIgnoreCase(value)
                    || "1".equals(value)) {
                return true;
            }
            if ("false".equalsIgnoreCase(value)
                    || "0".equals(value)) {
                return false;
            }
        }
        return fallback;
    }

    private static java.util.List<String> cleanListStrings(JSONArray raw) {
        JSONArray cleaned = cleanList(raw);
        java.util.List<String> values = new ArrayList<>();
        for (int i = 0; i < cleaned.length(); i++) {
            values.add(cleaned.optString(i));
        }
        return values;
    }

    private static JSONArray cleanList(JSONArray raw) {
        JSONArray cleaned = new JSONArray();
        if (raw == null) return cleaned;
        List<String> seen = new ArrayList<>();
        for (int i = 0; i < raw.length(); i++) {
            String value = raw.optString(i).trim();
            if (!value.isEmpty() && !seen.contains(value)) {
                seen.add(value);
                cleaned.put(value);
            }
        }
        return cleaned;
    }

    /** One-time cleanup of the pre-1.8 local notification list:
     *  drops the old "records" key if present. Idempotent, so
     *  calling it on every init only ever does work on the first
     *  launch after the update. The offline pending-push queue
     *  is a different key and is left untouched. */
    static void purgeLegacyRecords(Context context) {
        try {
            if (prefs(context).contains("records")) {
                prefs(context).edit().remove("records").apply();
            }
        } catch (Exception ignored) {
        }
    }

    static Set<String> disabledApps(Context context) {
        try {
            Set<String> stored = prefs(context)
                    .getStringSet("disabled", new HashSet<>());
            // Copy: the set returned by SharedPreferences must not be mutated.
            return stored == null ? new HashSet<>() : new HashSet<>(stored);
        } catch (ClassCastException e) {
            return new HashSet<>();
        }
    }

    /** Keyword mode: "block" forwards everything except notifications
     *  containing a keyword (the original behaviour, and the default so
     *  existing keyword lists keep their meaning); "allow" forwards
     *  only notifications containing a keyword. */
    static final String MODE_BLOCK = "block";
    static final String MODE_ALLOW = "allow";

    static String keywordMode(Context context) {
        try {
            return MODE_ALLOW.equals(
                    prefs(context).getString("keyword_mode", MODE_BLOCK))
                    ? MODE_ALLOW : MODE_BLOCK;
        } catch (ClassCastException e) {
            return MODE_BLOCK;
        }
    }

    /** Keyword lists, kept in insertion order. */
    private static List<String> listFor(Context context, String key) {
        List<String> keywords = new ArrayList<>();
        try {
            String raw = prefs(context).getString(key, "[]");
            JSONArray stored = new JSONArray(raw == null ? "[]" : raw);
            for (int i = 0; i < stored.length(); i++) {
                String keyword = stored.optString(i).trim();
                if (!keyword.isEmpty() && !keywords.contains(keyword)) {
                    keywords.add(keyword);
                }
            }
        } catch (Exception ignored) {
        }
        return keywords;
    }

    static List<String> keywords(Context context) {
        return listFor(context, "keywords");
    }

    /** Keywords that upgrade a notification to a long (persistent)
     *  reminder on the iPhone instead of a normal one. */
    static List<String> longKeywords(Context context) {
        return listFor(context, "long_keywords");
    }

    /** True when any keyword appears in the title or body
     *  (case-insensitive, so "OTP" also catches "otp"). */
    private static boolean matchesAny(List<String> keywords,
                                      String title, String body) {
        if (keywords.isEmpty()) return false;
        String haystack = ((title == null ? "" : title) + "\n"
                + (body == null ? "" : body)).toLowerCase(Locale.ROOT);
        for (String keyword : keywords) {
            if (haystack.contains(keyword.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    /** Whether a notification passes the keyword mode. In allow mode an
     *  empty keyword list forwards nothing, by definition. */
    static boolean shouldForward(Context context, String title, String body) {
        boolean hit = matchesAny(keywords(context), title, body);
        return MODE_ALLOW.equals(keywordMode(context)) ? hit : !hit;
    }

    // Calls are always long reminders, even without user keywords:
    // a missed-call style alert should keep reminding on the iPhone.
    private static final String[] LONG_BUILT_INS = {
            "来电", "语音通话", "视频通话", "正在呼叫"};

    static boolean isLong(Context context, String title, String body) {
        String haystack = (title == null ? "" : title) + "\n"
                + (body == null ? "" : body);
        for (String word : LONG_BUILT_INS) {
            if (haystack.contains(word)) return true;
        }
        return matchesAny(longKeywords(context), title, body);
    }

    /** First-launch permission walkthrough has been shown. */
    static boolean onboarded(Context context) {
        try {
            return prefs(context).getBoolean("onboarded", false);
        } catch (ClassCastException e) {
            return false;
        }
    }

    static void setOnboarded(Context context) {
        prefs(context).edit().putBoolean("onboarded", true).apply();
    }

    /** User has at least opened the autostart guide once. The system
     *  offers no API to read the real state, so this only drives the
     *  onboarding row from 去开启 to 已开启（自查）. */
    static boolean autostartVisited(Context context) {
        try {
            return prefs(context).getBoolean("autostart_visited", false);
        } catch (ClassCastException e) {
            return false;
        }
    }

    static void setAutostartVisited(Context context) {
        prefs(context).edit().putBoolean("autostart_visited", true).apply();
    }

    /** Same self-check pattern for Honor's 后台弹出界面：
     *  no API reads the real state, so this only drives the
     *  permission row from 去开启 to 已开启（自查）. */
    static boolean backgroundPopupVisited(Context context) {
        try {
            return prefs(context).getBoolean(
                    "background_popup_visited", false);
        } catch (ClassCastException e) {
            return false;
        }
    }

    static void setBackgroundPopupVisited(Context context) {
        prefs(context).edit()
                .putBoolean("background_popup_visited", true)
                .apply();
    }

    /** Honor 风控 (系统管家 > 病毒查杀 > 已管控风险应用):
     *  no API reads the管控 state, self-check like 自启动. */
    static boolean riskControlVisited(Context context) {
        try {
            return prefs(context).getBoolean(
                    "risk_control_visited", false);
        } catch (ClassCastException e) {
            return false;
        }
    }

    static void setRiskControlVisited(Context context) {
        prefs(context).edit()
                .putBoolean("risk_control_visited", true)
                .apply();
    }

    /** Permission-matrix test: forget the manual self-check
     *  rows so "all off" is honest. */
    static void clearPermissionVisited(Context context) {
        prefs(context).edit()
                .putBoolean("autostart_visited", false)
                .putBoolean("background_popup_visited", false)
                .putBoolean("risk_control_visited", false)
                .apply();
    }

    /** Hash of the last uploaded icon per package, so opening the app
     *  only re-uploads icons that actually changed instead of every
     *  launcher icon on every launch. */
    static String iconHash(Context context, String pkg) {
        try {
            JSONObject hashes = new JSONObject(
                    prefs(context).getString("icon_hashes", "{}"));
            return hashes.optString(pkg, "");
        } catch (Exception e) {
            return "";
        }
    }

    static synchronized void setIconHash(Context context, String pkg,
                                         String hash) {
        try {
            JSONObject hashes = new JSONObject(
                    prefs(context).getString("icon_hashes", "{}"));
            hashes.put(pkg, hash);
            prefs(context).edit().putString("icon_hashes", hashes.toString())
                    .apply();
        } catch (Exception ignored) {
        }
    }

    /** Pushes that failed to reach the server (offline, server down),
     *  kept as ready-to-send payloads and flushed on the next send or
     *  app open, so a notification is not lost to a network blip. */
    /** Offline pushes older than this are stale news: drop
     *  them instead of flooding the iPhone on reconnect. */
    static final long PENDING_MAX_AGE_MS = 12L * 60 * 60 * 1000;
    private static final int PENDING_MAX = 20;

    static synchronized void queuePending(Context context, String payload) {
        pendingCountCache = -1;
        try {
            // Stamp queue time inside the payload (stripped
            // before sending, see Forwarder) so expiry works
            // across process death; unstamped legacy entries
            // get stamped now and age out from here.
            long now = System.currentTimeMillis();
            String stamped = stampPending(payload, now);
            String fingerprint = pendingFingerprint(stamped);
            JSONArray pending = new JSONArray(
                    prefs(context).getString("pending_pushes", "[]"));
            JSONArray next = new JSONArray();
            for (int i = 0; i < pending.length(); i++) {
                String raw = pending.optString(i);
                if (raw.isEmpty()
                        || pendingExpired(raw, now)
                        || fingerprint.equals(
                                pendingFingerprint(raw))) {
                    continue; // expired or same news re-queued
                }
                next.put(stampPending(raw, now));
            }
            // Keep the newest PENDING_MAX-1 plus this one.
            while (next.length() >= PENDING_MAX) {
                next.remove(0);
            }
            next.put(stamped);
            prefs(context).edit()
                    .putString("pending_pushes", next.toString()).apply();
        } catch (Exception ignored) {
        }
    }

    /** Batch form of queuePending (5.2): requeueing a backlog
     *  one by one re-parsed and rewrote the whole queue JSON
     *  per entry. Same stamp/dedup/cap semantics, one prefs
     *  read + one write for the whole batch. */
    static synchronized void queuePendingBatch(
            Context context, java.util.List<String> payloads) {
        if (payloads == null || payloads.isEmpty()) return;
        pendingCountCache = -1;
        try {
            long now = System.currentTimeMillis();
            JSONArray pending = new JSONArray(
                    prefs(context).getString("pending_pushes", "[]"));
            JSONArray next = new JSONArray();
            java.util.Set<String> fingerprints =
                    new java.util.HashSet<>();
            for (String payload : payloads) {
                fingerprints.add(pendingFingerprint(
                        stampPending(payload, now)));
            }
            for (int i = 0; i < pending.length(); i++) {
                String raw = pending.optString(i);
                if (raw.isEmpty() || pendingExpired(raw, now)
                        || fingerprints.contains(
                                pendingFingerprint(raw))) {
                    continue;
                }
                next.put(stampPending(raw, now));
            }
            for (String payload : payloads) {
                String stamped = stampPending(payload, now);
                String fingerprint = pendingFingerprint(stamped);
                // Drop an earlier same-news entry in this batch.
                for (int i = next.length() - 1; i >= 0; i--) {
                    if (fingerprint.equals(pendingFingerprint(
                            next.optString(i)))) {
                        next.remove(i);
                    }
                }
                while (next.length() >= PENDING_MAX) {
                    next.remove(0);
                }
                next.put(stamped);
            }
            prefs(context).edit()
                    .putString("pending_pushes", next.toString())
                    .apply();
        } catch (Exception ignored) {
        }
    }

    private static String stampPending(String payload, long now) {
        try {
            JSONObject object = new JSONObject(payload);
            if (!object.has("_queued_at")) {
                object.put("_queued_at", now);
            }
            return object.toString();
        } catch (Exception e) {
            return payload;
        }
    }

    static boolean pendingExpired(String payload, long now) {
        try {
            long queuedAt = new JSONObject(payload)
                    .optLong("_queued_at", 0);
            return queuedAt > 0
                    && now - queuedAt > PENDING_MAX_AGE_MS;
        } catch (Exception e) {
            return false;
        }
    }

    /** Same title/body/pkg = same news, whatever the stamp. */
    private static String pendingFingerprint(String payload) {
        try {
            JSONObject object = new JSONObject(payload);
            return object.optString("pkg") + "\n"
                    + object.optString("title") + "\n"
                    + object.optString("body");
        } catch (Exception e) {
            return payload;
        }
    }

    /** Offline pushes still waiting to go out (status page
     *  shows 待发送 N 条 instead of a misleading 同步中). */
    /** Cached pending count, invalidated by every queue/take
     *  below; the status page reads it every collect and the
     *  uncached path re-parses the whole JSON queue. -1 =
     *  dirty. Expiry-only shrinkage is picked up on the next
     *  queue/take, at most one collect stale in between. */
    private static int pendingCountCache = -1;

    static synchronized int pendingCount(Context context) {
        if (pendingCountCache >= 0) return pendingCountCache;
        try {
            JSONArray pending = new JSONArray(prefs(context)
                    .getString("pending_pushes", "[]"));
            long now = System.currentTimeMillis();
            int count = 0;
            for (int i = 0; i < pending.length(); i++) {
                if (!pendingExpired(pending.optString(i), now)) {
                    count++;
                }
            }
            pendingCountCache = count;
            return count;
        } catch (Exception e) {
            return 0;
        }
    }

    static synchronized JSONArray takePending(Context context) {
        pendingCountCache = -1;
        JSONArray pending;
        try {
            pending = new JSONArray(
                    prefs(context).getString("pending_pushes", "[]"));
        } catch (Exception e) {
            pending = new JSONArray();
        }
        prefs(context).edit().remove("pending_pushes").apply();
        return pending;
    }

    static String template(Context context) {
        try {
            String template = prefs(context).getString("template", DEFAULT_TEMPLATE);
            // A blank template would render every forwarded title empty.
            return template == null || template.trim().isEmpty()
                    ? DEFAULT_TEMPLATE : template;
        } catch (ClassCastException e) {
            return DEFAULT_TEMPLATE;
        }
    }

    // ---------------------------------------------------- ADB mode

    /** ADB mode switched on by the user (wireless-debugging pairing
     *  done, PROJECT_MEDIA granted): shares skip the consent dialog. */
    static boolean adbEnabled(Context context) {
        try {
            return prefs(context).getBoolean("adb_enabled", false);
        } catch (ClassCastException e) {
            return false;
        }
    }

    static void setAdbEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean("adb_enabled", enabled).apply();
    }

    /** This phone's adbd has accepted our key at least once. */
    static boolean adbPaired(Context context) {
        try {
            return prefs(context).getBoolean("adb_paired", false);
        } catch (ClassCastException e) {
            return false;
        }
    }

    static void setAdbPaired(Context context, boolean paired) {
        prefs(context).edit().putBoolean("adb_paired", paired).apply();
    }

    /** Last known wireless-debugging connect port, 0 when
     *  unknown. Remembered from mDNS discovery and tried first
     *  on the next connect; the port changes when wireless
     *  debugging restarts, and a stale one just falls through
     *  to discovery again. */
    static int adbConnectPort(Context context) {
        try {
            return prefs(context).getInt("adb_connect_port", 0);
        } catch (ClassCastException e) {
            return 0;
        }
    }

    static void setAdbConnectPort(Context context, int port) {
        prefs(context).edit().putInt("adb_connect_port", port).apply();
    }

    /** Last time a connect to this phone's adbd succeeded
     *  (millis, 0 = never), for the ADB status card. */
    static long adbLastConnectedAt(Context context) {
        try {
            return prefs(context).getLong("adb_last_connected_at", 0);
        } catch (ClassCastException e) {
            return 0;
        }
    }

    static void setAdbLastConnectedAt(Context context, long at) {
        prefs(context).edit()
                .putLong("adb_last_connected_at", at).apply();
    }

    // ---------------------------------------------------- screen sharing

    /** Stable relay device id, generated once. */
    static synchronized String shareDeviceId(Context context) {
        String id = prefs(context).getString("share_device_id", "");
        if (id == null || id.isEmpty()) {
            id = "android-" + java.util.UUID.randomUUID()
                    .toString().replace("-", "").substring(0, 16);
            prefs(context).edit().putString("share_device_id", id).apply();
        }
        return id;
    }

}
