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
 * YANG 输入法 7.4 — same visual spec as iOS: light grey base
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
    private static final int MODE_SETTINGS = 7;
    private static final int MODE_PANEL = 8;
    private static final int MODE_KB_SELECT = 9;
    private static final int MODE_CUSTOM_SYMBOL = 11;

    private static final int KB_T9 = 0;
    private static final int KB_QWERTY = 1;
    private static final int KB_EN = 2;
    private static final int KB_WUBI = 3;
    private static final int KB_SHUANGPIN = 4;

    private static final int LAYOUT_NORMAL = 0;
    private static final int LAYOUT_LEFT = 1;
    private static final int LAYOUT_RIGHT = 2;
    private static final int LAYOUT_FLOAT = 3;

    private static final int KEY_WHITE = 0;
    private static final int KEY_GREY = 1;
    private static final int KEY_ACCENT = 2;

    /** Customizable toolbar tools: id, glyph, label. */
    // 7.2 功能卡全集：默认都在功能面板，长按卡片
    // 固定到工具栏（固定后面板里不再重复显示）。
    // 手写已删，YANG 跳转卡已删。
    private static final String[][] TOOLS = {
            {"voice", "🎙", "语音"},
            {"emoji", "☺", "表情"},
            {"clip", "▤", "剪贴板"},
            {"phrase", "≡", "常用语"},
            {"kbselect", "⌨", "键盘选择"},
            {"settings", "⚙", "设置"},
    };
    // 工具栏默认只有左上菜单 + 右上收起，中间不放按钮。
    private static final String DEFAULT_TOOLS = "";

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
    /** 7.4 开关：模糊拼音/智能纠错/热词/纯离线总开关，
     *  震动强度 0关1弱2中3强。 */
    private boolean fuzzyEnabled = true;
    private boolean correctionEnabled = true;
    private boolean hotEnabled = true;
    private boolean offlineOnly = false;
    private int hapticLevel = 2;
    /** 密码框：不学习、不联想、不读上下文、不记剪贴。 */
    private boolean passwordField = false;
    /** 长按候选菜单目标词，空=无菜单。 */
    private String menuWord = "";

    /** 选词调频： picked-word counts, persisted as JSON. */
    private final Map<String, Integer> learned =
            new HashMap<>();
    /** 个人词库元数据（与基础词库分离）：最近选用/
     *  固定置顶/删除该词。 */
    private final Map<String, Long> lastUsed = new HashMap<>();
    private final Set<String> pinnedWords =
            new LinkedHashSet<>();
    private final Set<String> blockedWords =
            new LinkedHashSet<>();
    private int learningVersion;
    private String candidateCacheKey = "";
    private List<ImeEngine.Candidate> candidateCache;

    /** 26-key pinyin buffer (internal, never composing text). */
    private final StringBuilder composing = new StringBuilder();
    /** T9 digit buffer + chosen spelling filter. */
    private final StringBuilder t9Digits = new StringBuilder();
    private String t9Filter = "";
    /** 7.3 候选上方小字编码筛选（与 iPhone 同效果）：
     *  点小字按编码前缀筛选候选、再点取消。筛选绑定
     *  设置时的组字快照，组字一变（打字/删除/选词
     *  消耗一段/切键盘）自动清筛选。 */
    private String codeFilter = "";
    private String codeFilterBuffer = "";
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
    private String voiceRaw = "";
    private String voiceDraft = "";
    private final Runnable voiceStopTimeout = () -> {
        if (listening) {
            listening = false;
            spaceVoiceActive = false;
            if (voiceDraft.isEmpty()) {
                voiceRaw = "";
                voiceInserted = "";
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

    private int panelPage;
    private int emojiCategory;
    /** 语音已直接插入输入框的文字（partial 先删后插）。 */
    private String voiceInserted = "";
    private boolean voiceCancelled;
    private LinearLayout voiceOverlay;
    private TextView voiceOverlayText;
    private WaveView voiceOverlayWave;
    private String lastCommitted = "";
    private LinearLayout voiceBar;
    private TextView voiceTextView;
    private LinearLayout voiceActionRow;
    private boolean voiceCommitOnResult;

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
        fuzzyEnabled = prefs.getBoolean("ime_fuzzy", true);
        correctionEnabled = prefs.getBoolean(
                "ime_correction", true);
        hotEnabled = prefs.getBoolean("ime_hot", true);
        offlineOnly = prefs.getBoolean("ime_offline", false);
        hapticLevel = prefs.getInt("haptic_level",
                hapticsEnabled ? 2 : 0);
        loadLearning();
        loadPersonalMeta();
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
        passwordField = isPasswordField(info);
        if (passwordField) lastCommitted = "";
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
        voiceInserted = "";
        voiceCancelled = false;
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
        codeFilter = "";
        codeFilterBuffer = "";
        currentWord.setLength(0);
        candidateExpanded = false;
        menuWord = "";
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

    private boolean isPasswordField(EditorInfo info) {
        if (info == null) return false;
        int type = info.inputType;
        int cls = type & android.text.InputType.TYPE_MASK_CLASS;
        int variation = type
                & android.text.InputType.TYPE_MASK_VARIATION;
        if (cls == android.text.InputType.TYPE_CLASS_TEXT) {
            return variation == android.text.InputType
                    .TYPE_TEXT_VARIATION_PASSWORD
                    || variation == android.text.InputType
                            .TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                    || variation == android.text.InputType
                            .TYPE_TEXT_VARIATION_WEB_PASSWORD;
        }
        if (cls == android.text.InputType.TYPE_CLASS_NUMBER) {
            return variation == android.text.InputType
                    .TYPE_NUMBER_VARIATION_PASSWORD;
        }
        return false;
    }

    private void loadPersonalMeta() {
        pinnedWords.clear();
        pinnedWords.addAll(loadList("ime_pinned"));
        blockedWords.clear();
        blockedWords.addAll(loadList("ime_blocked"));
        lastUsed.clear();
        try {
            JSONObject json = new JSONObject(
                    prefs.getString("ime_last_used", "{}"));
            java.util.Iterator<String> keys = json.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                long value = json.optLong(key);
                if (value > 0) lastUsed.put(key, value);
            }
        } catch (Throwable ignored) {
        }
    }

    private void savePersonalMeta() {
        saveList("ime_pinned", new ArrayList<>(pinnedWords));
        saveList("ime_blocked", new ArrayList<>(blockedWords));
        try {
            JSONObject json = new JSONObject();
            for (Map.Entry<String, Long> e
                    : lastUsed.entrySet()) {
                json.put(e.getKey(), e.getValue());
            }
            prefs.edit().putString("ime_last_used",
                    json.toString()).apply();
        } catch (Throwable ignored) {
        }
    }

    private void learnWord(String text) {
        if (passwordField || text == null || text.isEmpty()
                || text.length() > 16) {
            return;
        }
        blockedWords.remove(text);
        lastUsed.put(text, System.currentTimeMillis());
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
        savePersonalMeta();
    }

    private ImeEngine.Learning learning() {
        if (passwordField) return text -> 0;
        return new ImeEngine.Learning() {
            @Override
            public int count(String text) {
                return learned.getOrDefault(text, 0);
            }

            @Override
            public long lastUsedMillis(String text) {
                return lastUsed.getOrDefault(text, 0L);
            }
        };
    }

    /** 7.4 权重选项：开关+光标前上下文（密码框不读）
     *  +自定义短语/置顶/删词。纯离线时热词强制关。 */
    private ImeEngine.Options imeOptions() {
        ImeEngine.Options options = new ImeEngine.Options();
        options.fuzzy = fuzzyEnabled;
        options.correction = correctionEnabled;
        options.hot = hotEnabled;
        options.offlineOnly = offlineOnly;
        options.nowMillis = System.currentTimeMillis();
        if (!passwordField) {
            options.customPhrases = customPhrases();
            options.pinned = new LinkedHashSet<>(pinnedWords);
            options.blocked = new LinkedHashSet<>(blockedWords);
            try {
                InputConnection ic =
                        getCurrentInputConnection();
                CharSequence before = ic == null ? null
                        : ic.getTextBeforeCursor(32, 0);
                options.context = before == null ? ""
                        : before.toString();
            } catch (Throwable ignored) {
                options.context = lastCommitted;
            }
            if (options.context.isEmpty()) {
                options.context = lastCommitted;
            }
        }
        return options;
    }

    private void applyImeOptions() {
        ImeEngine.setOptions(imeOptions());
    }

    // ------------------------------------------------------------ colors

    private boolean dark() {
        return Ui.dark(this);
    }

    private int baseColor() {
        return dark() ? 0xFF1C1E22 : 0xFFE9EBEF;
    }

    /** 键盘底部统一微渐变：一整块上浅下稍深，不分段。 */
    private GradientDrawable baseBg() {
        GradientDrawable bg = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                dark() ? new int[]{0xFF1C1E22, 0xFF131519}
                        : new int[]{0xFFE9EBEF, 0xFFD6DAE1});
        if (layoutMode == LAYOUT_FLOAT) {
            bg.setCornerRadius(Ui.dp(this, 24));
        }
        return bg;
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
        if (!hapticsEnabled || hapticLevel <= 0) return;
        int constant = hapticLevel == 1
                ? HapticFeedbackConstants.CLOCK_TICK
                : hapticLevel == 3
                        ? HapticFeedbackConstants.LONG_PRESS
                        : HapticFeedbackConstants.KEYBOARD_TAP;
        view.performHapticFeedback(constant,
                HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING);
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
        inner.setBackground(baseBg());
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
        voiceOverlay = buildVoiceOverlay();
        voiceOverlay.setVisibility(View.GONE);
        FrameLayout.LayoutParams overlayParams =
                new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        Ui.dp(this, 300));
        overlayParams.gravity = Gravity.BOTTOM;
        outer.addView(voiceOverlay, overlayParams);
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
        return mode == MODE_PANEL || mode == MODE_KB_SELECT;
    }

    private void updateChrome() {
        if (toolbarScrollView == null || candidateBar == null) {
            return;
        }
        // 7.2 语音：识别中全键盘动画覆盖层；松手后
        // 文字已在输入框，只留撤回/重说/完成编辑条。
        boolean voiceVisible = !listening
                && !voiceDraft.isEmpty();
        if (voiceOverlay != null) {
            voiceOverlay.setVisibility(listening
                    ? View.VISIBLE : View.GONE);
            if (listening) {
                if (inner != null && inner.getHeight() > 0) {
                    ViewGroup.LayoutParams params =
                            voiceOverlay.getLayoutParams();
                    params.height = inner.getHeight();
                    voiceOverlay.setLayoutParams(params);
                }
                voiceOverlayText.setText(voiceDraft.isEmpty()
                        ? "请说话…" : voiceDraft);
            }
        }
        if (voiceBar != null) {
            voiceBar.setVisibility(voiceVisible && !isPanelMode()
                    ? View.VISIBLE : View.GONE);
            if (voiceVisible) refreshVoiceBar();
        }
        boolean showCandidates = !isPanelMode() && !voiceVisible
                && !listening
                && (hasBuffer() || listening
                        || !statusText.isEmpty()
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
                || listening ? View.GONE : View.VISIBLE);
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
        if (!prefs.contains("toolbar_v72")) {
            // 7.2 迁移：旧默认工具栏（语音/表情/剪贴板等）
            // 一次性清空，回到只有菜单+收起；之后长按
            // 功能卡自行固定。
            prefs.edit().putBoolean("toolbar_v72", true)
                    .putString("toolbar_tools", "").apply();
            return;
        }
        String saved = prefs.getString("toolbar_tools",
                DEFAULT_TOOLS);
        if (saved != null && !saved.isEmpty()) {
            for (String id : saved.split(",")) {
                for (String[] tool : TOOLS) {
                    if (tool[0].equals(id)) {
                        toolbarTools.add(id);
                    }
                }
            }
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
        // 左上菜单：点开功能面板，面板里再点收起。
        toolbarRow.addView(circleButton("☰",
                () -> switchMode(MODE_PANEL)));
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
            case "voice":
                backToKeyboard();
                startVoice();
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
            case "kbselect":
                switchMode(MODE_KB_SELECT);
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
            case MODE_SETTINGS:
                body.addView(settingsPad());
                break;
            case MODE_PANEL:
                body.addView(functionPanel());
                break;
            case MODE_KB_SELECT:
                body.addView(kbSelectPanel());
                break;
            case MODE_CUSTOM_SYMBOL:
                body.addView(customSymbolPad());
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
            int chipWidth = Ui.dp(this, 30 + Math.max(
                    candidate.text.length() * 19,
                    candidate.code.length() * 7));
            if (rowWidth > 0 && rowWidth + chipWidth > screenW) {
                grid.addView(row);
                row = keyRow();
                rowWidth = 0;
            }
            rowWidth += chipWidth;
            View chip = codedCandidateChip(candidate, i == 0);
            LinearLayout.LayoutParams params =
                    new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT);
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

    /** 微调键的边距/高度/字号（九宫格精致缩小用）。 */
    private TextView tuneKey(TextView key, float marginDp,
                             float heightDp, float textSize) {
        LinearLayout.LayoutParams params =
                (LinearLayout.LayoutParams)
                        key.getLayoutParams();
        int margin = Ui.dp(this, marginDp);
        params.setMargins(margin, margin, margin, margin);
        params.height = Ui.dp(this, heightDp);
        key.setLayoutParams(params);
        if (textSize > 0) key.setTextSize(textSize);
        return key;
    }

    /** 左侧字符键：点按上字，下滑直达自定义快捷符号。 */
    private TextView swipeDownKey(String label, float weight,
                                  int style, Runnable tap) {
        TextView key = key(label, weight, style, () -> {
        });
        final float[] downY = {0};
        final boolean[] swiped = {false};
        key.setOnTouchListener((v, event) -> {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downY[0] = event.getY();
                    swiped[0] = false;
                    pressVisual(v, style, 10, true);
                    haptic(v);
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (!swiped[0] && event.getY() - downY[0]
                            > Ui.dp(this, 26)) {
                        swiped[0] = true;
                        haptic(v);
                        switchMode(MODE_CUSTOM_SYMBOL);
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                    pressVisual(v, style, 10, false);
                    if (!swiped[0]) tap.run();
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    pressVisual(v, style, 10, false);
                    return true;
                default:
                    return true;
            }
        });
        return key;
    }

    /** T9 letter-group key: big letters, small digit top-right. */
    private TextView t9Key(String letters, char digit) {
        SpannableString label = new SpannableString(
                letters + " " + digit);
        label.setSpan(new RelativeSizeSpan(0.55f),
                letters.length() + 1, label.length(),
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        TextView key = key(label, 1.35f, KEY_WHITE,
                () -> onT9Digit(digit));
        tuneKey(key, 4.5f, 50 * heightScale, 17);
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
        final float[] downY = {0};
        final boolean[] cleared = {false};
        key.setOnTouchListener((v, event) -> {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    pressVisual(v, style, 10, true);
                    haptic(v);
                    downY[0] = event.getY();
                    cleared[0] = false;
                    interval[0] = 110;
                    repeats[0] = 0;
                    onDelete();
                    handler.postDelayed(repeat[0], 420);
                    return true;
                case MotionEvent.ACTION_MOVE:
                    // 上滑删除键：清除整段组字。
                    if (!cleared[0] && hasBuffer()
                            && downY[0] - event.getY()
                                    > Ui.dp(this, 30)) {
                        cleared[0] = true;
                        handler.removeCallbacks(repeat[0]);
                        clearBuffers();
                        statusText = "";
                        haptic(v);
                        updateCandidates();
                    }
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
        String spaceLabel = kbType == KB_WUBI ? "🎙 五笔"
                : kbType == KB_SHUANGPIN ? "🎙 双拼"
                : "🎙 空格";
        TextView key = key(spaceLabel, weight, KEY_WHITE,
                () -> {
                });
        key.setTextSize(15);
        final boolean[] longFired = {false};
        final boolean[] sliding = {false};
        final float[] downX = {0};
        final float[] downY = {0};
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
                    downY[0] = event.getY();
                    lastSteps[0] = 0;
                    pressVisual(v, KEY_WHITE, 10, true);
                    haptic(v);
                    // 长按 0.3 秒触发语音。
                    handler.postDelayed(longPress, 300);
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    // 语音中上滑：撤回（停识别+删已插入）。
                    if (longFired[0] && !voiceCancelled
                            && downY[0] - event.getY()
                                    > Ui.dp(this, 60)) {
                        voiceCancelled = true;
                        haptic(v);
                        cancelVoiceWithdraw();
                        return true;
                    }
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
                        if (!voiceCancelled) {
                            // 松手进编辑（撤回/重说/完成），
                            // 文字已在输入框，不重复上屏。
                            stopVoice(false);
                        }
                    } else if (!sliding[0]) {
                        onSpace();
                    }
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    handler.removeCallbacks(longPress);
                    pressVisual(v, KEY_WHITE, 10, false);
                    if (longFired[0]) {
                        spaceVoiceActive = false;
                        if (!voiceCancelled) stopVoice(false);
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
        // 7.2 九宫格精致缩小：间距加大、侧列收窄、
        // 字号收小；底行左右等宽对称，空格正中间。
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
            // 左标点列下滑直达自定义快捷符号。
            row.addView(tuneKey(swipeDownKey(punct, 0.72f,
                    KEY_GREY, () -> onPunctuation(
                            punct.equals(",") ? "，" : punct)),
                    4.5f, 50 * heightScale, 15));
            for (int c = 0; c < 3; c++) {
                row.addView(t9Key(groups[r][c], digits[r][c]));
            }
            if (r == 0) {
                row.addView(tuneKey(deleteKey(0.72f, KEY_GREY),
                        4.5f, 50 * heightScale, 16));
            } else if (r == 1) {
                row.addView(tuneKey(key("重输", 0.72f, KEY_GREY,
                        () -> {
                            clearBuffers();
                            statusText = "";
                            updateCandidates();
                        }), 4.5f, 50 * heightScale, 14));
            } else {
                row.addView(tuneKey(key("☺", 0.72f, KEY_GREY,
                        () -> switchMode(MODE_EMOJI)),
                        4.5f, 50 * heightScale, 16));
            }
            pad.addView(row);
        }
        pad.addView(bottomRow());
        return pad;
    }

    /** 底行：符 | 123 | 空格（正中间）| 中/英 | 换行，
     *  左右等宽对称，功能键弱化灰键。符键下滑直达
     *  自定义快捷符号。 */
    private LinearLayout bottomRow() {
        LinearLayout bottom = keyRow();
        bottom.addView(swipeDownKey("符", 1.0f, KEY_GREY,
                () -> switchMode(MODE_NUM)));
        bottom.addView(key("123", 1.2f, KEY_GREY,
                () -> switchMode(MODE_NUM)));
        bottom.addView(spaceKey(3.0f));
        boolean english = mode == MODE_EN;
        bottom.addView(key(english ? "中" : "中/英", 1.2f,
                KEY_GREY, () -> {
                    if (english) {
                        backToKeyboard();
                    } else {
                        switchMode(MODE_EN);
                    }
                }));
        bottom.addView(key("换行", 1.0f, KEY_GREY,
                this::onEnter));
        return bottom;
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
        pad.addView(bottomRow());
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
     * 左右滑不动。7.0: PagerLayout 在父层拦截横滑
     * （子卡片 clickable 会吃掉触摸，普通 OnTouchListener
     * 收不到），页点可点，左右边缘 ‹ › 点按兜底。
     */
    private View functionPanel() {
        // 7.2 功能面板：已固定到工具栏的卡不在这里
        // 重复显示；长按卡片固定/取消固定到工具栏。
        LinearLayout pad = new LinearLayout(this);
        pad.setOrientation(LinearLayout.VERTICAL);
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.addView(circleButton("☰", this::backToKeyboard));
        TextView hint = new TextView(this);
        hint.setText("长按卡片固定到工具栏");
        hint.setTextSize(13);
        hint.setTextColor(mutedColor());
        hint.setPadding(Ui.dp(this, 8), 0, 0, 0);
        top.addView(hint);
        pad.addView(top);
        java.util.List<String[]> cards =
                new java.util.ArrayList<>();
        for (String[] tool : TOOLS) {
            if (!toolbarTools.contains(tool[0])) {
                cards.add(tool);
            }
        }
        if (cards.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("功能都已固定到工具栏");
            empty.setTextColor(mutedColor());
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(0, Ui.dp(this, 36), 0,
                    Ui.dp(this, 36));
            pad.addView(empty);
            return pad;
        }
        for (int r = 0; r * 4 < cards.size(); r++) {
            LinearLayout row = keyRow();
            for (int c = 0; c < 4; c++) {
                int index = r * 4 + c;
                if (index < cards.size()) {
                    String[] tool = cards.get(index);
                    row.addView(functionCard(tool[1], tool[2],
                            () -> onTool(tool[0]), tool[0]));
                } else {
                    row.addView(spacer(1f));
                }
            }
            pad.addView(row);
        }
        return pad;
    }

    /** 父层拦截横滑翻页；纵向/点击放行给卡片。 */
    private class PagerLayout extends FrameLayout {
        private float downX;
        private float downY;
        private boolean intercepted;
        private final java.util.function.IntConsumer onSwipe;

        PagerLayout(Context context,
                    java.util.function.IntConsumer onSwipe) {
            super(context);
            this.onSwipe = onSwipe;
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
                    onSwipe.accept(-1);
                } else if (dx > Ui.dp(getContext(), 36)) {
                    onSwipe.accept(1);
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
                                + " 版本=7.4 键盘=" + kbType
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
                              Runnable action, String toolId) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER);
        card.setBackground(keyBg(KEY_WHITE, 16));
        addRipple(card, 16);
        card.setElevation(Ui.dp(this, 1));
        card.setClickable(true);
        card.setFocusable(false);
        card.setOnClickListener(v -> action.run());
        card.setOnLongClickListener(v -> {
            haptic(v);
            if (toolbarTools.contains(toolId)) {
                toolbarTools.remove(toolId);
                toast("已取消固定");
            } else {
                toolbarTools.add(toolId);
                toast("已固定到工具栏");
            }
            saveToolbarTools();
            rebuildToolbar();
            rebuildBody();
            return true;
        });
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
        top.addView(circleButton("☰", this::backToKeyboard));
        TextView titleView = new TextView(this);
        titleView.setText(title);
        titleView.setTextSize(16);
        titleView.setTextColor(inkColor());
        titleView.setPadding(Ui.dp(this, 8), 0, 0, 0);
        top.addView(titleView);
        return top;
    }

    private View kbSelectPanel() {
// 7.2 键盘选择横向一排：九宫格/26键/英文/五笔/双拼。
LinearLayout pad = new LinearLayout(this);
pad.setOrientation(LinearLayout.VERTICAL);
pad.addView(panelHeader("键盘选择"));
String[] options = {"九宫格", "26键", "英文",
"五笔", "双拼"};
LinearLayout row = keyRow();
for (int i = 0; i < options.length; i++) {
int type = i;
TextView option = key((kbType == type? "● ": "")
+ options[i],
1f, kbType == type? KEY_ACCENT: KEY_WHITE,
() -> {
kbType = type;
prefs.edit().putInt("kb_type", kbType)
.apply();
clearBuffers();
backToKeyboard();
});
option.setTextSize(15);
row.addView(option);
}
pad.addView(row);
View fill = new View(this);
fill.setLayoutParams(new LinearLayout.LayoutParams(
ViewGroup.LayoutParams.MATCH_PARENT,
Ui.dp(this, keyHeightDp() * 2)));
pad.addView(fill);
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
for (String[] rowLabels: rows) {
LinearLayout row = keyRow();
for (String label: rowLabels) {
TextView symbol = key(label, 1f, KEY_WHITE,
() -> commit(label));
symbol.setOnLongClickListener(v -> {
haptic(v);
addCustomSymbol(label);
toast("已加入自定义符号");
return true;
});
row.addView(symbol);
}
pad.addView(row);
}
LinearLayout bottom = keyRow();
bottom.addView(key("返回", 1.0f, KEY_GREY,
this::backToKeyboard));
bottom.addView(key("自定义", 1.2f, KEY_GREY,
() -> switchMode(MODE_CUSTOM_SYMBOL)));
bottom.addView(spaceKey(3.0f));
bottom.addView(deleteKey(1.2f, KEY_GREY));
bottom.addView(key("换行", 1.0f, KEY_GREY,
this::onEnter));
pad.addView(bottom);
return pad;
}

/** 自定义快捷符号（左字符下滑直达）：点按上屏，
* 长按删除；数字符号页长按符号添加。持久化。 */
private View customSymbolPad() {
LinearLayout pad = new LinearLayout(this);
pad.setOrientation(LinearLayout.VERTICAL);
LinearLayout top = keyRow();
top.addView(key("返回", 1f, KEY_GREY,
this::backToKeyboard));
top.addView(key("自定义符号 · 长按删除", 3f,
KEY_WHITE, () -> {
}));
top.addView(deleteKey(1f, KEY_GREY));
pad.addView(top);
java.util.List<String> symbols = customSymbols();
ScrollView scroll = new ScrollView(this);
scroll.setLayoutParams(new LinearLayout.LayoutParams(
ViewGroup.LayoutParams.MATCH_PARENT,
Ui.dp(this, keyHeightDp() * 3 + 12)));
LinearLayout grid = new LinearLayout(this);
grid.setOrientation(LinearLayout.VERTICAL);
if (symbols.isEmpty()) {
TextView empty = new TextView(this);
empty.setText("暂无，在数字符号页长按符号添加");
empty.setTextColor(mutedColor());
empty.setGravity(Gravity.CENTER);
empty.setPadding(0, Ui.dp(this, 28), 0,
Ui.dp(this, 28));
grid.addView(empty);
}
for (int i = 0; i < symbols.size(); i += 8) {
LinearLayout row = keyRow();
for (int j = i; j < Math.min(i + 8,
symbols.size()); j++) {
String symbol = symbols.get(j);
TextView symbolKey = key(symbol, 1f,
KEY_WHITE, () -> commit(symbol));
symbolKey.setOnLongClickListener(v -> {
haptic(v);
removeCustomSymbol(symbol);
toast("已删除");
rebuildBody();
return true;
});
row.addView(symbolKey);
}
grid.addView(row);
}
scroll.addView(grid);
pad.addView(scroll);
return pad;
}

private java.util.List<String> customSymbols() {
if (!prefs.contains("custom_symbols")) {
java.util.List<String> seed =
new java.util.ArrayList<>(Arrays.asList(
"★", "♥", "¥", "€", "$", "£",
"%", "°", "℃", "№", "§", "※",
"→", "←", "↑", "↓", "·", "—",
"…", "《", "》", "", "～"));
saveList("custom_symbols", seed);
return seed;
}
return loadList("custom_symbols");
}

private void addCustomSymbol(String symbol) {
java.util.List<String> symbols = customSymbols();
symbols.remove(symbol);
symbols.add(0, symbol);
while (symbols.size() > 64) {
symbols.remove(symbols.size() - 1);
}
saveList("custom_symbols", symbols);
}

private void removeCustomSymbol(String symbol) {
java.util.List<String> symbols = customSymbols();
if (symbols.remove(symbol)) {
saveList("custom_symbols", symbols);
}
}

     private static final String[][] EMOJI_CATS = {
            {"常用", "😀", "😂", "😊", "😍", "🤔", "😭", "🙏",
                    "👍", "❤️", "🔥", "🎉", "💯", "👀", "✅",
                    "❌", "⭐"},
            {"笑脸", "😀", "😁", "😂", "🤣", "😊", "😍", "😘",
                    "😎", "🤔", "😅", "😭", "😡", "🥺", "😴",
                    "🤗", "🙏"},
            {"手势", "👍", "👎", "👏", "🙌", "💪", "🤝", "👌",
                    "✌️", "🙏", "👀", "💬", "📌"},
            {"爱心", "❤️", "💔", "🔥", "⭐", "🎉", "🎁", "💰",
                    "🌹", "🌸", "🍀", "🧧", "🏆", "🎂", "💯"},
            {"物品", "📱", "💻", "⌚", "🎧", "📷", "🚗", "🏠",
                    "🍚", "☕", "🍺", "💰", "🎁"},
            {"自然", "🌞", "🌙", "☁️", "⚡", "🌹", "🌸", "🍀",
                    "🐶", "🐱", "😺"},
    };

    private View emojiPad() {
        // 7.2 表情分类：点分类或左右滑动切换。
        LinearLayout pad = new LinearLayout(this);
        pad.setOrientation(LinearLayout.VERTICAL);
        LinearLayout cats = keyRow();
        for (int i = 0; i < EMOJI_CATS.length; i++) {
            int category = i;
            TextView chip = key(EMOJI_CATS[i][0], 1f,
                    i == emojiCategory ? KEY_ACCENT : KEY_GREY,
                    () -> {
                        emojiCategory = category;
                        rebuildBody();
                    });
            tuneKey(chip, 3f, 38, 14);
            cats.addView(chip);
        }
        pad.addView(cats);
        String[] items = EMOJI_CATS[emojiCategory];
        LinearLayout grid = new LinearLayout(this);
        grid.setOrientation(LinearLayout.VERTICAL);
        for (int i = 1; i < items.length; i += 8) {
            LinearLayout row = keyRow();
            for (int j = i; j < Math.min(i + 8,
                    items.length); j++) {
                String emoji = items[j];
                row.addView(key(emoji, 1f, KEY_WHITE,
                        () -> commit(emoji)));
            }
            grid.addView(row);
        }
        PagerLayout pager = new PagerLayout(this, dir -> {
            int next = emojiCategory - dir;
            if (next < 0) next = EMOJI_CATS.length - 1;
            if (next >= EMOJI_CATS.length) next = 0;
            emojiCategory = next;
            rebuildBody();
            if (body != null) {
                body.setTranslationX(-dir * Ui.dp(this, 40));
                body.animate().translationX(0)
                        .setDuration(170).start();
            }
        });
        pager.addView(grid, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        pad.addView(pager);
        LinearLayout bottom = keyRow();
        bottom.addView(key("返回", 1.6f, KEY_GREY,
                this::backToKeyboard));
        bottom.addView(deleteKey(1.6f, KEY_GREY));
        pad.addView(bottom);
        return pad;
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
        boolean recording = prefs.getBoolean(
                "clip_record", true);
        LinearLayout settings = keyRow();
        settings.addView(key("记录 " + (recording ? "开" : "关"),
                1.5f, recording ? KEY_ACCENT : KEY_WHITE, () -> {
                    prefs.edit().putBoolean("clip_record",
                            !recording).apply();
                    rebuildBody();
                }));
        settings.addView(key("清空", 1.5f, KEY_WHITE, () -> {
            prefs.edit().remove("clip_history").apply();
            rebuildBody();
        }));
        pad.addView(settings);
        pad.addView(listPad(clipHistory(),
                recording ? "暂无剪贴板记录" : "记录已关",
                false));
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

    private TextView toggleKey(String label, boolean on,
                               Runnable toggle) {
        return key(label + (on ? " 开" : " 关"), 1.5f,
                on ? KEY_ACCENT : KEY_WHITE, () -> {
                    toggle.run();
                    learningVersion++;
                    rebuildBody();
                    updateCandidates();
                });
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
        // 7.1 砍冗余：打开YANG/键盘选择/定制工具栏只在
        // 面板（及工具栏）保留一处，设置页不再重复。
        pad.addView(floating);
        // 7.4 权重开关：模糊拼音/智能纠错/热词/纯离线。
        LinearLayout weights = keyRow();
        weights.addView(toggleKey("模糊拼音", fuzzyEnabled,
                () -> {
                    fuzzyEnabled = !fuzzyEnabled;
                    prefs.edit().putBoolean("ime_fuzzy",
                            fuzzyEnabled).apply();
                }));
        weights.addView(toggleKey("智能纠错",
                correctionEnabled, () -> {
                    correctionEnabled = !correctionEnabled;
                    prefs.edit().putBoolean("ime_correction",
                            correctionEnabled).apply();
                }));
        weights.addView(toggleKey("热词", hotEnabled
                && !offlineOnly, () -> {
                    hotEnabled = !hotEnabled;
                    prefs.edit().putBoolean("ime_hot",
                            hotEnabled).apply();
                }));
        weights.addView(toggleKey("纯离线", offlineOnly,
                () -> {
                    offlineOnly = !offlineOnly;
                    prefs.edit().putBoolean("ime_offline",
                            offlineOnly).apply();
                    statusText = offlineOnly
                            ? "纯离线已开，热词/联网语音已关"
                            : "纯离线已关";
                }));
        pad.addView(weights);
        LinearLayout feel = keyRow();
        String[] hapticNames = {"关", "弱", "中", "强"};
        feel.addView(key("震动 " + hapticNames[hapticLevel],
                1.5f, hapticLevel > 0 ? KEY_ACCENT : KEY_WHITE,
                () -> {
                    hapticLevel = (hapticLevel + 1) % 4;
                    hapticsEnabled = hapticLevel > 0;
                    prefs.edit().putInt("haptic_level",
                            hapticLevel).putBoolean("haptics",
                            hapticsEnabled).apply();
                    rebuildBody();
                }));
        feel.addView(key("复制诊断", 1.5f, KEY_WHITE,
                this::copyDiagnostics));
        feel.addView(key("返回键盘", 1.5f, KEY_ACCENT,
                this::backToKeyboard));
        feel.addView(key("清除选词学习", 1.5f, KEY_WHITE, () -> {
            learned.clear();
            lastUsed.clear();
            learningVersion++;
            prefs.edit().remove("ime_learned")
                    .remove("ime_last_used").apply();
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
        // 7.2 只推一个推荐模型：Zipformer 极速。
        LinearLayout section = new LinearLayout(this);
        section.setOrientation(LinearLayout.VERTICAL);
        String id = VoiceModelManager.ID_ZIPFORMER;
        VoiceModelManager.Spec spec =
                VoiceModelManager.spec(id);
        TextView header = new TextView(this);
        header.setText("语音模型（推荐）");
        header.setTextSize(13);
        header.setTextColor(mutedColor());
        header.setPadding(Ui.dp(this, 6), Ui.dp(this, 10),
                Ui.dp(this, 6), Ui.dp(this, 2));
        section.addView(header);
        LinearLayout title = keyRow();
        title.addView(key(spec.title + " · " + spec.tagline
                        + " · " + voiceModels.stateText(id),
                3f, KEY_ACCENT, () -> {
                }));
        section.addView(title);
        LinearLayout actions = keyRow();
        if (voiceModels.isBusy(id)) {
            actions.addView(key("取消", 1f, KEY_WHITE,
                    () -> voiceModels.cancel()));
        } else if (voiceModels.isReady(id)) {
            actions.addView(key("校验", 1f, KEY_WHITE,
                    () -> voiceModels.verify(id)));
            actions.addView(key("删除", 1f, KEY_WHITE,
                    () -> voiceModels.delete(id)));
        } else {
            actions.addView(key("下载", 1f, KEY_ACCENT,
                    () -> voiceModels.download(id)));
        }
        section.addView(actions);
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
            inner.setBackground(baseBg());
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
            // 五笔满四码自动上首选再开新码；
            // 双拼编码过长先上首选。
            if (kbType == KB_WUBI && composing.length() >= 4
                    && hasBuffer()) {
                commitFirstCandidate();
            } else if (kbType == KB_SHUANGPIN
                    && composing.length() >= 12
                    && hasBuffer()) {
                commitFirstCandidate();
            }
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

    private String bufferKey() {
        return kbType + "|" + t9Digits + "|" + composing;
    }

    /** Active small-print code filter, or "" — a composing
     *  change since it was set clears it automatically. */
    private String activeCodeFilter() {
        if (codeFilter.isEmpty()) return "";
        if (!bufferKey().equals(codeFilterBuffer)) {
            codeFilter = "";
            codeFilterBuffer = "";
            return "";
        }
        return codeFilter;
    }

    /** Tap the small code above a candidate: filter by
     *  that code; tap the same code again to cancel. */
    private void toggleCodeFilter(String code) {
        if (code == null || code.isEmpty()) return;
        if (code.equals(activeCodeFilter())) {
            codeFilter = "";
            codeFilterBuffer = "";
        } else {
            codeFilter = code;
            codeFilterBuffer = bufferKey();
        }
        if (candidateExpanded) rebuildBody();
        updateCandidates();
    }

    /** Engine candidates for the current buffer (cached:
     *  updateCandidates + expanded grid ask repeatedly).
     *  The small-print code filter applies on top of the
     *  cached list, so the highlighted first candidate and
     *  space always pick from what is shown; a filter that
     *  would leave zero candidates falls back to all. */
    private List<ImeEngine.Candidate> currentCandidates() {
        applyImeOptions();
        String key = kbType + "|" + t9Digits + "|"
                + composing + "|" + t9Filter + "|"
                + learningVersion + "|" + fuzzyEnabled
                + correctionEnabled + hotEnabled + offlineOnly
                + passwordField + "|"
                + ImeEngine.options().context + "|"
                + pinnedWords.hashCode() + "|"
                + blockedWords.hashCode() + "|"
                + customPhrases().hashCode();
        if (key.equals(candidateCacheKey)
                && candidateCache != null) {
            return applyCodeFilter(candidateCache);
        }
        List<ImeEngine.Candidate> result;
        if (t9Digits.length() > 0) {
            result = ImeEngine.t9Candidates(
                    t9Digits.toString(), t9Filter, learning());
        } else if (composing.length() > 0
                && kbType == KB_WUBI) {
            result = ImeEngine.wubiCandidates(
                    composing.toString(), learning());
        } else if (composing.length() > 0
                && kbType == KB_SHUANGPIN) {
            result = ImeEngine.shuangpinCandidates(
                    composing.toString(), learning());
        } else if (composing.length() > 0) {
            result = ImeEngine.pinyinCandidates(
                    composing.toString(), learning());
        } else {
            result = new ArrayList<>();
        }
        candidateCacheKey = key;
        candidateCache = result;
        return applyCodeFilter(result);
    }

    private List<ImeEngine.Candidate> applyCodeFilter(
            List<ImeEngine.Candidate> base) {
        String filter = activeCodeFilter();
        if (filter.isEmpty()) return new ArrayList<>(base);
        List<ImeEngine.Candidate> filtered = new ArrayList<>();
        for (ImeEngine.Candidate candidate : base) {
            if (candidate.code.startsWith(filter)) {
                filtered.add(candidate);
            }
        }
        return filtered.isEmpty()
                ? new ArrayList<>(base) : filtered;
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
    private boolean commit(String text) {
        if (text == null || text.isEmpty()) return false;
        InputConnection ic = getCurrentInputConnection();
        if (ic != null) {
            ic.beginBatchEdit();
            boolean ok = ic.commitText(text, 1);
            ic.endBatchEdit();
            if (ok) {
                noteCommitted(text);
                return true;
            }
            if (sendAsKeyEvents(ic, text)) return true;
            statusText = "当前输入框拒绝上屏";
            updateCandidates();
            return false;
        }
        statusText = "当前输入框不可用";
        updateCandidates();
        return false;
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
        applyImeOptions();
        candidateRow.removeAllViews();
        if (!menuWord.isEmpty()) {
            renderCandidateMenu();
            statusView.setText(menuWord);
            updateChrome();
            return;
        }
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
                candidateRow.addView(codedCandidateChip(
                        candidate, i == 0));
            }
        } else if (composing.length() > 0) {
            status = kbType == KB_WUBI
                    ? composing.toString()
                    : kbType == KB_SHUANGPIN
                            ? ImeEngine.shuangpinDisplay(
                                    composing.toString())
                            : ImeEngine.segmentDisplay(
                                    composing.toString(),
                                    false, learning());
            List<ImeEngine.Candidate> candidates =
                    currentCandidates();
            for (int i = 0; i < candidates.size(); i++) {
                ImeEngine.Candidate candidate = candidates.get(i);
                candidateRow.addView(codedCandidateChip(
                        candidate, i == 0));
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
            java.util.Set<String> seenEn =
                    new java.util.HashSet<>(candidates);
            for (String fix : ImeAi.englishCorrections(
                    currentWord.toString())) {
                if (!seenEn.add(fix)) continue;
                candidateRow.addView(candidateChip(fix + "✎",
                        false, () -> commitEnglish(fix)));
            }
        } else if (hasAssociation()) {
            status = "⌃ " + lastCommitted;
            java.util.Set<String> seenAssoc =
                    new java.util.HashSet<>();
            java.util.List<String> assoc =
                    ImeAi.predictCompletion(lastCommitted);
            String emoji = ImeAi.emojiFor(lastCommitted);
            if (!emoji.isEmpty()) assoc.add(emoji);
            for (String word : assoc) {
                if (!seenAssoc.add(word)) continue;
                candidateRow.addView(candidateChip(word, false,
                        () -> {
                            ImeAi.diagAssociations++;
                            learnWord(word);
                            commit(word);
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

    /** 7.4 长按候选菜单：固定置顶/删除该词/加常用语/
     *  复制/取消，候选栏内渲染，不弹窗不跳页。 */
    private void renderCandidateMenu() {
        String word = menuWord;
        for (String[] item : ImeEngine.CANDIDATE_MENU) {
            String id = item[0];
            String label = id.equals("pin")
                    && pinnedWords.contains(word)
                    ? "取消置顶" : item[1];
            candidateRow.addView(candidateChip(label,
                    id.equals("pin"), () -> {
                        menuWord = "";
                        switch (id) {
                            case "pin":
                                if (!pinnedWords.remove(word)) {
                                    pinnedWords.add(word);
                                    blockedWords.remove(word);
                                    statusText = "已固定置顶";
                                } else {
                                    statusText = "已取消置顶";
                                }
                                savePersonalMeta();
                                break;
                            case "delete":
                                blockedWords.add(word);
                                pinnedWords.remove(word);
                                learned.remove(word);
                                lastUsed.remove(word);
                                savePersonalMeta();
                                statusText = "已删除该词";
                                break;
                            case "phrase":
                                addCustomPhrase(word);
                                statusText = "已加常用语";
                                break;
                            case "copy":
                                if (clipboard != null) {
                                    clipboard.setPrimaryClip(
                                            ClipData.newPlainText(
                                                    "YANG", word));
                                }
                                statusText = "已复制";
                                break;
                            default:
                                statusText = "";
                                break;
                        }
                        learningVersion++;
                        updateCandidates();
                    }));
        }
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

    /** 7.3 候选两行芯片（与 iPhone 同效果）：上方小字
     *  编码胶囊（拼音/T9 拼写、五笔全码、双拼解码
     *  拼音），点小字按该编码筛选候选、再点取消，
     *  选中态 accent；下方候选本身点按正常上屏。
     *  无编码时退回单行芯片。 */
    private View codedCandidateChip(
            ImeEngine.Candidate candidate, boolean first) {
        TextView chip = candidateChip(
                candidate.text
                        + (candidate.corrected ? "✎" : ""),
                first, () -> commitCandidate(candidate));
        chip.setOnLongClickListener(v -> {
            haptic(v);
            menuWord = candidate.text;
            updateCandidates();
            return true;
        });
        if (candidate.code.isEmpty()) return chip;
        boolean selected = candidate.code
                .equals(activeCodeFilter());
        TextView codeView = new TextView(this);
        codeView.setText(candidate.code);
        codeView.setTextSize(9);
        codeView.setTypeface(Typeface.create(
                "sans-serif-medium", Typeface.BOLD));
        codeView.setTextColor(selected
                ? inkColor() : mutedColor());
        codeView.setGravity(Gravity.CENTER);
        codeView.setSingleLine(true);
        codeView.setPadding(Ui.dp(this, 6), 0,
                Ui.dp(this, 6), 0);
        int codeStyle = selected ? KEY_ACCENT : KEY_GREY;
        codeView.setBackground(keyBg(codeStyle, 999));
        LinearLayout.LayoutParams codeParams =
                new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        Ui.dp(this, 14));
        codeParams.gravity = Gravity.CENTER_HORIZONTAL;
        codeView.setLayoutParams(codeParams);
        codeView.setClickable(true);
        codeView.setFocusable(false);
        codeView.setContentDescription(
                "按编码 " + candidate.code + " 筛选候选");
        codeView.setOnClickListener(v -> {
            haptic(v);
            toggleCodeFilter(candidate.code);
        });
        attachPressFeedback(codeView, codeStyle, 999);
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setGravity(Gravity.CENTER_HORIZONTAL);
        LinearLayout.LayoutParams wrapParams =
                new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
        wrapParams.setMargins(Ui.dp(this, 2), Ui.dp(this, 1),
                Ui.dp(this, 2), Ui.dp(this, 1));
        wrap.setLayoutParams(wrapParams);
        LinearLayout.LayoutParams chipParams =
                (LinearLayout.LayoutParams)
                        chip.getLayoutParams();
        chipParams.gravity = Gravity.CENTER_HORIZONTAL;
        chipParams.setMargins(0, Ui.dp(this, 1), 0, 0);
        chip.setLayoutParams(chipParams);
        // Rise/fade as one unit, not text-only.
        chip.animate().cancel();
        chip.setAlpha(1f);
        chip.setTranslationY(0);
        wrap.addView(codeView);
        wrap.addView(chip);
        wrap.setAlpha(0f);
        wrap.setTranslationY(Ui.dp(this, 6));
        wrap.animate().alpha(1f).translationY(0)
                .setDuration(130).start();
        return wrap;
    }

    // ------------------------------------------------------------ voice bar

    /**
     * 语音实时条（输入框上方）：partial 大字实时显示 +
     * 波形 + 一键修正/原文、标点、同音备选、重说、上屏。
     * 无长说明文字。
     */
    private LinearLayout buildVoiceBar() {
        // 松手后的编辑条：撤回/重说/完成。文字已直接
        // 在输入框里，不再有上屏/原文/同音备选。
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
        voiceTextView = new TextView(this);
        voiceTextView.setTextSize(17);
        voiceTextView.setTextColor(inkColor());
        voiceTextView.setMaxLines(3);
        voiceTextView.setEllipsize(
                android.text.TextUtils.TruncateAt.START);
        bar.addView(voiceTextView);
        voiceActionRow = new LinearLayout(this);
        voiceActionRow.setOrientation(LinearLayout.HORIZONTAL);
        voiceActionRow.setGravity(Gravity.CENTER_VERTICAL);
        bar.addView(voiceActionRow);
        return bar;
    }

    /** 长按语音全键盘动画：整面渐变 + 波形 + 实时字。 */
    private LinearLayout buildVoiceOverlay() {
        LinearLayout overlay = new LinearLayout(this);
        overlay.setOrientation(LinearLayout.VERTICAL);
        overlay.setGravity(Gravity.CENTER);
        GradientDrawable bg = new GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                dark() ? new int[]{0xFF1D3A4A, 0xFF17453A,
                        0xFF4A3F1D}
                        : new int[]{0xFFBFE3FF, 0xFFB9F0D8,
                                0xFFFFE9B8});
        overlay.setBackground(bg);
        // 点按覆盖层停止识别进编辑（长按空格的手势
        // 目标仍是空格键，不受影响）。
        overlay.setClickable(true);
        overlay.setFocusable(false);
        overlay.setOnClickListener(v -> stopVoice(false));
        voiceOverlayWave = new WaveView(this);
        overlay.addView(voiceOverlayWave,
                new LinearLayout.LayoutParams(
                        Ui.dp(this, 180), Ui.dp(this, 56)));
        voiceOverlayText = new TextView(this);
        voiceOverlayText.setTextSize(23);
        voiceOverlayText.setTextColor(dark() ? 0xFFF2F4F7
                : 0xFF1F2328);
        voiceOverlayText.setGravity(Gravity.CENTER);
        voiceOverlayText.setMaxLines(4);
        voiceOverlayText.setPadding(Ui.dp(this, 24),
                Ui.dp(this, 14), Ui.dp(this, 24), 0);
        overlay.addView(voiceOverlayText);
        TextView hint = new TextView(this);
        hint.setText("上滑撤回 · 松手/点按编辑");
        hint.setTextSize(13);
        hint.setTextColor(mutedColor());
        hint.setGravity(Gravity.CENTER);
        hint.setPadding(0, Ui.dp(this, 16), 0, 0);
        overlay.addView(hint);
        return overlay;
    }

    private TextView voiceChip(String label, boolean accent,
                               Runnable action) {
        TextView chip = new TextView(this);
        chip.setText(label);
        chip.setTextSize(15);
        chip.setTextColor(accent ? 0xFF0B6B4A : inkColor());
        chip.setGravity(Gravity.CENTER);
        chip.setPadding(Ui.dp(this, 18), Ui.dp(this, 8),
                Ui.dp(this, 18), Ui.dp(this, 8));
        int style = accent ? KEY_ACCENT : KEY_GREY;
        chip.setBackground(keyBg(style, 999));
        LinearLayout.LayoutParams params =
                new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
        params.setMargins(Ui.dp(this, 3), Ui.dp(this, 6),
                Ui.dp(this, 3), Ui.dp(this, 2));
        chip.setLayoutParams(params);
        chip.setClickable(true);
        chip.setFocusable(false);
        chip.setOnClickListener(v -> action.run());
        attachPressFeedback(chip, style, 999);
        return chip;
    }

    private void refreshVoiceBar() {
        if (voiceTextView == null) return;
        voiceTextView.setText(voiceDraft);
        voiceActionRow.removeAllViews();
        voiceActionRow.addView(voiceChip("撤回", false,
                this::withdrawVoice));
        voiceActionRow.addView(voiceChip("重说", false, () -> {
            deleteVoiceInserted();
            voiceRaw = "";
            voiceDraft = "";
            voiceInserted = "";
            startVoice();
        }));
        View spacer = new View(this);
        voiceActionRow.addView(spacer,
                new LinearLayout.LayoutParams(0, 1, 1f));
        voiceActionRow.addView(voiceChip("完成", true,
                this::finishVoiceEdit));
    }

    /** partial/结果直接进输入框：先删已插入，再插新文。 */
    private void replaceVoiceInserted(String text) {
        InputConnection ic = getCurrentInputConnection();
        if (ic == null || text == null) return;
        ic.beginBatchEdit();
        if (!voiceInserted.isEmpty()) {
            ic.deleteSurroundingText(
                    voiceInserted.length(), 0);
        }
        boolean ok = text.isEmpty()
                || ic.commitText(text, 1);
        ic.endBatchEdit();
        voiceInserted = ok ? text : "";
        if (!ok) statusText = "当前输入框拒绝上屏";
    }

    private void deleteVoiceInserted() {
        if (voiceInserted.isEmpty()) return;
        InputConnection ic = getCurrentInputConnection();
        if (ic != null) {
            ic.deleteSurroundingText(
                    voiceInserted.length(), 0);
        }
        voiceInserted = "";
    }

    /** 上滑撤回：停识别，删掉已插入的文字。 */
    private void cancelVoiceWithdraw() {
        voiceCancelled = true;
        destroyRecognizer();
        listening = false;
        spaceVoiceActive = false;
        deleteVoiceInserted();
        voiceRaw = "";
        voiceDraft = "";
        statusText = "已撤回";
        rebuildToolbar();
        updateCandidates();
    }

    private void withdrawVoice() {
        deleteVoiceInserted();
        voiceRaw = "";
        voiceDraft = "";
        statusText = "已撤回";
        updateCandidates();
    }

    /** 完成：文字已在输入框，只收起编辑条，不重复上屏。 */
    private void finishVoiceEdit() {
        noteCommitted(voiceDraft);
        learnWord(voiceDraft.length() <= 8 ? voiceDraft : "");
        voiceRaw = "";
        voiceDraft = "";
        voiceInserted = "";
        statusText = "";
        rebuildToolbar();
        updateCandidates();
    }

    private void noteCommitted(String text) {
        if (passwordField) {
            lastCommitted = "";
            return;
        }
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
                && !passwordField
                && !ImeAi.predictCompletion(lastCommitted)
                        .isEmpty();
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
        // 7.2 语音文字直接插入输入框，无 composing 预览。
        voicePreview = false;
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
        voiceCancelled = false;
        // 新一轮语音：旧编辑稿文字已在输入框，保留；
        // 组字中的拼音先上首选，避免和语音文字混排。
        if (hasBuffer()) commitFirstCandidate();
        voiceRaw = "";
        voiceDraft = "";
        voiceInserted = "";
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
                && (!voiceForceRegular || offlineOnly);
        if (offlineOnly && !onDeviceAvailable) {
            statusText = "纯离线：设备无离线语音模型";
            toast("纯离线模式下无离线语音可用");
            updateCandidates();
            return;
        }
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
                if (voiceOverlayWave != null) {
                    voiceOverlayWave.setLevel(rmsdB);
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
                if (voiceCancelled) return;
                listening = false;
                spaceVoiceActive = false;
                if (voiceDraft.isEmpty()) {
                    clearVoicePreview();
                    voiceRaw = "";
                }
                destroyRecognizer();
                // On-device recognizer without a zh model:
                // fall back to the regular service once.
                if (recognizerOnDevice && !offlineOnly
                        && !voiceRetryUsed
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
                    toast(voiceErrorText(error)
                            + "，草稿已保留");
                }
                rebuildToolbar();
                updateCandidates();
            }

            @Override
            public void onResults(Bundle results) {
                if (voiceCancelled) return;
                listening = false;
                spaceVoiceActive = false;
                voiceCommitOnResult = false;
                ArrayList<String> texts = results == null ? null
                        : results.getStringArrayList(
                                SpeechRecognizer
                                        .RESULTS_RECOGNITION);
                statusText = "";
                if (texts != null && !texts.isEmpty()
                        && !texts.get(0).trim().isEmpty()) {
                    voiceRaw = texts.get(0).trim();
                    // 纠错只留默认修正版，直接替换已插入。
                    voiceDraft = ImeAi.voiceCorrect(voiceRaw);
                    replaceVoiceInserted(voiceDraft);
                } else if (voiceDraft.isEmpty()) {
                    voiceRaw = "";
                    statusText = "没听清，再试一次";
                }
                destroyRecognizer();
                rebuildToolbar();
                updateCandidates();
            }

            @Override
            public void onPartialResults(
                    Bundle partialResults) {
                if (voiceCancelled) return;
                ArrayList<String> texts =
                        partialResults == null ? null
                                : partialResults
                                        .getStringArrayList(
                                                SpeechRecognizer
                                                        .RESULTS_RECOGNITION);
                if (texts != null && !texts.isEmpty()
                        && !texts.get(0).trim().isEmpty()) {
                    ImeAi.diagVoicePartials++;
                    voiceRaw = texts.get(0).trim();
                    voiceDraft = ImeAi.voiceCorrect(voiceRaw);
                    statusText = "";
                    // 实时文字直接进输入框（先删后插）。
                    replaceVoiceInserted(voiceDraft);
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
        if (recognizerOnDevice || offlineOnly) {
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
        if (voiceOverlayWave != null) {
            voiceOverlayWave.reset();
        }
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
        if (passwordField) return;
        if (!prefs.getBoolean("clip_record", true)) return;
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

}
