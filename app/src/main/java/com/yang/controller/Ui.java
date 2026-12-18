package com.yang.controller;

import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Shared design tokens and programmatic building blocks, unified
 * with the download page palette: sky #5db4f2/#6fc2f7, mint
 * #5fe0b8/#4fd0a5 and warm yellow #f5cf5e over a light
 * #eef7f2 base, white glass cards and dark text kept clearly
 * readable. Dark mode is deep sky-slate with the same gradient
 * family muted down.
 *
 * The color constants are the light values; use ink()/muted()/
 * accent()/bg() (or dark()) when a surface must follow dark mode.
 */
public final class Ui {

    /** #22303a dark slate text on the white/light base. */
    public static final int INK = 0xFF22303A;
    /** #5b7183 secondary text. */
    public static final int MUTED = 0xFF5B7183;
    /** Download-page palette: sky, mint, warm yellow, light base. */
    public static final int SKY = 0xFF5DB4F2;
    public static final int SKY_LIGHT = 0xFF6FC2F7;
    public static final int MINT = 0xFF5FE0B8;
    public static final int MINT_DEEP = 0xFF4FD0A5;
    public static final int YELLOW = 0xFFF5CF5E;
    public static final int LIGHT_BG = 0xFFEEF7F2;
    /** #4fd0a5 mint accent (status, dots, notification color). */
    public static final int ACCENT = MINT_DEEP;
    /** #eef7f2 light page/window background; cards stay white. */
    public static final int BG = LIGHT_BG;

    private static final int INK_DARK = LIGHT_BG;
    private static final int MUTED_DARK = 0xFFA8C4BC;
    /** #5fe0b8 brighter mint accent on the dark base. */
    private static final int ACCENT_DARK = MINT;
    /** #0f2029 deep sky-slate background. */
    private static final int BG_DARK = 0xFF0F2029;

    private Ui() {}

    /** True in system dark mode (no in-app theme picker). */
    public static boolean dark(Context ctx) {
        int mode = ctx.getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK;
        return mode == Configuration.UI_MODE_NIGHT_YES;
    }

    public static int ink(Context ctx) {
        return dark(ctx) ? INK_DARK : INK;
    }

    public static int muted(Context ctx) {
        return dark(ctx) ? MUTED_DARK : MUTED;
    }

    public static int accent(Context ctx) {
        return dark(ctx) ? ACCENT_DARK : ACCENT;
    }

    public static int bg(Context ctx) {
        return dark(ctx) ? BG_DARK : BG;
    }

    /** Hairline divider color: secondary at low alpha, never brown/gray. */
    public static int divider(Context ctx) {
        return withAlpha(muted(ctx), dark(ctx) ? 0x33 : 0x2E);
    }

    /** Same RGB, new alpha (0-255). */
    public static int withAlpha(int color, int alpha) {
        return Color.argb(alpha, Color.red(color), Color.green(color),
                Color.blue(color));
    }

    public static int dp(Context ctx, float value) {
        return Math.round(value * ctx.getResources()
                .getDisplayMetrics().density);
    }

    /**
     * Liquid-glass card surface: white card washed with pale
     * sky -> mint -> yellow tints at high opacity over the
     * page wash, a hairline light edge for the glass rim, no
     * shadow (elevation read as a gray frame on the white base).
     */
    public static GradientDrawable glass(Context ctx) {
        return glass(ctx, 28f);
    }

    public static GradientDrawable glass(Context ctx, float radiusDp) {
        boolean dark = dark(ctx);
        GradientDrawable d = new GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                dark
                        ? new int[]{0xE61A2E3A, 0xE61C332E, 0xE633301E}
                        : new int[]{0xE6E9F6FE, 0xE6E7FBF5, 0xE6FEF8E7});
        d.setCornerRadius(dp(ctx, radiusDp));
        d.setStroke(Math.max(1, dp(ctx, 1)),
                dark ? 0x26FFFFFF : 0xB3FFFFFF);
        return d;
    }

    /**
     * Alert / live surface: the accent at low alpha over the
     * white base — deeper than the glass card so a
     * needs-attention banner or the 正在被控 card reads at a
     * glance, still flat with no stroke and no shadow.
     * {@code strong} for the most severe / live state.
     */
    public static GradientDrawable alertSurface(Context ctx,
                                                float radiusDp,
                                                boolean strong) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(withAlpha(accent(ctx),
                dark(ctx) ? (strong ? 0x3D : 0x2B)
                        : (strong ? 0x2E : 0x1C)));
        d.setCornerRadius(dp(ctx, radiusDp));
        return d;
    }

    /** Accent gradient (logo mark, primary capsule):
     *  sky #5db4f2 -> mint #5fe0b8, bright enough that the
     *  label on it stays dark (INK) in both modes. */
    public static GradientDrawable accentGradient(Context ctx) {
        return new GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                dark(ctx)
                        ? new int[]{SKY_LIGHT, MINT}
                        : new int[]{SKY, MINT});
    }

    /**
     * Page background: light #eef7f2 -> sky tint -> warm
     * yellow tint gradient with two very faint aurora blobs
     * (sky, then yellow) for the white glass to sit over;
     * deep sky-slate in dark mode.
     */
    public static Drawable background(Context ctx) {
        boolean dark = dark(ctx);
        GradientDrawable base = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                dark
                        ? new int[]{0xFF0F2029, 0xFF122A2E, 0xFF242A1E}
                        : new int[]{LIGHT_BG, 0xFFE9F6FE, 0xFFFEF8E7});
        int screenW = ctx.getResources().getDisplayMetrics().widthPixels;
        int screenH = ctx.getResources().getDisplayMetrics().heightPixels;
        LayerDrawable layers = new LayerDrawable(new Drawable[]{
                base,
                auroraBlob(ctx, dark, false),
                auroraBlob(ctx, dark, true)});
        // Blob 1: 340dp circle offset up-left, mostly off-screen.
        int blob1 = dp(ctx, 340);
        layers.setLayerInset(1, -dp(ctx, 120), -dp(ctx, 200),
                screenW + dp(ctx, 120) - blob1,
                screenH + dp(ctx, 200) - blob1);
        // Blob 2: 300dp circle offset down-right, fainter.
        int blob2 = dp(ctx, 300);
        int left2 = screenW / 2 + dp(ctx, 140) - blob2 / 2;
        int top2 = screenH / 2 + dp(ctx, 240) - blob2 / 2;
        layers.setLayerInset(2, left2, top2,
                screenW - left2 - blob2, screenH - top2 - blob2);
        return layers;
    }

    /** Radial aurora wash fading to transparent (blurred circle):
     *  sky blob (mint in dark mode), then a fainter yellow one. */
    private static GradientDrawable auroraBlob(Context ctx, boolean dark,
                                               boolean fainter) {
        int center = dark
                ? (fainter ? Color.argb(0x14, 245, 207, 94)
                        : Color.argb(0x29, 95, 224, 184))
                : (fainter ? Color.argb(0x1A, 245, 207, 94)
                        : Color.argb(0x33, 93, 180, 242));
        int mid = dark
                ? (fainter ? Color.argb(0x08, 245, 207, 94)
                        : Color.argb(0x14, 95, 224, 184))
                : (fainter ? Color.argb(0x0D, 245, 207, 94)
                        : Color.argb(0x1A, 93, 180, 242));
        // Colors via constructor: setColors() needs API 29, minSdk 26.
        GradientDrawable blob = new GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                new int[]{center, mid, Color.TRANSPARENT});
        blob.setShape(GradientDrawable.OVAL);
        blob.setGradientType(GradientDrawable.RADIAL_GRADIENT);
        blob.setGradientRadius(dp(ctx, fainter ? 150 : 170));
        return blob;
    }

    /** Glass card container (vertical, 20dp padding, radius 24). */
    public static LinearLayout card(Context ctx) {
        return card(ctx, 24f);
    }

    /** Glass card with an explicit radius (home scene cards: 30). */
    public static LinearLayout card(Context ctx, float radiusDp) {
        LinearLayout layout = new LinearLayout(ctx);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setBackground(glass(ctx, radiusDp));
        int pad = dp(ctx, 20);
        layout.setPadding(pad, pad, pad, pad);
        softShadow(layout);
        return layout;
    }

    /**
     * No shadow, ever: cards and capsules sit flat on the white
     * base (iOS dropped the glass shadow for the same reason —
     * it read as a gray frame). Kept as a named call so every
     * surface states the intent and any stray elevation from a
     * parent style is cleared.
     */
    public static void softShadow(View view) {
        view.setElevation(0);
        view.setTranslationZ(0);
    }

    /**
     * Pill button. Primary: sky -> mint gradient fill, dark
     * text. Secondary: glass fill, ink text.
     */
    public static TextView capsule(Context ctx, String text,
                                   boolean primary) {
        TextView view = new TextView(ctx);
        view.setText(text);
        view.setTextSize(14);
        view.setTypeface(Typeface.create("sans-serif-medium",
                Typeface.NORMAL));
        view.setGravity(Gravity.CENTER);
        view.setPadding(dp(ctx, 18), dp(ctx, 10), dp(ctx, 18), dp(ctx, 10));
        view.setClickable(true);
        view.setFocusable(true);
        GradientDrawable shape;
        if (primary) {
            view.setTextColor(INK);
            shape = accentGradient(ctx);
            shape.setCornerRadius(dp(ctx, 999));
        } else {
            view.setTextColor(ink(ctx));
            shape = glass(ctx, 999f);
        }
        view.setBackground(shape);
        softShadow(view);
        GradientDrawable mask = new GradientDrawable();
        mask.setCornerRadius(dp(ctx, 999));
        mask.setColor(Color.WHITE);
        view.setForeground(new RippleDrawable(
                ColorStateList.valueOf(dark(ctx) ? 0x33FFFFFF : 0x1422303A),
                null, mask));
        return view;
    }

    /** 17sp medium ink title. */
    public static TextView title(Context ctx, String text) {
        TextView view = new TextView(ctx);
        view.setText(text);
        view.setTextSize(17);
        view.setTypeface(Typeface.create("sans-serif-medium",
                Typeface.NORMAL));
        view.setTextColor(ink(ctx));
        return view;
    }

    /** 13sp muted secondary text. */
    public static TextView sub(Context ctx, String text) {
        TextView view = new TextView(ctx);
        view.setText(text);
        view.setTextSize(13);
        view.setTextColor(muted(ctx));
        return view;
    }
}
