package com.yang.controller.controlled;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.graphics.Canvas;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.os.IBinder;
import android.util.DisplayMetrics;
import android.view.WindowManager;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.Arrays;

/** Screen capture only: MediaProjection frames streamed as JPEG
 *  to whoever is watching, the relay viewer (ShareLink) and/or
 *  the LAN direct client (LanServer); ShareLink.sendBinary fans
 *  each frame out to both. Sharing is started by a viewer ask
 *  (relay start_share or LAN connect -> system consent ->
 *  ShareConsentActivity -> here) and stops when the last viewer
 *  on either path leaves, from the notification, or from system
 *  UI; the phone then falls back to standby on both paths.
 *  Input events go to AdbInput (ADB shell injection) while ADB
 *  mode is on; share guests' input is dropped by the relay, so
 *  guests can look, not touch. */
public class ScreenShareService extends Service {
    static final String ACTION_START = "com.yang.controller.controlled.SHARE_START";
    static final String ACTION_STOP = "com.yang.controller.controlled.SHARE_STOP";
    private static final int CHANNEL_ID = 41;
    private static final int TARGET_WIDTH = 720;
    // Relay viewers: ~10fps keeps the phone's uplink sane. A LAN
    // viewer costs no uplink, so it gets ~20fps: frame age is the
    // biggest slice of perceived LAN latency.
    private static final long FRAME_INTERVAL_MS = 100;
    private static final long LAN_FRAME_INTERVAL_MS = 50;
    // 自适应码率 (2.5): quality + interval move with encode
    // time, stale-frame drops and frame size. LAN starts
    // faster/sharper; relay protects the uplink. Bounds keep
    // text readable at the low end and latency low at top.
    private volatile int jpegQuality = 42;
    private volatile long adaptiveIntervalMs = FRAME_INTERVAL_MS;
    private volatile long encodeMs;
    private volatile long framesSent;
    private volatile long framesDroppedStale;
    private volatile int lastFrameBytes;
    private long lastAdaptAt;
    private long lastDroppedSeen;

    /** True while capturing. */
    static volatile boolean running;
    private static volatile ScreenShareService instance;

    private MediaProjection projection;
    private VirtualDisplay virtualDisplay;
    private ImageReader imageReader;
    private HandlerThread captureThread;
    private Handler captureHandler;
    private int captureWidth;
    private int captureHeight;
    private int screenWidth;
    private int screenHeight;
    private long lastFrameAt;
    /** Written on the capture thread, reset by onViewerJoined
     *  from link threads. */
    private volatile int lastFrameHash;
    private volatile byte[] latestFrame;
    private boolean trailingScheduled;
    private Runnable trailingFrame;
    // Reused across frames (capture thread only); allocating a
    // fresh 720-wide bitmap + crop every frame churns the GC
    // right in the latency path.
    private Bitmap frameBitmap;
    private Bitmap cropBitmap;
    private Canvas cropCanvas;
    /** Reused encode buffer (capture thread only). */
    private final ByteArrayOutputStream jpegOut =
            new ByteArrayOutputStream(64 * 1024);
    /** Sampled raw-frame hash of the last encoded frame and
     *  when it was sent (5.2 static-screen skip). */
    private long lastRawHash;
    private long lastSentAt;
    private long lastWakeHoldAt;

    /** A viewer attached (or re-attached after consent): force a
     *  fresh frame out even if the screen has not changed. */
    static void onViewerJoined() {
        ScreenShareService service = instance;
        if (service != null) {
            service.lastFrameHash = 0;
            byte[] frame = service.latestFrame;
            if (frame != null) ShareLink.sendBinary(frame);
        }
    }

    /** A viewer left: stop capturing, back to standby, but only
     *  once nobody is watching or waiting on either path. The
     *  recheck here (not just at the call sites) closes the race
     *  where a new viewer attaches between one side leaving and
     *  this running. */
    static void stopFromLink() {
        if (ShareLink.viewerConnected
                || LanServer.hasWatchingOrWaitingClient()) {
            return;
        }
        ScreenShareService service = instance;
        if (service != null) service.stopSharing(false);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopSharing(true);
            return START_NOT_STICKY;
        }
        if (running) return START_NOT_STICKY;
        int resultCode = intent == null ? 0
                : intent.getIntExtra("resultCode", 0);
        Intent data = intent == null ? null
                : intent.getParcelableExtra("data");
        if (data == null || resultCode != Activity.RESULT_OK) {
            failStart();
            return START_NOT_STICKY;
        }
        // Every step here can throw on some Android/OEM build
        // (foreground promotion refused, projection token already
        // spent, virtual display refused). Any failure must
        // clean up and answer the waiting viewer with an error:
        // an uncaught throw crashed the process, and a half-set
        // `running` stranded every later share.
        // 熄屏唤醒已由 consent/Wake 完成；会话期间保持亮屏。
        Wake.hold(this, 600000);
        adaptiveIntervalMs = LanServer.isWatching()
                ? LAN_FRAME_INTERVAL_MS : FRAME_INTERVAL_MS;
        jpegQuality = LanServer.isWatching() ? 50 : 42;
        try {
            // Foreground first (mediaProjection type), then obtain
            // the projection: Android 14 enforces this order.
            startForegroundWithNotification();
            MediaProjectionManager manager = (MediaProjectionManager)
                    getSystemService(Context.MEDIA_PROJECTION_SERVICE);
            if (manager == null) {
                throw new IllegalStateException("no projection manager");
            }
            projection = manager.getMediaProjection(resultCode, data);
            if (projection == null) {
                throw new IllegalStateException("no projection");
            }
            captureThread = new HandlerThread("yang-capture");
            captureThread.start();
            captureHandler = new Handler(captureThread.getLooper());
            // Required before createVirtualDisplay on Android 14;
            // also tells us when the user stops sharing from
            // system UI.
            projection.registerCallback(new MediaProjection.Callback() {
                @Override
                public void onStop() {
                    stopSharing(true);
                }
            }, captureHandler);
            latestFrame = null; // never replay a previous session
            startCapture();
            running = true;
            instance = this;
            ShareLink.onSharingStarted();
        } catch (Throwable failed) {
            if (ShareLink.sharing) {
                // Capture was announced, then something broke:
                // report a stop, not a refusal.
                stopSharing(true);
            } else {
                failStart();
            }
        }
        return START_NOT_STICKY;
    }


    // ------------------------------------------------------------ capture

    private void startCapture() {
        if (projection == null) {
            throw new IllegalStateException("capture without projection");
        }
        DisplayMetrics metrics = new DisplayMetrics();
        WindowManager windowManager = (WindowManager)
                getSystemService(Context.WINDOW_SERVICE);
        if (windowManager == null) {
            throw new IllegalStateException("no window manager");
        }
        windowManager.getDefaultDisplay().getRealMetrics(metrics);
        screenWidth = metrics.widthPixels;
        screenHeight = metrics.heightPixels;
        if (screenWidth <= 0 || screenHeight <= 0) {
            throw new IllegalStateException("no display size");
        }
        captureWidth = Math.min(TARGET_WIDTH, screenWidth);
        captureHeight = Math.max(2, captureWidth * screenHeight
                / Math.max(1, screenWidth));
        if (captureHeight % 2 != 0) captureHeight--;
        if (imageReader != null) imageReader.close();
        // 3 buffers: one being encoded, the newest waiting, and
        // headroom so the producer is not stalled (dropping the
        // freshest frame) while a throttled frame waits its turn.
        imageReader = ImageReader.newInstance(captureWidth, captureHeight,
                PixelFormat.RGBA_8888, 3);
        imageReader.setOnImageAvailableListener(
                this::onImage, captureHandler);
        if (virtualDisplay == null) {
            virtualDisplay = projection.createVirtualDisplay(
                    "YANG 屏幕共享", captureWidth, captureHeight,
                    metrics.densityDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    imageReader.getSurface(), null, captureHandler);
            if (virtualDisplay == null) {
                throw new IllegalStateException("no virtual display");
            }
        } else {
            virtualDisplay.resize(captureWidth, captureHeight,
                    metrics.densityDpi);
            virtualDisplay.setSurface(imageReader.getSurface());
        }
        lastFrameHash = 0;
        // A trailing frame queued for the old reader (rotation)
        // must not block scheduling for the new one.
        if (trailingFrame != null && captureHandler != null) {
            captureHandler.removeCallbacks(trailingFrame);
        }
        trailingScheduled = false;
        trailingFrame = null;
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        // Rotation: rebuild the virtual display at the new aspect.
        // A rebuild failure ends the share cleanly (viewer hears
        // share_stopped) instead of crashing the capture thread.
        if (running && projection != null && captureHandler != null) {
            captureHandler.post(() -> {
                try {
                    if (running) startCapture();
                } catch (Throwable failed) {
                    stopSharing(true);
                }
            });
        }
    }

    static org.json.JSONObject statsJson() {
        org.json.JSONObject out = new org.json.JSONObject();
        ScreenShareService service = instance;
        try {
            out.put("running", running);
            if (service != null) {
                out.put("width", service.captureWidth);
                out.put("height", service.captureHeight);
                out.put("quality", service.jpegQuality);
                out.put("interval_ms", service.adaptiveIntervalMs);
                out.put("encode_ms", service.encodeMs);
                out.put("frames", service.framesSent);
                out.put("dropped", ShareLink.droppedBinary
                        + LanServer.droppedFrames);
                out.put("last_frame_bytes",
                        service.lastFrameBytes);
                out.put("lan", LanServer.isWatching());
                out.put("channel", AdbInput.currentChannel());
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    /** One adaptation step (at most every 2s): drops or slow
     *  encode -> smaller/slower frames; clean run -> sharper/
     *  faster, up to the path's ceiling. */
    private void adapt(long jpegBytes) {
        long now = SystemClock.uptimeMillis();
        if (now - lastAdaptAt < 2000) return;
        lastAdaptAt = now;
        long dropped = ShareLink.droppedBinary
                + LanServer.droppedFrames;
        long droppedDelta = dropped - lastDroppedSeen;
        lastDroppedSeen = dropped;
        boolean lan = LanServer.isWatching();
        long minInterval = lan ? 40 : 70;
        long maxInterval = lan ? 140 : 220;
        if (droppedDelta >= 2 || encodeMs > 70
                || jpegBytes > 110 * 1024) {
            jpegQuality = Math.max(26, jpegQuality - 6);
            adaptiveIntervalMs = Math.min(maxInterval,
                    adaptiveIntervalMs + 25);
        } else if (droppedDelta == 0 && encodeMs < 38
                && jpegBytes < 70 * 1024) {
            jpegQuality = Math.min(lan ? 62 : 54,
                    jpegQuality + 3);
            adaptiveIntervalMs = Math.max(minInterval,
                    adaptiveIntervalMs - 10);
        }
        // Keep the display bright for the whole session.
        // 5.2: re-hold at most once a minute (was every
        // adapt step, ~2s: PowerManager IPC in the frame
        // path); the hold itself lasts 10 minutes.
        long nowMs = SystemClock.uptimeMillis();
        if (nowMs - lastWakeHoldAt > 60000) {
            lastWakeHoldAt = nowMs;
            Wake.hold(this, 600000);
        }
    }

    private void onImage(ImageReader reader) {
        long interval = adaptiveIntervalMs;
        long wait = interval
                - (SystemClock.uptimeMillis() - lastFrameAt);
        if (wait > 0) {
            // Throttled: leave the image queued (acquireLatest
            // will hand us the newest) and come back when the
            // interval ends. Dropping it outright lost the final
            // state of a change that then went static — the viewer
            // sat on a stale screen until the next change.
            if (!trailingScheduled && captureHandler != null) {
                trailingScheduled = true;
                trailingFrame = () -> {
                    trailingScheduled = false;
                    trailingFrame = null;
                    if (running && reader == imageReader) {
                        onImage(reader);
                    }
                };
                captureHandler.postDelayed(trailingFrame, wait);
            }
            return;
        }
        Image image = null;
        try {
            image = reader.acquireLatestImage();
            if (image == null) return;
            lastFrameAt = SystemClock.uptimeMillis();
            // 5.2 static-screen skip: sampled hash of the raw
            // pixels before the expensive JPEG encode. A
            // static screen was fully re-encoded 10-20x/s and
            // only then deduped by hash. Sampling can miss a
            // tiny change, so force an encode at least 1x/s —
            // worst case a small change lands 1s late, normal
            // changes trip the sampler immediately.
            long rawHash = sampledHash(image);
            if (rawHash != 0 && rawHash == lastRawHash
                    && lastFrameAt - lastSentAt < 1000) {
                return;
            }
            long encodeStart = SystemClock.uptimeMillis();
            byte[] jpeg = toJpeg(image);
            encodeMs = SystemClock.uptimeMillis() - encodeStart;
            if (jpeg == null) return;
            lastFrameBytes = jpeg.length;
            adapt(jpeg.length);
            int hash = Arrays.hashCode(jpeg);
            lastRawHash = rawHash;
            if (hash == lastFrameHash) return; // identical frame
            lastFrameHash = hash;
            lastSentAt = SystemClock.uptimeMillis();
            latestFrame = jpeg;
            framesSent++;
            if (ShareLink.hasViewer()) ShareLink.sendBinary(jpeg);
        } catch (Throwable ignored) {
            // A dropped frame is fine; the next one is an interval
            // away. Throwable, not Exception: a bitmap OOM here
            // must not kill the capture thread (and process).
        } finally {
            if (image != null) image.close();
        }
    }

    private byte[] toJpeg(Image image) {
        Image.Plane[] planes = image.getPlanes();
        if (planes == null || planes.length == 0) return null;
        Image.Plane plane = planes[0];
        ByteBuffer buffer = plane.getBuffer();
        int pixelStride = plane.getPixelStride();
        int rowStride = plane.getRowStride();
        if (buffer == null || pixelStride <= 0 || captureWidth <= 0
                || captureHeight <= 0) {
            return null;
        }
        int rowPadding = rowStride - pixelStride * captureWidth;
        if (rowPadding < 0) return null;
        int paddedWidth = captureWidth + rowPadding / pixelStride;
        if (frameBitmap == null
                || frameBitmap.getWidth() != paddedWidth
                || frameBitmap.getHeight() != captureHeight) {
            frameBitmap = Bitmap.createBitmap(paddedWidth,
                    captureHeight, Bitmap.Config.ARGB_8888);
        }
        buffer.rewind();
        frameBitmap.copyPixelsFromBuffer(buffer);
        Bitmap cropped = frameBitmap;
        if (paddedWidth != captureWidth) {
            if (cropBitmap == null
                    || cropBitmap.getWidth() != captureWidth
                    || cropBitmap.getHeight() != captureHeight) {
                cropBitmap = Bitmap.createBitmap(captureWidth,
                        captureHeight, Bitmap.Config.ARGB_8888);
                cropCanvas = new Canvas(cropBitmap);
            }
            cropCanvas.drawBitmap(frameBitmap, 0, 0, null);
            cropped = cropBitmap;
        }
        // Reused presized stream (5.2): a fresh 48KB buffer
        // per frame churned the GC in the latency path.
        jpegOut.reset();
        if (!cropped.compress(Bitmap.CompressFormat.JPEG,
                jpegQuality, jpegOut) || jpegOut.size() == 0) {
            return null;
        }
        return jpegOut.toByteArray();
    }

    /** Cheap sampled hash over the raw RGBA plane: ~4-8k
     *  absolute reads vs a full JPEG encode. 0 = could not
     *  sample (caller encodes unconditionally). */
    private long sampledHash(Image image) {
        try {
            Image.Plane[] planes = image.getPlanes();
            if (planes == null || planes.length == 0) return 0;
            ByteBuffer buffer = planes[0].getBuffer();
            if (buffer == null) return 0;
            int capacity = buffer.capacity();
            if (capacity <= 0) return 0;
            long hash = 1469598103934665603L ^ capacity;
            int stride = Math.max(64, capacity / 4096) | 1;
            for (int i = 0; i < capacity; i += stride) {
                hash ^= buffer.get(i) & 0xffL;
                hash *= 1099511628211L;
            }
            return hash == 0 ? 1 : hash;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    // ------------------------------------------------------------ lifecycle

    private void startForegroundWithNotification() {
        NotificationManager manager = (NotificationManager)
                getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager != null) {
            manager.createNotificationChannel(new NotificationChannel(
                    "yang-share", "YANG 屏幕共享",
                    NotificationManager.IMPORTANCE_LOW));
        }
        Intent open = new Intent(this, com.yang.controller.MainActivity.class);
        PendingIntent openIntent = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT
                        | PendingIntent.FLAG_IMMUTABLE);
        Intent stop = new Intent(this, ScreenShareService.class);
        stop.setAction(ACTION_STOP);
        PendingIntent stopIntent = PendingIntent.getService(this, 1, stop,
                PendingIntent.FLAG_UPDATE_CURRENT
                        | PendingIntent.FLAG_IMMUTABLE);
        Notification notification = new Notification.Builder(this, "yang-share")
                .setSmallIcon(com.yang.controller.R.drawable.ic_stat_yang)
                .setColor(com.yang.controller.Ui.ACCENT)
                .setContentTitle("YANG · 屏幕共享中")
                .setContentText(AdbMode.isEnabled(this)
                        ? "已连接的设备可以查看并操作这台手机的屏幕"
                        : "已连接的设备可以查看这台手机的屏幕（只看，不能操作）")
                .setContentIntent(openIntent)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(
                        android.R.drawable.ic_menu_close_clear_cancel,
                        "停止共享", stopIntent).build())
                .build();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(CHANNEL_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } else {
            startForeground(CHANNEL_ID, notification);
        }
    }

    /** Start never got going: release whatever was half-built
     *  and answer the waiting viewer with an error
     *  (share_denied / LAN error) instead of hanging or
     *  reporting a stop for a share that never started. */
    private synchronized void failStart() {
        running = false;
        if (instance == this) instance = null;
        releaseCapture();
        try {
            ShareLink.onConsentDenied();
        } catch (Throwable ignored) {
        }
        stopServiceQuietly();
    }

    private synchronized void stopSharing(boolean notifyRelay) {
        if (!running && projection == null) {
            stopSelf();
            return;
        }
        running = false;
        if (instance == this) instance = null;
        try {
            ShareLink.onSharingStopped(notifyRelay);
        } catch (Throwable ignored) {
            // Cleanup below must run whatever the link does.
        }
        releaseCapture();
        stopServiceQuietly();
    }

    /** Release capture resources, each guarded: one throwing
     *  release (already-released display, dead reader) must not
     *  skip the rest or leave the service foreground. Fields are
     *  nulled first so re-entry (projection callback, onDestroy)
     *  sees a clean state. */
    private void releaseCapture() {
        latestFrame = null;
        lastRawHash = 0;
        lastSentAt = 0;
        trailingScheduled = false;
        trailingFrame = null;
        frameBitmap = null;
        cropBitmap = null;
        cropCanvas = null;
        VirtualDisplay display = virtualDisplay;
        virtualDisplay = null;
        if (display != null) {
            try {
                display.release();
            } catch (Throwable ignored) {
            }
        }
        ImageReader reader = imageReader;
        imageReader = null;
        if (reader != null) {
            try {
                reader.close();
            } catch (Throwable ignored) {
            }
        }
        MediaProjection current = projection;
        projection = null;
        captureHandler = null;
        if (current != null) {
            try {
                current.stop(); // re-enters via callback; guarded
            } catch (Throwable ignored) {
            }
        }
        HandlerThread thread = captureThread;
        captureThread = null;
        if (thread != null) {
            try {
                thread.quitSafely();
            } catch (Throwable ignored) {
            }
        }
    }

    private void stopServiceQuietly() {
        try {
            stopForeground(true);
        } catch (Throwable ignored) {
        }
        try {
            stopSelf();
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onDestroy() {
        stopSharing(true);
        super.onDestroy();
    }
}
