package com.yang.controller.ime;

import android.Manifest;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.content.res.ColorStateList;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.inputmethodservice.InputMethodService;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.yang.controller.MainActivity;
import com.yang.controller.Ui;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * YANG 输入法 6.4 — same visual spec as iOS: light grey base
 * (#E9EBEF), white rounded keys, grey function keys
 * (#D3D7DE), radius 10, light shadow. Default keyboard is
 * the 9-key (T9) pad (left punctuation column, 3x3 letter
 * groups, right delete/retype/emoji, bottom
 * 符号/123/空格/中英/换行）; 26-key pinyin and English are
 * selectable in 键盘选择 and persisted. The top-left button
 * expands a 4x2 function-card panel; the circular toolbar
 * shows only a few tools by default and is customizable
 * （定制工具栏， persisted). Long-pressing space starts voice
 * input, releasing stops and commits.
 *
 * Engine (ImeEngine, architecture borrowed from studying
 * rime/librime + trime + fcitx5-android, original code):
 * the pinyin/T9 buffer is segmented by DP into syllable /
 * word / 简拼 / unfinished-tail edges; whole-sentence best
 * path first, then first-segment words. Picking a candidate
 * consumes only its own segment (Candidate.consumed), the
 * remainder keeps composing — long sentences never run out
 * of candidates (the 6.2 whole-string-match bug). Picked
 * words are learned （选词调频， SharedPreferences).
 *
 * Feel: candidate bar and toolbar share one fixed-height
 * slot and morph (crossfade/slide) instead of jumping;
 * candidates scroll horizontally with an expand-to-grid
 * button and a highlighted first candidate; keys scale +
 * darken on press with haptic feedback; delete long-press
 * repeats with acceleration; space slides the cursor;
 * 26-key letters swipe-up / long-press for symbols; panels
 * slide/fade in. The input view is built once and refreshed
 * in place, never swapped wholesale, so state and listeners
 * survive mode changes.
 *
 * Voice: system SpeechRecognizer (on-device preferred),
 * live partial in the voice bar above the keyboard with
 * local correction （去口头禅/同音/标点/金额）, one-tap
 * 原文/修正/标点/同音备选/重说/上屏； long-press space
 * release commits the corrected text. Local AI layer
 * (ImeAi): fuzzy-pinyin + neighbor-key correction,
 * English spelling, bigram association — all on-device,
 * no network. Offline model engine not linked yet.
 */
public class YangImeService extends InputMethodService {

    private static final int MODE_PINYIN = 0;
    private static final int MODE_EN = 1;
    private static final int MODE_NUM = 2;
    private static final int MODE_EMOJI = 3;
    private static final int MODE_CLIP = 4;
    private static final int MODE_PHRASE = 5;
    private static final int MODE_HAND = 6;
    private static final int MODE_SETTINGS = 7;
    private static final int MODE_PANEL = 8;
    private static final int MODE_KB_SELECT = 9;
    private static final int MODE_TOOLBAR_CUSTOM = 10;

    private static final int KB_T9 = 0;
    private static final int KB_QWERTY = 1;
    private static final int KB_EN = 2;

    private static final int LAYOUT_NORMAL = 0;
    private static final int LAYOUT_LEFT = 1;
    private static final int LAYOUT_RIGHT = 2;
    private static final int LAYOUT_FLOAT = 3;

    private static final int KEY_WHITE = 0;
    private static final int KEY_GREY = 1;
    private static final int KEY_ACCENT = 2;

    /** Customizable toolbar tools: id, glyph, label. */
    private static final String[][] TOOLS = {
            {"yang", "Y", "YANG 跳转"},
            {"voice", "🎙", "语音"},
            {"emoji", "☺", "表情"},
            {"clip", "▤", "剪贴板"},
            {"phrase", "≡", "常用语"},
            {"hand", "✎", "手写找字"},
            {"kbselect", "⌨", "键盘选择"},
            {"num", "123", "数字符号"},
            {"settings", "⚙", "设置"},
    };
    private static final String DEFAULT_TOOLS = "yang,voice,emoji,clip";

    private SharedPreferences prefs;
    private int mode = MODE_PINYIN;
    private int kbType = KB_T9;
    private int layoutMode = LAYOUT_NORMAL;
    private float heightScale = 1f;
    private int floatBottomDp = 24;
    private final Set<String> toolbarTools = new LinkedHashSet<>();

    private LinearLayout inner;
    private FrameLayout topBar;
    private HorizontalScrollView toolbarScrollView;
    private LinearLayout toolbarRow;
    private LinearLayout candidateBar;
    private HorizontalScrollView candidateScroll;
    private LinearLayout body;
    private LinearLayout candidateRow;
    private TextView statusView;
    private TextView voiceStopView;
    private TextView expandButton;
    private WaveView waveView;
    private boolean chromeCandidatesShown;
    private boolean chromeInitialized;
    private int lastBodyMode = -1;
    private boolean lastExpanded;
    private boolean candidateExpanded;
    private boolean hapticsEnabled = true;

    /** 选词调频： picked-word counts, persisted as JSON. */
    private final Map<String, Integer> learned =
            new HashMap<>();
    private int learningVersion;
    private String candidateCacheKey = "";
    private List<ImeEngine.Candidate> candidateCache;

    /** 26-key pinyin buffer (internal, never composing text). */
    private final StringBuilder composing = new StringBuilder();
    /** T9 digit buffer + chosen spelling filter. */
    private final StringBuilder t9Digits = new StringBuilder();
    private String t9Filter = "";
    private final StringBuilder currentWord = new StringBuilder();
    private boolean shift;
    private boolean caps;
    private String statusText = "";

    private SpeechRecognizer recognizer;
    private boolean listening;
    private boolean spaceVoiceActive;
    private long voiceStartedAt;
    private boolean recognizerOnDevice;
    private boolean voiceForceRegular;
    private boolean voiceRetryUsed;
    private boolean voicePreview;
    private final Runnable voiceStopTimeout = () -> {
        if (listening) {
            listening = false;
            spaceVoiceActive = false;
            if (voiceDraft.isEmpty()) {
                clearVoicePreview();
                voiceRaw = "";
                statusText = "语音识别无结果，再试一次";
            } else {
                statusText = "";
            }
            destroyRecognizer();
            rebuildToolbar();
            updateCandidates();
        }
    };
    private final Runnable voiceWatchdog = () -> {
        if (listening) {
            statusText = "语音超时，已停止";
            stopVoiceNow();
            updateCandidates();
        }
    };
    private final Handler handler = new Handler(Looper.getMainLooper());
    private VoiceModelManager voiceModels;
    private ClipboardManager clipboard;
    private final ClipboardManager.OnPrimaryClipChangedListener
            clipListener = this::rememberClipboard;

    private HandView handView;
    private int panelPage;
    private String lastCommitted = "";
    private LinearLayout voiceBar;
    private TextView voiceTextView;
    private LinearLayout voiceActionRow;
    private LinearLayout voiceAltRow;
    private WaveView voiceWaveView;
    private String voiceRaw = "";
    private String voiceDraft = "";
    private boolean voiceShowRaw;
    private boolean voiceCommitOnResult;
    private String handComponent = "";

    // ------------------------------------------------------------ lifecycle

    @Override
    public void onCreate() {
        super.onCreate();
        prefs = getSharedPreferences("yang_ime", MODE_PRIVATE);
        layoutMode = prefs.getInt("layout", LAYOUT_NORMAL);
        heightScale = prefs.getFloat("height", 1f);
        floatBottomDp = prefs.getInt("float_bottom", 24);
        kbType = prefs.getInt("kb_type", KB_T9);
        hapticsEnabled = prefs.getBoolean("haptics", true);
        loadLearning();
        mode = kbType == KB_EN ? MODE_EN : MODE_PINYIN;
        loadToolbarTools();
        voiceModels = new VoiceModelManager(this);
        voiceModels.setListener(id -> {
            if (voiceModels.isBusy(id)) {
                statusText = VoiceModelManager.spec(id).title
                        + " " + voiceModels.stateText(id);
            } else {
                statusText = voiceModels.lastMessage();
                if (mode == MODE_SETTINGS && body != null) {
                    rebuildBody();
                }
            }
            updateCandidates();
        });
        clipboard = (ClipboardManager) getSystemService(
                Context.CLIPBOARD_SERVICE);
        if (clipboard != null) {
            clipboard.addPrimaryClipChangedListener(clipListener);
            rememberClipboard();
        }
    }

    @Override
    public void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        if (clipboard != null) {
            clipboard.removePrimaryClipChangedListener(clipListener);
        }
        destroyRecognizer();
        super.onDestroy();
    }

    @Override
    public View onCreateInputView() {
        return buildRoot();
    }

    @Override
    public void onStartInput(EditorInfo info, boolean restarting) {
        super.onStartInput(info, restarting);
        // Fresh field (or restart): drop any stale buffer so a
        // leftover composing state can never eat new keystrokes.
        clearBuffers();
        shift = false;
        if (!listening) statusText = "";
        if (body != null) {
            refreshAll();
        }
    }

    @Override
    public void onStartInputView(EditorInfo info,
                                 boolean restarting) {
        super.onStartInputView(info, restarting);
        if (body == null) {
            setInputView(buildRoot());
        } else {
            refreshAll();
        }
    }

    @Override
    public void onFinishInputView(boolean finishingInput) {
        clearVoicePreview();
        voiceRaw = "";
        voiceDraft = "";
        stopVoice();
        clearBuffers();
        super.onFinishInputView(finishingInput);
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK && hasBuffer()) {
            clearBuffers();
            updateCandidates();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    private boolean hasBuffer() {
        return composing.length() > 0 || t9Digits.length() > 0;
    }

    private void clearBuffers() {
        composing.setLength(0);
        t9Digits.setLength(0);
        t9Filter = "";
        currentWord.setLength(0);
        candidateExpanded = false;
    }

    // ------------------------------------------------------------ learning

    private void loadLearning() {
        learned.clear();
        try {
            JSONObject json = new JSONObject(
                    prefs.getString("ime_learned", "{}"));
            java.util.Iterator<String> keys = json.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                int count = json.optInt(key);
                if (count > 0) learned.put(key, count);
            }
        } catch (Throwable ignored) {
        }
    }

    private void learnWord(String text) {
        if (text == null || text.isEmpty()
                || text.length() > 8) {
            return;
        }
        learned.merge(text, 1, Integer::sum);
        if (learned.size() > 600) {
            // Prune the least-used quarter.
            List<Map.Entry<String, Integer>> entries =
                    new ArrayList<>(learned.entrySet());
            entries.sort(Map.Entry.comparingByValue());
            for (int i = 0; i < entries.size() / 4; i++) {
                learned.remove(entries.get(i).getKey());
            }
        }
        learningVersion++;
        try {
            JSONObject json = new JSONObject();
            for (Map.Entry<String, Integer> e
                    : learned.entrySet()) {
                json.put(e.getKey(), e.getValue());
            }
            prefs.edit().putString("ime_learned",
                    json.toString()).apply();
        } catch (Throwable ignored) {
        }
    }

    private ImeEngine.Learning learning() {
        return text -> learned.getOrDefault(text, 0);
    }

    // ------------------------------------------------------------ colors

    private boolean dark() {
        return Ui.dark(this);
    }

    private int baseColor() {
        return dark() ? 0xFF1C1E22 : 0xFFE9EBEF;
    }

    private int whiteKeyColor() {
        return dark() ? 0xFF2E3138 : 0xFFFFFFFF;
    }

    private int greyKeyColor() {
        return dark() ? 0xFF3A3E46 : 0xFFD3D7DE;
    }

    private int inkColor() {
        return dark() ? 0xFFF2F4F7 : 0xFF1F2328;
    }

    private int mutedColor() {
        return dark() ? 0xFF9AA3AE : 0xFF6B7280;
    }

    private GradientDrawable keyBg(int style, float radiusDp) {
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(Ui.dp(this, radiusDp));
        if (style == KEY_GREY) {
            bg.setColor(greyKeyColor());
        } else if (style == KEY_ACCENT) {
            bg.setColor(dark() ? 0xFF2F5D50 : 0xFFD8F3E6);
        } else {
            bg.setColor(whiteKeyColor());
        }
        return bg;
    }


    /** Press ripple so every tap visibly lands (no more
     *  "点了没反应" doubt). */
    private void addRipple(View view, float radiusDp) {
        GradientDrawable mask = new GradientDrawable();
        mask.setCornerRadius(Ui.dp(this, radiusDp));
        mask.setColor(Color.WHITE);
        view.setForeground(new RippleDrawable(
                ColorStateList.valueOf(dark()
                        ? 0x33FFFFFF : 0x1F1F2328), null, mask));
    }

    private GradientDrawable pressedKeyBg(int style,
                                          float radiusDp) {
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(Ui.dp(this, radiusDp));
        if (style == KEY_GREY) {
            bg.setColor(dark() ? 0xFF4A4F58 : 0xFFB9BFC9);
        } else if (style == KEY_ACCENT) {
            bg.setColor(dark() ? 0xFF3E7A67 : 0xFFBDEBD3);
        } else {
            bg.setColor(dark() ? 0xFF3A3E46 : 0xFFDDE1E8);
        }
        return bg;
    }

    private void haptic(View view) {
        if (!hapticsEnabled) return;
        view.performHapticFeedback(
                HapticFeedbackConstants.KEYBOARD_TAP);
    }

    /** Press visual: shrink slightly + darken, spring back
     *  on release. Every key/chip/card goes through here so
     *  a tap always visibly and tangibly lands. */
    private void pressVisual(View view, int style,
                             float radiusDp, boolean pressed) {
        view.setBackground(pressed
                ? pressedKeyBg(style, radiusDp)
                : keyBg(style, radiusDp));
        view.animate()
                .scaleX(pressed ? 0.94f : 1f)
                .scaleY(pressed ? 0.94f : 1f)
                .setDuration(pressed ? 60 : 130)
                .start();
    }

    /** Default press feedback for click-driven views; the
     *  listener returns false so clicks/long-clicks still
     *  fire normally. */
    private void attachPressFeedback(View view, int style,
                                     float radiusDp) {
        view.setOnTouchListener((v, event) -> {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    pressVisual(v, style, radiusDp, true);
                    haptic(v);
                    break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    pressVisual(v, style, radiusDp, false);
                    break;
                default:
                    break;
            }
            return false;
        });
    }

    // ------------------------------------------------------------ root / chrome

    private View buildRoot() {
        chromeInitialized = false;
        lastBodyMode = -1;
        lastExpanded = false;
        FrameLayout outer = new FrameLayout(this);
        outer.setBackgroundColor(Color.TRANSPARENT);
        inner = new LinearLayout(this);
        inner.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(baseColor());
        if (layoutMode == LAYOUT_FLOAT) {
            bg.setCornerRadius(Ui.dp(this, 24));
        }
        inner.setBackground(bg);
        int pad = Ui.dp(this, 5);
        inner.setPadding(pad, pad, pad, pad);

        // Fixed-height top slot: toolbar and candidate bar
        // share it and morph (crossfade/slide) so the
        // keyboard never jumps when composing starts/stops.
        topBar = new FrameLayout(this);
        topBar.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                Ui.dp(this, 50)));

        // Circular toolbar (default few tools, customizable).
        toolbarScrollView = new HorizontalScrollView(this);
        toolbarScrollView.setHorizontalScrollBarEnabled(false);
        toolbarRow = new LinearLayout(this);
        toolbarRow.setOrientation(LinearLayout.HORIZONTAL);
        toolbarRow.setGravity(Gravity.CENTER_VERTICAL);
        toolbarScrollView.addView(toolbarRow);
        topBar.addView(toolbarScrollView,
                new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT));

        // Candidate bar (morphs in over the toolbar while
        // composing, like WeChat IME).
        candidateBar = new LinearLayout(this);
        candidateBar.setOrientation(LinearLayout.HORIZONTAL);
        candidateBar.setGravity(Gravity.CENTER_VERTICAL);
        statusView = new TextView(this);
        statusView.setTextSize(14);
        statusView.setTextColor(mutedColor());
        statusView.setPadding(Ui.dp(this, 8), 0, Ui.dp(this, 4), 0);
        statusView.setSingleLine(true);
        statusView.setMaxWidth(Ui.dp(this, 120));
        statusView.setEllipsize(
                android.text.TextUtils.TruncateAt.END);
        statusView.setClickable(true);
        statusView.setFocusable(false);
        statusView.setOnClickListener(v -> {
            if (!hasBuffer() && !listening && hasAssociation()
                    && statusText.isEmpty()) {
                panelPage = 0;
                switchMode(MODE_PANEL);
            } else if (!hasBuffer() && !listening) {
                statusText = "";
                updateCandidates();
            }
        });
        candidateBar.addView(statusView);
        waveView = new WaveView(this);
        waveView.setVisibility(View.GONE);
        candidateBar.addView(waveView,
                new LinearLayout.LayoutParams(
                        Ui.dp(this, 76), Ui.dp(this, 36)));
        candidateScroll = new HorizontalScrollView(this);
        candidateScroll.setHorizontalScrollBarEnabled(false);
        candidateRow = new LinearLayout(this);
        candidateRow.setOrientation(LinearLayout.HORIZONTAL);
        candidateRow.setGravity(Gravity.CENTER_VERTICAL);
        candidateScroll.addView(candidateRow);
        candidateBar.addView(candidateScroll,
                new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.MATCH_PARENT,
                        1f));
        expandButton = new TextView(this);
        expandButton.setText("⌄");
        expandButton.setTextSize(18);
        expandButton.setTextColor(inkColor());
        expandButton.setGravity(Gravity.CENTER);
        expandButton.setBackground(keyBg(KEY_GREY, 999));
        expandButton.setClickable(true);
        expandButton.setFocusable(false);
        LinearLayout.LayoutParams expandParams =
                new LinearLayout.LayoutParams(
                        Ui.dp(this, 38), Ui.dp(this, 38));
        expandParams.setMargins(Ui.dp(this, 3), 0,
                Ui.dp(this, 3), 0);
        expandButton.setLayoutParams(expandParams);
        expandButton.setOnClickListener(v -> {
            candidateExpanded = !candidateExpanded;
            haptic(v);
            rebuildBody();
            updateCandidates();
        });
        attachPressFeedback(expandButton, KEY_GREY, 999);
        candidateBar.addView(expandButton);
        voiceStopView = new TextView(this);
        voiceStopView.setText("停止");
        voiceStopView.setTextSize(14);
        voiceStopView.setTextColor(0xFFD64545);
        voiceStopView.setGravity(Gravity.CENTER);
        voiceStopView.setPadding(Ui.dp(this, 12), Ui.dp(this, 8),
                Ui.dp(this, 12), Ui.dp(this, 8));
        voiceStopView.setBackground(keyBg(KEY_WHITE, 999));
        voiceStopView.setClickable(true);
        voiceStopView.setFocusable(false);
        voiceStopView.setOnClickListener(v -> stopVoice());
        attachPressFeedback(voiceStopView, KEY_WHITE, 999);
        candidateBar.addView(voiceStopView);
        candidateBar.setVisibility(View.GONE);
        topBar.addView(candidateBar,
                new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT));
        inner.addView(topBar);
        voiceBar = buildVoiceBar();
        voiceBar.setVisibility(View.GONE);
        inner.addView(voiceBar);

        body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        inner.addView(body);

        outer.addView(inner, innerParams());
        refreshAll();
        return outer;
    }

    private FrameLayout.LayoutParams innerParams() {
        int screenW = getResources().getDisplayMetrics().widthPixels;
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        if (layoutMode == LAYOUT_LEFT) {
            params.rightMargin = (int) (screenW * 0.16f);
        } else if (layoutMode == LAYOUT_RIGHT) {
            params.leftMargin = (int) (screenW * 0.16f);
        } else if (layoutMode == LAYOUT_FLOAT) {
            params.leftMargin = (int) (screenW * 0.07f);
            params.rightMargin = (int) (screenW * 0.07f);
            params.bottomMargin = Ui.dp(this, floatBottomDp);
        }
        params.gravity = Gravity.BOTTOM;
        return params;
    }

    /** Refresh toolbar + body + candidates in place. The root
     *  view and its listeners are never swapped wholesale. */
    private void refreshAll() {
        if (body == null) return;
        rebuildToolbar();
        rebuildBody();
        updateCandidates();
    }

    private boolean isPanelMode() {
        return mode == MODE_PANEL || mode == MODE_KB_SELECT
                || mode == MODE_TOOLBAR_CUSTOM;
    }

    private void updateChrome() {
        if (toolbarScrollView == null || candidateBar == null) {
            return;
        }
        boolean voiceVisible = listening
                || !voiceDraft.isEmpty() || !voiceRaw.isEmpty();
        if (voiceBar != null) {
            voiceBar.setVisibility(voiceVisible && !isPanelMode()
                    ? View.VISIBLE : View.GONE);
            if (voiceVisible) refreshVoiceBar();
        }
        boolean showCandidates = !isPanelMode() && !voiceVisible
                && (hasBuffer() || listening
                        || !statusText.isEmpty()
                        || mode == MODE_HAND
                        || hasAssociation());
        if (voiceStopView != null) {
            voiceStopView.setVisibility(listening
                    ? View.VISIBLE : View.GONE);
        }
        if (expandButton != null) {
            expandButton.setVisibility(hasBuffer() && !listening
                    ? View.VISIBLE : View.GONE);
            expandButton.setText(candidateExpanded ? "⌃" : "⌄");
        }
        if (waveView != null) {
            waveView.setVisibility(listening
                    ? View.VISIBLE : View.GONE);
            if (!listening) waveView.reset();
        }
        // Panel pages carry their own header; the top slot
        // collapses entirely there.
        topBar.setVisibility(isPanelMode() || voiceVisible
                ? View.GONE : View.VISIBLE);
        if (isPanelMode()) {
            chromeInitialized = false;
            return;
        }
        if (!chromeInitialized) {
            chromeInitialized = true;
            chromeCandidatesShown = showCandidates;
            toolbarScrollView.setVisibility(showCandidates
                    ? View.GONE : View.VISIBLE);
            candidateBar.setVisibility(showCandidates
                    ? View.VISIBLE : View.GONE);
            toolbarScrollView.setAlpha(1f);
            candidateBar.setAlpha(1f);
            toolbarScrollView.setTranslationY(0);
            candidateBar.setTranslationY(0);
            return;
        }
        if (showCandidates == chromeCandidatesShown) return;
        chromeCandidatesShown = showCandidates;
        View incoming = showCandidates
                ? candidateBar : toolbarScrollView;
        View outgoing = showCandidates
                ? toolbarScrollView : candidateBar;
        incoming.animate().cancel();
        outgoing.animate().cancel();
        incoming.setVisibility(View.VISIBLE);
        incoming.setAlpha(0f);
        incoming.setTranslationY(Ui.dp(this, 10));
        incoming.animate().alpha(1f).translationY(0)
                .setDuration(170).start();
        outgoing.animate().alpha(0f)
                .translationY(-Ui.dp(this, 6))
                .setDuration(140)
                .withEndAction(() -> {
                    outgoing.setVisibility(View.GONE);
                    outgoing.setAlpha(1f);
                    outgoing.setTranslationY(0);
                }).start();
    }

    // ------------------------------------------------------------ toolbar

    private void loadToolbarTools() {
        toolbarTools.clear();
        String saved = prefs.getString("toolbar_tools", DEFAULT_TOOLS);
        if (saved != null && !saved.isEmpty()) {
            toolbarTools.addAll(Arrays.asList(saved.split(",")));
        }
    }

    private void saveToolbarTools() {
        StringBuilder out = new StringBuilder();
        for (String[] tool : TOOLS) {
            if (toolbarTools.contains(tool[0])) {
                if (out.length() > 0) out.append(',');
                out.append(tool[0]);
            }
        }
        prefs.edit().putString("toolbar_tools", out.toString()).apply();
    }

    private void rebuildToolbar() {
        if (toolbarRow == null) return;
        toolbarRow.removeAllViews();
        toolbarRow.setMinimumWidth(getResources()
                .getDisplayMetrics().widthPixels - Ui.dp(this, 20));
        // Top-left expand button (always): opens the 4x2 panel.
        toolbarRow.addView(circleButton("⌃", () -> { panelPage = 0; switchMode(MODE_PANEL); }));
        for (String[] tool : TOOLS) {
            if (!toolbarTools.contains(tool[0])) continue;
            String id = tool[0];
            String glyph = listening && id.equals("voice")
                    ? "■" : tool[1];
            toolbarRow.addView(circleButton(glyph,
                    () -> onTool(id)));
        }
        View spacer = new View(this);
        toolbarRow.addView(spacer, new LinearLayout.LayoutParams(
                0, 1, 1f));
        // Collapse keyboard (always, far right).
        toolbarRow.addView(circleButton("⌄",
                () -> requestHideSelf(0)));
    }

    private void onTool(String id) {
        switch (id) {
            case "yang":
                openYang();
                break;
            case "voice":
                toggleVoice();
                break;
            case "emoji":
                switchMode(MODE_EMOJI);
                break;
            case "clip":
                switchMode(MODE_CLIP);
                break;
            case "phrase":
                switchMode(MODE_PHRASE);
                break;
            case "hand":
                switchMode(MODE_HAND);
                break;
            case "kbselect":
                switchMode(MODE_KB_SELECT);
                break;
            case "num":
                switchMode(MODE_NUM);
                break;
            case "settings":
                switchMode(MODE_SETTINGS);
                break;
            default:
                break;
        }
    }

    private TextView circleButton(String glyph, Runnable action) {
        TextView button = new TextView(this);
        button.setText(glyph);
        button.setTextSize(glyph.length() > 1 ? 13 : 18);
        button.setTextColor(inkColor());
        button.setGravity(Gravity.CENTER);
        int size = Ui.dp(this, 42);
        LinearLayout.LayoutParams params =
                new LinearLayout.LayoutParams(size, size);
        params.setMargins(Ui.dp(this, 4), Ui.dp(this, 4),
                Ui.dp(this, 4), Ui.dp(this, 4));
        button.setLayoutParams(params);
        button.setBackground(keyBg(KEY_WHITE, 999));
        addRipple(button, 999);
        button.setElevation(Ui.dp(this, 1));
        button.setClickable(true);
        button.setFocusable(false);
        button.setOnClickListener(v -> action.run());
        attachPressFeedback(button, KEY_WHITE, 999);
        return button;
    }

    private void switchMode(int newMode) {
        candidateExpanded = false;
        mode = newMode;
        if (!listening) statusText = "";
        refreshAll();
    }

    /** Back to the letter keyboard for the chosen kb type. */
    private void backToKeyboard() {
        switchMode(kbType == KB_EN ? MODE_EN : MODE_PINYIN);
    }

    private void openYang() {
        try {
            Intent intent = new Intent(this, MainActivity.class);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            startActivity(intent);
        } catch (Throwable ignored) {
        }
    }

    // ------------------------------------------------------------ body dispatch

    private void rebuildBody() {
        if (body == null) return;
        body.removeAllViews();
        if (candidateExpanded && hasBuffer()) {
            body.addView(expandedCandidateGrid());
            animateBodyIn();
            return;
        }
        switch (mode) {
            case MODE_NUM:
                body.addView(numberPad());
                break;
            case MODE_EMOJI:
                body.addView(emojiPad());
                break;
            case MODE_CLIP:
                body.addView(clipboardPad());
                break;
            case MODE_PHRASE:
                body.addView(phrasePad());
                break;
            case MODE_HAND:
                body.addView(handPad());
                break;
            case MODE_SETTINGS:
                body.addView(settingsPad());
                break;
            case MODE_PANEL:
                body.addView(functionPanel());
                break;
            case MODE_KB_SELECT:
                body.addView(kbSelectPanel());
                break;
            case MODE_TOOLBAR_CUSTOM:
                body.addView(toolbarCustomPanel());
                break;
            case MODE_EN:
                body.addView(qwertyPad(true));
                break;
            default:
                body.addView(kbType == KB_T9
                        ? t9Pad() : qwertyPad(false));
                break;
        }
        animateBodyIn();
    }

    /** Panels slide/fade in; same-mode rebuilds (height
     *  adjust, shift toggle) stay still. */
    private void animateBodyIn() {
        boolean changed = mode != lastBodyMode
                || candidateExpanded != lastExpanded;
        lastBodyMode = mode;
        lastExpanded = candidateExpanded;
        if (!changed || body == null) return;
        body.animate().cancel();
        body.setAlpha(0f);
        body.setTranslationY(Ui.dp(this, 14));
        body.animate().alpha(1f).translationY(0)
                .setDuration(180).start();
    }

    /** Expanded candidate grid (tap ⌄ in the candidate
     *  bar): all candidates wrapped, first highlighted,
     *  picking one consumes only its segment and the grid
     *  stays open while a remainder is still composing. */
    private View expandedCandidateGrid() {
        LinearLayout pad = new LinearLayout(this);
        pad.setOrientation(LinearLayout.VERTICAL);
        LinearLayout header = keyRow();
        header.addView(key("收起 ⌃", 1.2f, KEY_GREY, () -> {
            candidateExpanded = false;
            rebuildBody();
            updateCandidates();
        }));
        header.addView(key(composing.length() > 0
                        ? ImeEngine.segmentDisplay(
                                composing.toString(), false,
                                learning())
                        : ImeEngine.segmentDisplay(
                                t9Digits.toString(), true,
                                learning(), t9Filter),
                2.6f, KEY_WHITE, () -> {
                }));
        header.addView(deleteKey(1.2f, KEY_GREY));
        pad.addView(header);
        ScrollView scroll = new ScrollView(this);
        scroll.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                Ui.dp(this, keyHeightDp() * 3 + 12)));
        LinearLayout grid = new LinearLayout(this);
        grid.setOrientation(LinearLayout.VERTICAL);
        List<ImeEngine.Candidate> candidates =
                currentCandidates();
        int screenW = getResources().getDisplayMetrics()
                .widthPixels - Ui.dp(this, 16);
        LinearLayout row = keyRow();
        int rowWidth = 0;
        for (int i = 0; i < candidates.size(); i++) {
            ImeEngine.Candidate candidate = candidates.get(i);
            int chipWidth = Ui.dp(this,
                    30 + candidate.text.length() * 19);
            if (rowWidth > 0 && rowWidth + chipWidth > screenW) {
                grid.addView(row);
                row = keyRow();
                rowWidth = 0;
            }
            rowWidth += chipWidth;
            TextView chip = candidateChip(candidate.text + (candidate.corrected ? "✎" : ""),
                    i == 0, () -> commitCandidate(candidate));
            LinearLayout.LayoutParams params =
                    new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            Ui.dp(this, 46));
            params.setMargins(Ui.dp(this, 3), Ui.dp(this, 3),
                    Ui.dp(this, 3), Ui.dp(this, 3));
            chip.setLayoutParams(params);
            row.addView(chip);
        }
        grid.addView(row);
        scroll.addView(grid);
        pad.addView(scroll);
        return pad;
    }

    private int keyHeightDp() {
        return Math.round(54 * heightScale);
    }

    private LinearLayout keyRow() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER);
        return row;
    }

    private TextView key(CharSequence label, float weight,
                         int style, Runnable action) {
        TextView key = new TextView(this);
        key.setText(label);
        key.setTextSize(label.length() > 3 ? 14 : 18);
        key.setTextColor(inkColor());
        key.setGravity(Gravity.CENTER);
        key.setBackground(keyBg(style, 10));
        addRipple(key, 10);
        key.setElevation(Ui.dp(this, 1));
        key.setClickable(true);
        key.setFocusable(false);
        key.setOnClickListener(v -> action.run());
        attachPressFeedback(key, style, 10);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                0, Ui.dp(this, keyHeightDp()), weight);
        int margin = Ui.dp(this, 3);
        params.setMargins(margin, margin, margin, margin);
        key.setLayoutParams(params);
        return key;
    }

    /** T9 letter-group key: big letters, small digit top-right. */
    private TextView t9Key(String letters, char digit) {
        SpannableString label = new SpannableString(
                letters + " " + digit);
        label.setSpan(new RelativeSizeSpan(0.55f),
                letters.length() + 1, label.length(),
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        TextView key = key(label, 1.5f, KEY_WHITE,
                () -> onT9Digit(digit));
        key.setTextSize(19);
        key.setTypeface(Typeface.create("sans-serif-medium",
                Typeface.NORMAL));
        // Long press commits the digit itself.
        key.setOnLongClickListener(v -> {
            haptic(v);
            if (hasBuffer()) commitFirstCandidate();
            commit(String.valueOf(digit));
            return true;
        });
        return key;
    }

    /** Delete: tap deletes one unit; long-press repeats
     *  with acceleration (420ms delay, then 110ms -> 38ms
     *  interval). Replaces the old long-press-clears-all,
     *  which destroyed whole compositions by accident. */
    private TextView deleteKey(float weight, int style) {
        TextView key = key("⌫", weight, style, this::onDelete);
        final int[] interval = {110};
        final int[] repeats = {0};
        final Runnable[] repeat = new Runnable[1];
        repeat[0] = () -> {
            onDelete();
            repeats[0]++;
            if (repeats[0] % 3 == 0) haptic(key);
            interval[0] = Math.max(38,
                    (int) (interval[0] * 0.82f));
            handler.postDelayed(repeat[0], interval[0]);
        };
        key.setOnTouchListener((v, event) -> {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    pressVisual(v, style, 10, true);
                    haptic(v);
                    interval[0] = 110;
                    repeats[0] = 0;
                    onDelete();
                    handler.postDelayed(repeat[0], 420);
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    handler.removeCallbacks(repeat[0]);
                    pressVisual(v, style, 10, false);
                    return true;
                default:
                    return true;
            }
        });
        return key;
    }

    /**
     * Space key with mic: short press = space / first
     * candidate; long press (350ms) starts voice recording,
     * releasing stops and the result commits (WeChat style);
     * horizontal slide moves the text cursor (one step per
     * 24dp, haptic tick per step) when not composing.
     */
    private TextView spaceKey(float weight) {
        TextView key = key("🎙 空格", weight, KEY_WHITE, () -> {
        });
        key.setTextSize(15);
        final boolean[] longFired = {false};
        final boolean[] sliding = {false};
        final float[] downX = {0};
        final int[] lastSteps = {0};
        final Runnable longPress = () -> {
            longFired[0] = true;
            spaceVoiceActive = true;
            haptic(key);
            startVoice();
        };
        key.setOnTouchListener((v, event) -> {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    longFired[0] = false;
                    sliding[0] = false;
                    downX[0] = event.getX();
                    lastSteps[0] = 0;
                    pressVisual(v, KEY_WHITE, 10, true);
                    haptic(v);
                    handler.postDelayed(longPress, 350);
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    float dx = event.getX() - downX[0];
                    int stepPx = Ui.dp(this, 24);
                    if (!longFired[0]
                            && Math.abs(dx) > stepPx) {
                        handler.removeCallbacks(longPress);
                        if (!hasBuffer()) sliding[0] = true;
                    }
                    if (sliding[0]) {
                        int steps = (int) (dx / stepPx);
                        while (steps != lastSteps[0]) {
                            int dir = steps > lastSteps[0]
                                    ? 1 : -1;
                            moveCursor(dir);
                            haptic(v);
                            lastSteps[0] += dir;
                        }
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP:
                    handler.removeCallbacks(longPress);
                    pressVisual(v, KEY_WHITE, 10, false);
                    if (longFired[0]) {
                        spaceVoiceActive = false;
                        stopVoice(true);
                    } else if (!sliding[0]) {
                        onSpace();
                    }
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    handler.removeCallbacks(longPress);
                    pressVisual(v, KEY_WHITE, 10, false);
                    if (longFired[0]) {
                        spaceVoiceActive = false;
                        stopVoice(true);
                    }
                    return true;
                default:
                    return true;
            }
        });
        return key;
    }

    private void moveCursor(int dir) {
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) return;
        int code = dir > 0 ? KeyEvent.KEYCODE_DPAD_RIGHT
                : KeyEvent.KEYCODE_DPAD_LEFT;
        ic.sendKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, code));
        ic.sendKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, code));
        currentWord.setLength(0);
    }

    // ------------------------------------------------------------ T9 pad

    private View t9Pad() {
        LinearLayout pad = new LinearLayout(this);
        pad.setOrientation(LinearLayout.VERTICAL);
        String[] leftPunct = {",", "。", "?", "!"};
        String[][] groups = {
                {"@#", "ABC", "DEF"},
                {"GHI", "JKL", "MNO"},
                {"PQRS", "TUV", "WXYZ"},
        };
        char[][] digits = {
                {'1', '2', '3'},
                {'4', '5', '6'},
                {'7', '8', '9'},
        };
        for (int r = 0; r < 3; r++) {
            LinearLayout row = keyRow();
            String punct = leftPunct[r];
            row.addView(key(punct, 0.9f, KEY_GREY,
                    () -> onPunctuation(punct.equals(",")
                            ? "，" : punct)));
            for (int c = 0; c < 3; c++) {
                row.addView(t9Key(groups[r][c], digits[r][c]));
            }
            if (r == 0) {
                row.addView(deleteKey(0.9f, KEY_GREY));
            } else if (r == 1) {
                // 重输: clear the current composition.
                row.addView(key("重输", 0.9f, KEY_GREY, () -> {
                    clearBuffers();
                    statusText = "";
                    updateCandidates();
                }));
            } else {
                row.addView(key("☺", 0.9f, KEY_GREY,
                        () -> switchMode(MODE_EMOJI)));
            }
            pad.addView(row);
        }
        LinearLayout bottom = keyRow();
        bottom.addView(key("符号", 0.9f, KEY_GREY,
                () -> switchMode(MODE_NUM)));
        bottom.addView(key("123", 1.5f, KEY_WHITE,
                () -> switchMode(MODE_NUM)));
        bottom.addView(spaceKey(3.0f));
        bottom.addView(key("中/英", 1.0f, KEY_WHITE,
                () -> switchMode(MODE_EN)));
        bottom.addView(key("换行", 0.9f, KEY_GREY, this::onEnter));
        pad.addView(bottom);
        return pad;
    }

    private void onT9Digit(char digit) {
        if (digit == '1') {
            // @# key: punctuation, commits first candidate first.
            onPunctuation("，");
            return;
        }
        t9Digits.append(digit);
        t9Filter = "";
        statusText = "";
        updateCandidates();
    }

    // ------------------------------------------------------------ 26-key pad

    private View qwertyPad(boolean english) {
        LinearLayout pad = new LinearLayout(this);
        pad.setOrientation(LinearLayout.VERTICAL);
        String[] rows = {"qwertyuiop", "asdfghjkl", "zxcvbnm"};
        for (int r = 0; r < rows.length; r++) {
            LinearLayout row = keyRow();
            if (r == 1) row.addView(spacer(0.5f));
            if (r == 2) {
                row.addView(key(shift || caps ? "⇪" : "⇧", 1.5f,
                        shift || caps ? KEY_ACCENT : KEY_GREY,
                        this::toggleShift));
            }
            for (int i = 0; i < rows[r].length(); i++) {
                char c = rows[r].charAt(i);
                row.addView(letterKey(c));
            }
            if (r == 1) row.addView(spacer(0.5f));
            if (r == 2) row.addView(deleteKey(1.5f, KEY_GREY));
            pad.addView(row);
        }
        LinearLayout bottom = keyRow();
        bottom.addView(key("符号", 1.2f, KEY_GREY,
                () -> switchMode(MODE_NUM)));
        bottom.addView(key("123", 1.2f, KEY_WHITE,
                () -> switchMode(MODE_NUM)));
        bottom.addView(key(english ? "," : "，", 1f, KEY_WHITE,
                () -> onPunctuation(english ? "," : "，")));
        bottom.addView(spaceKey(3.6f));
        bottom.addView(key(english ? "." : "。", 1f, KEY_WHITE,
                () -> onPunctuation(english ? "." : "。")));
        bottom.addView(key(english ? "中" : "中/英", 1.2f,
                KEY_WHITE, () -> {
                    if (english) {
                        backToKeyboard();
                    } else {
                        switchMode(MODE_EN);
                    }
                }));
        bottom.addView(key("换行", 1.4f, KEY_GREY, this::onEnter));
        pad.addView(bottom);
        return pad;
    }

    /** Swipe-up / long-press symbol for each 26-key letter
     *  (top row digits, home row punctuation). */
    private static final String LETTER_SYMBOLS =
            "q1 w2 e3 r4 t5 y6 u7 i8 o9 p0 "
            + "a@ s# d￥ f% g& h* j- k+ l= "
            + "z( x) c[ v] b{ n} m<";

    private String symbolFor(char c) {
        for (String pair : LETTER_SYMBOLS.split(" ")) {
            if (pair.charAt(0) == c) return pair.substring(1);
        }
        return "";
    }

    /** 26-key letter: tap = letter, swipe up or long-press
     *  (450ms) = the small symbol hinted on the key. */
    private TextView letterKey(char c) {
        String symbol = symbolFor(c);
        String label = (shift || caps)
                ? String.valueOf(Character.toUpperCase(c))
                : String.valueOf(c);
        SpannableString text = new SpannableString(
                label + symbol);
        text.setSpan(new RelativeSizeSpan(0.55f),
                label.length(), text.length(),
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        text.setSpan(new ForegroundColorSpan(mutedColor()),
                label.length(), text.length(),
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        TextView key = key(text, 1f, KEY_WHITE, () -> {
        });
        final boolean[] fired = {false};
        final float[] downY = {0};
        final Runnable longPress = () -> {
            fired[0] = true;
            haptic(key);
            commitSymbol(symbol);
        };
        key.setOnTouchListener((v, event) -> {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    fired[0] = false;
                    downY[0] = event.getY();
                    pressVisual(v, KEY_WHITE, 10, true);
                    haptic(v);
                    handler.postDelayed(longPress, 450);
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (!fired[0] && downY[0] - event.getY()
                            > Ui.dp(this, 26)) {
                        fired[0] = true;
                        handler.removeCallbacks(longPress);
                        haptic(v);
                        commitSymbol(symbol);
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                    handler.removeCallbacks(longPress);
                    pressVisual(v, KEY_WHITE, 10, false);
                    if (!fired[0]) onLetter(c);
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    handler.removeCallbacks(longPress);
                    pressVisual(v, KEY_WHITE, 10, false);
                    return true;
                default:
                    return true;
            }
        });
        return key;
    }

    private void commitSymbol(String symbol) {
        if (symbol == null || symbol.isEmpty()) return;
        if (hasBuffer()) commitFirstCandidate();
        commit(symbol);
        currentWord.setLength(0);
        updateCandidates();
    }

    private View spacer(float weight) {
        View view = new View(this);
        view.setLayoutParams(new LinearLayout.LayoutParams(
                0, Ui.dp(this, keyHeightDp()), weight));
        return view;
    }

    private void toggleShift() {
        if (caps) {
            caps = false;
            shift = false;
        } else if (shift) {
            caps = true;
            shift = false;
        } else {
            shift = true;
        }
        rebuildBody();
    }

    // ------------------------------------------------------------ function panel (图1)

    /**
     * 工具面板两页。6.3 只有一页且无任何翻页手势，所以
     * 左右滑不动。6.4: PagerLayout 在父层拦截横滑
     * （子卡片 clickable 会吃掉触摸，普通 OnTouchListener
     * 收不到），页点可点，左右边缘 ‹ › 点按兜底。
     */
    private View functionPanel() {
        LinearLayout pad = new LinearLayout(this);
        pad.setOrientation(LinearLayout.VERTICAL);
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.addView(circleButton("⌃", this::backToKeyboard));
        View fill = new View(this);
        top.addView(fill, new LinearLayout.LayoutParams(
                0, 1, 1f));
        TextView adjust = new TextView(this);
        adjust.setText("＋  调节");
        adjust.setTextSize(15);
        adjust.setTextColor(inkColor());
        adjust.setGravity(Gravity.CENTER);
        adjust.setPadding(Ui.dp(this, 18), Ui.dp(this, 10),
                Ui.dp(this, 18), Ui.dp(this, 10));
        adjust.setBackground(keyBg(KEY_WHITE, 999));
        adjust.setElevation(Ui.dp(this, 1));
        adjust.setClickable(true);
        adjust.setFocusable(false);
        adjust.setOnClickListener(v -> switchMode(MODE_SETTINGS));
        top.addView(adjust);
        pad.addView(top);

        String[][][] pages = {
                {{"🎙", "语音"}, {"☺", "表情"},
                 {"⌨", "键盘选择"}, {"▦", "定制工具栏"},
                 {"▤", "剪贴板"}, {"≡", "常用语"},
                 {"✎", "手写找字"}, {"123", "数字符号"}},
                {{"⚙", "设置"}, {"⧉", "复制诊断"},
                 {"⇄", "切换输入法"}, {"🎙", "麦克风权限"},
                 {"Y", "打开 YANG"}, {"＋", "高度＋"},
                 {"－", "高度－"}, {"⌨", "返回键盘"}},
        };
        Runnable[][] actions = {
                {() -> { backToKeyboard(); startVoice(); },
                 () -> switchMode(MODE_EMOJI),
                 () -> switchMode(MODE_KB_SELECT),
                 () -> switchMode(MODE_TOOLBAR_CUSTOM),
                 () -> switchMode(MODE_CLIP),
                 () -> switchMode(MODE_PHRASE),
                 () -> switchMode(MODE_HAND),
                 () -> switchMode(MODE_NUM)},
                {() -> switchMode(MODE_SETTINGS),
                 this::copyDiagnostics,
                 () -> {
                     InputMethodManager imm = (InputMethodManager)
                             getSystemService(INPUT_METHOD_SERVICE);
                     if (imm != null) imm.showInputMethodPicker();
                 },
                 this::openAppSettings,
                 this::openYang,
                 () -> { adjustHeight(0.1f); },
                 () -> { adjustHeight(-0.1f); },
                 this::backToKeyboard},
        };
        int page = Math.max(0, Math.min(1, panelPage));
        PagerLayout pager = new PagerLayout(this);
        LinearLayout grid = new LinearLayout(this);
        grid.setOrientation(LinearLayout.VERTICAL);
        for (int r = 0; r < 2; r++) {
            LinearLayout row = keyRow();
            for (int c = 0; c < 4; c++) {
                int index = r * 4 + c;
                row.addView(functionCard(pages[page][index][0],
                        pages[page][index][1],
                        actions[page][index]));
            }
            grid.addView(row);
        }
        pager.addView(grid, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        // 边缘点按兜底
        pager.addView(edgeButton("‹", page > 0,
                () -> flipPanelPage(page - 1)),
                edgeParams(Gravity.START));
        pager.addView(edgeButton("›", page < 1,
                () -> flipPanelPage(page + 1)),
                edgeParams(Gravity.END));
        pad.addView(pager);
        // 页点（可点）
        LinearLayout dots = new LinearLayout(this);
        dots.setOrientation(LinearLayout.HORIZONTAL);
        dots.setGravity(Gravity.CENTER);
        for (int i = 0; i < 2; i++) {
            int target = i;
            TextView dot = new TextView(this);
            dot.setText(i == page ? "●" : "○");
            dot.setTextSize(11);
            dot.setTextColor(i == page ? inkColor()
                    : mutedColor());
            dot.setGravity(Gravity.CENTER);
            dot.setPadding(Ui.dp(this, 14), Ui.dp(this, 4),
                    Ui.dp(this, 14), Ui.dp(this, 6));
            dot.setClickable(true);
            dot.setFocusable(false);
            dot.setOnClickListener(v -> flipPanelPage(target));
            dots.addView(dot);
        }
        pad.addView(dots);
        return pad;
    }

    private FrameLayout.LayoutParams edgeParams(int gravity) {
        FrameLayout.LayoutParams params =
                new FrameLayout.LayoutParams(Ui.dp(this, 26),
                        ViewGroup.LayoutParams.MATCH_PARENT);
        params.gravity = gravity;
        return params;
    }

    private TextView edgeButton(String glyph, boolean enabled,
                                Runnable action) {
        TextView button = new TextView(this);
        button.setText(glyph);
        button.setTextSize(22);
        button.setTextColor(enabled ? mutedColor()
                : Ui.withAlpha(mutedColor(), 0x44));
        button.setGravity(Gravity.CENTER);
        button.setClickable(enabled);
        button.setFocusable(false);
        if (enabled) {
            button.setOnClickListener(v -> action.run());
        }
        return button;
    }

    private void flipPanelPage(int target) {
        int clamped = Math.max(0, Math.min(1, target));
        if (clamped == panelPage) return;
        int dir = clamped > panelPage ? 1 : -1;
        panelPage = clamped;
        ImeAi.diagPanelFlips++;
        rebuildBody();
        if (body != null) {
            body.setTranslationX(dir * Ui.dp(this, 48));
            body.setAlpha(0.35f);
            body.animate().translationX(0).alpha(1f)
                    .setDuration(190).start();
        }
    }

    /** 父层拦截横滑翻页；纵向/点击放行给卡片。 */
    private class PagerLayout extends FrameLayout {
        private float downX;
        private float downY;
        private boolean intercepted;

        PagerLayout(Context context) {
            super(context);
        }

        @Override
        public boolean onInterceptTouchEvent(MotionEvent event) {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downX = event.getX();
                    downY = event.getY();
                    intercepted = false;
                    return false;
                case MotionEvent.ACTION_MOVE:
                    float dx = event.getX() - downX;
                    float dy = event.getY() - downY;
                    if (!intercepted
                            && Math.abs(dx) > Ui.dp(getContext(), 24)
                            && Math.abs(dx) > Math.abs(dy) * 1.4f) {
                        intercepted = true;
                        return true;
                    }
                    return intercepted;
                default:
                    return false;
            }
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            if (event.getActionMasked()
                    == MotionEvent.ACTION_UP && intercepted) {
                float dx = event.getX() - downX;
                intercepted = false;
                if (dx < -Ui.dp(getContext(), 36)) {
                    flipPanelPage(panelPage + 1);
                } else if (dx > Ui.dp(getContext(), 36)) {
                    flipPanelPage(panelPage - 1);
                }
                return true;
            }
            if (event.getActionMasked()
                    == MotionEvent.ACTION_CANCEL) {
                intercepted = false;
            }
            return true;
        }
    }

    private void copyDiagnostics() {
        try {
            if (clipboard != null) {
                clipboard.setPrimaryClip(ClipData.newPlainText(
                        "yang-ime", ImeAi.diagnostics()
                                + " 版本=6.4 键盘=" + kbType
                                + " 模式=" + mode
                                + " 面板页=" + panelPage));
            }
            statusText = "诊断已复制";
            toast("诊断已复制");
        } catch (Throwable e) {
            statusText = "复制诊断失败";
            toast("复制诊断失败");
        }
        updateCandidates();
    }

    private View functionCard(String icon, String label,
                              Runnable action) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER);
        card.setBackground(keyBg(KEY_WHITE, 16));
        addRipple(card, 16);
        card.setElevation(Ui.dp(this, 1));
        card.setClickable(true);
        card.setFocusable(false);
        card.setOnClickListener(v -> action.run());
        attachPressFeedback(card, KEY_WHITE, 16);
        TextView iconView = new TextView(this);
        iconView.setText(icon);
        iconView.setTextSize(26);
        iconView.setTextColor(inkColor());
        iconView.setGravity(Gravity.CENTER);
        card.addView(iconView);
        TextView labelView = new TextView(this);
        labelView.setText(label);
        labelView.setTextSize(13);
        labelView.setTextColor(inkColor());
        labelView.setGravity(Gravity.CENTER);
        labelView.setPadding(0, Ui.dp(this, 4), 0, 0);
        card.addView(labelView);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                0, Ui.dp(this, Math.round(88 * heightScale)), 1f);
        int margin = Ui.dp(this, 5);
        params.setMargins(margin, margin, margin, margin);
        card.setLayoutParams(params);
        return card;
    }

    // ------------------------------------------------------------ keyboard select / toolbar custom

    private View panelHeader(String title) {
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.addView(circleButton("⌃", this::backToKeyboard));
        TextView titleView = new TextView(this);
        titleView.setText(title);
        titleView.setTextSize(16);
        titleView.setTextColor(inkColor());
        titleView.setPadding(Ui.dp(this, 8), 0, 0, 0);
        top.addView(titleView);
        return top;
    }

    private View kbSelectPanel() {
        LinearLayout pad = new LinearLayout(this);
        pad.setOrientation(LinearLayout.VERTICAL);
        pad.addView(panelHeader("键盘选择"));
        String[] options = {"九宫格", "26键", "英文"};
        for (int i = 0; i < options.length; i++) {
            int type = i;
            LinearLayout row = keyRow();
            row.addView(key((kbType == type ? "● " : "○ ")
                            + options[i],
                    1f, kbType == type ? KEY_ACCENT : KEY_WHITE,
                    () -> {
                        kbType = type;
                        prefs.edit().putInt("kb_type", kbType)
                                .apply();
                        clearBuffers();
                        backToKeyboard();
                    }));
            pad.addView(row);
        }
        return pad;
    }

    private View toolbarCustomPanel() {
        LinearLayout pad = new LinearLayout(this);
        pad.setOrientation(LinearLayout.VERTICAL);
        pad.addView(panelHeader("定制工具栏"));
        ScrollView scroll = new ScrollView(this);
        scroll.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                Ui.dp(this, keyHeightDp() * 4)));
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        for (String[] tool : TOOLS) {
            String id = tool[0];
            boolean on = toolbarTools.contains(id);
            LinearLayout row = keyRow();
            row.addView(key((on ? "✓ " : "○ ") + tool[1]
                            + "  " + tool[2],
                    1f, on ? KEY_ACCENT : KEY_WHITE, () -> {
                        if (toolbarTools.contains(id)) {
                            toolbarTools.remove(id);
                        } else {
                            toolbarTools.add(id);
                        }
                        saveToolbarTools();
                        rebuildToolbar();
                        rebuildBody();
                    }));
            list.addView(row);
        }
        scroll.addView(list);
        pad.addView(scroll);
        return pad;
    }

    // ------------------------------------------------------------ other pads

    private View numberPad() {
        LinearLayout pad = new LinearLayout(this);
        pad.setOrientation(LinearLayout.VERTICAL);
        String[][] rows = {
                {"1", "2", "3", "4", "5", "6", "7", "8", "9", "0"},
                {"-", "/", ":", ";", "(", ")", "¥", "&", "@", "\""},
                {".", ",", "?", "!", "'", "、", "：", "；", "（", "）"},
        };
        for (String[] rowLabels : rows) {
            LinearLayout row = keyRow();
            for (String label : rowLabels) {
                row.addView(key(label, 1f, KEY_WHITE,
                        () -> commit(label)));
            }
            pad.addView(row);
        }
        LinearLayout bottom = keyRow();
        bottom.addView(key("返回", 1.4f, KEY_GREY,
                this::backToKeyboard));
        bottom.addView(spaceKey(3.4f));
        bottom.addView(deleteKey(1.4f, KEY_GREY));
        bottom.addView(key("换行", 1.4f, KEY_GREY, this::onEnter));
        pad.addView(bottom);
        return pad;
    }

    private View emojiPad() {
        ScrollView scroll = new ScrollView(this);
        scroll.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                Ui.dp(this, keyHeightDp() * 4 + 12)));
        LinearLayout pad = new LinearLayout(this);
        pad.setOrientation(LinearLayout.VERTICAL);
        for (int i = 0; i < ImeDictionary.EMOJI.length; i += 8) {
            LinearLayout row = keyRow();
            for (int j = i; j < Math.min(i + 8,
                    ImeDictionary.EMOJI.length); j++) {
                String emoji = ImeDictionary.EMOJI[j];
                row.addView(key(emoji, 1f, KEY_WHITE,
                        () -> commit(emoji)));
            }
            pad.addView(row);
        }
        LinearLayout bottom = keyRow();
        bottom.addView(key("返回", 1.6f, KEY_GREY,
                this::backToKeyboard));
        bottom.addView(deleteKey(1.6f, KEY_GREY));
        pad.addView(bottom);
        scroll.addView(pad);
        return scroll;
    }

    private View listPad(List<String> items, String emptyText,
                         boolean deletableCustom) {
        ScrollView scroll = new ScrollView(this);
        scroll.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                Ui.dp(this, keyHeightDp() * 3)));
        LinearLayout pad = new LinearLayout(this);
        pad.setOrientation(LinearLayout.VERTICAL);
        if (items.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText(emptyText);
            empty.setTextColor(mutedColor());
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(0, Ui.dp(this, 24), 0, Ui.dp(this, 24));
            pad.addView(empty);
        }
        for (String item : items) {
            TextView row = new TextView(this);
            row.setText(item);
            row.setTextSize(15);
            row.setTextColor(inkColor());
            row.setSingleLine(true);
            row.setEllipsize(android.text.TextUtils.TruncateAt.END);
            row.setPadding(Ui.dp(this, 14), Ui.dp(this, 12),
                    Ui.dp(this, 14), Ui.dp(this, 12));
            row.setBackground(keyBg(KEY_WHITE, 10));
            LinearLayout.LayoutParams params =
                    new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT);
            int margin = Ui.dp(this, 3);
            params.setMargins(margin, margin, margin, margin);
            row.setLayoutParams(params);
            row.setClickable(true);
            row.setFocusable(false);
            row.setOnClickListener(v -> commit(item));
            attachPressFeedback(row, KEY_WHITE, 10);
            if (deletableCustom) {
                row.setOnLongClickListener(v -> {
                    removeCustomPhrase(item);
                    rebuildBody();
                    return true;
                });
            }
            pad.addView(row);
        }
        scroll.addView(pad);
        return scroll;
    }

    private View clipboardPad() {
        LinearLayout pad = new LinearLayout(this);
        pad.setOrientation(LinearLayout.VERTICAL);
        LinearLayout actions = keyRow();
        actions.addView(key("返回", 1f, KEY_GREY,
                this::backToKeyboard));
        actions.addView(key("清空历史", 1.5f, KEY_WHITE, () -> {
            prefs.edit().remove("clip_history").apply();
            rebuildBody();
        }));
        actions.addView(key("存为常用语", 1.5f, KEY_WHITE, () -> {
            String current = currentClipboard();
            if (!current.isEmpty()) addCustomPhrase(current);
            statusText = current.isEmpty() ? "剪贴板为空" : "已存常用语";
            updateCandidates();
        }));
        pad.addView(actions);
        pad.addView(listPad(clipHistory(), "暂无剪贴板记录", false));
        return pad;
    }

    private View phrasePad() {
        LinearLayout pad = new LinearLayout(this);
        pad.setOrientation(LinearLayout.VERTICAL);
        LinearLayout actions = keyRow();
        actions.addView(key("返回", 1f, KEY_GREY,
                this::backToKeyboard));
        actions.addView(key("把剪贴板存为常用语", 2.5f, KEY_WHITE,
                () -> {
                    String current = currentClipboard();
                    if (!current.isEmpty()) addCustomPhrase(current);
                    statusText = current.isEmpty()
                            ? "剪贴板为空" : "已添加";
                    rebuildBody();
                    updateCandidates();
                }));
        pad.addView(actions);
        List<String> items = new ArrayList<>(customPhrases());
        for (String phrase : ImeDictionary.DEFAULT_PHRASES) {
            if (!items.contains(phrase)) items.add(phrase);
        }
        pad.addView(listPad(items, "暂无常用语（长按删除自加的）", true));
        return pad;
    }

    private View handPad() {
        LinearLayout pad = new LinearLayout(this);
        pad.setOrientation(LinearLayout.VERTICAL);
        handView = new HandView(this);
        handView.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                Ui.dp(this, Math.round(150 * heightScale))));
        handView.onStroke = this::updateCandidates;
        pad.addView(handView);
        HorizontalScrollView scroll = new HorizontalScrollView(this);
        scroll.setHorizontalScrollBarEnabled(false);
        LinearLayout chips = new LinearLayout(this);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        for (String component : ImeDictionary.COMPONENTS.keySet()) {
            TextView chip = new TextView(this);
            chip.setText(component);
            chip.setTextSize(15);
            chip.setTextColor(inkColor());
            chip.setGravity(Gravity.CENTER);
            chip.setPadding(Ui.dp(this, 12), Ui.dp(this, 7),
                    Ui.dp(this, 12), Ui.dp(this, 7));
            chip.setBackground(keyBg(component.equals(handComponent)
                    ? KEY_ACCENT : KEY_WHITE, 999));
            LinearLayout.LayoutParams params =
                    new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT);
            params.setMargins(Ui.dp(this, 2), Ui.dp(this, 2),
                    Ui.dp(this, 2), Ui.dp(this, 2));
            chip.setLayoutParams(params);
            chip.setClickable(true);
            chip.setFocusable(false);
            attachPressFeedback(chip, component.equals(handComponent)
                    ? KEY_ACCENT : KEY_WHITE, 999);
            chip.setOnClickListener(v -> {
                handComponent = component.equals(handComponent)
                        ? "" : component;
                rebuildBody();
                updateCandidates();
            });
            chips.addView(chip);
        }
        scroll.addView(chips);
        pad.addView(scroll);
        LinearLayout actions = keyRow();
        actions.addView(key("返回", 1.2f, KEY_GREY,
                this::backToKeyboard));
        actions.addView(key("清除", 1.2f, KEY_WHITE, () -> {
            if (handView != null) handView.clear();
            handComponent = "";
            rebuildBody();
            updateCandidates();
        }));
        actions.addView(deleteKey(1.2f, KEY_GREY));
        actions.addView(key("换行", 1.2f, KEY_GREY, this::onEnter));
        pad.addView(actions);
        return pad;
    }

    private View settingsPad() {
        LinearLayout pad = new LinearLayout(this);
        pad.setOrientation(LinearLayout.VERTICAL);
        LinearLayout height = keyRow();
        height.addView(key("高度 －", 1.5f, KEY_WHITE,
                () -> adjustHeight(-0.1f)));
        height.addView(key("高度 " + Math.round(heightScale * 100)
                + "%", 2f, KEY_ACCENT, () -> {
        }));
        height.addView(key("高度 ＋", 1.5f, KEY_WHITE,
                () -> adjustHeight(0.1f)));
        pad.addView(height);
        LinearLayout layouts = keyRow();
        layouts.addView(key("普通", 1f, layoutMode == LAYOUT_NORMAL
                ? KEY_ACCENT : KEY_WHITE,
                () -> setLayout(LAYOUT_NORMAL)));
        layouts.addView(key("单手左", 1f, layoutMode == LAYOUT_LEFT
                ? KEY_ACCENT : KEY_WHITE,
                () -> setLayout(LAYOUT_LEFT)));
        layouts.addView(key("单手右", 1f, layoutMode == LAYOUT_RIGHT
                ? KEY_ACCENT : KEY_WHITE,
                () -> setLayout(LAYOUT_RIGHT)));
        layouts.addView(key("悬浮", 1f, layoutMode == LAYOUT_FLOAT
                ? KEY_ACCENT : KEY_WHITE,
                () -> setLayout(LAYOUT_FLOAT)));
        pad.addView(layouts);
        LinearLayout floating = keyRow();
        floating.addView(key("悬浮上移", 1.5f, KEY_WHITE,
                () -> adjustFloat(16)));
        floating.addView(key("悬浮下移", 1.5f, KEY_WHITE,
                () -> adjustFloat(-16)));
        floating.addView(key("打开 YANG", 1.5f, KEY_ACCENT,
                this::openYang));
        pad.addView(floating);
        LinearLayout kb = keyRow();
        kb.addView(key("键盘选择", 1.5f, KEY_WHITE,
                () -> switchMode(MODE_KB_SELECT)));
        kb.addView(key("定制工具栏", 1.5f, KEY_WHITE,
                () -> switchMode(MODE_TOOLBAR_CUSTOM)));
        kb.addView(key("返回键盘", 1.5f, KEY_ACCENT,
                this::backToKeyboard));
        pad.addView(kb);
        LinearLayout system = keyRow();
        system.addView(key("输入法设置", 1.5f, KEY_WHITE, () -> {
            try {
                Intent intent = new Intent(
                        Settings.ACTION_INPUT_METHOD_SETTINGS);
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(intent);
            } catch (Throwable ignored) {
            }
        }));
        system.addView(key("切换输入法", 1.5f, KEY_WHITE, () -> {
            InputMethodManager imm = (InputMethodManager)
                    getSystemService(INPUT_METHOD_SERVICE);
            if (imm != null) imm.showInputMethodPicker();
        }));
        system.addView(key("麦克风权限", 1.5f, KEY_WHITE,
                this::openAppSettings));
        pad.addView(system);
        LinearLayout feel = keyRow();
        feel.addView(key("震动反馈 " + (hapticsEnabled
                        ? "开" : "关"), 1.5f,
                hapticsEnabled ? KEY_ACCENT : KEY_WHITE, () -> {
                    hapticsEnabled = !hapticsEnabled;
                    prefs.edit().putBoolean("haptics",
                            hapticsEnabled).apply();
                    rebuildBody();
                }));
        feel.addView(key("复制诊断", 1.5f, KEY_WHITE,
                this::copyDiagnostics));
        feel.addView(key("清除选词学习", 1.5f, KEY_WHITE, () -> {
            learned.clear();
            learningVersion++;
            prefs.edit().remove("ime_learned").apply();
            statusText = "选词学习已清除";
            updateCandidates();
        }));
        pad.addView(feel);
        pad.addView(voiceModelSection());
        ScrollView scroll = new ScrollView(this);
        scroll.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                Ui.dp(this, keyHeightDp() * 4)));
        scroll.addView(pad);
        return scroll;
    }

    private View voiceModelSection() {
        LinearLayout section = new LinearLayout(this);
        section.setOrientation(LinearLayout.VERTICAL);
        TextView header = new TextView(this);
        header.setText("离线语音模型");
        header.setTextSize(12);
        header.setTextColor(mutedColor());
        header.setPadding(Ui.dp(this, 6), Ui.dp(this, 10),
                Ui.dp(this, 6), Ui.dp(this, 2));
        section.addView(header);
        for (String id : VoiceModelManager.IDS) {
            VoiceModelManager.Spec spec =
                    VoiceModelManager.spec(id);
            boolean selected = id.equals(voiceModels.selectedId());
            LinearLayout title = keyRow();
            title.addView(key((selected ? "● " : "○ ")
                            + spec.title + " "
                            + voiceModels.stateText(id),
                    3f, selected ? KEY_ACCENT : KEY_WHITE,
                    () -> voiceModels.select(id)));
            section.addView(title);
            LinearLayout actions = keyRow();
            if (voiceModels.isBusy(id)) {
                actions.addView(key("取消", 1f, KEY_WHITE,
                        () -> voiceModels.cancel()));
            } else if (voiceModels.isReady(id)) {
                if (!selected) {
                    actions.addView(key("选用", 1f, KEY_ACCENT,
                            () -> voiceModels.select(id)));
                }
                actions.addView(key("校验", 1f, KEY_WHITE,
                        () -> voiceModels.verify(id)));
                actions.addView(key("删除", 1f, KEY_WHITE,
                        () -> voiceModels.delete(id)));
            } else {
                actions.addView(key("下载", 1f, KEY_ACCENT,
                        () -> voiceModels.download(id)));
            }
            section.addView(actions);
        }
        return section;
    }

    private void adjustHeight(float delta) {
        heightScale = Math.max(0.75f,
                Math.min(1.45f, heightScale + delta));
        prefs.edit().putFloat("height", heightScale).apply();
        rebuildBody();
    }

    private void setLayout(int value) {
        layoutMode = value;
        prefs.edit().putInt("layout", layoutMode).apply();
        statusText = layoutName();
        if (inner != null) {
            inner.setLayoutParams(innerParams());
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(baseColor());
            if (layoutMode == LAYOUT_FLOAT) {
                bg.setCornerRadius(Ui.dp(this, 24));
            }
            inner.setBackground(bg);
        }
        updateCandidates();
    }

    private void adjustFloat(int deltaDp) {
        floatBottomDp = Math.max(0,
                Math.min(320, floatBottomDp + deltaDp));
        if (layoutMode != LAYOUT_FLOAT) layoutMode = LAYOUT_FLOAT;
        prefs.edit().putInt("float_bottom", floatBottomDp)
                .putInt("layout", layoutMode).apply();
        setLayout(LAYOUT_FLOAT);
    }

    private String layoutName() {
        switch (layoutMode) {
            case LAYOUT_LEFT:
                return "单手·左";
            case LAYOUT_RIGHT:
                return "单手·右";
            case LAYOUT_FLOAT:
                return "悬浮键盘";
            default:
                return "普通布局";
        }
    }

    // ------------------------------------------------------------ input logic

    private void onLetter(char c) {
        if (mode == MODE_PINYIN) {
            composing.append(c);
            statusText = "";
            updateCandidates();
            return;
        }
        String text = (shift || caps)
                ? String.valueOf(Character.toUpperCase(c))
                : String.valueOf(c);
        commit(text);
        currentWord.append(c);
        if (shift && !caps) {
            shift = false;
            rebuildBody();
        }
        updateCandidates();
    }

    private void onPunctuation(String text) {
        if (hasBuffer()) commitFirstCandidate();
        commit(text);
        currentWord.setLength(0);
        updateCandidates();
    }

    private void onSpace() {
        if (hasBuffer()) {
            commitFirstCandidate();
            return;
        }
        commit(" ");
        currentWord.setLength(0);
        updateCandidates();
    }

    private void onEnter() {
        if (hasBuffer()) {
            commitFirstCandidate();
            return;
        }
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) {
            statusText = "当前输入框不可用";
            updateCandidates();
            return;
        }
        EditorInfo info = getCurrentInputEditorInfo();
        int action = info == null ? EditorInfo.IME_ACTION_NONE
                : info.imeOptions & EditorInfo.IME_MASK_ACTION;
        boolean done = false;
        if (action != EditorInfo.IME_ACTION_NONE
                && action != EditorInfo.IME_ACTION_UNSPECIFIED) {
            done = ic.performEditorAction(action);
        }
        if (!done) {
            ic.sendKeyEvent(new KeyEvent(
                    KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER));
            ic.sendKeyEvent(new KeyEvent(
                    KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER));
        }
        currentWord.setLength(0);
    }

    private void onDelete() {
        onDeleteInternal();
        if (candidateExpanded) {
            if (!hasBuffer()) candidateExpanded = false;
            rebuildBody();
            updateCandidates();
        }
    }

    private void onDeleteInternal() {
        if (t9Digits.length() > 0) {
            t9Digits.deleteCharAt(t9Digits.length() - 1);
            t9Filter = "";
            updateCandidates();
            return;
        }
        if (composing.length() > 0) {
            composing.deleteCharAt(composing.length() - 1);
            updateCandidates();
            return;
        }
        InputConnection ic = getCurrentInputConnection();
        boolean done = ic != null
                && ic.deleteSurroundingText(1, 0);
        if (!done && ic != null) {
            ic.sendKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN,
                    KeyEvent.KEYCODE_DEL));
            ic.sendKeyEvent(new KeyEvent(KeyEvent.ACTION_UP,
                    KeyEvent.KEYCODE_DEL));
        }
        if (currentWord.length() > 0) {
            currentWord.deleteCharAt(currentWord.length() - 1);
        }
        updateCandidates();
    }

    /** Engine candidates for the current buffer (cached:
     *  updateCandidates + expanded grid ask repeatedly). */
    private List<ImeEngine.Candidate> currentCandidates() {
        String key = t9Digits + "|" + composing + "|"
                + t9Filter + "|" + learningVersion;
        if (key.equals(candidateCacheKey)
                && candidateCache != null) {
            return candidateCache;
        }
        List<ImeEngine.Candidate> result;
        if (t9Digits.length() > 0) {
            result = ImeEngine.t9Candidates(
                    t9Digits.toString(), t9Filter, learning());
        } else if (composing.length() > 0) {
            result = ImeEngine.pinyinCandidates(
                    composing.toString(), learning());
        } else {
            result = new ArrayList<>();
        }
        candidateCacheKey = key;
        candidateCache = result;
        return result;
    }

    private void commitFirstCandidate() {
        List<ImeEngine.Candidate> candidates =
                currentCandidates();
        if (!candidates.isEmpty()) {
            commitCandidate(candidates.get(0));
        } else if (composing.length() > 0) {
            String raw = composing.toString();
            clearBuffers();
            commit(raw);
            updateCandidates();
        } else {
            clearBuffers();
            updateCandidates();
        }
    }

    /** Pick a candidate: commit it, learn it, and consume
     *  ONLY its segment — the remainder keeps composing and
     *  immediately produces fresh candidates. */
    private void commitCandidate(ImeEngine.Candidate candidate) {
        learnWord(candidate.text);
        if (t9Digits.length() > 0) {
            int consumed = Math.min(candidate.consumed,
                    t9Digits.length());
            t9Digits.delete(0, consumed);
            t9Filter = "";
        } else if (composing.length() > 0) {
            int consumed = Math.min(candidate.consumed,
                    composing.length());
            composing.delete(0, consumed);
        }
        commit(candidate.text);
        if (!hasBuffer()) {
            candidateExpanded = false;
            if (body != null && lastExpanded) rebuildBody();
        } else if (candidateExpanded) {
            rebuildBody();
        }
        updateCandidates();
    }

    /**
     * Commit text and verify it landed. Editors that refuse
     * commitText (return false / no connection) get hardware
     * key events for ASCII instead of silent failure.
     */
    private void commit(String text) {
        if (text == null || text.isEmpty()) return;
        InputConnection ic = getCurrentInputConnection();
        if (ic != null) {
            ic.beginBatchEdit();
            boolean ok = ic.commitText(text, 1);
            ic.endBatchEdit();
            if (ok) {
                noteCommitted(text);
                return;
            }
            if (sendAsKeyEvents(ic, text)) return;
            statusText = "当前输入框拒绝上屏";
            updateCandidates();
            return;
        }
        statusText = "当前输入框不可用";
        updateCandidates();
    }

    private boolean sendAsKeyEvents(InputConnection ic, String text) {
        boolean any = false;
        for (int i = 0; i < text.length(); i++) {
            int code = keyCodeFor(text.charAt(i));
            if (code == 0) continue;
            ic.sendKeyEvent(new KeyEvent(
                    KeyEvent.ACTION_DOWN, code));
            ic.sendKeyEvent(new KeyEvent(
                    KeyEvent.ACTION_UP, code));
            any = true;
        }
        return any;
    }

    private int keyCodeFor(char c) {
        if (c >= 'a' && c <= 'z') {
            return KeyEvent.KEYCODE_A + (c - 'a');
        }
        if (c >= 'A' && c <= 'Z') {
            return KeyEvent.KEYCODE_A + (c - 'A');
        }
        if (c >= '0' && c <= '9') {
            return KeyEvent.KEYCODE_0 + (c - '0');
        }
        switch (c) {
            case ' ':
                return KeyEvent.KEYCODE_SPACE;
            case ',':
                return KeyEvent.KEYCODE_COMMA;
            case '.':
                return KeyEvent.KEYCODE_PERIOD;
            case '-':
                return KeyEvent.KEYCODE_MINUS;
            case '/':
                return KeyEvent.KEYCODE_SLASH;
            case '@':
                return KeyEvent.KEYCODE_AT;
            case ';':
                return KeyEvent.KEYCODE_SEMICOLON;
            case '\'':
                return KeyEvent.KEYCODE_APOSTROPHE;
            case '\n':
                return KeyEvent.KEYCODE_ENTER;
            default:
                return 0;
        }
    }

    private void commitEnglish(String candidate) {
        InputConnection ic = getCurrentInputConnection();
        if (ic != null && currentWord.length() > 0) {
            ic.deleteSurroundingText(currentWord.length(), 0);
        }
        currentWord.setLength(0);
        commit(candidate + " ");
        updateCandidates();
    }

    private void updateCandidates() {
        if (candidateRow == null || statusView == null) return;
        candidateRow.removeAllViews();
        String status = statusText;
        if (t9Digits.length() > 0) {
            status = ImeEngine.segmentDisplay(
                    t9Digits.toString(), true, learning(),
                    t9Filter);
            // Spelling filter chips first.
            for (String spelling : ImeEngine.t9Spellings(
                    t9Digits.toString())) {
                candidateRow.addView(spellingChip(spelling));
            }
            List<ImeEngine.Candidate> candidates =
                    currentCandidates();
            for (int i = 0; i < candidates.size(); i++) {
                ImeEngine.Candidate candidate = candidates.get(i);
                candidateRow.addView(candidateChip(candidate.text + (candidate.corrected ? "✎" : ""),
                        i == 0,
                        () -> commitCandidate(candidate)));
            }
        } else if (composing.length() > 0) {
            status = ImeEngine.segmentDisplay(
                    composing.toString(), false, learning());
            List<ImeEngine.Candidate> candidates =
                    currentCandidates();
            for (int i = 0; i < candidates.size(); i++) {
                ImeEngine.Candidate candidate = candidates.get(i);
                candidateRow.addView(candidateChip(candidate.text + (candidate.corrected ? "✎" : ""),
                        i == 0,
                        () -> commitCandidate(candidate)));
            }
        } else if (mode == MODE_EN && currentWord.length() > 0) {
            status = currentWord.toString();
            List<String> candidates = ImeDictionary
                    .englishCandidates(currentWord.toString());
            if (candidates.isEmpty() && statusText.isEmpty()) {
                status = "";
            }
            for (int i = 0; i < candidates.size(); i++) {
                String candidate = candidates.get(i);
                candidateRow.addView(candidateChip(candidate,
                        i == 0, () -> commitEnglish(candidate)));
            }
            for (String fix : ImeAi.englishCorrections(
                    currentWord.toString())) {
                if (candidates.contains(fix)) continue;
                candidateRow.addView(candidateChip(fix + "✎",
                        false, () -> commitEnglish(fix)));
            }
        } else if (hasAssociation()) {
            status = "⌃ " + lastCommitted;
            for (String word : ImeAi.nextWords(lastCommitted)) {
                candidateRow.addView(candidateChip(word, false,
                        () -> {
                            ImeAi.diagAssociations++;
                            learnWord(word);
                            commit(word);
                            updateCandidates();
                        }));
            }
        } else if (mode == MODE_HAND) {
            int strokes = handView == null ? 0
                    : handView.strokeCount();
            status = strokes > 0 ? strokes + " 画"
                    + (handComponent.isEmpty()
                            ? "" : " · " + handComponent)
                    : handComponent.isEmpty()
                            ? "写字或选偏旁找字" : handComponent;
            List<String> candidates = ImeDictionary
                    .strokeCandidates(strokes, handComponent);
            for (int i = 0; i < candidates.size(); i++) {
                String candidate = candidates.get(i);
                candidateRow.addView(candidateChip(candidate,
                        i == 0, () -> {
                            commit(candidate);
                            if (handView != null) handView.clear();
                            handComponent = "";
                            rebuildBody();
                            updateCandidates();
                        }));
            }
        }
        statusView.setText(status);
        if (hasBuffer() && candidateScroll != null) {
            candidateScroll.scrollTo(0, 0);
        }
        updateChrome();
    }

    private TextView spellingChip(String spelling) {
        TextView chip = new TextView(this);
        chip.setText(spelling);
        chip.setTextSize(13);
        chip.setTextColor(spelling.equals(t9Filter)
                ? inkColor() : mutedColor());
        chip.setGravity(Gravity.CENTER);
        chip.setPadding(Ui.dp(this, 9), Ui.dp(this, 5),
                Ui.dp(this, 9), Ui.dp(this, 5));
        int style = spelling.equals(t9Filter)
                ? KEY_ACCENT : KEY_GREY;
        chip.setBackground(keyBg(style, 999));
        LinearLayout.LayoutParams params =
                new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
        params.setMargins(Ui.dp(this, 2), Ui.dp(this, 2),
                Ui.dp(this, 2), Ui.dp(this, 2));
        chip.setLayoutParams(params);
        chip.setClickable(true);
        chip.setFocusable(false);
        chip.setOnClickListener(v -> {
            t9Filter = spelling.equals(t9Filter) ? "" : spelling;
            updateCandidates();
        });
        attachPressFeedback(chip, style, 999);
        return chip;
    }

    /** Candidate chip; the first candidate is highlighted
     *  (accent + bold) because space picks it. Chips fade/
     *  rise in with a small stagger on every refresh. */
    private TextView candidateChip(String candidate,
                                   boolean first,
                                   Runnable action) {
        TextView chip = new TextView(this);
        chip.setText(candidate);
        chip.setTextSize(17);
        chip.setTextColor(inkColor());
        if (first) {
            chip.setTypeface(Typeface.create(
                    "sans-serif-medium", Typeface.BOLD));
        }
        chip.setGravity(Gravity.CENTER);
        chip.setPadding(Ui.dp(this, 12), Ui.dp(this, 6),
                Ui.dp(this, 12), Ui.dp(this, 6));
        int style = first ? KEY_ACCENT : KEY_WHITE;
        chip.setBackground(keyBg(style, 10));
        chip.setElevation(Ui.dp(this, 1));
        LinearLayout.LayoutParams params =
                new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
        params.setMargins(Ui.dp(this, 2), Ui.dp(this, 2),
                Ui.dp(this, 2), Ui.dp(this, 2));
        chip.setLayoutParams(params);
        chip.setClickable(true);
        chip.setFocusable(false);
        chip.setOnClickListener(v -> action.run());
        attachPressFeedback(chip, style, 10);
        chip.setAlpha(0f);
        chip.setTranslationY(Ui.dp(this, 6));
        chip.animate().alpha(1f).translationY(0)
                .setDuration(130).start();
        return chip;
    }

    // ------------------------------------------------------------ voice bar

    /**
     * 语音实时条（输入框上方）：partial 大字实时显示 +
     * 波形 + 一键修正/原文、标点、同音备选、重说、上屏。
     * 无长说明文字。
     */
    private LinearLayout buildVoiceBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.VERTICAL);
        bar.setBackground(keyBg(KEY_WHITE, 14));
        bar.setElevation(Ui.dp(this, 1));
        int pad = Ui.dp(this, 10);
        bar.setPadding(pad, Ui.dp(this, 8), pad, Ui.dp(this, 8));
        LinearLayout.LayoutParams barParams =
                new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
        barParams.setMargins(Ui.dp(this, 3), Ui.dp(this, 3),
                Ui.dp(this, 3), Ui.dp(this, 3));
        bar.setLayoutParams(barParams);
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        voiceTextView = new TextView(this);
        voiceTextView.setTextSize(19);
        voiceTextView.setTextColor(inkColor());
        voiceTextView.setMaxLines(3);
        voiceTextView.setEllipsize(
                android.text.TextUtils.TruncateAt.START);
        top.addView(voiceTextView, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        voiceWaveView = new WaveView(this);
        top.addView(voiceWaveView, new LinearLayout.LayoutParams(
                Ui.dp(this, 64), Ui.dp(this, 34)));
        bar.addView(top);
        HorizontalScrollView altScroll =
                new HorizontalScrollView(this);
        altScroll.setHorizontalScrollBarEnabled(false);
        voiceAltRow = new LinearLayout(this);
        voiceAltRow.setOrientation(LinearLayout.HORIZONTAL);
        altScroll.addView(voiceAltRow);
        bar.addView(altScroll);
        voiceActionRow = new LinearLayout(this);
        voiceActionRow.setOrientation(LinearLayout.HORIZONTAL);
        voiceActionRow.setGravity(Gravity.CENTER_VERTICAL);
        bar.addView(voiceActionRow);
        return bar;
    }

    private TextView voiceChip(String label, boolean accent,
                               Runnable action) {
        TextView chip = new TextView(this);
        chip.setText(label);
        chip.setTextSize(14);
        chip.setTextColor(accent ? 0xFF0B6B4A : inkColor());
        chip.setGravity(Gravity.CENTER);
        chip.setPadding(Ui.dp(this, 12), Ui.dp(this, 7),
                Ui.dp(this, 12), Ui.dp(this, 7));
        int style = accent ? KEY_ACCENT : KEY_GREY;
        chip.setBackground(keyBg(style, 999));
        LinearLayout.LayoutParams params =
                new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
        params.setMargins(Ui.dp(this, 3), Ui.dp(this, 4),
                Ui.dp(this, 3), Ui.dp(this, 2));
        chip.setLayoutParams(params);
        chip.setClickable(true);
        chip.setFocusable(false);
        chip.setOnClickListener(v -> action.run());
        attachPressFeedback(chip, style, 999);
        return chip;
    }

    private String voiceShownText() {
        return voiceShowRaw ? voiceRaw : voiceDraft;
    }

    private void refreshVoiceBar() {
        if (voiceTextView == null) return;
        String shown = voiceShownText();
        voiceTextView.setText(shown.isEmpty()
                ? (listening ? "请说话…" : "") : shown);
        if (voiceWaveView != null) {
            voiceWaveView.setVisibility(listening
                    ? View.VISIBLE : View.GONE);
        }
        voiceAltRow.removeAllViews();
        if (!voiceShowRaw && !voiceDraft.isEmpty()) {
            for (Map.Entry<Integer, String> e
                    : ImeAi.homophoneAlts(voiceDraft).entrySet()) {
                int pos = e.getKey();
                char from = voiceDraft.charAt(pos);
                for (int i = 0; i < e.getValue().length(); i++) {
                    char to = e.getValue().charAt(i);
                    voiceAltRow.addView(voiceChip(
                            from + "→" + to, false, () -> {
                                voiceDraft = voiceDraft.substring(0, pos)
                                        + to + voiceDraft.substring(pos + 1);
                                updateVoicePreview();
                                refreshVoiceBar();
                            }));
                }
            }
        }
        voiceActionRow.removeAllViews();
        voiceActionRow.addView(voiceChip(
                voiceShowRaw ? "修正版" : "原文", false, () -> {
                    voiceShowRaw = !voiceShowRaw;
                    updateVoicePreview();
                    refreshVoiceBar();
                }));
        voiceActionRow.addView(voiceChip("标点", false, () -> {
            String text = voiceDraft.replaceAll("[。？！，]$", "");
            String[] marks = {"。", "？", "！", "，"};
            String current = voiceDraft.length() > text.length()
                    ? voiceDraft.substring(text.length()) : "";
            int next = 0;
            for (int i = 0; i < marks.length; i++) {
                if (marks[i].equals(current)) next = (i + 1) % marks.length;
            }
            voiceDraft = text + marks[next];
            voiceShowRaw = false;
            updateVoicePreview();
            refreshVoiceBar();
        }));
        voiceActionRow.addView(voiceChip("重说", false, () -> {
            clearVoicePreview();
            voiceRaw = "";
            voiceDraft = "";
            voiceShowRaw = false;
            if (listening) {
                destroyRecognizer();
                listening = false;
            }
            startVoice();
        }));
        View spacer = new View(this);
        voiceActionRow.addView(spacer,
                new LinearLayout.LayoutParams(0, 1, 1f));
        if (listening) {
            voiceActionRow.addView(voiceChip("停止", false,
                    () -> stopVoice(false)));
        } else {
            voiceActionRow.addView(voiceChip("关闭", false, () -> {
                clearVoicePreview();
                voiceRaw = "";
                voiceDraft = "";
                updateCandidates();
            }));
        }
        voiceActionRow.addView(voiceChip("上屏", true,
                this::commitVoiceDraft));
    }

    private void updateVoicePreview() {
        InputConnection ic = getCurrentInputConnection();
        if (ic == null || hasBuffer()) return;
        try {
            if (ic.setComposingText(voiceShownText(), 1)) {
                voicePreview = true;
            }
        } catch (Throwable ignored) {
        }
    }

    private void commitVoiceDraft() {
        String text = voiceShownText();
        if (text == null || text.isEmpty()) {
            statusText = "没有可上屏的语音文字";
            updateCandidates();
            return;
        }
        if (listening) {
            voiceCommitOnResult = true;
            stopVoice(true);
            return;
        }
        boolean wasPreview = voicePreview;
        voicePreview = false;
        voiceRaw = "";
        voiceDraft = "";
        voiceShowRaw = false;
        if (hasBuffer()) clearBuffers();
        InputConnection ic = getCurrentInputConnection();
        boolean done = false;
        if (wasPreview && ic != null) {
            ic.beginBatchEdit();
            done = ic.commitText(text, 1);
            ic.endBatchEdit();
        }
        if (!done) {
            clearVoicePreview();
            commit(text);
        } else {
            noteCommitted(text);
        }
        learnWord(text.length() <= 8 ? text : "");
        statusText = "";
        rebuildToolbar();
        updateCandidates();
    }

    private void noteCommitted(String text) {
        if (text == null || text.isEmpty()) return;
        String trimmed = text.replaceAll("[。？！，、,.!?\\s]+$", "");
        if (trimmed.isEmpty()) {
            lastCommitted = "";
            return;
        }
        lastCommitted = trimmed.length() > 4
                ? trimmed.substring(trimmed.length() - 4)
                : trimmed;
    }

    private boolean hasAssociation() {
        return !hasBuffer() && !listening
                && statusText.isEmpty()
                && (mode == MODE_PINYIN || mode == MODE_EN)
                && !ImeAi.nextWords(lastCommitted).isEmpty();
    }

    // ------------------------------------------------------------ voice

    private void toggleVoice() {
        if (listening) {
            stopVoice();
        } else {
            startVoice();
        }
    }

    private boolean hasMicPermission() {
        return checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;
    }

    private void openAppSettings() {
        try {
            Intent intent = new Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    android.net.Uri.parse("package:" + getPackageName()));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
        } catch (Throwable ignored) {
        }
    }

    private void toast(String text) {
        try {
            Toast.makeText(this, text, Toast.LENGTH_SHORT)
                    .show();
        } catch (Throwable ignored) {
        }
    }

    /** Remove a partial-result composing preview without
     *  committing it (error / cancel path). */
    private void clearVoicePreview() {
        if (!voicePreview) return;
        voicePreview = false;
        InputConnection ic = getCurrentInputConnection();
        if (ic != null) {
            try {
                ic.setComposingText("", 1);
                ic.finishComposingText();
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * System SpeechRecognizer voice input, fixed end to end:
     * RECORD_AUDIO checked first with a guided fix (an IME
     * cannot request it, so status tap opens app settings);
     * on-device recognizer preferred on API 31+ with the
     * regular service as fallback; a fresh recognizer per
     * session, destroyed on result/error (a reused one sticks
     * in ERROR_CLIENT/busy); busy and language errors retry
     * once; RMS drives the waveform; partial results preview
     * live as composing text and the final result replaces
     * the preview; a 20s watchdog stops a stuck session;
     * errors map to plain Chinese. Offline model engine is
     * not linked yet — never pretend otherwise.
     */
    private void startVoice() {
        voiceRetryUsed = false;
        voiceForceRegular = false;
        voiceCommitOnResult = false;
        voiceShowRaw = false;
        voiceRaw = "";
        voiceDraft = "";
        startVoiceInternal();
    }

    private void startVoiceInternal() {
        if (listening) return;
        if (!hasMicPermission()) {
            statusText = "麦克风权限未开，点这里去开启";
            toast("麦克风权限未开，点状态栏去开启");
            updateCandidates();
            statusView.setOnClickListener(v -> openAppSettings());
            return;
        }
        statusView.setOnClickListener(v -> {
            if (!hasBuffer() && !listening) {
                statusText = "";
                updateCandidates();
            }
        });
        boolean onDeviceAvailable = Build.VERSION.SDK_INT >= 31
                && SpeechRecognizer
                        .isOnDeviceRecognitionAvailable(this);
        boolean regularAvailable = SpeechRecognizer
                .isRecognitionAvailable(this);
        if (!onDeviceAvailable && !regularAvailable) {
            statusText = "系统语音识别不可用";
            toast("系统语音识别不可用");
            updateCandidates();
            return;
        }
        destroyRecognizer();
        recognizerOnDevice = onDeviceAvailable
                && !voiceForceRegular;
        try {
            recognizer = recognizerOnDevice
                    ? SpeechRecognizer
                            .createOnDeviceSpeechRecognizer(this)
                    : SpeechRecognizer
                            .createSpeechRecognizer(this);
        } catch (Throwable e) {
            statusText = "语音识别启动失败，再试一次";
            updateCandidates();
            return;
        }
        recognizer.setRecognitionListener(new RecognitionListener() {
            @Override
            public void onReadyForSpeech(Bundle params) {
                statusText = "请说话…";
                updateCandidates();
            }

            @Override
            public void onBeginningOfSpeech() {
                statusText = "正在听…";
                updateCandidates();
            }

            @Override
            public void onRmsChanged(float rmsdB) {
                if (waveView != null) waveView.setLevel(rmsdB);
                if (voiceWaveView != null) {
                    voiceWaveView.setLevel(rmsdB);
                }
            }

            @Override
            public void onBufferReceived(byte[] buffer) {
            }

            @Override
            public void onEndOfSpeech() {
                statusText = "识别中…";
                updateCandidates();
            }

            @Override
            public void onError(int error) {
                listening = false;
                spaceVoiceActive = false;
                if (voiceDraft.isEmpty()) {
                    clearVoicePreview();
                    voiceRaw = "";
                }
                destroyRecognizer();
                // On-device recognizer without a zh model:
                // fall back to the regular service once.
                if (recognizerOnDevice && !voiceRetryUsed
                        && (error == SpeechRecognizer
                                .ERROR_LANGUAGE_UNAVAILABLE
                        || error == SpeechRecognizer
                                .ERROR_LANGUAGE_NOT_SUPPORTED)) {
                    voiceRetryUsed = true;
                    voiceForceRegular = true;
                    statusText = "切换系统语音…";
                    updateCandidates();
                    startVoiceInternal();
                    return;
                }
                if (!voiceRetryUsed && error == SpeechRecognizer
                        .ERROR_RECOGNIZER_BUSY) {
                    voiceRetryUsed = true;
                    statusText = "语音识别忙，马上重试…";
                    updateCandidates();
                    handler.postDelayed(
                            YangImeService.this::startVoiceInternal,
                            450);
                    return;
                }
                statusText = voiceDraft.isEmpty()
                        ? voiceErrorText(error) : "";
                if (!voiceDraft.isEmpty()) {
                    toast(voiceErrorText(error));
                }
                rebuildToolbar();
                updateCandidates();
            }

            @Override
            public void onResults(Bundle results) {
                boolean commitNow = voiceCommitOnResult
                        || spaceVoiceActive;
                listening = false;
                spaceVoiceActive = false;
                voiceCommitOnResult = false;
                ArrayList<String> texts = results == null ? null
                        : results.getStringArrayList(
                                SpeechRecognizer.RESULTS_RECOGNITION);
                statusText = "";
                if (texts != null && !texts.isEmpty()
                        && !texts.get(0).trim().isEmpty()) {
                    voiceRaw = texts.get(0).trim();
                    voiceDraft = ImeAi.voiceCorrect(voiceRaw);
                    voiceShowRaw = false;
                    updateVoicePreview();
                    destroyRecognizer();
                    if (commitNow) {
                        // 松手上屏修正版
                        commitVoiceDraft();
                        return;
                    }
                    // 工具栏语音：停在实时条，可一键修改再上屏
                } else if (voiceDraft.isEmpty()) {
                    clearVoicePreview();
                    voiceRaw = "";
                    statusText = "没听清，再试一次";
                    destroyRecognizer();
                } else {
                    destroyRecognizer();
                }
                rebuildToolbar();
                updateCandidates();
            }

            @Override
            public void onPartialResults(Bundle partialResults) {
                ArrayList<String> texts = partialResults == null
                        ? null : partialResults.getStringArrayList(
                                SpeechRecognizer.RESULTS_RECOGNITION);
                if (texts != null && !texts.isEmpty()
                        && !texts.get(0).trim().isEmpty()) {
                    ImeAi.diagVoicePartials++;
                    voiceRaw = texts.get(0).trim();
                    voiceDraft = ImeAi.voiceCorrect(voiceRaw);
                    statusText = "";
                    updateVoicePreview();
                    refreshVoiceBar();
                    updateCandidates();
                }
            }

            @Override
            public void onEvent(int eventType, Bundle params) {
            }
        });
        Intent intent = new Intent(
                RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE,
                Locale.SIMPLIFIED_CHINESE.toLanguageTag());
        intent.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
        intent.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3);
        intent.putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE,
                getPackageName());
        if (recognizerOnDevice) {
            intent.putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE,
                    true);
        }
        try {
            recognizer.startListening(intent);
            listening = true;
            voiceStartedAt = System.currentTimeMillis();
            handler.removeCallbacks(voiceWatchdog);
            handler.postDelayed(voiceWatchdog, 20000);
            boolean offlineReady = voiceModels.isReady(
                    voiceModels.selectedId())
                    && VoiceModelManager.RUNTIME_LINKED;
            statusText = "请说话…";
            rebuildToolbar();
            updateCandidates();
        } catch (Throwable e) {
            listening = false;
            statusText = "语音识别启动失败，再试一次";
            destroyRecognizer();
            updateCandidates();
        }
    }

    private String voiceErrorText(int error) {
        switch (error) {
            case SpeechRecognizer.ERROR_AUDIO:
                return "录音失败，检查麦克风";
            case SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS:
                return "麦克风权限未开，去 YANG 设置开启";
            case SpeechRecognizer.ERROR_NETWORK:
            case SpeechRecognizer.ERROR_NETWORK_TIMEOUT:
                return "语音识别需要网络，当前网络不可用";
            case SpeechRecognizer.ERROR_NO_MATCH:
                return "没听清，再试一次";
            case SpeechRecognizer.ERROR_RECOGNIZER_BUSY:
                return "语音识别忙，稍后再试";
            case SpeechRecognizer.ERROR_SPEECH_TIMEOUT:
                return "没听到声音，再试一次";
            case SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED:
            case SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE:
                return "系统语音不支持当前语言";
            case SpeechRecognizer.ERROR_CLIENT:
                return "语音服务异常，再试一次";
            case SpeechRecognizer.ERROR_SERVER:
                return "语音服务器异常，稍后再试";
            case SpeechRecognizer.ERROR_TOO_MANY_REQUESTS:
                return "语音请求太频繁，稍后再试";
            case SpeechRecognizer.ERROR_SERVER_DISCONNECTED:
                return "语音服务断开，再试一次";
            default:
                return "语音识别失败，可重试";
        }
    }

    private void stopVoice() {
        stopVoice(false);
    }

    /** Stop; commitOnResult=松手上屏修正版，否则停实时条编辑。 */
    private void stopVoice(boolean commitOnResult) {
        voiceCommitOnResult = commitOnResult;
        // Released almost immediately (short long-press):
        // give the recognizer a moment or it errors NO_MATCH
        // before hearing anything.
        long held = System.currentTimeMillis() - voiceStartedAt;
        if (listening && held < 700) {
            statusText = "识别中…";
            updateCandidates();
            handler.postDelayed(this::stopVoiceNow, 700 - held);
            return;
        }
        stopVoiceNow();
    }

    private void stopVoiceNow() {
        if (recognizer != null && listening) {
            try {
                recognizer.stopListening();
                statusText = "识别中…";
                handler.removeCallbacks(voiceStopTimeout);
                handler.postDelayed(voiceStopTimeout, 3000);
                updateCandidates();
                return;
            } catch (Throwable ignored) {
            }
        }
        listening = false;
    }

    private void destroyRecognizer() {
        handler.removeCallbacks(voiceWatchdog);
        handler.removeCallbacks(voiceStopTimeout);
        if (waveView != null) waveView.reset();
        if (voiceWaveView != null) voiceWaveView.reset();
        if (recognizer != null) {
            try {
                recognizer.cancel();
            } catch (Throwable ignored) {
            }
            try {
                recognizer.destroy();
            } catch (Throwable ignored) {
            }
            recognizer = null;
        }
        listening = false;
    }

    // ------------------------------------------------------------ clipboard / phrases

    private String currentClipboard() {
        try {
            if (clipboard == null || !clipboard.hasPrimaryClip()) {
                return "";
            }
            ClipData clip = clipboard.getPrimaryClip();
            if (clip == null || clip.getItemCount() == 0) return "";
            CharSequence text = clip.getItemAt(0)
                    .coerceToText(this);
            return text == null ? "" : text.toString().trim();
        } catch (Throwable ignored) {
            return "";
        }
    }

    private void rememberClipboard() {
        String current = currentClipboard();
        if (current.isEmpty() || current.length() > 500) return;
        List<String> history = clipHistory();
        history.remove(current);
        history.add(0, current);
        while (history.size() > 20) {
            history.remove(history.size() - 1);
        }
        saveList("clip_history", history);
        if (mode == MODE_CLIP && body != null) rebuildBody();
    }

    private List<String> clipHistory() {
        List<String> history = loadList("clip_history");
        String current = currentClipboard();
        if (!current.isEmpty() && !history.contains(current)) {
            history.add(0, current);
        }
        return history;
    }

    private List<String> customPhrases() {
        return loadList("custom_phrases");
    }

    private void addCustomPhrase(String phrase) {
        List<String> phrases = customPhrases();
        phrases.remove(phrase);
        phrases.add(0, phrase);
        while (phrases.size() > 50) {
            phrases.remove(phrases.size() - 1);
        }
        saveList("custom_phrases", phrases);
    }

    private void removeCustomPhrase(String phrase) {
        List<String> phrases = customPhrases();
        if (phrases.remove(phrase)) {
            saveList("custom_phrases", phrases);
            statusText = "已删除常用语";
        }
    }

    private List<String> loadList(String key) {
        List<String> out = new ArrayList<>();
        try {
            JSONArray array = new JSONArray(
                    prefs.getString(key, "[]"));
            for (int i = 0; i < array.length(); i++) {
                String value = array.optString(i);
                if (!value.isEmpty()) out.add(value);
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    private void saveList(String key, List<String> values) {
        try {
            JSONArray array = new JSONArray();
            for (String value : values) array.put(value);
            prefs.edit().putString(key, array.toString()).apply();
        } catch (Throwable ignored) {
        }
    }

    // ------------------------------------------------------------ voice waveform

    /** Live RMS waveform shown in the candidate bar while
     *  listening: 24 bars scrolling left, height from
     *  onRmsChanged, decaying to a flat line in silence. */
    private class WaveView extends View {
        private final float[] levels = new float[24];
        private final Paint paint =
                new Paint(Paint.ANTI_ALIAS_FLAG);

        WaveView(Context context) {
            super(context);
            paint.setColor(dark() ? 0xFF5FE0B8 : 0xFF1FA97A);
            paint.setStrokeCap(Paint.Cap.ROUND);
        }

        void setLevel(float rmsdB) {
            // SpeechRecognizer RMS is roughly -2..10 dB.
            float level = Math.max(0.06f,
                    Math.min(1f, (rmsdB + 2f) / 12f));
            System.arraycopy(levels, 1, levels, 0,
                    levels.length - 1);
            levels[levels.length - 1] = level;
            invalidate();
        }

        void reset() {
            Arrays.fill(levels, 0f);
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float w = getWidth();
            float h = getHeight();
            float step = w / levels.length;
            paint.setStrokeWidth(Math.max(2f, step * 0.45f));
            for (int i = 0; i < levels.length; i++) {
                float level = Math.max(0.06f, levels[i]);
                float barH = level * (h - Ui.dp(getContext(), 4));
                float x = step * i + step / 2f;
                canvas.drawLine(x, (h - barH) / 2f,
                        x, (h + barH) / 2f, paint);
            }
        }
    }

    // ------------------------------------------------------------ handwriting canvas

    /** Draw strokes; stroke count feeds 笔画找字. */
    private class HandView extends View {
        private final List<Path> paths = new ArrayList<>();
        private Path current;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        Runnable onStroke;

        HandView(Context context) {
            super(context);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            paint.setStrokeWidth(Ui.dp(context, 4));
            paint.setColor(inkColor());
            setBackground(keyBg(KEY_WHITE, 10));
        }

        int strokeCount() {
            return paths.size();
        }

        void clear() {
            paths.clear();
            current = null;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            Paint guide = new Paint();
            guide.setColor(Ui.withAlpha(mutedColor(), 0x55));
            guide.setStrokeWidth(1f);
            canvas.drawLine(getWidth() / 2f, 0,
                    getWidth() / 2f, getHeight(), guide);
            canvas.drawLine(0, getHeight() / 2f,
                    getWidth(), getHeight() / 2f, guide);
            for (Path path : paths) canvas.drawPath(path, paint);
            if (current != null) canvas.drawPath(current, paint);
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    current = new Path();
                    current.moveTo(event.getX(), event.getY());
                    invalidate();
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (current != null) {
                        current.lineTo(event.getX(), event.getY());
                        invalidate();
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    if (current != null) {
                        paths.add(current);
                        current = null;
                        invalidate();
                        if (onStroke != null) onStroke.run();
                    }
                    return true;
                default:
                    return super.onTouchEvent(event);
            }
        }
    }
}
