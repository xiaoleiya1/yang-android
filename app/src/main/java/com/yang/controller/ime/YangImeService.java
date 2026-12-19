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
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.RelativeSizeSpan;
import android.view.Gravity;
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

import com.yang.controller.MainActivity;
import com.yang.controller.Ui;

import org.json.JSONArray;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * YANG 输入法 6.2 — WeChat-IME style layout: light grey base,
 * white rounded keys, grey side keys.
 *
 * Default keyboard is the 9-key (T9) pad: tapping a letter
 * group appends its digit to an internal buffer and candidates
 * come from ImeDictionary entries whose pinyin T9 signature
 * starts with those digits (spelling chips filter further).
 * 26-key pinyin and English are selectable in 键盘选择 and
 * persisted. The top-left button expands a 4x2 function-card
 * panel; the circular toolbar shows only a few tools by
 * default and is customizable （定制工具栏， persisted).
 * Long-pressing space starts voice input (mic on the space
 * key), releasing stops and commits; short press is space /
 * first candidate. Voice uses the system SpeechRecognizer
 * (offline model engine not linked yet, labelled honestly).
 *
 * Input reliability (the 6.1 "键盘输入不了" fix): the pinyin /
 * T9 buffer is internal only — no setComposingText dependency,
 * so editors that mishandle composing regions cannot swallow
 * keystrokes; candidates show in our own bar and commit with
 * commitText whose boolean result is checked, falling back to
 * hardware key events when an editor refuses text (TYPE_NULL
 * fields etc.). The input view is built once and refreshed in
 * place (toolbar/body/candidates), never swapped wholesale via
 * setInputView on mode/voice changes, so key listeners are
 * never lost to a view rebuild.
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
    private LinearLayout toolbarRow;
    private LinearLayout candidateBar;
    private LinearLayout body;
    private LinearLayout candidateRow;
    private TextView statusView;
    private TextView voiceStopView;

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
    private final Handler handler = new Handler(Looper.getMainLooper());
    private VoiceModelManager voiceModels;
    private ClipboardManager clipboard;
    private final ClipboardManager.OnPrimaryClipChangedListener
            clipListener = this::rememberClipboard;

    private HandView handView;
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

    // ------------------------------------------------------------ root / chrome

    private View buildRoot() {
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

        // Circular toolbar (default few tools, customizable).
        HorizontalScrollView toolbarScroll =
                new HorizontalScrollView(this);
        toolbarScroll.setHorizontalScrollBarEnabled(false);
        toolbarRow = new LinearLayout(this);
        toolbarRow.setOrientation(LinearLayout.HORIZONTAL);
        toolbarRow.setGravity(Gravity.CENTER_VERTICAL);
        toolbarScroll.addView(toolbarRow);
        inner.addView(toolbarScroll);
        // Keep a handle for visibility toggling via the scroll.
        toolbarRow.setTag(toolbarScroll);

        // Candidate bar (replaces toolbar while composing,
        // like WeChat IME).
        candidateBar = new LinearLayout(this);
        candidateBar.setOrientation(LinearLayout.HORIZONTAL);
        candidateBar.setGravity(Gravity.CENTER_VERTICAL);
        candidateBar.setMinimumHeight(Ui.dp(this, 46));
        statusView = new TextView(this);
        statusView.setTextSize(14);
        statusView.setTextColor(mutedColor());
        statusView.setPadding(Ui.dp(this, 8), 0, Ui.dp(this, 4), 0);
        statusView.setClickable(true);
        statusView.setFocusable(false);
        statusView.setOnClickListener(v -> {
            if (!hasBuffer() && !listening) {
                statusText = "";
                updateCandidates();
            }
        });
        candidateBar.addView(statusView);
        HorizontalScrollView scroll = new HorizontalScrollView(this);
        scroll.setHorizontalScrollBarEnabled(false);
        candidateRow = new LinearLayout(this);
        candidateRow.setOrientation(LinearLayout.HORIZONTAL);
        candidateRow.setGravity(Gravity.CENTER_VERTICAL);
        scroll.addView(candidateRow);
        candidateBar.addView(scroll, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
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
        candidateBar.addView(voiceStopView);
        inner.addView(candidateBar);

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
        if (toolbarRow == null || candidateBar == null) return;
        View toolbarScroll = (View) toolbarRow.getTag();
        boolean showCandidates = !isPanelMode()
                && (hasBuffer() || listening
                        || !statusText.isEmpty()
                        || mode == MODE_HAND);
        if (toolbarScroll != null) {
            toolbarScroll.setVisibility(isPanelMode()
                    || showCandidates ? View.GONE : View.VISIBLE);
        }
        candidateBar.setVisibility(showCandidates
                ? View.VISIBLE : View.GONE);
        if (voiceStopView != null) {
            voiceStopView.setVisibility(listening
                    ? View.VISIBLE : View.GONE);
        }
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
        toolbarRow.addView(circleButton("⌃", () -> switchMode(MODE_PANEL)));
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
        return button;
    }

    private void switchMode(int newMode) {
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
            if (hasBuffer()) commitFirstCandidate();
            commit(String.valueOf(digit));
            return true;
        });
        return key;
    }

    private TextView deleteKey(float weight, int style) {
        TextView key = key("⌫", weight, style, this::onDelete);
        key.setOnLongClickListener(v -> {
            if (hasBuffer()) {
                clearBuffers();
            } else {
                InputConnection ic = getCurrentInputConnection();
                if (ic != null) ic.deleteSurroundingText(20, 0);
                currentWord.setLength(0);
            }
            updateCandidates();
            return true;
        });
        return key;
    }

    /**
     * Space key with mic: short press = space / first
     * candidate; long press (350ms) starts voice recording,
     * releasing stops and the result commits (WeChat style).
     */
    private TextView spaceKey(float weight) {
        TextView key = key("🎙 空格", weight, KEY_WHITE, () -> {
        });
        key.setTextSize(15);
        final boolean[] longFired = {false};
        final Runnable longPress = () -> {
            longFired[0] = true;
            spaceVoiceActive = true;
            startVoice();
        };
        key.setOnTouchListener((v, event) -> {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    longFired[0] = false;
                    handler.postDelayed(longPress, 350);
                    return true;
                case MotionEvent.ACTION_UP:
                    handler.removeCallbacks(longPress);
                    if (longFired[0]) {
                        spaceVoiceActive = false;
                        stopVoice();
                    } else {
                        onSpace();
                    }
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    handler.removeCallbacks(longPress);
                    if (longFired[0]) {
                        spaceVoiceActive = false;
                        stopVoice();
                    }
                    return true;
                default:
                    return true;
            }
        });
        return key;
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
                String label = (shift || caps)
                        ? String.valueOf(Character.toUpperCase(c))
                        : String.valueOf(c);
                row.addView(key(label, 1f, KEY_WHITE,
                        () -> onLetter(c)));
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

    private View functionPanel() {
        LinearLayout pad = new LinearLayout(this);
        pad.setOrientation(LinearLayout.VERTICAL);
        // Top row: white circle up-arrow (collapse) left,
        // white capsule + adjust right.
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

        String[][] cards = {
                {"🎙", "语音转文字"},
                {"☺", "表情"},
                {"⌨", "键盘选择"},
                {"▦", "定制工具栏"},
                {"▤", "剪贴板"},
                {"≡", "常用语"},
                {"✎", "手写找字"},
                {"🎙", "AI录音笔"},
        };
        Runnable[] actions = {
                () -> {
                    backToKeyboard();
                    startVoice();
                },
                () -> switchMode(MODE_EMOJI),
                () -> switchMode(MODE_KB_SELECT),
                () -> switchMode(MODE_TOOLBAR_CUSTOM),
                () -> switchMode(MODE_CLIP),
                () -> switchMode(MODE_PHRASE),
                () -> switchMode(MODE_HAND),
                () -> {
                    backToKeyboard();
                    startVoice();
                },
        };
        for (int r = 0; r < 2; r++) {
            LinearLayout row = keyRow();
            for (int c = 0; c < 4; c++) {
                int index = r * 4 + c;
                row.addView(functionCard(cards[index][0],
                        cards[index][1], actions[index]));
            }
            pad.addView(row);
        }
        TextView note = new TextView(this);
        note.setText("语音/AI录音笔：系统语音识别（离线引擎未接入）"
                + " · 长按空格也可语音");
        note.setTextSize(11);
        note.setTextColor(mutedColor());
        note.setGravity(Gravity.CENTER);
        note.setPadding(0, Ui.dp(this, 6), 0, Ui.dp(this, 2));
        pad.addView(note);
        return pad;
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
        String[][] options = {
                {"九宫格（9键）", "拼音九宫格，默认"},
                {"26键", "全键盘拼音"},
                {"英文", "26键英文"},
        };
        for (int i = 0; i < options.length; i++) {
            int type = i;
            LinearLayout row = keyRow();
            row.addView(key((kbType == type ? "● " : "○ ")
                            + options[i][0] + "   "
                            + options[i][1],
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
        TextView note = new TextView(this);
        note.setText("选择会保存，下次打开键盘保持");
        note.setTextSize(11);
        note.setTextColor(mutedColor());
        note.setGravity(Gravity.CENTER);
        note.setPadding(0, Ui.dp(this, 6), 0, Ui.dp(this, 2));
        pad.addView(note);
        return pad;
    }

    private View toolbarCustomPanel() {
        LinearLayout pad = new LinearLayout(this);
        pad.setOrientation(LinearLayout.VERTICAL);
        pad.addView(panelHeader("定制工具栏（点选增减）"));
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
        TextView note = new TextView(this);
        note.setText("左上展开与右上收起固定显示 · 修改即时保存");
        note.setTextSize(11);
        note.setTextColor(mutedColor());
        note.setGravity(Gravity.CENTER);
        note.setPadding(0, Ui.dp(this, 6), 0, Ui.dp(this, 2));
        pad.addView(note);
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
        header.setText("离线语音模型（按需下载，不占安装包）· "
                + voiceModels.engineDescription()
                + " · 可用空间"
                + VoiceModelManager.formatBytes(
                        voiceModels.freeBytes()));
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
            TextView detail = new TextView(this);
            detail.setText(spec.tagline);
            detail.setTextSize(11);
            detail.setTextColor(mutedColor());
            detail.setPadding(Ui.dp(this, 8), 0,
                    Ui.dp(this, 8), Ui.dp(this, 2));
            section.addView(detail);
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

    private List<String> currentCandidates() {
        if (t9Digits.length() > 0) {
            return ImeDictionary.t9Candidates(
                    t9Digits.toString(), t9Filter);
        }
        if (composing.length() > 0) {
            return ImeDictionary.pinyinCandidates(
                    composing.toString());
        }
        return new ArrayList<>();
    }

    private void commitFirstCandidate() {
        List<String> candidates = currentCandidates();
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

    private void commitCandidate(String candidate) {
        clearBuffers();
        commit(candidate);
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
            if (ok) return;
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

    private void updateCandidates() {
        if (candidateRow == null || statusView == null) return;
        candidateRow.removeAllViews();
        List<String> candidates = new ArrayList<>();
        String status = statusText;
        if (t9Digits.length() > 0) {
            status = t9Filter.isEmpty()
                    ? t9Digits.toString() : t9Filter;
            // Spelling filter chips first.
            for (String spelling : ImeDictionary.t9Spellings(
                    t9Digits.toString())) {
                candidateRow.addView(spellingChip(spelling));
            }
            candidates = currentCandidates();
            if (candidates.isEmpty()) {
                candidates = new ArrayList<>();
                candidates.add(t9Digits.toString());
            }
        } else if (composing.length() > 0) {
            status = composing.toString();
            candidates = currentCandidates();
        } else if (mode == MODE_EN && currentWord.length() > 0) {
            status = currentWord.toString();
            candidates = ImeDictionary.englishCandidates(
                    currentWord.toString());
            if (candidates.isEmpty() && statusText.isEmpty()) {
                status = "";
            }
        } else if (mode == MODE_HAND) {
            int strokes = handView == null ? 0 : handView.strokeCount();
            status = strokes > 0 ? strokes + " 画"
                    + (handComponent.isEmpty()
                            ? "" : " · " + handComponent)
                    : handComponent.isEmpty()
                            ? "写字或选偏旁找字" : handComponent;
            candidates = ImeDictionary.strokeCandidates(
                    strokes, handComponent);
        }
        statusView.setText(status);
        for (String candidate : candidates) {
            candidateRow.addView(candidateChip(candidate));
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
        chip.setBackground(keyBg(spelling.equals(t9Filter)
                ? KEY_ACCENT : KEY_GREY, 999));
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
        return chip;
    }

    private TextView candidateChip(String candidate) {
        TextView chip = new TextView(this);
        chip.setText(candidate);
        chip.setTextSize(17);
        chip.setTextColor(inkColor());
        chip.setGravity(Gravity.CENTER);
        chip.setPadding(Ui.dp(this, 12), Ui.dp(this, 6),
                Ui.dp(this, 12), Ui.dp(this, 6));
        chip.setBackground(keyBg(KEY_WHITE, 10));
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
        chip.setOnClickListener(v -> {
            if (mode == MODE_EN) {
                InputConnection ic = getCurrentInputConnection();
                if (ic != null && currentWord.length() > 0) {
                    ic.deleteSurroundingText(
                            currentWord.length(), 0);
                }
                currentWord.setLength(0);
                commit(candidate + " ");
                updateCandidates();
            } else if (mode == MODE_HAND) {
                commit(candidate);
                if (handView != null) handView.clear();
                handComponent = "";
                rebuildBody();
                updateCandidates();
            } else {
                commitCandidate(candidate);
            }
        });
        return chip;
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

    /**
     * System SpeechRecognizer voice input. Fixes vs 6.1:
     * RECORD_AUDIO runtime permission is checked first (an IME
     * cannot request it, so we say so and open app settings);
     * a fresh recognizer is created per session and destroyed
     * on result/error (a reused one sticks in ERROR_CLIENT /
     * busy); error codes map to plain Chinese; results commit
     * through the verified commit() path. Offline model engine
     * is not linked yet — never pretend otherwise.
     */
    private void startVoice() {
        if (listening) return;
        if (!hasMicPermission()) {
            statusText = "麦克风权限未开，点状态栏去开启";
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
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            statusText = "系统语音识别不可用（无识别服务）";
            updateCandidates();
            return;
        }
        destroyRecognizer();
        try {
            recognizer = SpeechRecognizer
                    .createSpeechRecognizer(this);
        } catch (Throwable e) {
            statusText = "语音识别启动失败";
            updateCandidates();
            return;
        }
        recognizer.setRecognitionListener(new RecognitionListener() {
            @Override
            public void onReadyForSpeech(Bundle params) {
                statusText = "请说话…（松手/点停止结束）";
                updateCandidates();
            }

            @Override
            public void onBeginningOfSpeech() {
                statusText = "正在听…";
                updateCandidates();
            }

            @Override
            public void onRmsChanged(float rmsdB) {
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
                statusText = voiceErrorText(error);
                destroyRecognizer();
                rebuildToolbar();
                updateCandidates();
            }

            @Override
            public void onResults(Bundle results) {
                listening = false;
                spaceVoiceActive = false;
                ArrayList<String> texts = results == null ? null
                        : results.getStringArrayList(
                                SpeechRecognizer.RESULTS_RECOGNITION);
                statusText = "";
                if (texts != null && !texts.isEmpty()
                        && !texts.get(0).trim().isEmpty()) {
                    if (hasBuffer()) clearBuffers();
                    commit(texts.get(0).trim());
                } else {
                    statusText = "没听清，再试一次";
                }
                destroyRecognizer();
                rebuildToolbar();
                updateCandidates();
            }

            @Override
            public void onPartialResults(Bundle partialResults) {
                ArrayList<String> texts = partialResults == null
                        ? null : partialResults.getStringArrayList(
                                SpeechRecognizer.RESULTS_RECOGNITION);
                if (texts != null && !texts.isEmpty()) {
                    statusText = texts.get(0);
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
        try {
            recognizer.startListening(intent);
            listening = true;
            voiceStartedAt = System.currentTimeMillis();
            boolean offlineReady = voiceModels.isReady(
                    voiceModels.selectedId())
                    && VoiceModelManager.RUNTIME_LINKED;
            statusText = offlineReady
                    ? "请说话…" : "请说话…（系统语音）";
            rebuildToolbar();
            updateCandidates();
        } catch (Throwable e) {
            listening = false;
            statusText = "语音识别启动失败";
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
            default:
                return "语音识别失败，可重试";
        }
    }

    /** Stop and let the recognizer deliver its result. */
    private void stopVoice() {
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
                updateCandidates();
                return;
            } catch (Throwable ignored) {
            }
        }
        listening = false;
    }

    private void destroyRecognizer() {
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
