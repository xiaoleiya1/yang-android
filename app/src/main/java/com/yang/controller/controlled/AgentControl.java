package com.yang.controller.controlled;

import com.yang.controller.Net;

import android.accessibilityservice.AccessibilityService;
import android.app.KeyguardManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.util.Base64;
import android.util.DisplayMetrics;
import android.util.Xml;
import android.view.Surface;
import android.view.ViewConfiguration;
import android.view.WindowManager;
import org.json.JSONArray;
import org.json.JSONObject;
import org.xmlpull.v1.XmlPullParser;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.StringReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 智能体控制执行端：WebSocket 常驻通道（AgentWsClient）
 *  + HTTP 长轮询双通道收指令，无障碍
 *  （AgentAccessibilityService）优先执行、ADB
 *  （AdbMode.shellAgent）只兜底，回传结果。无 UI，纯被控
 *  单页不受影响。
 *
 *  协议：WS wss://113.44.75.227/api/agent/ws（Bearer 安卓
 *  设备 token）服务器推 {type:"command",id,command:{...}}，
 *  回 {type:"result",id,ok,result,error,image_base64}；
 *  HTTP GET /api/agent/pending?wait=25 长轮询返回
 *  {command:{id,type,...}} 或 {command:null}，执行后 POST
 *  /api/agent/result {id,ok,result,error,image_base64}。
 *  两通道共用串行锁 + 指令 id 结果缓存，同一 id 只执行
 *  一次。字段可扁平在 command 上，也可嵌套在
 *  command.params 里（扁平优先）。
 *  type：screenshot{width,quality} / tap{x,y}
 *  / double_tap{x,y} / long_press{x,y,duration}
 *  / swipe{x1,y1,x2,y2,duration}（任意方向）
 *  / fling{x1,y1,x2,y2,duration}（快速滑动，默认 120ms）
 *  / drag{x1,y1,x2,y2,duration}（慢速拖拽，落点停顿拾取）
 *  / draw{points:[[x,y],...],duration}（一笔画多点轨迹，
 *  上限 512 点）/ pinch{x,y,scale,angle,duration}（双指
 *  缩放+旋转，scale>1 放大 <1 缩小，angle 度，正=顺时针）
 *  / key{key:back|home|recents|lock|wake|unlock|
 *  notification|quick_settings|power|volume_up|
 *  volume_down|volume_mute|enter|delete|tab,steps,stream}
 *  / brightness{level:0-1,auto} / unlock{pin|password|
 *  pattern:[[x,y],...]}（唤醒+上滑+输码，只试一次，
 *  密码不落盘不回显）/ text{text,replace}
 *  / open_app{package}（包名或常用别名，如微信）
 *  / install_app{url,package}（https 下载后 ADB 静默装；
 *  只有包名时仅报告是否已装）/ uninstall_app{package,
 *  keep_data}（ADB pm uninstall，拒系统应用与自身）
 *  / ui_tree{dump}
 *  / tap_text{text,exact,scrolls,timeout_ms,fallback_x,
 *  fallback_y}（默认滚动查找 1 次、总超时上限 8s）
 *  / wait_text{text,exact,timeout_ms} / wait{ms}
 *  / wait_package{package,timeout_ms}
 *  / batch{steps:[{type,retry,retry_delay_ms,optional,...}]}，
 *  坐标为 0-1 比例，所有 type 均可进 batch。batch 本地
 *  连贯执行、遇错停止（optional 步骤失败不中断），result
 *  为 {steps:[{type,ok,result,error,ms,attempts?}]}，截图
 *  的 image_base64 仍在顶层回传；ui_tree 的 result 为
 *  {screen:{w,h},foreground_package,source,nodes:[...]}。
 *
 *  执行层去 ADB 化：无障碍开启时 tap/double_tap/
 *  long_press/swipe/fling/pinch 走 dispatchGesture、key
 *  走 performGlobalAction（音量走 AudioManager）、text
 *  走节点 setText/粘贴、screenshot 走 takeScreenshot
 *  (540/q50)、open_app 走 PackageManager 启动意图并校验
 *  前台、ui_tree/tap_text/wait_text 走节点树——全部毫秒
 *  级；任一环节被系统拒绝才回退 ADB。例外 draw/drag：
 *  荣耀笔记等手写画布不吃无障碍手势（不落笔/变滚动），
 *  优先 ADB `input motionevent DOWN/MOVE/UP` 序列，失败
 *  回退分段 swipe/draganddrop，再回退无障碍多点 Path。
 *  pinch 无 ADB 多指通道，无障碍未开时明确报错。
 *  执行前息屏先唤醒并等亮屏，锁屏回明确错误「锁屏中」
 *  （unlock/brightness/install_app/uninstall_app/音量键
 *  不需要解锁，锁屏也可执行；batch 以这类步骤开头同理）。
 *  每条指令的 shell/手势等待都有上限，节点为空快速
 *  失败，不会卡死通道；WS 断线指数退避重连、HTTP 长
 *  轮询退避重试（见 AgentWsClient / loop）。
 *
 *  长轮询拿到指令立即执行、执行完立即下一轮；无指令且
 *  服务器秒回 / 失败时短睡防忙转，失败指数退避。未配对
 *  （token 为空）跳过；401 按 RemoteConfig 的方式清 token。
 *  所有入口 catch Throwable，绝不崩溃；执行失败回明确中文
 *  error，不静默。ADB 命令只由钳制整数、固定字符串和
 *  校验过的包名/component 拼成，文本永不进 shell
 *  （见 text），没有任意 shell 入口。 */
final class AgentControl {
    private static final String PENDING_ENDPOINT =
            Net.BASE + "/api/agent/pending?wait=25";
    private static final String RESULT_ENDPOINT =
            Net.BASE + "/api/agent/result";
    private static final Pattern PACKAGE_PATTERN = Pattern.compile(
            "^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+$");
    private static final Pattern COMPONENT_PATTERN = Pattern.compile(
            "^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+"
                    + "/\\.?[a-zA-Z][a-zA-Z0-9_.$]*$");
    private static final Pattern BOUNDS_PATTERN = Pattern.compile(
            "\\[(\\d+),(\\d+)\\]\\[(\\d+),(\\d+)\\]");
    private static final int MAX_TEXT_LENGTH = 500;
    private static final int DEFAULT_SCREENSHOT_WIDTH = 540;
    private static final int DEFAULT_SCREENSHOT_QUALITY = 50;
    private static final int MAX_UI_NODES_OUT = 120;
    private static final int MAX_UI_NODES_IN = 600;
    private static final int MAX_VISIBLE_TEXTS = 30;
    private static final long MAX_WAIT_MS = 15000;
    /** draw / unlock-pattern point cap: each point is one
     *  `input motionevent` process in the ADB sequence, so
     *  the cap also bounds worst-case stroke time. */
    private static final int MAX_DRAW_POINTS = 512;
    /** tap_text scroll-search total budget cap (search only;
     *  the final tap after a find still runs). */
    private static final long TAP_TEXT_MAX_MS = 8000;
    private static final int TAP_TEXT_MAX_SCROLLS = 3;
    /** install_app download size cap. */
    private static final long MAX_APK_BYTES = 300L * 1024 * 1024;

    private static final AtomicBoolean STARTED = new AtomicBoolean(false);
    /** The poll thread itself, so start() can tell a live loop
     *  from one that died and restart it instead of trusting
     *  the STARTED latch for the life of the process. */
    private static volatile Thread loopThread;

    /** Serializes execution across both channels (WS executor
     *  + HTTP poll thread): the phone does one command at a
     *  time, and a duplicate delivery waits, then replays the
     *  cached result instead of acting on the phone twice. */
    private static final Object EXEC_LOCK = new Object();

    /** Recent results by command id (LRU, newest 32). If the
     *  server redelivers a command — result lost in flight,
     *  or the same id arrives on both WS and HTTP — the
     *  cached payload is returned without re-executing.
     *  Guarded by EXEC_LOCK. */
    private static final LinkedHashMap<String, JSONObject>
            RECENT_RESULTS =
            new LinkedHashMap<String, JSONObject>(48, 0.75f,
                    true) {
                @Override
                protected boolean removeEldestEntry(
                        Map.Entry<String, JSONObject> eldest) {
                    return size() > 32;
                }
            };

    /** Launcher component per package, resolved once via ADB
     *  and reused (the PackageManager intent path needs no
     *  component; this only speeds the ADB fallback). */
    private static final Map<String, String> COMPONENT_CACHE =
            new HashMap<>();

    /** Command executing right now (raw type, "" = idle) and
     *  when it started; last* remember the most recent finished
     *  command. Read by the status page ("智能体 First"). */
    static volatile String executingType = "";
    static volatile long executingSince;
    static volatile String lastType = "";
    static volatile long lastExecutedAt;

    /** Queue-wait expiry: a command that sat behind others
     *  longer than this is stale (the screen it was aimed at
     *  is gone) — fail it instead of acting late. Execution
     *  time itself is not capped here. */
    private static final long MAX_QUEUE_WAIT_MS = 30000;
    /** Last successful unlock, for merging repeats: a second
     *  unlock right after one succeeded (screen still on and
     *  unlocked) is answered 已解锁 without re-entering PIN. */
    private static volatile long lastUnlockOkAt;
    /** Human reason the HTTP poll last failed ("" = healthy),
     *  for the status page when WS is down too. */
    static volatile String lastPollReason = "";

    /** Chinese name of a command type, for display. */
    static String typeLabel(String type) {
        switch (type == null ? "" : type) {
            case "screenshot": return "截图";
            case "tap": return "点击";
            case "double_tap": return "双击";
            case "long_press": return "长按";
            case "swipe": return "滑动";
            case "fling": return "快速滑动";
            case "drag": return "拖拽";
            case "draw": return "手写绘制";
            case "pinch": return "双指缩放";
            case "key": return "按键";
            case "brightness": return "调亮度";
            case "unlock": return "解锁";
            case "text": return "输入文本";
            case "open_app": return "打开应用";
            case "notification_tap": return "点通知跳转";
            case "install_app": return "安装应用";
            case "uninstall_app": return "卸载应用";
            case "batch": return "批量指令";
            case "ui_tree": return "读取界面";
            case "tap_text": return "按文字点击";
            case "wait_text": return "等待文字";
            case "wait_package":
            case "wait_app": return "等待应用";
            case "wait": return "等待";
            case "permission_status": return "查权限";
            case "grant_permissions": return "一键授权";
            case "revoke_permissions": return "撤销权限";
            case "wake": return "唤醒屏幕";
            case "diagnostics": return "诊断";
            case "list_apps": return "读取软件";
            case "get_config": return "读取配置";
            case "clipboard_set": return "写入剪贴板";
            case "clipboard_get": return "读取剪贴板";
            default: return "指令";
        }
    }

    /** Execution failure with a user-facing Chinese reason and
     *  an optional structured detail (e.g. visible texts) that
     *  rides back in result so the caller need not screenshot. */
    private static final class Fail extends Exception {
        final JSONObject detail;
        /** Screenshot taken before a batch failure, if any. */
        final String image;
        /** Attempts made (retry), set by executeWithRetry. */
        int attempts = 1;

        Fail(String message) {
            this(message, null, "");
        }

        Fail(String message, JSONObject detail) {
            this(message, detail, "");
        }

        Fail(String message, JSONObject detail, String image) {
            super(message);
            this.detail = detail;
            this.image = image == null ? "" : image;
        }
    }

    /** One step's outcome: result is either plain text or a
     *  JSON object (ui_tree / tap_text / wait_text / batch). */
    private static final class Outcome {
        String text = "";
        JSONObject json;
        String image = "";
        /** Attempts made (retry), set by executeWithRetry. */
        int attempts = 1;
    }

    /** One UI node, from accessibility or uiautomator dump. */
    static final class UiNode {
        String text = "";
        String desc = "";
        int left;
        int top;
        int right;
        int bottom;
        boolean clickable;
        boolean scrollable;
        boolean enabled = true;
        boolean editable;
        boolean focused;

        int centerX() {
            return (left + right) / 2;
        }

        int centerY() {
            return (top + bottom) / 2;
        }

        long area() {
            return (long) Math.max(0, right - left)
                    * Math.max(0, bottom - top);
        }
    }

    /** A whole-screen node snapshot plus where it came from. */
    static final class UiSnapshot {
        final List<UiNode> nodes = new ArrayList<>();
        int screenWidth;
        int screenHeight;
        String foregroundPackage = "";
        String source = "";
    }

    private AgentControl() {
    }

    /** Starts the long-poll loop (idempotent). Safe before
     *  pairing: unpaired rounds are no-ops and pick the token
     *  up as soon as pairing succeeds. Hooked into
     *  RemoteConfig.start, which every controlled-side revival
     *  path calls (app open, listener connect, boot, standby
     *  service, watchdog), so polling recovers after process
     *  death with the rest of the standby threads. */
    static synchronized void start(Context context) {
        try {
            if (context == null) return;
            Forwarder.appContext = context.getApplicationContext();
            // WS resident channel alongside the long poll;
            // idempotent and self-restarting on its own.
            try {
                AgentWsClient.start(context);
            } catch (Throwable ignored) {
            }
            Thread current = loopThread;
            if (current != null && current.isAlive()) return;
            STARTED.set(true);
            try {
                Thread thread = new Thread(
                        AgentControl::loop, "yang-agent-control");
                thread.setDaemon(true);
                loopThread = thread;
                thread.start();
            } catch (Throwable e) {
                STARTED.set(false);
                loopThread = null;
            }
        } catch (Throwable ignored) {
        }
    }

    // ------------------------------------------------------------ poll

    /** Single-thread long-poll loop: fetch (server holds up to
     *  25s), execute at once, fetch again at once. Only an
     *  instant empty reply or a failure sleeps briefly, so a
     *  server without long-poll support cannot busy-spin us. */
    private static void loop() {
        int failures = 0;
        while (true) {
            long sleepMs;
            try {
                sleepMs = pollOnce();
            } catch (Throwable ignored) {
                sleepMs = -1;
            }
            if (sleepMs < 0) {
                // Server/network down: back off 2s -> 30s cap
                // instead of retrying every 2s all night. The
                // first healthy round resets to instant polling,
                // so command latency only suffers while offline.
                failures = Math.min(failures + 1, 5);
                sleepMs = Math.min(2000L << (failures - 1), 30000L);
            } else {
                failures = 0;
            }
            if (sleepMs > 0) {
                try {
                    Thread.sleep(sleepMs);
                } catch (InterruptedException ignored) {
                    // The loop is the agent channel: an interrupt
                    // must not kill or busy-spin it.
                }
            }
        }
    }

    /** @return ms to sleep before the next round (0 = now,
     *  -1 = round failed, caller backs off). */
    private static long pollOnce() {
        Context context = Forwarder.appContext;
        if (context == null) return -1;
        String token = ControlledStore.token(context);
        // Unpaired: nothing to poll and no ADB warm-up needed;
        // pairing is picked up within a few seconds.
        if (token.isEmpty()) return 5000;
        // WS resident channel is authoritative while it is
        // HEALTHY (connected + inbound heartbeat fresh; the
        // server suppresses HTTP claims then anyway): skip
        // the pending long-poll instead of waking the radio
        // every 2s slice. A half-open WS (no inbound for
        // 55s) does not suppress polling — HTTP takes over
        // at once, and the WS loop drops/reconnects itself.
        if (AgentWsClient.isHealthy()) return 2000;
        // Warm the ADB shell connection while the long poll
        // waits, so the first command does not pay the connect
        // latency. No-op when already connected / ADB off;
        // AdbMode guards against piling up connect attempts.
        try {
            AdbMode.prepareInput(context);
        } catch (Throwable ignored) {
        }
        long startedAt = System.currentTimeMillis();
        JSONObject response = fetchPending(context, token);
        if (response == null) return -1;
        JSONObject command = response.optJSONObject("command");
        if (command == null) {
            // Held long poll expiring empty: next round now.
            // Instant empty (old server): breathe for 1s.
            return System.currentTimeMillis() - startedAt < 2000
                    ? 1000 : 0;
        }
        Object id = command.opt("id");
        if (id == null || id == JSONObject.NULL) return 1000;
        // Shared with the WS channel: serial + id dedup, so a
        // command delivered on both channels runs once and
        // the second delivery replays the cached result.
        JSONObject payload = executeCommand(context, command, id,
                System.currentTimeMillis());
        postResult(context, token, payload);
        return 0;
    }

    /** @return the pending response, or null on any failure
     *  (401 also clears the dead token, as RemoteConfig does).
     *  Read timeout exceeds the server's 25s hold. */
    private static JSONObject fetchPending(Context context, String token) {
        try {
            Net.Resp resp = Net.getNoRetry(PENDING_ENDPOINT,
                    token, 5000, 35000);
            if (resp.status == 401) {
                lastPollReason = "配对已失效，请重新配对";
                ControlledStore.clearTokenExpired(context);
                return null;
            }
            if (resp.status != 200) {
                lastPollReason = "服务器异常（" + resp.status
                        + "），正在重试";
                return null;
            }
            JSONObject body = resp.json();
            lastPollReason = "";
            return body;
        } catch (Exception failure) {
            lastPollReason = Net.friendly(failure)
                    .contains("超时")
                    || Net.friendly(failure).contains("连不上")
                    ? "网络不可达，正在重试"
                    : "连接失败，正在重试";
            return null;
        }
    }

    /** POSTs the result, retrying briefly on network failure.
     *  @return true once delivered (or the token is dead: 401
     *  clears it and the command will not be redelivered). */
    private static boolean postResult(Context context, String token,
                                      JSONObject payload) {
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                int status = Net.post(RESULT_ENDPOINT, token,
                        payload, 5000, 15000).status;
                if (status == 200) return true;
                if (status == 401) {
                    ControlledStore.clearTokenExpired(context);
                    return true;
                }
            } catch (Exception ignored) {
            }
            if (attempt < 2) {
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
        }
        return false;
    }


    // ------------------------------------------------------------ params
    // Fields may sit flat on the command/step or nested under
    // "params"; flat wins. batch steps likewise.

    private static JSONObject params(JSONObject command) {
        JSONObject nested = command == null
                ? null : command.optJSONObject("params");
        return nested == null ? new JSONObject() : nested;
    }

    private static boolean has(JSONObject command, String key) {
        return command.has(key) && !command.isNull(key)
                || params(command).has(key)
                        && !params(command).isNull(key);
    }

    private static String str(JSONObject command, String key) {
        String value = command.optString(key);
        if (!value.isEmpty()) return value;
        return params(command).optString(key);
    }

    private static double dbl(JSONObject command, String key) {
        if (command.has(key) && !command.isNull(key)) {
            return command.optDouble(key, Double.NaN);
        }
        return params(command).optDouble(key, Double.NaN);
    }

    private static long lng(JSONObject command, String key,
                            long fallback) {
        if (command.has(key) && !command.isNull(key)) {
            return command.optLong(key, fallback);
        }
        return params(command).optLong(key, fallback);
    }

    private static boolean bool(JSONObject command, String key,
                                boolean fallback) {
        if (command.has(key) && !command.isNull(key)) {
            return command.optBoolean(key, fallback);
        }
        return params(command).optBoolean(key, fallback);
    }

    private static JSONArray stepsOf(JSONObject command) {
        JSONArray steps = command.optJSONArray("steps");
        if (steps == null) {
            steps = params(command).optJSONArray("steps");
        }
        return steps;
    }

    // ------------------------------------------------------------ execute

    /** Entry for both channels (WS + HTTP poll): serializes
     *  on EXEC_LOCK and dedups by command id — a redelivery
     *  (either channel) replays the cached payload instead
     *  of executing again. Never throws. */
    static JSONObject executeCommand(Context context,
                                     JSONObject command, Object id) {
        return executeCommand(context, command, id, 0);
    }

    /** @param receivedAt when the frame reached the phone
     *  (0 = unknown); queue_ms in the payload is the wait
     *  behind earlier commands, phone_ms the execution
     *  itself, so end-to-end latency can be split honestly. */
    static JSONObject executeCommand(Context context,
                                     JSONObject command, Object id,
                                     long receivedAt) {
        String idKey = String.valueOf(id);
        synchronized (EXEC_LOCK) {
            JSONObject cached = RECENT_RESULTS.get(idKey);
            if (cached != null) return cached;
            long startedAt = System.currentTimeMillis();
            long queueMs = receivedAt > 0
                    ? Math.max(0, startedAt - receivedAt) : 0;
            JSONObject payload;
            if (queueMs > MAX_QUEUE_WAIT_MS) {
                // Sat in queue too long (long batch ahead, or
                // channel stall): acting now would hit a
                // screen the caller no longer sees. Fail fast
                // with the real reason; caller may re-issue.
                payload = new JSONObject();
                try {
                    payload.put("id", id);
                    payload.put("ok", false);
                    payload.put("result", "");
                    payload.put("error",
                            "指令排队超时，已取消，请重试");
                    payload.put("image_base64", "");
                } catch (Exception ignored) {
                }
            } else if (isUnlockCommand(command)
                    && startedAt - lastUnlockOkAt < 15000
                    && screenOnAndUnlocked(context)) {
                // Merged repeat unlock: one just succeeded and
                // the phone is still on + unlocked, so this
                // one is already satisfied — no PIN re-entry.
                payload = new JSONObject();
                try {
                    payload.put("id", id);
                    payload.put("ok", true);
                    payload.put("result", "已解锁");
                    payload.put("error", "");
                    payload.put("image_base64", "");
                } catch (Exception ignored) {
                }
            } else {
                payload = execute(context, command, id);
                if (isUnlockCommand(command)
                        && payload.optBoolean("ok")) {
                    lastUnlockOkAt =
                            System.currentTimeMillis();
                }
            }
            try {
                payload.put("phone_ms",
                        System.currentTimeMillis() - startedAt);
                if (receivedAt > 0) {
                    payload.put("queue_ms", queueMs);
                }
            } catch (Exception ignored) {
            }
            RECENT_RESULTS.put(idKey, payload);
            return payload;
        }
    }

    /** Cache a result produced for a merged unlock id, so a
     *  redelivery on either channel replays it. */
    static void cacheResult(Object id, JSONObject payload) {
        synchronized (EXEC_LOCK) {
            RECENT_RESULTS.put(String.valueOf(id), payload);
        }
    }

    private static boolean isUnlockCommand(JSONObject command) {
        String type = command == null ? ""
                : command.optString("type");
        if ("unlock".equals(type)) return true;
        return "key".equals(type) && "unlock".equals(
                str(command, "key").trim()
                        .toLowerCase(Locale.ROOT));
    }

    private static boolean screenOnAndUnlocked(Context context) {
        try {
            PowerManager power = (PowerManager) context
                    .getSystemService(Context.POWER_SERVICE);
            return power != null && power.isInteractive()
                    && !isLocked(context);
        } catch (Throwable e) {
            return false;
        }
    }

    /** Runs one top-level command; never throws. The payload
     *  always carries id/ok/result/error/image_base64.
     *  Screen-off is woken first and held bright for the
     *  duration; a locked keyguard fails fast with 锁屏中
     *  (except wait / key lock, which need no unlocked UI). */
    private static JSONObject execute(Context context,
                                      JSONObject command, Object id) {
        String type = command.optString("type");
        executingType = type;
        executingSince = System.currentTimeMillis();
        JSONObject payload = new JSONObject();
        PowerManager.WakeLock wakeLock = null;
        try {
            if (!"wait".equals(type)) {
                wakeLock = ensureAwake(context, command, type);
            }
            Outcome outcome = executeWithRetry(context, command);
            payload.put("id", id);
            payload.put("ok", true);
            payload.put("result", outcome.json != null
                    ? outcome.json : outcome.text);
            payload.put("error", "");
            payload.put("image_base64", outcome.image);
        } catch (Fail e) {
            putFailure(payload, id, e);
        } catch (AdbMode.AgentException e) {
            putFailure(payload, id, new Fail(messageOf(e)));
        } catch (Throwable e) {
            putFailure(payload, id, new Fail("执行失败，请重试"));
        } finally {
            if (wakeLock != null) {
                try {
                    if (wakeLock.isHeld()) wakeLock.release();
                } catch (Throwable ignored) {
                }
            }
            lastType = type;
            lastExecutedAt = System.currentTimeMillis();
            executingType = "";
            executingSince = 0;
        }
        return payload;
    }

    /** retry / retry_delay_ms on any command or batch step:
     *  re-run the step on failure up to `retry` extra times
     *  (clamped 0-3, delay clamped 0-5000ms, default 500).
     *  Opt-in only — a retried tap can land twice if the
     *  first attempt actually worked but reported failure,
     *  so the caller asks for it explicitly. */
    private static Outcome executeWithRetry(Context context,
                                            JSONObject step)
            throws Exception {
        int retry = (int) clamp(lng(step, "retry", 0), 0, 3);
        long delay = clamp(lng(step, "retry_delay_ms", 500),
                0, 5000);
        for (int attempt = 1; ; attempt++) {
            try {
                Outcome outcome = executeStep(context, step);
                outcome.attempts = attempt;
                return outcome;
            } catch (Fail e) {
                e.attempts = attempt;
                if (attempt > retry) throw e;
            } catch (AdbMode.AgentException e) {
                if (attempt > retry) throw e;
            }
            sleepQuietly(delay);
        }
    }

    // ------------------------------------------------------------ wake / lock

    /** Wakes the screen when off and holds it bright until
     *  the caller releases the returned lock (null when no
     *  lock could be taken — execution still proceeds).
     *  Throws Fail 锁屏中 when the keyguard is locked, and
     *  息屏唤醒失败 when the screen stays dark after both
     *  the WakeLock and the ADB keyevent-224 fallback.
     *  Commands that need no unlocked UI skip the lock
     *  check (see needsUnlocked): locking a locked phone,
     *  waking to the lock screen, unlocking itself, volume,
     *  brightness and ADB install/uninstall all work
     *  behind the keyguard. */
    private static PowerManager.WakeLock ensureAwake(
            Context context, JSONObject command, String type)
            throws Fail {
        // 熄屏唤醒 (2.5): multi-route Wake (WakeLock causes-
        // wakeup -> ADB 224 -> ADB 26 while verified off ->
        // turn-screen-on activity), verified by isInteractive.
        // Hold bright for the command chain; a lock command
        // releases instead so it can actually go dark.
        boolean lockKey = "key".equals(type) && "lock".equals(
                str(command, "key").trim()
                        .toLowerCase(Locale.ROOT));
        if (lockKey) {
            Wake.releaseSession();
            return null;
        }
        if (!Wake.wake(context, "agent-" + type, 180000)) {
            JSONObject detail = new JSONObject();
            try {
                detail.put("screen_on", false);
                detail.put("wake_method", Wake.lastMethod);
            } catch (Exception ignored) {
            }
            throw new Fail("息屏唤醒失败，请手动亮屏后重试", detail);
        }
        if (needsUnlocked(command, type) && isLocked(context)) {
            JSONObject detail = new JSONObject();
            try {
                detail.put("locked", true);
                detail.put("screen_on", true);
            } catch (Exception ignored) {
            }
            throw new Fail("锁屏中：请先解锁手机再执行", detail);
        }
        return null;
    }

    /** Whether this command needs an unlocked screen. A
     *  batch is judged by its first step: unlock-first
     *  batches (unlock, then tap...) must pass the gate,
     *  and any later step that still faces the keyguard
     *  fails on its own merits. */
    private static boolean needsUnlocked(JSONObject command,
                                         String type) {
        if ("batch".equals(type)) {
            JSONArray steps = stepsOf(command);
            JSONObject first = steps == null || steps.length() == 0
                    ? null : steps.optJSONObject(0);
            return first == null || needsUnlocked(first,
                    first.optString("type"));
        }
        return !lockExempt(command, type);
    }

    private static boolean lockExempt(JSONObject command,
                                      String type) {
        switch (type == null ? "" : type) {
            case "unlock":
            case "brightness":
            case "install_app":
            case "uninstall_app":
            case "permission_status":
            case "grant_permissions":
            case "revoke_permissions":
            case "wake":
            case "diagnostics":
            case "list_apps":
            case "get_config":
            case "clipboard_set":
            case "clipboard_get":
            case "wait":
                return true;
            case "key": {
                String key = str(command, "key").trim()
                        .toLowerCase(Locale.ROOT);
                return "lock".equals(key) || "wake".equals(key)
                        || "unlock".equals(key)
                        || key.startsWith("volume_");
            }
            default:
                return false;
        }
    }

    private static boolean waitInteractive(PowerManager power,
                                           long timeoutMs) {
        if (power == null) return true;
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            try {
                if (power.isInteractive()) return true;
            } catch (Throwable ignored) {
                return true;
            }
            sleepQuietly(100);
        }
        try {
            return power.isInteractive();
        } catch (Throwable ignored) {
            return true;
        }
    }

    private static boolean isLocked(Context context) {
        try {
            KeyguardManager keyguard = (KeyguardManager)
                    context.getSystemService(
                            Context.KEYGUARD_SERVICE);
            return keyguard != null
                    && keyguard.isKeyguardLocked();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean screenOn(Context context) {
        try {
            PowerManager power = (PowerManager)
                    context.getSystemService(
                            Context.POWER_SERVICE);
            return power == null || power.isInteractive();
        } catch (Throwable ignored) {
            return true;
        }
    }

    private static void putFailure(JSONObject payload, Object id,
                                   Fail fail) {
        try {
            payload.put("id", id);
            payload.put("ok", false);
            payload.put("result", fail.detail != null
                    ? fail.detail : "");
            payload.put("error", messageOf(fail));
            payload.put("image_base64", fail.image);
            if (fail.detail != null
                    && fail.detail.has("visible_texts")) {
                payload.put("visible_texts",
                        fail.detail.optJSONArray("visible_texts"));
            }
        } catch (Exception ignored) {
        }
    }

    private static String messageOf(Exception e) {
        String message = e.getMessage();
        return message == null || message.isEmpty()
                ? "执行失败，请重试" : message;
    }

    /** The reusable single-step executor: top-level commands
     *  and every batch step run through here, so behaviour is
     *  identical either way. Throws Fail / AgentException. */
    private static Outcome executeStep(Context context,
                                       JSONObject step)
            throws Exception {
        String type = step.optString("type");
        // Any action may change the screen: the short-lived
        // screenshot cache only survives back-to-back shots.
        if (!"screenshot".equals(type)) {
            cachedShotImage = "";
            cachedShotAt = 0;
        }
        Outcome outcome = new Outcome();
        switch (type) {
            case "screenshot": {
                int width = (int) clamp(
                        lng(step, "width", DEFAULT_SCREENSHOT_WIDTH),
                        320, 1080);
                int quality = (int) clamp(
                        lng(step, "quality",
                                DEFAULT_SCREENSHOT_QUALITY),
                        30, 90);
                outcome.image = screenshot(context, width, quality);
                outcome.text = "截图完成";
                break;
            }
            case "tap": {
                int[] point = toPixels(context, step, "x", "y");
                if (AgentAccessibilityService.tapAt(
                        point[0], point[1])) {
                    outcome.text = "已点击（无障碍）";
                } else {
                    checkOutput(AdbMode.shellAgent(context,
                            "input tap " + point[0] + " "
                                    + point[1],
                            5000));
                    outcome.text = "已点击";
                }
                break;
            }
            case "swipe": {
                int[] from = toPixels(context, step, "x1", "y1");
                int[] to = toPixels(context, step, "x2", "y2");
                long duration = AdbInput.clampDuration(
                        lng(step, "duration", 300));
                if (AgentAccessibilityService.swipeAt(
                        from[0], from[1], to[0], to[1],
                        duration)) {
                    outcome.text = "已滑动（无障碍）";
                } else {
                    checkOutput(AdbMode.shellAgent(context,
                            "input swipe " + from[0] + " "
                                    + from[1]
                                    + " " + to[0] + " " + to[1]
                                    + " " + duration,
                            duration + 5000));
                    outcome.text = "已滑动";
                }
                break;
            }
            case "double_tap": {
                int[] point = toPixels(context, step, "x", "y");
                if (AgentAccessibilityService.doubleTapAt(
                        point[0], point[1])) {
                    outcome.text = "已双击（无障碍）";
                } else {
                    checkOutput(AdbMode.shellAgent(context,
                            "input tap " + point[0] + " " + point[1]
                                    + "; sleep 0.08 2>/dev/null"
                                    + "; input tap " + point[0]
                                    + " " + point[1],
                            6000));
                    outcome.text = "已双击";
                }
                break;
            }
            case "long_press": {
                int[] point = toPixels(context, step, "x", "y");
                // Floor at the system's long-press timeout
                // (+50ms margin): shorter holds never trigger
                // a long press, longer defaults just feel slow.
                long floor = ViewConfiguration
                        .getLongPressTimeout() + 50L;
                long duration = clamp(
                        lng(step, "duration",
                                Math.max(500, floor)),
                        floor, 10000);
                if (AgentAccessibilityService.longPressAt(
                        point[0], point[1], duration)) {
                    outcome.text = "已长按（无障碍）";
                } else {
                    // Same-point swipe is how `input`
                    // expresses a held press.
                    checkOutput(AdbMode.shellAgent(context,
                            "input swipe " + point[0] + " "
                                    + point[1] + " " + point[0]
                                    + " " + point[1] + " "
                                    + duration,
                            duration + 5000));
                    outcome.text = "已长按";
                }
                break;
            }
            case "fling": {
                int[] from = toPixels(context, step, "x1", "y1");
                int[] to = toPixels(context, step, "x2", "y2");
                long duration = clamp(
                        lng(step, "duration", 120), 50, 400);
                if (AgentAccessibilityService.swipeAt(
                        from[0], from[1], to[0], to[1],
                        Math.max(80, duration))) {
                    outcome.text = "已快速滑动（无障碍）";
                } else {
                    checkOutput(AdbMode.shellAgent(context,
                            "input swipe " + from[0] + " "
                                    + from[1] + " " + to[0] + " "
                                    + to[1] + " " + duration,
                            duration + 5000));
                    outcome.text = "已快速滑动";
                }
                break;
            }
            case "draw":
                outcome.text = draw(context, step);
                break;
            case "drag":
                outcome.text = drag(context, step);
                break;
            case "pinch":
                outcome.text = pinch(context, step);
                break;
            case "brightness":
                outcome.text = brightness(context, step);
                break;
            case "unlock":
                outcome.text = unlock(context, step);
                break;
            case "install_app":
                outcome.text = installApp(context, step);
                break;
            case "uninstall_app":
                outcome.text = uninstallApp(context, step);
                break;
            case "key": {
                String key = str(step, "key").trim()
                        .toLowerCase(Locale.ROOT);
                if ("unlock".equals(key)) {
                    outcome.text = unlock(context, step);
                    break;
                }
                if (key.startsWith("volume_")) {
                    outcome.text = volume(context, step, key);
                    break;
                }
                int code = keyCode(key);
                if (code < 0) throw new Fail("不支持的按键");
                if ("lock".equals(key) && !screenOn(context)) {
                    // Power keyevent would toggle the screen
                    // back on; already-dark is already locked.
                    outcome.text = "已息屏";
                    break;
                }
                int action = globalActionFor(key);
                if (action != 0
                        && AgentAccessibilityService
                                .globalAction(action)) {
                    outcome.text = "按键已执行（无障碍）";
                } else if ("quick_settings".equals(key)) {
                    // No keyevent exists; the statusbar
                    // command is the ADB path (same as
                    // AdbInput's remote global actions).
                    checkOutput(AdbMode.shellAgent(context,
                            "cmd statusbar expand-settings",
                            5000));
                    outcome.text = "已展开快捷设置";
                } else if ("notification".equals(key)
                        || "notifications".equals(key)) {
                    checkOutput(AdbMode.shellAgent(context,
                            "cmd statusbar"
                                    + " expand-notifications",
                            5000));
                    outcome.text = "已展开通知栏";
                } else if (code == 0) {
                    throw new Fail("该按键需要开启无障碍"
                            + "（智能体操作）");
                } else {
                    checkOutput(AdbMode.shellAgent(context,
                            "input keyevent " + code, 5000));
                    outcome.text = "按键已执行";
                }
                break;
            }
            case "text":
                outcome.text = text(context, str(step, "text"),
                        bool(step, "replace", false));
                break;
            case "open_app": {
                String target = str(step, "package");
                if (target.isEmpty()) target = str(step, "pkg");
                if (target.isEmpty()) target = str(step, "app");
                if (target.isEmpty()) target = str(step, "name");
                outcome.text = openApp(context, target);
                break;
            }
            case "notification_tap":
                outcome.text = NotifyListener.tapNotification(
                        context, str(step, "nid"),
                        str(step, "package"));
                break;
            case "wait": {
                if (!has(step, "ms") && !has(step, "duration")) {
                    throw new Fail("指令参数不完整：缺少等待时长");
                }
                long ms = clamp(has(step, "ms")
                        ? lng(step, "ms", 0)
                        : lng(step, "duration", 0), 0, MAX_WAIT_MS);
                sleepQuietly(ms);
                outcome.text = "已等待 " + ms + " 毫秒";
                break;
            }
            case "ui_tree":
                outcome.json = uiTree(context,
                        bool(step, "dump", false));
                outcome.text = "已读取界面";
                break;
            case "tap_text":
                outcome.json = tapText(context, step);
                outcome.text = "已按文字点击";
                break;
            case "wait_text":
                outcome.json = waitText(context, step);
                outcome.text = "文字已出现";
                break;
            case "wait_package":
            case "wait_app":
                outcome.json = waitPackage(context, step);
                outcome.text = "应用已到前台";
                break;
            case "permission_status":
                outcome.json = PermissionAutoGrant
                        .statusJson(context);
                outcome.text = "已读取权限矩阵";
                break;
            case "grant_permissions":
                outcome.json = PermissionAutoGrant
                        .grantAllJson(context);
                outcome.text = "已一键授权";
                break;
            case "revoke_permissions":
                outcome.json = PermissionAutoGrant
                        .revokeAllJson(context);
                outcome.text = "已撤销权限";
                break;
            case "wake": {
                boolean on = Wake.wake(context, "agent-wake",
                        180000);
                JSONObject wakeJson = Wake.json(context);
                outcome.json = wakeJson;
                outcome.text = on
                        ? (Wake.locked(context)
                                ? "已唤醒（锁屏中）" : "已唤醒")
                        : "唤醒失败";
                if (!on) {
                    throw new Fail("息屏唤醒失败（"
                            + Wake.lastMethod + "）", wakeJson);
                }
                break;
            }
            case "diagnostics":
                outcome.json = Diagnostics.json(context);
                outcome.text = "已读取诊断";
                break;
            case "list_apps": {
                org.json.JSONArray apps =
                        Diagnostics.listAppsJson(context);
                JSONObject result = new JSONObject();
                result.put("apps", apps);
                result.put("count", apps.length());
                outcome.json = result;
                outcome.text = "已读取 " + apps.length() + " 个软件";
                break;
            }
            case "get_config":
                outcome.json = Diagnostics.configJson(context);
                outcome.text = "已读取配置";
                break;
            case "clipboard_set": {
                String text = str(step, "text");
                if (text.isEmpty()) {
                    throw new Fail("剪贴板内容为空");
                }
                if (text.length() > 20000) {
                    throw new Fail("剪贴板内容太长（上限 20000 字）");
                }
                if (!setClipboard(context, text)) {
                    throw new Fail("写入安卓剪贴板失败，"
                            + "请打开 YANG 后重试");
                }
                JSONObject result = new JSONObject();
                result.put("chars", text.length());
                outcome.json = result;
                outcome.text = "已写入剪贴板（"
                        + text.length() + " 字）";
                break;
            }
            case "clipboard_get": {
                String text = getClipboard(context);
                JSONObject result = new JSONObject();
                result.put("text", text);
                result.put("chars", text.length());
                outcome.json = result;
                outcome.text = text.isEmpty()
                        ? "安卓剪贴板是空的"
                        : "已读取剪贴板（" + text.length() + " 字）";
                break;
            }
            case "batch":
                return executeBatch(context, step);
            default:
                throw new Fail("不支持的指令类型");
        }
        return outcome;
    }

    /** 跨端剪贴板 (7.0): real system clipboard, main thread.
     *  Android may restrict background clipboard access when
     *  YANG is not the current input method / foreground —
     *  callers surface that instead of pretending. */
    private static boolean setClipboard(Context context,
                                        String text) {
        final boolean[] ok = {false};
        runOnMain(() -> {
            try {
                android.content.ClipboardManager cm =
                        (android.content.ClipboardManager)
                                context.getSystemService(
                                        Context.CLIPBOARD_SERVICE);
                if (cm == null) return;
                cm.setPrimaryClip(android.content.ClipData
                        .newPlainText("YANG", text));
                ok[0] = true;
            } catch (Throwable ignored) {
            }
        });
        return ok[0];
    }

    private static String getClipboard(Context context) {
        final String[] out = {""};
        runOnMain(() -> {
            try {
                android.content.ClipboardManager cm =
                        (android.content.ClipboardManager)
                                context.getSystemService(
                                        Context.CLIPBOARD_SERVICE);
                if (cm == null || !cm.hasPrimaryClip()) return;
                android.content.ClipData clip =
                        cm.getPrimaryClip();
                if (clip == null || clip.getItemCount() == 0) {
                    return;
                }
                CharSequence text = clip.getItemAt(0)
                        .coerceToText(context);
                out[0] = text == null ? "" : text.toString();
            } catch (Throwable ignored) {
            }
        });
        return out[0];
    }

    private static void runOnMain(Runnable task) {
        if (android.os.Looper.myLooper()
                == android.os.Looper.getMainLooper()) {
            task.run();
            return;
        }
        java.util.concurrent.CountDownLatch latch =
                new java.util.concurrent.CountDownLatch(1);
        new android.os.Handler(
                android.os.Looper.getMainLooper()).post(() -> {
            try {
                task.run();
            } finally {
                latch.countDown();
            }
        });
        try {
            latch.await(3, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** batch: steps run back-to-back locally (no inter-step
     *  delay beyond explicit wait steps), stopping at the
     *  first failure — except a step marked optional:true,
     *  whose failure is recorded and the batch continues.
     *  Every attempted step is reported with its own
     *  ok/result/error/ms (plus attempts when retry ran);
     *  the last screenshot taken rides back in the top-level
     *  image_base64. A failed non-optional step fails the
     *  whole batch (error = that step's). */
    /** Batch nesting depth, guarded by EXEC_LOCK (execution
     *  is serial): a batch inside a batch is rejected
     *  instead of recursing on crafted input. */
    private static int batchDepth;

    private static Outcome executeBatch(Context context,
                                        JSONObject command)
            throws Exception {
        if (batchDepth > 0) {
            throw new Fail("batch 不能嵌套 batch");
        }
        batchDepth++;
        try {
            return executeBatchLocked(context, command);
        } finally {
            batchDepth--;
        }
    }

    private static Outcome executeBatchLocked(Context context,
                                              JSONObject command)
            throws Exception {
        JSONArray steps = stepsOf(command);
        if (steps == null || steps.length() == 0) {
            throw new Fail("批量指令为空");
        }
        if (steps.length() > 50) {
            throw new Fail("批量指令步数太多（上限 50 步）");
        }
        JSONArray records = new JSONArray();
        String lastImage = "";
        String failure = "";
        JSONObject failureDetail = null;
        for (int i = 0; i < steps.length(); i++) {
            JSONObject step = steps.optJSONObject(i);
            JSONObject record = new JSONObject();
            long startedAt = System.currentTimeMillis();
            if (step == null) {
                record.put("type", "");
                record.put("ok", false);
                record.put("result", "");
                record.put("error", "步骤格式不对");
                record.put("ms", 0);
                records.put(record);
                failure = "步骤格式不对";
                break;
            }
            String type = step.optString("type");
            boolean optional = bool(step, "optional", false);
            String stepFailure = "";
            try {
                Outcome outcome =
                        executeWithRetry(context, step);
                if (!outcome.image.isEmpty()) {
                    lastImage = outcome.image;
                }
                record.put("type", type);
                record.put("ok", true);
                record.put("result", outcome.json != null
                        ? outcome.json : outcome.text);
                record.put("error", "");
                if (outcome.attempts > 1) {
                    record.put("attempts", outcome.attempts);
                }
            } catch (Fail e) {
                stepFailure = messageOf(e);
                if (!optional) {
                    failure = stepFailure;
                    failureDetail = e.detail;
                }
                if (!e.image.isEmpty()) lastImage = e.image;
                record.put("type", type);
                record.put("ok", false);
                record.put("result",
                        e.detail != null ? e.detail : "");
                record.put("error", stepFailure);
                if (e.attempts > 1) {
                    record.put("attempts", e.attempts);
                }
            } catch (AdbMode.AgentException e) {
                stepFailure = messageOf(e);
                if (!optional) failure = stepFailure;
                record.put("type", type);
                record.put("ok", false);
                record.put("result", "");
                record.put("error", stepFailure);
            } catch (Throwable e) {
                stepFailure = "执行失败，请重试";
                if (!optional) failure = stepFailure;
                record.put("type", type);
                record.put("ok", false);
                record.put("result", "");
                record.put("error", stepFailure);
            }
            if (optional && !stepFailure.isEmpty()) {
                record.put("optional", true);
            }
            record.put("ms",
                    System.currentTimeMillis() - startedAt);
            records.put(record);
            if (!failure.isEmpty()) break;
        }
        JSONObject result = new JSONObject();
        result.put("steps", records);
        if (!failure.isEmpty()) {
            // Carry the step records (and any visible texts)
            // back even though the batch as a whole failed:
            // the caller sees exactly how far it got; a
            // screenshot taken before the failure still rides
            // back in the top-level image_base64.
            if (failureDetail != null
                    && failureDetail.has("visible_texts")) {
                result.put("visible_texts", failureDetail
                        .optJSONArray("visible_texts"));
            }
            throw new Fail(failure, result, lastImage);
        }
        Outcome outcome = new Outcome();
        outcome.json = result;
        outcome.text = "批量指令完成";
        outcome.image = lastImage;
        return outcome;
    }

    // ------------------------------------------------------------ gestures
    // draw / drag are ADB-first (motionevent): handwriting
    // canvases such as Honor Notes ignore accessibility
    // strokes or read them as page scrolls, while injected
    // DOWN/MOVE/UP lands like a real pen. Everything else
    // gesture-shaped is accessibility-first in executeStep.

    /** Parse points:[[x,y],...] (flat or under params, like
     *  steps) into deduped pixel points. Coordinates are
     *  0-1 and clamped by AdbInput.toPixels; malformed
     *  entries fail fast with the index, never silently
     *  draw a wrong stroke. */
    private static int[][] parsePoints(Context context,
                                       JSONObject step, String key)
            throws Fail {
        JSONArray raw = step.optJSONArray(key);
        if (raw == null) raw = params(step).optJSONArray(key);
        if (raw == null || raw.length() == 0) {
            throw new Fail("指令参数不完整：缺少 " + key
                    + " 点列 [[x,y],...]");
        }
        if (raw.length() > MAX_DRAW_POINTS) {
            throw new Fail("点数太多（上限 " + MAX_DRAW_POINTS
                    + " 点），请分笔发送");
        }
        List<int[]> points = new ArrayList<>();
        for (int i = 0; i < raw.length(); i++) {
            JSONArray pair = raw.optJSONArray(i);
            double x = pair == null ? Double.NaN
                    : pair.optDouble(0, Double.NaN);
            double y = pair == null ? Double.NaN
                    : pair.optDouble(1, Double.NaN);
            if (Double.isNaN(x) || Double.isInfinite(x)
                    || Double.isNaN(y) || Double.isInfinite(y)) {
                throw new Fail("第 " + (i + 1)
                        + " 个点坐标不合法");
            }
            int[] pixel = AdbInput.toPixels(context, x, y);
            int n = points.size();
            // Consecutive duplicates cost a whole `input`
            // process each and draw nothing new.
            if (n == 0 || points.get(n - 1)[0] != pixel[0]
                    || points.get(n - 1)[1] != pixel[1]) {
                points.add(pixel);
            }
        }
        return points.toArray(new int[0][]);
    }

    /** One ADB shell call running the whole stroke:
     *    input motionevent DOWN x y
     *    input motionevent MOVE x y   (per point)
     *    input motionevent UP x y
     *  joined with ';' so the sequence is one stream, not
     *  one connect per point. Built only from clamped
     *  integers and fixed strings. When duration asks for
     *  a slower stroke than the per-process overhead
     *  (~15ms), the remainder is spread as fractional
     *  `sleep` between MOVEs (stderr dropped: a ROM whose
     *  sleep rejects fractions must not poison the output
     *  check or stop the stroke). holdStartMs/holdEndMs
     *  pause after DOWN / before UP (drag pickup/drop).
     *  Throws AgentException when ADB itself is unreachable
     *  (caller skips further ADB fallbacks — reconnecting
     *  again would double the wait) and Fail when the
     *  commands ran but reported an error (e.g. a ROM
     *  without motionevent; caller falls back). */
    private static void motioneventStroke(Context context,
                                          int[][] points,
                                          long durationMs,
                                          long holdStartMs,
                                          long holdEndMs)
            throws Exception {
        int moves = Math.max(0, points.length - 1);
        long perMove = moves == 0 ? 0 : durationMs / moves;
        StringBuilder command = new StringBuilder();
        command.append("input motionevent DOWN ")
                .append(points[0][0]).append(' ')
                .append(points[0][1]);
        appendSleep(command, holdStartMs);
        for (int i = 1; i < points.length; i++) {
            // Each `input motionevent` is a fresh process
            // (~90ms measured on device): only sleep the
            // remainder when the requested pace is slower
            // than that, never on top of it.
            if (perMove >= 110) {
                appendSleep(command, perMove - 90);
            }
            command.append("; input motionevent MOVE ")
                    .append(points[i][0]).append(' ')
                    .append(points[i][1]);
        }
        appendSleep(command, holdEndMs);
        int[] last = points[points.length - 1];
        command.append("; input motionevent UP ")
                .append(last[0]).append(' ').append(last[1]);
        // Bounded: nominal duration + generous per-point
        // process budget + connect slack, hard-capped so a
        // wedged shell can never hold the channel forever.
        long timeout = clamp(durationMs + holdStartMs + holdEndMs
                + points.length * 200L + 10000, 15000, 150000);
        checkOutput(AdbMode.shellAgent(context,
                command.toString(), timeout));
    }

    private static void appendSleep(StringBuilder command,
                                    long ms) {
        if (ms < 10) return;
        command.append("; sleep ")
                .append(String.format(Locale.ROOT, "%.3f",
                        ms / 1000.0))
                .append(" 2>/dev/null");
    }

    /** Ramer-Douglas-Peucker simplification: a handwriting
     *  stroke sampled every few px needs far fewer MOVE
     *  events than the caller sent (33 points -> ~12 for a
     *  typical curve at 4px epsilon) with no visible shape
     *  change. Endpoints always kept; epsilon grows until
     *  the stroke fits 128 points. */
    private static int[][] simplifyPoints(Context context,
                                          int[][] points) {
        if (points.length <= 3) return points;
        int[] size = screenSize(context);
        double epsilon = Math.max(3.0, size[0] / 300.0);
        int[][] simplified = points;
        for (int attempt = 0; attempt < 6; attempt++) {
            simplified = rdp(points, epsilon);
            if (simplified.length <= 128) break;
            epsilon *= 1.6;
        }
        return simplified;
    }

    private static int[][] rdp(int[][] points, double epsilon) {
        int n = points.length;
        boolean[] keep = new boolean[n];
        keep[0] = keep[n - 1] = true;
        // Explicit stack of [start, end] segments.
        int[][] stack = new int[n][2];
        int depth = 0;
        stack[depth++] = new int[]{0, n - 1};
        while (depth > 0) {
            int[] segment = stack[--depth];
            int start = segment[0];
            int end = segment[1];
            if (end <= start + 1) continue;
            double ax = points[start][0];
            double ay = points[start][1];
            double dx = points[end][0] - ax;
            double dy = points[end][1] - ay;
            double length = Math.hypot(dx, dy);
            double worst = -1;
            int worstIndex = -1;
            for (int i = start + 1; i < end; i++) {
                double distance = length < 1
                        ? Math.hypot(points[i][0] - ax,
                                points[i][1] - ay)
                        : Math.abs(dy * points[i][0]
                                - dx * points[i][1]
                                + points[end][0] * ay
                                - points[end][1] * ax) / length;
                if (distance > worst) {
                    worst = distance;
                    worstIndex = i;
                }
            }
            if (worstIndex > 0 && worst > epsilon) {
                keep[worstIndex] = true;
                stack[depth++] = new int[]{start, worstIndex};
                stack[depth++] = new int[]{worstIndex, end};
            }
        }
        List<int[]> out = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            if (keep[i]) out.add(points[i]);
        }
        return out.toArray(new int[0][]);
    }

    /** One pen stroke, fastest channel first: sendevent
     *  (raw evdev writes from one shell process, ~ms per
     *  MOVE) when the touchscreen node is writable, else
     *  the motionevent process sequence. @return label of
     *  the channel that actually injected. Throws like
     *  motioneventStroke (AgentException = ADB down, Fail =
     *  injected-but-rejected) so callers' fallbacks hold. */
    private static String stroke(Context context, int[][] points,
                                 long durationMs, long holdStartMs,
                                 long holdEndMs) throws Exception {
        if (sendeventStroke(context, points, durationMs,
                holdStartMs, holdEndMs)) {
            return "ADB 落笔";
        }
        motioneventStroke(context, points, durationMs,
                holdStartMs, holdEndMs);
        return "ADB 落笔";
    }

    // ---------------------------------------------------- sendevent
    // `input motionevent` spawns a fresh app_process per
    // point (~90ms measured: a 33-point draw took 3.2s).
    // Writing struct input_event records straight to the
    // touchscreen's /dev/input node from one shell process
    // (printf is a shell builtin) costs ~ms per MOVE and
    // looks exactly like a real finger to handwriting
    // canvases. Discovery parses `getevent -lp` once and
    // caches the node + ABS ranges; any doubt (no node,
    // rotated display, write refused) returns false BEFORE
    // injecting and the caller uses motionevent instead.
    // Only clamped integers / the discovered /dev/input/
    // eventN path (regex-checked) enter the shell string.

    private static final class TouchNode {
        String path;
        int minX;
        int maxX;
        int minY;
        int maxY;
    }

    private static volatile TouchNode touchNode;
    private static volatile boolean sendeventBroken;

    /** @return true when the stroke was injected; false
     *  when sendevent is unavailable and nothing was
     *  injected (safe to fall back). AgentException from
     *  the ADB layer propagates (ADB down: caller skips
     *  further ADB fallbacks, as with motionevent). */
    private static boolean sendeventStroke(Context context,
                                           int[][] points,
                                           long durationMs,
                                           long holdStartMs,
                                           long holdEndMs)
            throws Exception {
        if (sendeventBroken || points.length == 0) return false;
        // Panel coordinates are in native orientation; a
        // rotated display would need axis remapping, so
        // landscape falls back to motionevent.
        try {
            WindowManager windowManager = (WindowManager)
                    context.getSystemService(
                            Context.WINDOW_SERVICE);
            if (windowManager.getDefaultDisplay().getRotation()
                    != Surface.ROTATION_0) {
                return false;
            }
        } catch (Throwable ignored) {
        }
        TouchNode node = touchNode;
        if (node == null) {
            node = discoverTouchNode(context);
            if (node == null) {
                sendeventBroken = true;
                return false;
            }
            touchNode = node;
        }
        int[] size = screenSize(context);
        int moves = Math.max(0, points.length - 1);
        long perMove = moves == 0 ? 0 : durationMs / moves;
        // DOWN first, alone, with an explicit verdict: a
        // refused write (SELinux/permission) must fall back
        // cleanly, never half-inject.
        String down = "printf '" + touchEvents(node, size,
                points[0], true, false) + "' >> " + node.path
                + " && echo YANG_SE_OK || echo YANG_SE_FAIL";
        String verdict = AdbMode.shellAgent(context, down, 8000);
        if (verdict == null || !verdict.contains("YANG_SE_OK")) {
            sendeventBroken = true;
            touchNode = null;
            return false;
        }
        // MOVEs + UP in one shell call; UP is separated by
        // ';' so the finger always lifts even if a MOVE
        // write fails mid-stroke.
        // Leading ":" so appendSleep's "; sleep" prefix is
        // never a leading-semicolon syntax error.
        StringBuilder command = new StringBuilder(":");
        appendSleep(command, holdStartMs);
        for (int i = 1; i < points.length; i++) {
            if (perMove >= 20) {
                appendSleep(command, perMove - 8);
            }
            if (command.length() > 0) command.append("; ");
            command.append("printf '")
                    .append(touchEvents(node, size, points[i],
                            false, false))
                    .append("' >> ").append(node.path);
        }
        appendSleep(command, holdEndMs);
        int[] last = points[points.length - 1];
        if (command.length() > 0) command.append("; ");
        command.append("printf '")
                .append(touchEvents(node, size, last,
                        false, true))
                .append("' >> ").append(node.path)
                .append("; echo YANG_SE_DONE");
        long timeout = clamp(durationMs + holdStartMs + holdEndMs
                + points.length * 50L + 8000, 12000, 120000);
        String output = AdbMode.shellAgent(context,
                command.toString(), timeout);
        if (output == null || !output.contains("YANG_SE_DONE")) {
            // DOWN landed but the rest is unconfirmed: do
            // not fall back and draw the stroke twice.
            throw new Fail("绘制中断，请重试");
        }
        return true;
    }

    /** printf-octal input_event records for one touch
     *  phase. struct input_event on 64-bit: timeval (16B)
     *  + type u16 + code u16 + value s32 = 24B, little
     *  endian; the kernel stamps the time on injection. */
    private static String touchEvents(TouchNode node, int[] size,
                                      int[] point, boolean down,
                                      boolean up) {
        StringBuilder events = new StringBuilder();
        if (down) {
            appendEvent(events, 3, 0x2f, 0); // ABS_MT_SLOT
            appendEvent(events, 3, 0x39, 1); // TRACKING_ID
        }
        if (up) {
            appendEvent(events, 3, 0x39, -1); // TRACKING_ID
            appendEvent(events, 1, 0x14a, 0); // BTN_TOUCH
        } else {
            int rawX = node.minX + (int) Math.round(
                    (double) point[0] / Math.max(1, size[0] - 1)
                            * (node.maxX - node.minX));
            int rawY = node.minY + (int) Math.round(
                    (double) point[1] / Math.max(1, size[1] - 1)
                            * (node.maxY - node.minY));
            appendEvent(events, 3, 0x35, rawX); // POSITION_X
            appendEvent(events, 3, 0x36, rawY); // POSITION_Y
            appendEvent(events, 3, 0x3a, 50); // PRESSURE
            if (down) {
                appendEvent(events, 1, 0x14a, 1); // BTN_TOUCH
            }
        }
        appendEvent(events, 0, 0, 0); // SYN_REPORT
        return events.toString();
    }

    private static void appendEvent(StringBuilder out, int type,
                                    int code, int value) {
        for (int i = 0; i < 16; i++) out.append("\\000");
        appendOctal(out, type & 0xff);
        appendOctal(out, (type >> 8) & 0xff);
        appendOctal(out, code & 0xff);
        appendOctal(out, (code >> 8) & 0xff);
        for (int i = 0; i < 4; i++) {
            appendOctal(out, (value >> (8 * i)) & 0xff);
        }
    }

    private static void appendOctal(StringBuilder out, int b) {
        out.append('\\')
                .append((char) ('0' + ((b >> 6) & 7)))
                .append((char) ('0' + ((b >> 3) & 7)))
                .append((char) ('0' + (b & 7)));
    }

    /** Parse `getevent -lp` for the touchscreen: a device
     *  with ABS_MT_POSITION_X/Y ranges (and tracking id or
     *  BTN_TOUCH). Largest panel wins. Null when none. */
    private static TouchNode discoverTouchNode(Context context)
            throws Exception {
        String output = AdbMode.shellAgent(context,
                "getevent -lp", 10000);
        if (output == null) return null;
        Pattern devicePattern = Pattern.compile(
                "add device \\d+: (/dev/input/event\\d+)");
        Pattern axisPattern = Pattern.compile(
                "(ABS_MT_POSITION_X|ABS_MT_POSITION_Y|0035|0036)"
                        + "\\s*:\\s*value\\s+-?\\d+,\\s*min\\s+"
                        + "(-?\\d+),\\s*max\\s+(-?\\d+)");
        TouchNode best = null;
        long bestArea = -1;
        TouchNode current = null;
        boolean currentHasTouch = false;
        for (String line : output.split("\n")) {
            Matcher device = devicePattern.matcher(line);
            if (device.find()) {
                if (current != null && currentHasTouch
                        && current.maxX > current.minX
                        && current.maxY > current.minY) {
                    long area = (long) (current.maxX - current.minX)
                            * (current.maxY - current.minY);
                    if (area > bestArea) {
                        bestArea = area;
                        best = current;
                    }
                }
                current = new TouchNode();
                current.path = device.group(1);
                currentHasTouch = false;
                continue;
            }
            if (current == null) continue;
            if (line.contains("ABS_MT_TRACKING_ID")
                    || line.contains("BTN_TOUCH")
                    || line.contains("0039")
                    || line.contains("014a")) {
                currentHasTouch = true;
            }
            Matcher axis = axisPattern.matcher(line);
            if (axis.find()) {
                String which = axis.group(1);
                int min = Integer.parseInt(axis.group(2));
                int max = Integer.parseInt(axis.group(3));
                if ("ABS_MT_POSITION_X".equals(which)
                        || "0035".equals(which)) {
                    current.minX = min;
                    current.maxX = max;
                } else {
                    current.minY = min;
                    current.maxY = max;
                }
            }
        }
        if (current != null && currentHasTouch
                && current.maxX > current.minX
                && current.maxY > current.minY) {
            long area = (long) (current.maxX - current.minX)
                    * (current.maxY - current.minY);
            if (area > bestArea) best = current;
        }
        return best;
    }

    /** Segmented-swipe fallback for draw when motionevent
     *  is rejected: consecutive short `input swipe` legs in
     *  one shell call. Each leg lifts the pen, so handwriting
     *  apps may dot the line — strictly a fallback. Legs are
     *  capped by thinning long point lists to ~64 legs. */
    private static void segmentedSwipeStroke(Context context,
                                             int[][] points,
                                             long durationMs)
            throws Exception {
        int stride = Math.max(1,
                (points.length + 63) / 64);
        int legs = 0;
        for (int i = stride; i < points.length; i += stride) {
            legs++;
        }
        if ((points.length - 1) % stride != 0) legs++;
        long legMs = clamp(durationMs / Math.max(1, legs),
                30, 500);
        StringBuilder command = new StringBuilder();
        int prev = 0;
        for (int i = stride; ; i += stride) {
            int idx = Math.min(i, points.length - 1);
            if (command.length() > 0) command.append("; ");
            command.append("input swipe ")
                    .append(points[prev][0]).append(' ')
                    .append(points[prev][1]).append(' ')
                    .append(points[idx][0]).append(' ')
                    .append(points[idx][1]).append(' ')
                    .append(legMs);
            prev = idx;
            if (idx >= points.length - 1) break;
        }
        long timeout = clamp(legs * (legMs + 200L) + 10000,
                15000, 120000);
        checkOutput(AdbMode.shellAgent(context,
                command.toString(), timeout));
    }

    /** draw{points,duration}: one pen stroke. ADB
     *  motionevent first, segmented swipe when the ROM
     *  rejects motionevent, accessibility Path last (and
     *  straight there when ADB is unreachable, so a dead
     *  wireless-debugging link is not retried twice). */
    private static String draw(Context context, JSONObject step)
            throws Exception {
        int[][] raw = parsePoints(context, step, "points");
        int[][] points = simplifyPoints(context, raw);
        long duration = has(step, "duration")
                ? clamp(lng(step, "duration", 0), 80, 30000)
                : clamp(points.length * 12L, 240, 3000);
        try {
            String via = stroke(context, points, duration, 0, 0);
            return "已绘制 " + points.length + " 点（" + via
                    + (raw.length != points.length
                            ? "，原 " + raw.length + " 点简化" : "")
                    + "）";
        } catch (AdbMode.AgentException adbDown) {
            if (AgentAccessibilityService.pathGesture(
                    points, duration)) {
                return "已绘制 " + points.length
                        + " 点（无障碍，ADB 不可用）";
            }
            throw adbDown;
        } catch (Fail rejected) {
            try {
                segmentedSwipeStroke(context, points, duration);
                return "已绘制 " + points.length
                        + " 点（ADB 分段滑动）";
            } catch (Exception segmentedFailed) {
                if (AgentAccessibilityService.pathGesture(
                        points, duration)) {
                    return "已绘制 " + points.length
                            + " 点（无障碍）";
                }
                throw rejected;
            }
        }
    }

    /** drag{x1,y1,x2,y2,duration}: slow press-move-release
     *  with a pickup hold after DOWN and a settle hold
     *  before UP, so long-press-to-drag surfaces (home
     *  screen icons, list reorder) actually pick the item
     *  up. ADB motionevent first like draw; fallbacks
     *  `input draganddrop` (start/end only, which is all a
     *  straight drag needs), then accessibility Path. */
    private static String drag(Context context, JSONObject step)
            throws Exception {
        int[] from = toPixels(context, step, "x1", "y1");
        int[] to = toPixels(context, step, "x2", "y2");
        long duration = clamp(lng(step, "duration", 1000),
                300, 8000);
        long holdStart = Math.min(400, duration / 3);
        long holdEnd = 100;
        long moveMs = Math.max(200,
                duration - holdStart - holdEnd);
        // Interpolate MOVEs every ~70ms / ~64px: the dragged
        // item still tracks the finger, and each MOVE is no
        // longer a ~90ms process on the sendevent path (and
        // far fewer processes on the motionevent fallback).
        double dist = Math.hypot(to[0] - from[0],
                to[1] - from[1]);
        int steps = (int) clamp(Math.max(moveMs / 70,
                (long) (dist / 64)), 6, 20);
        int[][] points = new int[steps + 1][];
        for (int i = 0; i <= steps; i++) {
            double t = (double) i / steps;
            points[i] = new int[]{
                    (int) Math.round(
                            from[0] + (to[0] - from[0]) * t),
                    (int) Math.round(
                            from[1] + (to[1] - from[1]) * t)};
        }
        try {
            String via = stroke(context, points, moveMs,
                    holdStart, holdEnd);
            return "已拖拽（" + via + "）";
        } catch (AdbMode.AgentException adbDown) {
            if (AgentAccessibilityService.pathGesture(
                    points, duration)) {
                return "已拖拽（无障碍，ADB 不可用）";
            }
            throw adbDown;
        } catch (Fail rejected) {
            try {
                checkOutput(AdbMode.shellAgent(context,
                        "input draganddrop " + from[0] + " "
                                + from[1] + " " + to[0] + " "
                                + to[1] + " " + duration,
                        duration + 8000));
                return "已拖拽（ADB draganddrop）";
            } catch (Exception dragFailed) {
                if (AgentAccessibilityService.pathGesture(
                        points, duration)) {
                    return "已拖拽（无障碍）";
                }
                throw rejected;
            }
        }
    }

    /** pinch{x,y,scale,angle,duration}: two-finger
     *  scale/rotate around the centre. Accessibility only —
     *  `input` injects a single pointer, so there is no ADB
     *  multi-touch fallback; without the service this fails
     *  fast and says so instead of faking it with swipes. */
    private static String pinch(Context context, JSONObject step)
            throws Exception {
        int[] centre = toPixels(context, step, "x", "y");
        double scale = dbl(step, "scale");
        if (Double.isNaN(scale) || Double.isInfinite(scale)) {
            scale = 1.0;
        }
        scale = Math.max(0.2, Math.min(5.0, scale));
        double angle = dbl(step, "angle");
        if (Double.isNaN(angle) || Double.isInfinite(angle)) {
            angle = 0;
        }
        angle = Math.max(-360, Math.min(360, angle));
        if (Math.abs(scale - 1.0) < 0.01 && Math.abs(angle) < 1) {
            throw new Fail("pinch 需要 scale≠1 或 angle≠0");
        }
        long duration = clamp(lng(step, "duration", 500),
                150, 3000);
        int[] size = screenSize(context);
        // Rotating fingers sweep a circle: cap the radius
        // by the nearest screen edge so neither finger
        // leaves the display mid-gesture (which cancels it).
        double maxRadius = Math.max(24, Math.min(
                Math.min(centre[0], size[0] - centre[0]),
                Math.min(centre[1], size[1] - centre[1])) - 8);
        double root = Math.sqrt(scale);
        double base = Math.min(0.16 * Math.min(size[0], size[1]),
                maxRadius / Math.max(root, 1.0 / root));
        double rStart = Math.max(12, base / root);
        double rEnd = Math.max(12, base * root);
        if (!AgentAccessibilityService.pinchAt(centre[0],
                centre[1], rStart, rEnd, angle, duration)) {
            throw new Fail("双指缩放需要开启无障碍"
                    + "（智能体操作），ADB 无法注入双指手势");
        }
        return "已双指" + (angle != 0 && scale == 1.0
                ? "旋转 " + Math.round(angle) + "°"
                : (scale > 1 ? "放大" : "缩小")
                        + (angle != 0
                                ? "并旋转 " + Math.round(angle)
                                        + "°" : ""))
                + "（无障碍）";
    }

    // ------------------------------------------------------------ system

    /** key volume_up/down/mute{steps,stream}: AudioManager
     *  in-process (instant, no ADB/accessibility), showing
     *  the system volume panel as feedback. ADB keyevent
     *  only if AudioManager is unavailable. */
    private static String volume(Context context, JSONObject step,
                                 String key) throws Exception {
        int steps = (int) clamp(lng(step, "steps", 1), 1, 15);
        String streamName = str(step, "stream").trim()
                .toLowerCase(Locale.ROOT);
        int stream = AudioManager.STREAM_MUSIC;
        if ("ring".equals(streamName)) {
            stream = AudioManager.STREAM_RING;
        } else if ("alarm".equals(streamName)) {
            stream = AudioManager.STREAM_ALARM;
        } else if ("notification".equals(streamName)) {
            stream = AudioManager.STREAM_NOTIFICATION;
        } else if ("call".equals(streamName)
                || "voice".equals(streamName)) {
            stream = AudioManager.STREAM_VOICE_CALL;
        }
        try {
            AudioManager audio = (AudioManager) context
                    .getSystemService(Context.AUDIO_SERVICE);
            if (audio == null) throw new IllegalStateException();
            if ("volume_mute".equals(key)) {
                audio.adjustStreamVolume(stream,
                        AudioManager.ADJUST_TOGGLE_MUTE,
                        AudioManager.FLAG_SHOW_UI);
                return "已切换静音";
            }
            int direction = "volume_up".equals(key)
                    ? AudioManager.ADJUST_RAISE
                    : AudioManager.ADJUST_LOWER;
            for (int i = 0; i < steps; i++) {
                audio.adjustStreamVolume(stream, direction,
                        AudioManager.FLAG_SHOW_UI);
            }
            int level = audio.getStreamVolume(stream);
            int max = audio.getStreamMaxVolume(stream);
            return ("volume_up".equals(key) ? "音量已调高到 "
                    : "音量已调低到 ") + level + "/" + max;
        } catch (Throwable e) {
            int code = keyCode(key);
            StringBuilder command = new StringBuilder();
            for (int i = 0; i < steps; i++) {
                if (i > 0) command.append("; ");
                command.append("input keyevent ").append(code);
            }
            checkOutput(AdbMode.shellAgent(context,
                    command.toString(), 8000));
            return "volume_mute".equals(key) ? "已切换静音"
                    : "volume_up".equals(key) ? "音量已调高"
                            : "音量已调低";
        }
    }

    /** brightness{level:0-1} or {auto:true}: in-process
     *  Settings.System when WRITE_SETTINGS is granted,
     *  else ADB `settings put system`. Level is floored
     *  above true black so the screen never goes
     *  unrecoverably dark from a 0. */
    private static String brightness(Context context,
                                     JSONObject step)
            throws Exception {
        boolean auto = bool(step, "auto", false);
        double level = dbl(step, "level");
        if (!auto && (Double.isNaN(level)
                || Double.isInfinite(level))) {
            throw new Fail("指令参数不完整：缺少 level（0-1）");
        }
        level = Math.max(0.01, Math.min(1.0, level));
        int value = Math.max(3,
                (int) Math.round(level * 255));
        try {
            if (Settings.System.canWrite(context)) {
                Settings.System.putInt(
                        context.getContentResolver(),
                        Settings.System
                                .SCREEN_BRIGHTNESS_MODE,
                        auto ? Settings.System
                                        .SCREEN_BRIGHTNESS_MODE_AUTOMATIC
                                : Settings.System
                                        .SCREEN_BRIGHTNESS_MODE_MANUAL);
                if (!auto) {
                    Settings.System.putInt(
                            context.getContentResolver(),
                            Settings.System.SCREEN_BRIGHTNESS,
                            value);
                }
                return auto ? "已恢复自动亮度"
                        : "亮度已调到 "
                                + Math.round(level * 100) + "%";
            }
        } catch (Throwable ignored) {
            // Fall through to ADB.
        }
        String command = auto
                ? "settings put system screen_brightness_mode 1"
                : "settings put system screen_brightness_mode 0"
                        + "; settings put system"
                        + " screen_brightness " + value;
        checkOutput(AdbMode.shellAgent(context, command, 8000));
        return auto ? "已恢复自动亮度"
                : "亮度已调到 " + Math.round(level * 100) + "%";
    }

    /** unlock{pin|password|pattern}: wake (already held
     *  bright by ensureAwake), swipe up past the lockscreen
     *  shade, then enter the credential the server sent —
     *  exactly one attempt, so a wrong code can never walk
     *  the phone into lockout escalation. The credential
     *  lives only in this call frame: never stored, never
     *  logged, never echoed in result/error. Digit PINs go
     *  in as keyevents (the text itself never enters the
     *  shell); letter/symbol passwords use quoted
     *  `input text` after a strict charset check. Pattern
     *  reuses the draw motionevent stroke. */
    private static String unlock(Context context, JSONObject step)
            throws Exception {
        if (!Wake.wake(context, "agent-unlock", 180000)) {
            throw new Fail("息屏唤醒失败，请手动亮屏后重试");
        }
        sleepQuietly(250);
        if (!isLocked(context)) {
            return "已解锁（本来就没锁）";
        }
        // Swipe up to reveal the credential prompt (a
        // swipe-only lock opens right here). ADB injection
        // first: accessibility gestures can report success
        // on the keyguard without the shade actually
        // lifting, leaving the credential typed nowhere.
        int[] from = AdbInput.toPixels(context, 0.5, 0.85);
        int[] to = AdbInput.toPixels(context, 0.5, 0.35);
        int[][] swipePoints = new int[9][];
        for (int i = 0; i < swipePoints.length; i++) {
            double t = (double) i / (swipePoints.length - 1);
            swipePoints[i] = new int[]{
                    (int) Math.round(from[0]
                            + (to[0] - from[0]) * t),
                    (int) Math.round(from[1]
                            + (to[1] - from[1]) * t)};
        }
        boolean swiped = false;
        try {
            stroke(context, swipePoints, 300, 0, 0);
            swiped = true;
        } catch (Throwable ignored) {
        }
        if (!swiped) {
            AgentAccessibilityService.swipeAt(from[0], from[1],
                    to[0], to[1], 300);
        }
        sleepQuietly(800);
        if (!isLocked(context)) {
            return "已解锁（上滑）";
        }
        if (has(step, "pattern")) {
            int[][] points = parsePoints(context, step,
                    "pattern");
            long duration = clamp(points.length * 120L,
                    400, 3000);
            try {
                motioneventStroke(context, points, duration,
                        0, 0);
            } catch (AdbMode.AgentException adbDown) {
                if (!AgentAccessibilityService.pathGesture(
                        points, duration)) {
                    throw adbDown;
                }
            }
        } else {
            String credential = str(step, "pin");
            if (credential.isEmpty()) {
                credential = str(step, "password");
            }
            if (credential.isEmpty()) {
                throw new Fail("手机有锁屏密码，unlock 需要"
                        + "带 pin/password/pattern");
            }
            if (credential.length() > 64) {
                throw new Fail("解锁密码太长");
            }
            enterCredential(context, credential);
            // The reference is dropped with the frame; the
            // string itself was never copied anywhere.
            credential = null;
        }
        sleepQuietly(1300);
        if (!isLocked(context)) {
            return "已解锁";
        }
        throw new Fail("解锁没成功（密码可能不对，"
                + "只试了一次，请确认后再发）");
    }

    /** Tap the PIN pad's digit nodes directly (found in
     *  the accessibility snapshot of the lockscreen).
     *  Keyevents are ignored by some OEM PIN pads; node
     *  taps land like a finger. @return true when every
     *  digit was tapped (plus 确认/完成 when present, else
     *  Enter); false when the pad is not exposed, so the
     *  caller falls back to keyevents. The credential is
     *  only read digit by digit, never logged. */
    private static boolean tapPinDigits(Context context,
                                        String credential) {
        UiSnapshot snapshot;
        try {
            snapshot = AgentAccessibilityService.snapshot();
        } catch (Throwable e) {
            return false;
        }
        if (snapshot == null) return false;
        // Resolve every digit first: a half-tapped PIN from
        // a pad that lacks a digit would count as a wrong
        // attempt, so bail before touching anything.
        int[][] centres = new int[credential.length()][];
        for (int i = 0; i < credential.length(); i++) {
            String digit = credential.substring(i, i + 1);
            UiNode best = null;
            for (UiNode node : snapshot.nodes) {
                if (digit.equals(node.text.trim())
                        || digit.equals(node.desc.trim())) {
                    if (best == null
                            || node.area() < best.area()) {
                        best = node;
                    }
                }
            }
            if (best == null) return false;
            centres[i] = new int[]{best.centerX(),
                    best.centerY()};
        }
        for (int[] centre : centres) {
            if (!AgentAccessibilityService.tapAt(centre[0],
                    centre[1])) {
                try {
                    checkOutput(AdbMode.shellAgent(context,
                            "input tap " + centre[0] + " "
                                    + centre[1], 5000));
                } catch (Exception e) {
                    return false;
                }
            }
            sleepQuietly(130);
        }
        // Some pads need an explicit confirm; most unlock
        // on the last digit. Tap it when exposed.
        for (UiNode node : snapshot.nodes) {
            String label = node.text.trim();
            if ("确认".equals(label) || "完成".equals(label)
                    || "OK".equalsIgnoreCase(label)) {
                AgentAccessibilityService.tapAt(node.centerX(),
                        node.centerY());
                break;
            }
        }
        return true;
    }

    /** Type a lockscreen credential + Enter. A digits-only
     *  PIN becomes keyevents, so it never appears in a
     *  shell command. Anything with letters/symbols uses
     *  single-quoted `input text` (`input keyevent` cannot
     *  chord Shift, so capitals would come out lowercase)
     *  after rejecting every shell-active character; the
     *  credential then exists only inside that one shell
     *  stream, never stored or echoed back. */
    private static void enterCredential(Context context,
                                        String credential)
            throws Exception {
        boolean digitsOnly = true;
        for (int i = 0; i < credential.length(); i++) {
            char c = credential.charAt(i);
            if (c < '0' || c > '9') {
                digitsOnly = false;
                break;
            }
        }
        if (digitsOnly && tapPinDigits(context, credential)) {
            return;
        }
        if (digitsOnly) {
            StringBuilder command = new StringBuilder();
            for (int i = 0; i < credential.length(); i++) {
                if (i > 0) command.append("; ");
                command.append("input keyevent ")
                        .append(7 + (credential.charAt(i) - '0'));
            }
            command.append("; input keyevent 66");
            checkOutput(AdbMode.shellAgent(context,
                    command.toString(), 15000));
            return;
        }
        for (int i = 0; i < credential.length(); i++) {
            char c = credential.charAt(i);
            // '%' too: `input text` reads %s as space, so a
            // literal % cannot be typed faithfully.
            if (c == '\'' || c == '"' || c == '\\' || c == '$'
                    || c == '`' || c == '!' || c == ';'
                    || c == '&' || c == '|' || c == '<'
                    || c == '>' || c == '(' || c == ')'
                    || c == '%' || c == ' ' || c == '\n'
                    || c == '\r' || c < 0x20 || c > 0x7e) {
                throw new Fail("解锁密码含不支持的字符，"
                        + "请手动解锁");
            }
        }
        checkOutput(AdbMode.shellAgent(context,
                "input text '" + credential + "'"
                        + "; input keyevent 66",
                15000));
    }

    /** install_app{url,package}: https-download the APK
     *  (size-capped, archive-verified, package-checked when
     *  named) and silent-install through the same ADB shell
     *  mechanism as the self-update. Package-only requests
     *  can only report installed state — there is no store
     *  silent-install channel to pull from. Installing our
     *  own package kills this process mid-install (the
     *  shell relaunches the app); that command's result is
     *  lost and the channel reconnect is the confirmation. */
    private static String installApp(Context context,
                                     JSONObject step)
            throws Exception {
        String url = str(step, "url").trim();
        String wanted = str(step, "package").trim();
        if (wanted.isEmpty()) wanted = str(step, "pkg").trim();
        if (!wanted.isEmpty()
                && !PACKAGE_PATTERN.matcher(wanted).matches()) {
            throw new Fail("应用包名不合法");
        }
        if (url.isEmpty()) {
            if (wanted.isEmpty()) {
                throw new Fail("指令参数不完整：install_app"
                        + " 需要 url（或 package 查是否已装）");
            }
            PackageInfo installed = packageInfo(context, wanted);
            if (installed != null) {
                return wanted + " 已安装（"
                        + installed.versionName + "）";
            }
            throw new Fail(wanted + " 未安装，且没有下载地址："
                    + "请带 https url 再发 install_app");
        }
        if (!url.toLowerCase(Locale.ROOT)
                .startsWith("https://")) {
            throw new Fail("install_app 只接受 https 下载地址");
        }
        File dir = context.getExternalFilesDir(null);
        if (dir == null) {
            throw new Fail("外部存储不可用，无法下载安装包");
        }
        File apk = new File(dir, "yang-install.apk");
        downloadApk(url, apk);
        try {
            PackageInfo archive = context.getPackageManager()
                    .getPackageArchiveInfo(apk.getAbsolutePath(),
                            0);
            if (archive == null || archive.packageName == null) {
                throw new Fail("下载的不是有效的 APK");
            }
            if (!wanted.isEmpty()
                    && !wanted.equals(archive.packageName)) {
                throw new Fail("APK 包名与要求不一致（实际 "
                        + archive.packageName + "），已取消安装");
            }
            boolean own = archive.packageName
                    .equals(context.getPackageName());
            String output = AdbMode.installPackageApk(context,
                    apk, own);
            if (output == null
                    || !output.contains("Success")) {
                throw new Fail("安装失败："
                        + truncate(output == null ? ""
                                : output, 160));
            }
            return "已安装 " + archive.packageName + "（"
                    + archive.versionName + "）";
        } finally {
            try {
                apk.delete();
            } catch (Throwable ignored) {
            }
        }
    }

    private static void downloadApk(String url, File target)
            throws Exception {
        HttpURLConnection conn = null;
        try {
            conn = Net.open(url, 15000, 60000);
            conn.setInstanceFollowRedirects(true);
            int status = conn.getResponseCode();
            if (status < 200 || status >= 300) {
                throw new Fail("安装包下载失败（HTTP "
                        + status + "）");
            }
            long total = 0;
            try (InputStream in = conn.getInputStream();
                 FileOutputStream out =
                         new FileOutputStream(target)) {
                byte[] buffer = new byte[65536];
                int read;
                while ((read = in.read(buffer)) >= 0) {
                    total += read;
                    if (total > MAX_APK_BYTES) {
                        throw new Fail("安装包太大（上限 300MB）");
                    }
                    out.write(buffer, 0, read);
                }
            }
            if (total == 0) {
                throw new Fail("安装包下载为空");
            }
        } catch (Fail e) {
            throw e;
        } catch (Exception e) {
            throw new Fail("安装包下载失败，请检查地址后重试");
        } finally {
            // Download abort paths can leave an unread body;
            // disconnect is right here (not a hot path).
            if (conn != null) conn.disconnect();
        }
    }

    /** uninstall_app{package,keep_data}: ADB pm uninstall.
     *  Format-whitelisted package only; system apps and
     *  YANG itself are refused (uninstalling ourselves
     *  would kill the control channel mid-command).
     *  Not-installed is a successful no-op so batches stay
     *  idempotent. */
    private static String uninstallApp(Context context,
                                       JSONObject step)
            throws Exception {
        String pkg = str(step, "package").trim();
        if (pkg.isEmpty()) pkg = str(step, "pkg").trim();
        if (!PACKAGE_PATTERN.matcher(pkg).matches()) {
            throw new Fail("应用包名不合法");
        }
        if (pkg.equals(context.getPackageName())) {
            throw new Fail("不能卸载 YANG 自身"
                    + "（会断开控制通道）");
        }
        PackageInfo installed = packageInfo(context, pkg);
        if (installed == null) {
            return pkg + " 未安装，无需卸载";
        }
        if (installed.applicationInfo != null
                && (installed.applicationInfo.flags
                        & ApplicationInfo.FLAG_SYSTEM) != 0) {
            throw new Fail(pkg + " 是系统应用，拒绝卸载");
        }
        boolean keepData = bool(step, "keep_data", false);
        String output = AdbMode.shellAgent(context,
                "pm uninstall " + (keepData ? "-k " : "") + pkg,
                60000);
        if (output == null || !output.contains("Success")) {
            throw new Fail("卸载失败："
                    + truncate(output == null ? "" : output,
                            160));
        }
        return "已卸载 " + pkg;
    }

    private static PackageInfo packageInfo(Context context,
                                           String pkg) {
        try {
            return context.getPackageManager()
                    .getPackageInfo(pkg, 0);
        } catch (Throwable e) {
            return null;
        }
    }

    /** 0-1 coordinates to pixels via AdbInput's conversion
     *  (clamped), after checking both are present and finite. */
    private static int[] toPixels(Context context, JSONObject command,
                                  String xKey, String yKey) throws Fail {
        double x = dbl(command, xKey);
        double y = dbl(command, yKey);
        if (Double.isNaN(x) || Double.isInfinite(x)
                || Double.isNaN(y) || Double.isInfinite(y)) {
            throw new Fail("指令参数不完整：缺少坐标");
        }
        return AdbInput.toPixels(context, x, y);
    }

    private static int keyCode(String key) {
        switch (key == null ? ""
                : key.trim().toLowerCase(Locale.ROOT)) {
            case "back":
                return 4; // KEYCODE_BACK
            case "home":
                return 3; // KEYCODE_HOME
            case "recents":
            case "recent":
                return 187; // KEYCODE_APP_SWITCH
            case "lock":
                return 26; // KEYCODE_POWER
            case "wake":
                return 224; // KEYCODE_WAKEUP
            case "notification":
            case "notifications":
                return 83; // KEYCODE_NOTIFICATION
            case "volume_up":
                return 24; // KEYCODE_VOLUME_UP
            case "volume_down":
                return 25; // KEYCODE_VOLUME_DOWN
            case "volume_mute":
                return 164; // KEYCODE_VOLUME_MUTE
            case "quick_settings":
                return 0; // no keyevent; global action only
            case "power":
                return 26; // KEYCODE_POWER (menu via long press
                           // is not an input keyevent; the
                           // global action below is the path)
            case "enter":
                return 66; // KEYCODE_ENTER
            case "delete":
            case "backspace":
                return 67; // KEYCODE_DEL
            case "tab":
                return 61; // KEYCODE_TAB
            default:
                return -1;
        }
    }

    /** Accessibility global action for a key name, 0 when the
     *  key has none (enter/delete/tab/wake go to ADB, and
     *  quick_settings/power exist only as global actions —
     *  their keyCode fallback is a plain power press). */
    private static int globalActionFor(String key) {
        switch (key == null ? "" : key) {
            case "back":
                return AccessibilityService.GLOBAL_ACTION_BACK;
            case "home":
                return AccessibilityService.GLOBAL_ACTION_HOME;
            case "recents":
            case "recent":
                return AccessibilityService
                        .GLOBAL_ACTION_RECENTS;
            case "notification":
            case "notifications":
                return AccessibilityService
                        .GLOBAL_ACTION_NOTIFICATIONS;
            case "quick_settings":
                return AccessibilityService
                        .GLOBAL_ACTION_QUICK_SETTINGS;
            case "power":
                return AccessibilityService
                        .GLOBAL_ACTION_POWER_DIALOG;
            case "lock":
                // GLOBAL_ACTION_LOCK_SCREEN is API 28+.
                return Build.VERSION.SDK_INT >= 28
                        ? AccessibilityService
                                .GLOBAL_ACTION_LOCK_SCREEN
                        : 0;
            default:
                return 0;
        }
    }

    /** `input ...` is silent on success; an error line in its
     *  output means the injection was rejected. */
    private static void checkOutput(String output) throws Fail {
        if (output == null) return;
        String trimmed = output.trim();
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.contains("error") || lower.contains("exception")) {
            throw new Fail("执行失败："
                    + trimmed.substring(0,
                            Math.min(120, trimmed.length())));
        }
    }

    private static long clamp(long value, long min, long max) {
        return Math.max(min, Math.min(max, value));
    }

    private static void sleepQuietly(long ms) {
        if (ms <= 0) return;
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static String truncate(String value, int max) {
        if (value == null) return "";
        String trimmed = value.trim();
        return trimmed.length() <= max
                ? trimmed : trimmed.substring(0, max);
    }

    // ------------------------------------------------------------ ui tree

    /** ui_tree result: screen size, foreground package, source
     *  and the visible labelled/clickable nodes with 0-1
     *  centres, so the caller can tap by ratio or by text
     *  without a screenshot. */
    private static JSONObject uiTree(Context context,
                                     boolean forceDump)
            throws Exception {
        UiSnapshot snapshot = fetchSnapshot(context, forceDump);
        JSONObject result = new JSONObject();
        JSONObject screen = new JSONObject();
        screen.put("w", snapshot.screenWidth);
        screen.put("h", snapshot.screenHeight);
        result.put("screen", screen);
        result.put("foreground_package",
                snapshot.foregroundPackage);
        result.put("source", snapshot.source);
        JSONArray nodes = new JSONArray();
        // Dedupe: accessibility trees repeat identical nodes
        // (same label+bounds) and wrap labelled rows in empty
        // clickable twins with the same bounds. Both bloat
        // the payload (and the caller's parse) with nothing.
        Set<String> labelledBounds = new java.util.HashSet<>();
        for (UiNode node : snapshot.nodes) {
            if (!node.text.trim().isEmpty()
                    || !node.desc.trim().isEmpty()) {
                labelledBounds.add(node.left + "," + node.top
                        + "," + node.right + "," + node.bottom);
            }
        }
        Set<String> seen = new java.util.HashSet<>();
        for (UiNode node : snapshot.nodes) {
            if (nodes.length() >= MAX_UI_NODES_OUT) break;
            // Scrollable-only containers stay in the internal
            // snapshot (scroll-search needs them) but are not
            // part of the reported tree.
            boolean unlabelled = node.text.trim().isEmpty()
                    && node.desc.trim().isEmpty();
            if (unlabelled && !node.clickable && !node.editable) {
                continue;
            }
            String boundsKey = node.left + "," + node.top + ","
                    + node.right + "," + node.bottom;
            if (unlabelled && labelledBounds.contains(boundsKey)) {
                continue;
            }
            String key = truncate(node.text, 80) + "|"
                    + truncate(node.desc, 80) + "|" + boundsKey
                    + "|" + node.clickable + "|" + node.editable;
            if (!seen.add(key)) continue;
            nodes.put(nodeJson(snapshot, node));
        }
        result.put("nodes", nodes);
        return result;
    }

    private static JSONObject nodeJson(UiSnapshot snapshot,
                                       UiNode node) throws Exception {
        JSONObject json = new JSONObject();
        json.put("text", truncate(node.text, 80));
        json.put("desc", truncate(node.desc, 80));
        JSONArray bounds = new JSONArray();
        bounds.put(node.left);
        bounds.put(node.top);
        bounds.put(node.right);
        bounds.put(node.bottom);
        json.put("bounds", bounds);
        json.put("cx", snapshot.screenWidth > 0
                ? round4((double) node.centerX()
                        / snapshot.screenWidth) : 0);
        json.put("cy", snapshot.screenHeight > 0
                ? round4((double) node.centerY()
                        / snapshot.screenHeight) : 0);
        json.put("clickable", node.clickable);
        if (node.editable) json.put("editable", true);
        if (node.focused) json.put("focused", true);
        return json;
    }

    private static double round4(double value) {
        return Math.round(value * 10000.0) / 10000.0;
    }

    /** Accessibility first (milliseconds, no ADB). When the
     *  service is connected its snapshot is trusted even if
     *  the window exposes no labelled nodes (WeChat/canvas
     *  pages): falling through to a 3-12s uiautomator dump
     *  for the same empty answer was the old slow path.
     *  dump:true forces the dump anyway; the dump is also
     *  the fallback when the service is off or has no root.
     *  Throws a clear Chinese Fail when both paths fail. */
    private static UiSnapshot fetchSnapshot(Context context)
            throws Exception {
        return fetchSnapshot(context, false);
    }

    private static UiSnapshot fetchSnapshot(Context context,
                                            boolean forceDump)
            throws Exception {
        return fetchSnapshot(context, forceDump, 0);
    }

    /** budgetMs > 0 caps the uiautomator dump shell timeout
     *  (tap_text's total search budget); 0 = default 15s. */
    private static UiSnapshot fetchSnapshot(Context context,
                                            boolean forceDump,
                                            long budgetMs)
            throws Exception {
        UiSnapshot snapshot = null;
        if (!forceDump) {
            try {
                snapshot = AgentAccessibilityService.snapshot();
            } catch (Throwable ignored) {
                snapshot = null;
            }
            if (snapshot != null) {
                finishSnapshot(context, snapshot,
                        "accessibility");
                return snapshot;
            }
        }
        UiSnapshot dumped = dumpSnapshot(context,
                budgetMs > 0 ? Math.min(15000, budgetMs)
                        : 15000);
        if (dumped != null) return dumped;
        if (forceDump) {
            // Forced dump failed: the accessibility tree is
            // still better than an error.
            try {
                snapshot = AgentAccessibilityService.snapshot();
            } catch (Throwable ignored) {
                snapshot = null;
            }
            if (snapshot != null) {
                finishSnapshot(context, snapshot,
                        "accessibility");
                return snapshot;
            }
        }
        String reason = lastDumpError;
        throw new Fail("读取界面失败："
                + (reason == null || reason.isEmpty()
                        ? "无障碍未开启且界面抓取失败" : reason)
                + "。也可开启「无障碍（智能体操作）」后重试");
    }

    private static void finishSnapshot(Context context,
                                       UiSnapshot snapshot,
                                       String source) {
        snapshot.source = source;
        int[] size = screenSize(context);
        snapshot.screenWidth = size[0];
        snapshot.screenHeight = size[1];
        trimToScreen(snapshot);
    }

    /** Real display size (rotation-aware), for 0-1 centres. */
    private static int[] screenSize(Context context) {
        try {
            DisplayMetrics metrics = new DisplayMetrics();
            WindowManager windowManager = (WindowManager)
                    context.getSystemService(
                            Context.WINDOW_SERVICE);
            windowManager.getDefaultDisplay()
                    .getRealMetrics(metrics);
            return new int[]{Math.max(1, metrics.widthPixels),
                    Math.max(1, metrics.heightPixels)};
        } catch (Throwable ignored) {
            return new int[]{1, 1};
        }
    }

    /** Drop degenerate / fully off-screen nodes so the 120
     *  output slots go to what is actually visible. */
    private static void trimToScreen(UiSnapshot snapshot) {
        List<UiNode> kept = new ArrayList<>();
        for (UiNode node : snapshot.nodes) {
            if (node.right <= node.left
                    || node.bottom <= node.top) {
                continue;
            }
            if (node.right <= 0 || node.bottom <= 0
                    || node.left >= snapshot.screenWidth
                    || node.top >= snapshot.screenHeight) {
                continue;
            }
            kept.add(node);
            if (kept.size() >= MAX_UI_NODES_IN) break;
        }
        snapshot.nodes.clear();
        snapshot.nodes.addAll(kept);
    }

    /** uiautomator dump to a fixed temp file, cat it back and
     *  parse. Fixed path and fixed command only. @return null
     *  when the dump produced nothing parseable (caller turns
     *  that into the user-facing error). AgentException from
     *  the ADB layer propagates with its own clear reason
     *  only when accessibility is also unavailable — handled
     *  by returning null here and letting fetchSnapshot
     *  compose the message. */
    private static volatile String lastDumpError = "";

    private static UiSnapshot dumpSnapshot(Context context,
                                           long timeoutMs) {
        String xml;
        try {
            xml = AdbMode.shellAgent(context,
                    "rm -f /data/local/tmp/yang_ui.xml; "
                            + "uiautomator dump "
                            + "/data/local/tmp/yang_ui.xml"
                            + " >/dev/null 2>&1 && cat "
                            + "/data/local/tmp/yang_ui.xml",
                    Math.max(1000, timeoutMs));
        } catch (Throwable e) {
            lastDumpError = e instanceof AdbMode.AgentException
                    ? messageOf((Exception) e) : "";
            return null;
        }
        if (xml == null || !xml.contains("<hierarchy")) {
            lastDumpError = "界面抓取没有返回内容"
                    + "（可能锁屏或无线调试已断开）";
            return null;
        }
        try {
            UiSnapshot snapshot = parseDump(xml);
            finishSnapshot(context, snapshot, "uiautomator");
            if (snapshot.foregroundPackage.isEmpty()) {
                snapshot.foregroundPackage =
                        foregroundViaDumpsys(context);
            }
            return snapshot;
        } catch (Throwable e) {
            return null;
        }
    }

    private static UiSnapshot parseDump(String xml) throws Exception {
        UiSnapshot snapshot = new UiSnapshot();
        Map<String, Integer> packages = new HashMap<>();
        XmlPullParser parser = Xml.newPullParser();
        parser.setInput(new StringReader(xml));
        int event = parser.getEventType();
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG
                    && "node".equals(parser.getName())) {
                String pkg = attr(parser, "package");
                if (!pkg.isEmpty()) {
                    Integer count = packages.get(pkg);
                    packages.put(pkg, count == null ? 1 : count + 1);
                }
                UiNode node = new UiNode();
                node.text = attr(parser, "text");
                node.desc = attr(parser, "content-desc");
                node.clickable = "true".equals(
                        attr(parser, "clickable"));
                node.scrollable = "true".equals(
                        attr(parser, "scrollable"));
                node.enabled = !"false".equals(
                        attr(parser, "enabled"));
                Matcher bounds = BOUNDS_PATTERN.matcher(
                        attr(parser, "bounds"));
                if (bounds.find()) {
                    node.left = Integer.parseInt(bounds.group(1));
                    node.top = Integer.parseInt(bounds.group(2));
                    node.right = Integer.parseInt(bounds.group(3));
                    node.bottom = Integer.parseInt(bounds.group(4));
                }
                // Scrollable containers are kept internally
                // (scroll-search needs them); ui_tree output
                // filters them back out.
                if ((!node.text.trim().isEmpty()
                        || !node.desc.trim().isEmpty()
                        || node.clickable || node.scrollable)
                        && snapshot.nodes.size() < MAX_UI_NODES_IN) {
                    snapshot.nodes.add(node);
                }
            }
            event = parser.next();
        }
        String best = "";
        int bestCount = 0;
        for (Map.Entry<String, Integer> entry
                : packages.entrySet()) {
            if (entry.getValue() > bestCount) {
                bestCount = entry.getValue();
                best = entry.getKey();
            }
        }
        snapshot.foregroundPackage = best;
        return snapshot;
    }

    private static String attr(XmlPullParser parser, String name) {
        String value = parser.getAttributeValue(null, name);
        return value == null ? "" : value;
    }

    /** Last-resort foreground package via dumpsys (fixed
     *  command, output parsed against the package pattern).
     *  "" when it cannot be determined. */
    private static String foregroundViaDumpsys(Context context) {
        try {
            String output = AdbMode.shellAgent(context,
                    "dumpsys window windows"
                            + " | grep -m 1 mCurrentFocus",
                    4000);
            if (output == null) return "";
            Matcher matcher = Pattern.compile(
                    "([a-zA-Z][a-zA-Z0-9_]*(?:\\.[a-zA-Z]"
                            + "[a-zA-Z0-9_]*)+)/").matcher(output);
            return matcher.find() ? matcher.group(1) : "";
        } catch (Throwable e) {
            return "";
        }
    }

    /** Visible labels, deduplicated and capped — attached to
     *  tap_text/wait_text failures so the caller can pick a
     *  real label next try without a screenshot. */
    private static JSONArray visibleTexts(UiSnapshot snapshot) {
        JSONArray texts = new JSONArray();
        Set<String> seen = new LinkedHashSet<>();
        for (UiNode node : snapshot.nodes) {
            for (String label : new String[]{node.text, node.desc}) {
                String trimmed = truncate(label, 40);
                if (!trimmed.isEmpty() && seen.add(trimmed)) {
                    texts.put(trimmed);
                    if (texts.length() >= MAX_VISIBLE_TEXTS) {
                        return texts;
                    }
                }
            }
        }
        return texts;
    }

    private static JSONObject visibleDetail(UiSnapshot snapshot)
            throws Exception {
        JSONObject detail = new JSONObject();
        detail.put("visible_texts", visibleTexts(snapshot));
        detail.put("foreground_package",
                snapshot.foregroundPackage);
        return detail;
    }

    /** Best match for a label: exact text/desc beats contains
     *  (unless exact was requested), clickable beats not,
     *  smaller area beats bigger (the button, not its whole
     *  card). Null when nothing matches on screen. */
    private static UiNode findByText(UiSnapshot snapshot,
                                     String query, boolean exact) {
        String wanted = query.trim();
        UiNode best = null;
        long bestScore = Long.MAX_VALUE;
        for (UiNode node : snapshot.nodes) {
            if (!node.enabled) continue;
            int match = matchRank(node.text, wanted, exact);
            match = Math.min(match,
                    matchRank(node.desc, wanted, exact));
            if (match == Integer.MAX_VALUE) continue;
            long score = (long) match * 1_000_000_000_000L
                    + (node.clickable ? 0 : 500_000_000_000L)
                    + Math.min(node.area(), 499_999_999_999L);
            if (score < bestScore) {
                bestScore = score;
                best = node;
            }
        }
        return best;
    }

    /** 0 = exact label, 1 = contains, MAX = no match. */
    private static int matchRank(String label, String wanted,
                                 boolean exact) {
        if (label == null) return Integer.MAX_VALUE;
        String trimmed = label.trim();
        if (trimmed.isEmpty()) return Integer.MAX_VALUE;
        if (trimmed.equals(wanted)) return 0;
        if (!exact && trimmed.contains(wanted)) return 1;
        return Integer.MAX_VALUE;
    }

    // ------------------------------------------------------------ tap_text

    /** Find a label and tap it. Accessibility node click
     *  first, then a gesture tap on the node centre, ADB
     *  only as the last fallback. Scroll-search is tightly
     *  bounded so a missing label can never hold the
     *  channel: default 1 scroll (scroll:false / scrolls:0
     *  disables, hard cap 3), total search budget 8s
     *  (timeout_ms may only shorten it), each snapshot
     *  fetch — including a uiautomator dump — gets only
     *  the remaining budget, and an empty node tree fails
     *  immediately instead of scrolling a blank screen.
     *  The budget bounds the search; once found, the tap
     *  itself always runs. Not found: when the step
     *  carries fallback_x/fallback_y (or plain x/y) 0-1
     *  coordinates, tap those instead and report
     *  found:false, via:"fallback_tap"; otherwise error
     *  plus the visible labels. */
    private static JSONObject tapText(Context context,
                                      JSONObject step)
            throws Exception {
        String query = str(step, "text");
        if (query.trim().isEmpty()) {
            throw new Fail("指令参数不完整：缺少要点击的文字");
        }
        boolean exact = bool(step, "exact", false);
        int maxScrolls = maxScrolls(step, 1,
                TAP_TEXT_MAX_SCROLLS);
        boolean forceDump = bool(step, "dump", false);
        long budget = clamp(has(step, "timeout_ms")
                ? lng(step, "timeout_ms", TAP_TEXT_MAX_MS)
                : TAP_TEXT_MAX_MS, 1000, TAP_TEXT_MAX_MS);
        long deadline = System.currentTimeMillis() + budget;
        UiSnapshot snapshot = null;
        int scrollsUsed = 0;
        for (int attempt = 0; ; attempt++) {
            long remaining = deadline
                    - System.currentTimeMillis();
            if (attempt > 0 && remaining <= 0) break;
            snapshot = fetchSnapshot(context, forceDump,
                    Math.max(remaining, 500));
            UiNode node = findByText(snapshot, query, exact);
            if (node != null) {
                String via = clickNode(context, snapshot, node,
                        query, exact);
                JSONObject result = nodeJson(snapshot, node);
                result.put("tapped_text", truncate(
                        node.text.trim().isEmpty()
                                ? node.desc : node.text, 80));
                result.put("via", via);
                result.put("scrolls", scrollsUsed);
                result.put("foreground_package",
                        snapshot.foregroundPackage);
                return result;
            }
            // Empty tree (canvas/WebView with no nodes):
            // scrolling cannot reveal a label that the tree
            // will never contain — fail fast.
            if (snapshot.nodes.isEmpty()) break;
            remaining = deadline - System.currentTimeMillis();
            if (attempt >= maxScrolls || remaining <= 600
                    || !scrollOnce(context, snapshot)) {
                break;
            }
            scrollsUsed++;
            sleepQuietly(Math.min(450,
                    Math.max(0, remaining - 500)));
        }
        // Coordinate fallback, only when the caller supplied
        // one: tap where the label was expected to be.
        String xKey = has(step, "fallback_x") ? "fallback_x"
                : has(step, "x") ? "x" : null;
        String yKey = has(step, "fallback_y") ? "fallback_y"
                : has(step, "y") ? "y" : null;
        if (xKey != null && yKey != null) {
            int[] point = toPixels(context, step, xKey, yKey);
            String via;
            if (AgentAccessibilityService.tapAt(
                    point[0], point[1])) {
                via = "fallback_tap";
            } else {
                checkOutput(AdbMode.shellAgent(context,
                        "input tap " + point[0] + " " + point[1],
                        5000));
                via = "fallback_tap_adb";
            }
            JSONObject result = new JSONObject();
            result.put("found", false);
            result.put("tapped_text", "");
            result.put("via", via);
            result.put("scrolls", scrollsUsed);
            result.put("cx", round4(dbl(step, xKey)));
            result.put("cy", round4(dbl(step, yKey)));
            result.put("foreground_package",
                    snapshot.foregroundPackage);
            result.put("visible_texts",
                    visibleTexts(snapshot));
            return result;
        }
        throw new Fail("没找到文字「" + truncate(query, 40)
                + "」，当前界面可见文字见 result",
                visibleDetail(snapshot));
    }

    /** @return how the tap landed: "accessibility" (node
     *  ACTION_CLICK), "gesture" (dispatchGesture on the node
     *  centre — for labels whose node/ancestors refuse the
     *  click action) or "adb". */
    private static String clickNode(Context context,
                                    UiSnapshot snapshot, UiNode node,
                                    String query, boolean exact)
            throws Exception {
        if ("accessibility".equals(snapshot.source)) {
            try {
                if (AgentAccessibilityService.clickByText(
                        query, exact)) {
                    return "accessibility";
                }
            } catch (Throwable ignored) {
                // Fall through to the gesture centre tap.
            }
        }
        if (AgentAccessibilityService.tapAt(node.centerX(),
                node.centerY())) {
            return "gesture";
        }
        checkOutput(AdbMode.shellAgent(context,
                "input tap " + node.centerX() + " " + node.centerY(),
                5000));
        return "adb";
    }

    /** scroll / scrolls params: bool or count, clamped
     *  0-cap (tap_text caps at 3, wait_text keeps 5 since
     *  its own timeout already bounds the loop). */
    private static int maxScrolls(JSONObject step, int fallback,
                                  int cap) {
        if (has(step, "scrolls")) {
            return (int) clamp(lng(step, "scrolls", fallback),
                    0, cap);
        }
        if (has(step, "scroll")) {
            return bool(step, "scroll", fallback > 0)
                    ? Math.max(1, fallback) : 0;
        }
        return fallback;
    }

    /** One scroll-search step: accessibility scroll action on
     *  a scrollable node, else a gesture upward swipe, ADB
     *  last — but only when the snapshot shows something
     *  scrollable, so a missing label never shoves a static
     *  screen around. */
    private static boolean scrollOnce(Context context,
                                      UiSnapshot snapshot) {
        boolean scrollable = false;
        for (UiNode node : snapshot.nodes) {
            if (node.scrollable) {
                scrollable = true;
                break;
            }
        }
        if (!scrollable) return false;
        if ("accessibility".equals(snapshot.source)) {
            try {
                if (AgentAccessibilityService.scrollForward()) {
                    return true;
                }
            } catch (Throwable ignored) {
            }
        }
        try {
            int[] from = AdbInput.toPixels(context, 0.5, 0.75);
            int[] to = AdbInput.toPixels(context, 0.5, 0.35);
            if (AgentAccessibilityService.swipeAt(
                    from[0], from[1], to[0], to[1], 300)) {
                return true;
            }
            checkOutput(AdbMode.shellAgent(context,
                    "input swipe " + from[0] + " " + from[1]
                            + " " + to[0] + " " + to[1] + " 300",
                    5000));
            return true;
        } catch (Throwable e) {
            return false;
        }
    }

    // ------------------------------------------------------------ wait_text

    /** Poll the node tree until a label appears (accessibility
     *  polls are cheap; dump polls pace themselves by the dump
     *  cost). Returns the node's centre; timeout errors with
     *  the visible labels. Never scrolls unless asked. */
    private static JSONObject waitText(Context context,
                                       JSONObject step)
            throws Exception {
        String query = str(step, "text");
        if (query.trim().isEmpty()) {
            throw new Fail("指令参数不完整：缺少要等待的文字");
        }
        boolean exact = bool(step, "exact", false);
        long timeout = clamp(has(step, "timeout_ms")
                ? lng(step, "timeout_ms", 5000)
                : lng(step, "timeout", 5000), 0, MAX_WAIT_MS);
        int maxScrolls = maxScrolls(step, 0, 5);
        boolean forceDump = bool(step, "dump", false);
        long deadline = System.currentTimeMillis() + timeout;
        UiSnapshot snapshot = null;
        int scrolls = 0;
        String lastError = "";
        while (true) {
            try {
                snapshot = fetchSnapshot(context, forceDump);
            } catch (Exception e) {
                // Transient dump/ADB hiccup: keep waiting
                // until the deadline instead of failing fast.
                lastError = messageOf(e);
                long remaining =
                        deadline - System.currentTimeMillis();
                if (remaining <= 0) break;
                sleepQuietly(Math.min(300, remaining));
                continue;
            }
            UiNode node = findByText(snapshot, query, exact);
            if (node != null) {
                JSONObject result = nodeJson(snapshot, node);
                result.put("found_text", truncate(
                        node.text.trim().isEmpty()
                                ? node.desc : node.text, 80));
                result.put("foreground_package",
                        snapshot.foregroundPackage);
                return result;
            }
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0) break;
            if (scrolls < maxScrolls
                    && scrollOnce(context, snapshot)) {
                scrolls++;
                sleepQuietly(Math.min(450, remaining));
                continue;
            }
            long pace = "accessibility".equals(snapshot.source)
                    ? 120 : 250;
            sleepQuietly(Math.min(pace, remaining));
        }
        if (snapshot == null) {
            throw new Fail(lastError.isEmpty()
                    ? "读取界面失败，请重试" : lastError);
        }
        throw new Fail("等了 " + timeout + " 毫秒没等到文字「"
                + truncate(query, 40) + "」，当前界面可见文字见 result",
                visibleDetail(snapshot));
    }

    // ------------------------------------------------------------ wait_package

    /** Poll the foreground package until it is the wanted app
     *  (package name or alias, same resolution as open_app).
     *  Accessibility reads are milliseconds; without it the
     *  dumpsys fallback paces at 800ms. Timeout errors with
     *  the package actually in front. */
    private static JSONObject waitPackage(Context context,
                                          JSONObject step)
            throws Exception {
        String target = str(step, "package");
        if (target.isEmpty()) target = str(step, "pkg");
        if (target.isEmpty()) target = str(step, "app");
        if (target.isEmpty()) target = str(step, "name");
        String pkg = resolvePackageName(target);
        if (pkg == null) {
            throw new Fail("应用包名不合法"
                    + "（可用包名或常用应用名，如微信、抖音）");
        }
        long timeout = clamp(has(step, "timeout_ms")
                ? lng(step, "timeout_ms", 8000)
                : lng(step, "timeout", 8000), 0, MAX_WAIT_MS);
        long startedAt = System.currentTimeMillis();
        long deadline = startedAt + timeout;
        String foreground = "";
        while (true) {
            foreground = foregroundPackage(context);
            if (pkg.equals(foreground)) {
                JSONObject result = new JSONObject();
                result.put("package", pkg);
                result.put("foreground_package", foreground);
                result.put("ms",
                        System.currentTimeMillis() - startedAt);
                return result;
            }
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0) break;
            long pace = AgentAccessibilityService.isConnected()
                    ? 120 : 800;
            sleepQuietly(Math.min(pace, remaining));
        }
        JSONObject detail = new JSONObject();
        detail.put("package", pkg);
        detail.put("foreground_package", foreground);
        throw new Fail("等了 " + timeout + " 毫秒，" + pkg
                + " 还没到前台（当前前台："
                + (foreground.isEmpty() ? "未知" : foreground)
                + "）", detail);
    }

    /** Alias-or-package resolution shared by open_app and
     *  wait_package. Null when neither a known alias nor a
     *  well-formed package name. */
    private static String resolvePackageName(String target) {
        String name = target == null ? "" : target.trim();
        String pkg = APP_ALIASES.get(name);
        if (pkg == null) {
            pkg = APP_ALIASES.get(name.toLowerCase(Locale.ROOT));
        }
        if (pkg != null) return pkg;
        return PACKAGE_PATTERN.matcher(name).matches()
                ? name : null;
    }

    /** Current foreground package: accessibility live window
     *  when connected (even when it momentarily reports "",
     *  a 4s dumpsys stall inside a poll loop costs more than
     *  one empty read), dumpsys over ADB only when the
     *  service is off. "" unknown. */
    private static String foregroundPackage(Context context) {
        if (AgentAccessibilityService.isConnected()) {
            try {
                String pkg = AgentAccessibilityService
                        .foregroundPackage();
                return pkg == null ? "" : pkg;
            } catch (Throwable ignored) {
                return "";
            }
        }
        return foregroundViaDumpsys(context);
    }

    // ------------------------------------------------------------ screenshot

    /** Accessibility takeScreenshot first (in-process, no
     *  shell round trip; default 540 wide / quality 50 —
     *  cheap to upload, still readable). The system rate-
     *  limits it to roughly one per second and some windows
     *  refuse, so any failure falls back to ADB screencap:
     *  PNG to a temp file, base64 read back as text (raw
     *  bytes over the shell stream risk pty CRLF corruption;
     *  toybox base64 ships with Android), decoded with
     *  inSampleSize downsampling toward the target width.
     *  @return base64 JPEG. */
    /** Last encoded screenshot (back-to-back shots within
     *  700ms reuse it; any other step clears it, see
     *  executeStep). Guarded by EXEC_LOCK like all agent
     *  execution. */
    private static String cachedShotImage = "";
    private static long cachedShotAt;
    private static int cachedShotWidth;
    private static int cachedShotQuality;

    private static String screenshot(Context context, int width,
                                     int quality) throws Exception {
        if (!cachedShotImage.isEmpty()
                && cachedShotWidth == width
                && cachedShotQuality == quality
                && System.currentTimeMillis() - cachedShotAt
                        < 700) {
            return cachedShotImage;
        }
        String image = screenshotUncached(context, width, quality);
        cachedShotImage = image;
        cachedShotAt = System.currentTimeMillis();
        cachedShotWidth = width;
        cachedShotQuality = quality;
        return image;
    }

    private static String screenshotUncached(Context context,
                                             int width,
                                             int quality)
            throws Exception {
        Bitmap shot = null;
        try {
            shot = AgentAccessibilityService.screenshotBitmap(width);
        } catch (Throwable ignored) {
            shot = null;
        }
        if (shot != null) {
            try {
                return encodeJpeg(shot, width, quality);
            } catch (Fail e) {
                // Compression trouble: try the ADB path below
                // rather than failing the command outright.
            } finally {
                shot.recycle();
            }
        }
        String encoded = AdbMode.shellAgent(context,
                "screencap -p /data/local/tmp/yang_agent.png"
                        + " && base64 /data/local/tmp/yang_agent.png"
                        + "; rm -f /data/local/tmp/yang_agent.png",
                20000);
        if (encoded == null || encoded.trim().isEmpty()) {
            throw new Fail("截图失败：没有拿到图片"
                    + "（可能锁屏或无线调试已断开）");
        }
        byte[] png;
        try {
            png = Base64.decode(encoded.trim(), Base64.DEFAULT);
        } catch (IllegalArgumentException e) {
            throw new Fail("截图失败：图片数据损坏");
        }
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(png, 0, png.length, bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            throw new Fail("截图失败：图片解码失败");
        }
        int sample = 1;
        while (bounds.outWidth / (sample * 2) >= width) {
            sample *= 2;
        }
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = sample;
        Bitmap bitmap = BitmapFactory.decodeByteArray(
                png, 0, png.length, options);
        if (bitmap == null) {
            throw new Fail("截图失败：图片解码失败");
        }
        try {
            return encodeJpeg(bitmap, width, quality);
        } finally {
            bitmap.recycle();
        }
    }

    /** Scale to at most `width` and JPEG-compress.
     *  @return base64 JPEG. Caller recycles `bitmap`. */
    private static String encodeJpeg(Bitmap bitmap, int width,
                                     int quality) throws Fail {
        Bitmap scaled = bitmap;
        try {
            if (bitmap.getWidth() > width) {
                int height = Math.max(1, Math.round(
                        bitmap.getHeight() * (float) width
                                / bitmap.getWidth()));
                scaled = Bitmap.createScaledBitmap(
                        bitmap, width, height, false);
            }
            ByteArrayOutputStream out =
                    new ByteArrayOutputStream(64 * 1024);
            boolean compressed = scaled.compress(
                    Bitmap.CompressFormat.JPEG, quality, out);
            if (!compressed) {
                throw new Fail("截图失败：图片压缩失败");
            }
            return Base64.encodeToString(
                    out.toByteArray(), Base64.NO_WRAP);
        } finally {
            if (scaled != bitmap) scaled.recycle();
        }
    }

    // ------------------------------------------------------------ text

    /** Node input first: ACTION_SET_TEXT on the focused
     *  editable (append by default, replace:true overwrites),
     *  then clipboard + node ACTION_PASTE — both in-process,
     *  any language, text never enters the shell. ADB is the
     *  fallback: `input text` for a small ASCII-safe set
     *  (it cannot type Chinese), clipboard + KEYCODE_PASTE
     *  (279) for everything else. Either way an editable
     *  field must be focused. */
    private static String text(Context context, String text,
                               boolean replace) throws Exception {
        if (text == null || text.isEmpty()) {
            throw new Fail("文本为空");
        }
        if (text.length() > MAX_TEXT_LENGTH) {
            throw new Fail("文本太长（上限 " + MAX_TEXT_LENGTH + " 字）");
        }
        if (AgentAccessibilityService.setFocusedText(
                text, replace)) {
            return replace ? "文本已替换（无障碍）"
                    : "文本已输入（无障碍）";
        }
        if (replace) {
            // Paste/input-text can only append; pretending to
            // replace would silently corrupt the field.
            throw new Fail("替换文本失败：需要开启无障碍"
                    + "（智能体操作）并先聚焦输入框");
        }
        if (!replace && AgentAccessibilityService.isConnected()
                && setClipboard(context, text)) {
            // Let the clipboard settle before the paste lands.
            sleepQuietly(120);
            if (AgentAccessibilityService.pasteFocused()) {
                return "已粘贴文本（无障碍）";
            }
        }
        if (isAsciiSafe(text) && !replace) {
            checkOutput(AdbMode.shellAgent(context,
                    "input text " + text.replace(" ", "%s"), 8000));
            return "文本已输入";
        }
        if (!setClipboard(context, text)) {
            throw new Fail("设置剪贴板失败，无法输入文本");
        }
        // Let the clipboard settle before the paste lands.
        sleepQuietly(150);
        checkOutput(AdbMode.shellAgent(context,
                "input keyevent 279", 5000)); // KEYCODE_PASTE
        return "已粘贴文本";
    }

    /** Only characters that are inert unquoted in the shell
     *  and understood by `input text`. A leading '-' would be
     *  parsed as an option, so it takes the clipboard path. */
    private static boolean isAsciiSafe(String text) {
        if (text.charAt(0) == '-') return false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            boolean safe = (c >= 'a' && c <= 'z')
                    || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9')
                    || c == ' ' || c == '.' || c == ','
                    || c == '_' || c == '-' || c == '+'
                    || c == ':' || c == '/' || c == '@';
            if (!safe) return false;
        }
        return true;
    }

    /** Clipboard writes belong on the main thread; wait
     *  briefly for it so the paste keyevent cannot race ahead. */
    private static boolean setClipboard(Context context, String text) {
        CountDownLatch done = new CountDownLatch(1);
        AtomicBoolean ok = new AtomicBoolean(false);
        new Handler(Looper.getMainLooper()).post(() -> {
            try {
                ClipboardManager clipboard = (ClipboardManager)
                        context.getSystemService(
                                Context.CLIPBOARD_SERVICE);
                if (clipboard != null) {
                    clipboard.setPrimaryClip(
                            ClipData.newPlainText("yang-agent", text));
                    ok.set(true);
                }
            } catch (Throwable ignored) {
            } finally {
                done.countDown();
            }
        });
        try {
            return done.await(2, TimeUnit.SECONDS) && ok.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    // ------------------------------------------------------------ open_app

    /** Common app aliases, resolved on-device so the caller
     *  can say 微信 instead of remembering package names. The
     *  server only needs to let the alias through; anything
     *  that is neither a known alias nor a well-formed package
     *  name is rejected here and never reaches the shell. */
    private static final Map<String, String> APP_ALIASES =
            new HashMap<>();

    static {
        APP_ALIASES.put("豆包", "com.larus.nova");
        APP_ALIASES.put("doubao", "com.larus.nova");
        APP_ALIASES.put("抖音", "com.ss.android.ugc.aweme");
        APP_ALIASES.put("douyin", "com.ss.android.ugc.aweme");
        APP_ALIASES.put("tiktok", "com.zhiliaoapp.musically");
        APP_ALIASES.put("微信", "com.tencent.mm");
        APP_ALIASES.put("wechat", "com.tencent.mm");
        APP_ALIASES.put("qq", "com.tencent.mobileqq");
        APP_ALIASES.put("支付宝", "com.eg.android.AlipayGphone");
        APP_ALIASES.put("alipay", "com.eg.android.AlipayGphone");
        APP_ALIASES.put("淘宝", "com.taobao.taobao");
        APP_ALIASES.put("taobao", "com.taobao.taobao");
        APP_ALIASES.put("京东", "com.jingdong.app.mall");
        APP_ALIASES.put("jd", "com.jingdong.app.mall");
        APP_ALIASES.put("拼多多", "com.xunmeng.pinduoduo");
        APP_ALIASES.put("pinduoduo", "com.xunmeng.pinduoduo");
        APP_ALIASES.put("pdd", "com.xunmeng.pinduoduo");
        APP_ALIASES.put("美团", "com.sankuai.meituan");
        APP_ALIASES.put("meituan", "com.sankuai.meituan");
        APP_ALIASES.put("高德", "com.autonavi.minimap");
        APP_ALIASES.put("高德地图", "com.autonavi.minimap");
        APP_ALIASES.put("amap", "com.autonavi.minimap");
        APP_ALIASES.put("设置", "com.android.settings");
        APP_ALIASES.put("settings", "com.android.settings");
        APP_ALIASES.put("百度地图", "com.baidu.BaiduMap");
        APP_ALIASES.put("哔哩哔哩", "tv.danmaku.bili");
        APP_ALIASES.put("b站", "tv.danmaku.bili");
        APP_ALIASES.put("微博", "com.sina.weibo");
        APP_ALIASES.put("小红书", "com.xingin.xhs");
        APP_ALIASES.put("快手", "com.smile.gifmaker");
        APP_ALIASES.put("闲鱼", "com.taobao.idlefish");
        APP_ALIASES.put("饿了么", "me.ele");
        APP_ALIASES.put("滴滴", "com.sdu.didi.psnger");
        APP_ALIASES.put("今日头条", "com.ss.android.article.news");
        APP_ALIASES.put("知乎", "com.zhihu.android");
        APP_ALIASES.put("钉钉", "com.alibaba.android.rimet");
        APP_ALIASES.put("企业微信", "com.tencent.wework");
        APP_ALIASES.put("飞书", "com.ss.android.lark");
        APP_ALIASES.put("网易云音乐", "com.netease.cloudmusic");
        APP_ALIASES.put("qq音乐", "com.tencent.qqmusic");
        APP_ALIASES.put("酷狗音乐", "com.kugou.android");
    }

    /** PackageManager launcher intent first (in-process, no
     *  shell): start it, then verify via the accessibility
     *  foreground package — background-activity-start rules
     *  can silently swallow the intent, and only a verified
     *  foreground counts as opened. When accessibility is
     *  off there is no cheap verification, so the ADB path
     *  (cached component `am start -n`, monkey last) runs
     *  as before, with tighter timeouts than the old
     *  8s+8s+12s chain that blew the caller's budget.
     *  The component coming back from the shell is
     *  re-validated against a strict pattern and must belong
     *  to the requested package before it is used. */
    private static String openApp(Context context, String target)
            throws Exception {
        String name = target == null ? "" : target.trim();
        String pkg = resolvePackageName(name);
        if (pkg == null) {
            // 按已装软件的显示名打开（读取全部软件后匹配）：
            // exact label first, then unique contains.
            pkg = resolveByLabel(context, name);
        }
        if (pkg == null) {
            throw new Fail("没找到这个应用"
                    + "（可用包名、常用名或已装软件名，如微信）");
        }
        boolean alias = !pkg.equals(name);
        // Already-foreground check via accessibility only:
        // the dumpsys fallback would cost more than it saves.
        if (pkg.equals(AgentAccessibilityService
                .foregroundPackage())) {
            return openedLabel(name, pkg, alias)
                    + "（已在前台）";
        }
        Intent launch = null;
        try {
            launch = context.getPackageManager()
                    .getLaunchIntentForPackage(pkg);
        } catch (Throwable ignored) {
            launch = null;
        }
        if (launch == null) {
            throw new Fail("打开应用失败：可能未安装或无启动入口 "
                    + (alias ? name + "（" + pkg + "）" : pkg));
        }
        if (AgentAccessibilityService.isConnected()) {
            try {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                context.startActivity(launch);
            } catch (Throwable ignored) {
                // Fall through to the ADB path below.
            }
            long deadline =
                    System.currentTimeMillis() + 2500;
            while (System.currentTimeMillis() < deadline) {
                if (pkg.equals(AgentAccessibilityService
                        .foregroundPackage())) {
                    return openedLabel(name, pkg, alias);
                }
                sleepQuietly(120);
            }
            // Intent swallowed (background-start rules) or the
            // app is slow: ADB start below is authoritative.
        }
        String component = resolveLauncher(context, pkg);
        if (component != null) {
            try {
                String output = AdbMode.shellAgent(context,
                        "am start -n " + component, 6000);
                String out = output == null ? "" : output;
                String lower = out.toLowerCase(Locale.ROOT);
                if (!lower.contains("error")
                        && !lower.contains("exception")
                        && !out.contains("does not exist")) {
                    if (waitForeground(context, pkg, 3000)) {
                        return openedLabel(name, pkg, alias);
                    }
                    // Started but not foreground (splash/OEM
                    // gate): fall through to monkey retry.
                }
                // Stale cached component (app updated):
                // drop it so monkey / next resolve is fresh.
                synchronized (COMPONENT_CACHE) {
                    COMPONENT_CACHE.remove(pkg);
                }
            } catch (AdbMode.AgentException e) {
                // A dead ADB connection will fail monkey too;
                // surface its clear reason instead of masking.
                throw e;
            }
        }
        String output = AdbMode.shellAgent(context,
                "monkey -p " + pkg
                        + " -c android.intent.category.LAUNCHER 1",
                8000);
        String out = output == null ? "" : output;
        if (out.contains("No activities found")
                || out.contains("monkey aborted")
                || out.contains("** Error")) {
            throw new Fail("打开应用失败：可能未安装 "
                    + (alias ? name + "（" + pkg + "）" : pkg));
        }
        if (AgentAccessibilityService.isConnected()
                && !waitForeground(context, pkg, 4000)) {
            throw new Fail("打开应用失败："
                    + openedLabel(name, pkg, alias)
                    + " 未到前台（可能被系统拦截）");
        }
        return openedLabel(name, pkg, alias);
    }

    private static String openedLabel(String name, String pkg,
                                      boolean alias) {
        return alias
                ? "已打开 " + name + "（" + pkg + "）"
                : "已打开 " + pkg;
    }

    private static boolean waitForeground(Context context,
                                          String pkg,
                                          long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (pkg.equals(AgentAccessibilityService
                    .foregroundPackage())) {
                return true;
            }
            sleepQuietly(150);
        }
        return pkg.equals(AgentAccessibilityService
                .foregroundPackage());
    }

    /** Installed-app label -> package (exact, then unique
     *  contains; launcher apps preferred). Null when no
     *  unambiguous match. */
    private static String resolveByLabel(Context context,
                                         String name) {
        if (name == null || name.isEmpty()) return null;
        String exact = null;
        String contains = null;
        int containsCount = 0;
        for (android.content.pm.ApplicationInfo info
                : Diagnostics.installedApps(context)) {
            String label = String.valueOf(info.loadLabel(
                    context.getPackageManager())).trim();
            boolean launcher = context.getPackageManager()
                    .getLaunchIntentForPackage(
                            info.packageName) != null;
            if (!launcher) continue;
            if (label.equalsIgnoreCase(name)) {
                exact = info.packageName;
                break;
            }
            if (label.toLowerCase(Locale.ROOT).contains(
                    name.toLowerCase(Locale.ROOT))) {
                contains = info.packageName;
                containsCount++;
            }
        }
        return exact != null ? exact
                : containsCount == 1 ? contains : null;
    }

    /** @return validated "pkg/activity" component, or null.
     *  Cached per package after the first resolve. */
    private static String resolveLauncher(Context context,
                                          String pkg) {
        synchronized (COMPONENT_CACHE) {
            String cached = COMPONENT_CACHE.get(pkg);
            if (cached != null) return cached;
        }
        try {
            String output = AdbMode.shellAgent(context,
                    "cmd package resolve-activity --brief"
                            + " -a android.intent.action.MAIN"
                            + " -c android.intent.category.LAUNCHER"
                            + " -p " + pkg,
                    5000);
            if (output == null) return null;
            for (String line : output.split("\n")) {
                String candidate = line.trim();
                if (candidate.startsWith(pkg + "/")
                        && COMPONENT_PATTERN.matcher(candidate)
                                .matches()) {
                    synchronized (COMPONENT_CACHE) {
                        COMPONENT_CACHE.put(pkg, candidate);
                    }
                    return candidate;
                }
            }
            return null;
        } catch (Throwable e) {
            return null;
        }
    }
}
