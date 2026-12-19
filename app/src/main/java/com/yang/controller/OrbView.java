package com.yang.controller;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Rect;
import android.graphics.SweepGradient;
import android.os.SystemClock;
import android.view.View;

/** 首页动态状态球 (2.5): a liquid-glass sphere with rotating
 *  sky→mint→yellow rings, drawn from the wall clock so the
 *  once-a-second page rebuild never restarts the motion.
 *  State drives colour + speed: connected breathes slowly in
 *  mint, being controlled spins faster in sky, needs-setup
 *  pulses warm yellow, offline sits dim red. Pure canvas,
 *  no allocation in onDraw beyond gradients cached per size. */
public class OrbView extends View {
    public static final int MODE_OFFLINE = 0;
    public static final int MODE_CONNECTED = 1;
    public static final int MODE_ACTIVE = 2;
    public static final int MODE_SETUP = 3;

    private int mode = MODE_SETUP;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF arcRect = new RectF();
    private RadialGradient sphereGradient;
    private RadialGradient haloGradient;
    private SweepGradient ringGradient;
    private int gradientSize;
    private int haloSize;
    private int haloAccent;
    private int ringSize;
    private final Matrix shaderMatrix = new Matrix();
    private final RectF ovalRect = new RectF();
    private static final int[] ORBIT_COLORS =
            {Ui.SKY, Ui.MINT_DEEP, Ui.YELLOW};
    private boolean attached;
    private boolean windowVisible = true;
    private boolean windowFocused = true;
    /** Activity resumed: MainActivity flips this so a paused /
     *  backgrounded page never keeps the orb animating. */
    private boolean running = true;
    /** Geometry cached in onSizeChanged (no per-frame reads). */
    private float cx;
    private float cy;
    private float base;
    private final Rect visibleRect = new Rect();
    private boolean recheckQueued;

    public OrbView(Context context) {
        super(context);
        // Hardware-accelerated canvas, no layer: a hardware
        // layer would re-render an offscreen buffer every
        // frame, a software layer a full CPU bitmap. Gradients
        // are cached per size/accent below, so a frame is a
        // handful of GPU draw calls at a throttled rate.
        setLayerType(LAYER_TYPE_NONE, null);
        setWillNotCacheDrawing(true);
    }

    /** Start/stop with the host activity's resume/pause. */
    public void setRunning(boolean value) {
        if (running == value) return;
        running = value;
        if (value) maybeInvalidate();
    }

    private boolean shouldAnimate() {
        return running && attached && windowVisible
                && windowFocused && getVisibility() == VISIBLE;
    }

    private void maybeInvalidate() {
        if (shouldAnimate()) postInvalidateOnAnimation();
    }

    /** Frame interval by state: active stays lively, the
     *  resting states drop to ~12-15fps (the motion is slow
     *  breathing/rotation, indistinguishable from 30fps but
     *  half the GPU wakeups — the reported 首页卡顿 fix). */
    private long frameIntervalMs() {
        if (!isHardwareAccelerated()) return 100;
        switch (mode) {
            case MODE_ACTIVE:
                return 50;
            case MODE_SETUP:
                return 66;
            case MODE_CONNECTED:
                return 80;
            default:
                return 120;
        }
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        cx = w / 2f;
        cy = h / 2f;
        base = Math.min(w, h) / 2f;
        // Size-keyed caches rebuild once for the new size.
        sphereGradient = null;
        haloGradient = null;
        ringGradient = null;
    }

    public void setMode(int newMode) {
        if (mode != newMode) {
            mode = newMode;
            invalidate();
        }
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        attached = true;
        maybeInvalidate();
    }

    @Override
    protected void onDetachedFromWindow() {
        attached = false;
        super.onDetachedFromWindow();
    }

    @Override
    protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        windowVisible = visibility == VISIBLE;
        maybeInvalidate();
    }

    @Override
    public void onWindowFocusChanged(boolean hasWindowFocus) {
        super.onWindowFocusChanged(hasWindowFocus);
        windowFocused = hasWindowFocus;
        maybeInvalidate();
    }

    @Override
    protected void onVisibilityChanged(View changedView,
                                       int visibility) {
        super.onVisibilityChanged(changedView, visibility);
        maybeInvalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (base <= 0) return;
        // Scrolled off screen (or clipped away): draw nothing
        // and stop the frame loop; a slow recheck restarts it
        // when the orb scrolls back into view.
        if (!getLocalVisibleRect(visibleRect)
                || visibleRect.width() < base
                || visibleRect.height() < base) {
            if (!recheckQueued) {
                recheckQueued = true;
                postDelayed(() -> {
                    recheckQueued = false;
                    maybeInvalidate();
                }, 300);
            }
            return;
        }
        long now = SystemClock.uptimeMillis();
        double t = now / 1000.0;
        float speed = mode == MODE_ACTIVE ? 2.2f
                : mode == MODE_CONNECTED ? 0.85f
                : mode == MODE_SETUP ? 1.3f : 0.35f;
        // 5.3: animation amplified — deeper breathing.
        float breathe = 1f + 0.065f
                * (float) Math.sin(t * (mode == MODE_ACTIVE
                        ? 4.2 : 2.1));
        float sphereR = base * 0.62f * breathe;

        int accent = mode == MODE_ACTIVE ? Ui.SKY
                : mode == MODE_CONNECTED ? Ui.MINT_DEEP
                : mode == MODE_SETUP ? Ui.YELLOW
                : 0xFFE0655A;

        // Soft halo (gradient cached per size/accent, drawn
        // around the origin via translate).
        paint.setStyle(Paint.Style.FILL);
        int basePx = Math.round(base);
        if (haloGradient == null || haloSize != basePx
                || haloAccent != accent) {
            haloSize = basePx;
            haloAccent = accent;
            haloGradient = new RadialGradient(0, 0, base,
                    new int[]{Ui.withAlpha(accent, 0x38),
                            Ui.withAlpha(accent, 0x00)},
                    new float[]{0.55f, 1f},
                    Shader.TileMode.CLAMP);
        }
        paint.setShader(haloGradient);
        canvas.save();
        canvas.translate(cx, cy);
        canvas.drawCircle(0, 0, base, paint);
        canvas.restore();
        paint.setShader(null);

        // Rotating liquid rings (two arcs, opposite ways).
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeCap(Paint.Cap.ROUND);
        float ringR = base * 0.86f;
        arcRect.set(cx - ringR, cy - ringR, cx + ringR, cy + ringR);
        paint.setStrokeWidth(base * 0.075f);
        if (ringGradient == null || ringSize != basePx) {
            ringSize = basePx;
            ringGradient = new SweepGradient(cx, cy,
                    new int[]{Ui.SKY, Ui.MINT, Ui.YELLOW,
                            Ui.SKY}, null);
        }
        float start = (float) ((t * 70 * speed) % 360);
        // Rotate the cached sweep instead of allocating a new
        // gradient (and its native shader) every frame.
        shaderMatrix.setRotate(start, cx, cy);
        ringGradient.setLocalMatrix(shaderMatrix);
        paint.setShader(ringGradient);
        canvas.drawArc(arcRect, 0, 235, false, paint);
        paint.setShader(null);
        paint.setColor(Ui.withAlpha(accent, 0xB3));
        paint.setStrokeWidth(base * 0.055f);
        float ring2 = base * 0.74f;
        arcRect.set(cx - ring2, cy - ring2, cx + ring2, cy + ring2);
        canvas.drawArc(arcRect,
                (float) (360 - (t * 50 * speed) % 360), 150,
                false, paint);

        // Glass sphere: offset radial light, liquid tint that
        // slowly drifts (the highlight orbits a little).
        float driftX = (float) Math.sin(t * 0.9 * speed)
                * sphereR * 0.20f;
        float driftY = (float) Math.cos(t * 0.7 * speed)
                * sphereR * 0.16f;
        // Bucket by base size, not the breathing radius:
        // rounding sphereR changed almost every frame and
        // rebuilt the gradient each time. The shader is in
        // sphere-local space, so a fixed bucket is invisible.
        if (sphereGradient == null || gradientSize != basePx) {
            gradientSize = basePx;
            float bucketR = base * 0.62f;
            sphereGradient = new RadialGradient(
                    -bucketR * 0.35f, -bucketR * 0.4f,
                    bucketR * 1.9f,
                    new int[]{0xF2FFFFFF,
                            Ui.withAlpha(Ui.SKY_LIGHT, 0xD9),
                            Ui.withAlpha(Ui.MINT, 0xC7),
                            Ui.withAlpha(Ui.YELLOW, 0xB3)},
                    new float[]{0f, 0.38f, 0.72f, 1f},
                    Shader.TileMode.CLAMP);
        }
        canvas.save();
        canvas.translate(cx + driftX, cy + driftY);
        paint.setStyle(Paint.Style.FILL);
        paint.setShader(sphereGradient);
        canvas.drawCircle(0, 0, sphereR, paint);
        paint.setShader(null);
        // Specular highlight.
        paint.setColor(0xCCFFFFFF);
        canvas.save();
        canvas.translate(-sphereR * 0.36f, -sphereR * 0.44f);
        canvas.rotate(-24);
        ovalRect.set(-sphereR * 0.30f, -sphereR * 0.13f,
                sphereR * 0.30f, sphereR * 0.13f);
        canvas.drawOval(ovalRect, paint);
        canvas.restore();
        // Glass rim.
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(Math.max(1f, base * 0.012f));
        paint.setColor(0x99FFFFFF);
        canvas.drawCircle(0, 0, sphereR, paint);
        canvas.restore();

        // Orbiting satellites (5.3 amplified motion, three
        // cheap circles on the outer ring).
        paint.setStyle(Paint.Style.FILL);
        int[] orbitColors = ORBIT_COLORS;
        for (int i = 0; i < 3; i++) {
            double angle = t * speed * 1.4 + i * 2.094;
            float ox = cx + (float) Math.cos(angle) * ringR;
            float oy = cy + (float) Math.sin(angle) * ringR;
            paint.setColor(orbitColors[i]);
            canvas.drawCircle(ox, oy,
                    base * (0.028f + 0.010f
                            * (float) Math.sin(t * 3 + i)),
                    paint);
            paint.setColor(0xCCFFFFFF);
            canvas.drawCircle(ox, oy, base * 0.011f, paint);
        }

        // State core dot, pulsing while active/setup.
        float pulse = mode == MODE_CONNECTED
                ? 1f + 0.18f * (float) Math.sin(t * 2.6)
                : 1f + 0.4f * (float) Math.sin(t * 5);
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(accent);
        canvas.drawCircle(cx, cy, base * 0.075f * pulse, paint);
        paint.setColor(Color.WHITE);
        canvas.drawCircle(cx, cy, base * 0.032f * pulse, paint);

        // Throttled frames while actually on screen;
        // hidden/paused/off-screen orb stops entirely
        // (visibility/focus/running callbacks restart it).
        if (shouldAnimate()) {
            postInvalidateDelayed(frameIntervalMs());
        }
    }
}
