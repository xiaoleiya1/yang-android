package com.yang.controller.ime;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.drawable.GradientDrawable;
import android.inputmethodservice.InputMethodService;
import android.os.Bundle;
import android.provider.Settings;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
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
import java.util.List;
import java.util.Locale;

/**
 * YANG 输入法 — a self-contained InputMethodService:
 * pinyin (simple built-in dictionary) / English / number /
 * emoji / clipboard history / phrases / voice (system
 * SpeechRecognizer) / handwriting character lookup (drawn
 * stroke count + component + pinyin) / adjustable height /
 * one-hand (left/right) and floating layouts / YANG jump.
 * Everything is programmatic views in the YANG palette;
 * settings persist in SharedPreferences.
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

    private static final int LAYOUT_NORMAL = 0;
    private static final int LAYOUT_LEFT = 1;
    private static final int LAYOUT_RIGHT = 2;
    private static final int LAYOUT_FLOAT = 3;

    private SharedPreferences prefs;
    private int mode = MODE_PINYIN;
    private int layoutMode = LAYOUT_NORMAL;
    private float heightScale = 1f;
    private int floatBottomDp = 24;

    private LinearLayout body;
    private LinearLayout candidateRow;
    private TextView statusView;
    private final StringBuilder composing = new StringBuilder();
    private final StringBuilder currentWord = new StringBuilder();
    private boolean shift;
    private boolean caps;
    private String statusText = "";

    private SpeechRecognizer recognizer;
    private boolean listening;
    /** 离线语音模型下载管理（按需下载，不进安装包）。 */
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
        voiceModels = new VoiceModelManager(this);
        voiceModels.setListener(id -> {
            // 下载进度走候选栏状态（不重建设置页，免得
            // 滚动位置每 1% 跳一次）；完成/失败才原地刷新。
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
        stopVoice();
        if (recognizer != null) {
            recognizer.destroy();
            recognizer = null;
        }
        super.onDestroy();
    }

    @Override
    public View onCreateInputView() {
        return buildRoot();
    }

    @Override
    public void onStartInputView(EditorInfo info,
                                 boolean restarting) {
        super.onStartInputView(info, restarting);
        composing.setLength(0);
        currentWord.setLength(0);
        shift = false;
        if (body != null) {
            rebuildBody();
            updateCandidates();
        }
    }

    @Override
    public void onFinishInputView(boolean finishingInput) {
        stopVoice();
        super.onFinishInputView(finishingInput);
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK
                && composing.length() > 0) {
            composing.setLength(0);
            setComposing("");
            updateCandidates();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    // ------------------------------------------------------------ root / chrome

    private View buildRoot() {
        FrameLayout outer = new FrameLayout(this);
        outer.setBackgroundColor(Color.TRANSPARENT);
        LinearLayout inner = new LinearLayout(this);
        inner.setOrientation(LinearLayout.VERTICAL);
        inner.setBackground(keyboardBackground());
        int pad = Ui.dp(this, 6);
        inner.setPadding(pad, pad, pad, pad);

        inner.addView(toolbar());

        LinearLayout candidateBar = new LinearLayout(this);
        candidateBar.setOrientation(LinearLayout.HORIZONTAL);
        candidateBar.setGravity(Gravity.CENTER_VERTICAL);
        candidateBar.setMinimumHeight(Ui.dp(this, 42));
        statusView = new TextView(this);
        statusView.setTextSize(13);
        statusView.setTextColor(Ui.accent(this));
        statusView.setPadding(Ui.dp(this, 6), 0, Ui.dp(this, 4), 0);
        candidateBar.addView(statusView);
        HorizontalScrollView scroll = new HorizontalScrollView(this);
        scroll.setHorizontalScrollBarEnabled(false);
        candidateRow = new LinearLayout(this);
        candidateRow.setOrientation(LinearLayout.HORIZONTAL);
        candidateRow.setGravity(Gravity.CENTER_VERTICAL);
        scroll.addView(candidateRow);
        candidateBar.addView(scroll, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        inner.addView(candidateBar);

        body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        inner.addView(body);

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
        outer.addView(inner, params);
        rebuildBody();
        updateCandidates();
        return outer;
    }

    private GradientDrawable keyboardBackground() {
        GradientDrawable bg = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                Ui.dark(this)
                        ? new int[]{0xF21A2E3A, 0xF2122A2E}
                        : new int[]{0xF2E9F6FE, 0xF2EEF7F2});
        if (layoutMode == LAYOUT_FLOAT) {
            bg.setCornerRadius(Ui.dp(this, 24));
            bg.setStroke(Math.max(1, Ui.dp(this, 1)),
                    Ui.withAlpha(Ui.accent(this), 0x66));
        }
        return bg;
    }

    private View toolbar() {
        HorizontalScrollView scroll = new HorizontalScrollView(this);
        scroll.setHorizontalScrollBarEnabled(false);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(toolButton("YANG", this::openYang));
        row.addView(toolButton(mode == MODE_PINYIN ? "中" : "EN",
                () -> switchMode(mode == MODE_PINYIN
                        ? MODE_EN : MODE_PINYIN)));
        row.addView(toolButton("123", () -> switchMode(MODE_NUM)));
        row.addView(toolButton("表情", () -> switchMode(MODE_EMOJI)));
        row.addView(toolButton("剪贴板", () -> switchMode(MODE_CLIP)));
        row.addView(toolButton("常用语", () -> switchMode(MODE_PHRASE)));
        row.addView(toolButton(listening ? "停止" : "语音",
                this::toggleVoice));
        row.addView(toolButton("手写", () -> switchMode(MODE_HAND)));
        row.addView(toolButton("布局", this::cycleLayout));
        row.addView(toolButton("设置", () -> switchMode(MODE_SETTINGS)));
        row.addView(toolButton("收起",
                () -> requestHideSelf(0)));
        scroll.addView(row);
        return scroll;
    }

    private TextView toolButton(String label, Runnable action) {
        TextView button = new TextView(this);
        button.setText(label);
        button.setTextSize(13);
        button.setTextColor(Ui.ink(this));
        button.setGravity(Gravity.CENTER);
        button.setPadding(Ui.dp(this, 12), Ui.dp(this, 7),
                Ui.dp(this, 12), Ui.dp(this, 7));
        LinearLayout.LayoutParams params =
                new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
        params.setMargins(Ui.dp(this, 2), Ui.dp(this, 2),
                Ui.dp(this, 2), Ui.dp(this, 2));
        button.setLayoutParams(params);
        button.setBackground(keyBackground(false));
        button.setClickable(true);
        button.setOnClickListener(v -> action.run());
        return button;
    }

    private GradientDrawable keyBackground(boolean accentKey) {
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(Ui.dp(this, 12));
        if (accentKey) {
            bg.setColor(Ui.withAlpha(Ui.accent(this), 0x59));
        } else {
            bg.setColor(Ui.dark(this) ? 0xFF223B47 : 0xE6FFFFFF);
        }
        bg.setStroke(Math.max(1, Ui.dp(this, 1)),
                Ui.dark(this) ? 0x26FFFFFF : 0x1A22303A);
        return bg;
    }

    private void switchMode(int newMode) {
        mode = newMode;
        statusText = "";
        // Toolbar labels （中/EN, 语音） depend on mode: rebuild
        // the whole input view (cheap, user-initiated only).
        setInputView(buildRoot());
    }

    private void cycleLayout() {
        layoutMode = (layoutMode + 1) % 4;
        prefs.edit().putInt("layout", layoutMode).apply();
        statusText = layoutName();
        setInputView(buildRoot());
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

    private void openYang() {
        try {
            Intent intent = new Intent(this, MainActivity.class);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            startActivity(intent);
        } catch (Throwable ignored) {
        }
    }

    // ------------------------------------------------------------ body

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
            default:
                body.addView(letterPad());
                break;
        }
    }

    private int keyHeightDp() {
        return Math.round(52 * heightScale);
    }

    private LinearLayout keyRow() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER);
        return row;
    }

    private TextView key(String label, float weight,
                         Runnable action) {
        return key(label, weight, action, false);
    }

    private TextView key(String label, float weight,
                         Runnable action, boolean accentKey) {
        TextView key = new TextView(this);
        key.setText(label);
        key.setTextSize(label.length() > 2 ? 14 : 18);
        key.setTextColor(Ui.ink(this));
        key.setGravity(Gravity.CENTER);
        key.setBackground(keyBackground(accentKey));
        key.setClickable(true);
        key.setOnClickListener(v -> action.run());
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                0, Ui.dp(this, keyHeightDp()), weight);
        int margin = Ui.dp(this, 3);
        params.setMargins(margin, margin, margin, margin);
        key.setLayoutParams(params);
        return key;
    }

    private View letterPad() {
        LinearLayout pad = new LinearLayout(this);
        pad.setOrientation(LinearLayout.VERTICAL);
        String[] rows = {"qwertyuiop", "asdfghjkl", "zxcvbnm"};
        for (int r = 0; r < rows.length; r++) {
            LinearLayout row = keyRow();
            if (r == 1) row.addView(spacer(0.5f));
            if (r == 2) {
                row.addView(key(shift || caps ? "⇪" : "⇧", 1.5f,
                        this::toggleShift, shift || caps));
            }
            for (int i = 0; i < rows[r].length(); i++) {
                char c = rows[r].charAt(i);
                String label = (shift || caps)
                        ? String.valueOf(Character.toUpperCase(c))
                        : String.valueOf(c);
                row.addView(key(label, 1f, () -> onLetter(c)));
            }
            if (r == 1) row.addView(spacer(0.5f));
            if (r == 2) row.addView(deleteKey(1.5f));
            pad.addView(row);
        }
        LinearLayout bottom = keyRow();
        bottom.addView(key(mode == MODE_PINYIN ? "EN" : "中", 1.4f,
                () -> switchMode(mode == MODE_PINYIN
                        ? MODE_EN : MODE_PINYIN)));
        bottom.addView(key("123", 1.2f, () -> switchMode(MODE_NUM)));
        bottom.addView(key(",", 1f, () -> onPunctuation(
                mode == MODE_PINYIN ? "，" : ",")));
        bottom.addView(key("空格", 4f, this::onSpace, true));
        bottom.addView(key(".", 1f, () -> onPunctuation(
                mode == MODE_PINYIN ? "。" : ".")));
        bottom.addView(key("换行", 1.6f, this::onEnter, true));
        pad.addView(bottom);
        return pad;
    }

    private View spacer(float weight) {
        View view = new View(this);
        view.setLayoutParams(new LinearLayout.LayoutParams(
                0, Ui.dp(this, keyHeightDp()), weight));
        return view;
    }

    private TextView deleteKey(float weight) {
        TextView key = key("⌫", weight, this::onDelete);
        key.setOnLongClickListener(v -> {
            if (composing.length() > 0) {
                composing.setLength(0);
                setComposing("");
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
                row.addView(key(label, 1f,
                        () -> commit(label)));
            }
            pad.addView(row);
        }
        LinearLayout bottom = keyRow();
        bottom.addView(key("中/EN", 1.6f,
                () -> switchMode(MODE_PINYIN)));
        bottom.addView(key("空格", 4f, this::onSpace, true));
        bottom.addView(deleteKey(1.6f));
        bottom.addView(key("换行", 1.6f, this::onEnter, true));
        pad.addView(bottom);
        return pad;
    }

    private View emojiPad() {
        ScrollView scroll = new ScrollView(this);
        scroll.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                Ui.dp(this, keyHeightDp() * 4)));
        LinearLayout pad = new LinearLayout(this);
        pad.setOrientation(LinearLayout.VERTICAL);
        for (int i = 0; i < ImeDictionary.EMOJI.length; i += 8) {
            LinearLayout row = keyRow();
            for (int j = i; j < Math.min(i + 8,
                    ImeDictionary.EMOJI.length); j++) {
                String emoji = ImeDictionary.EMOJI[j];
                row.addView(key(emoji, 1f, () -> commit(emoji)));
            }
            pad.addView(row);
        }
        LinearLayout bottom = keyRow();
        bottom.addView(key("中/EN", 1.6f,
                () -> switchMode(MODE_PINYIN)));
        bottom.addView(deleteKey(1.6f));
        pad.addView(bottom);
        scroll.addView(pad);
        return scroll;
    }

    private View listPad(List<String> items, String emptyText,
                         boolean deletableCustom) {
        ScrollView scroll = new ScrollView(this);
        scroll.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                Ui.dp(this, keyHeightDp() * 4)));
        LinearLayout pad = new LinearLayout(this);
        pad.setOrientation(LinearLayout.VERTICAL);
        if (items.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText(emptyText);
            empty.setTextColor(Ui.muted(this));
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(0, Ui.dp(this, 24), 0, Ui.dp(this, 24));
            pad.addView(empty);
        }
        for (String item : items) {
            TextView row = new TextView(this);
            row.setText(item);
            row.setTextSize(15);
            row.setTextColor(Ui.ink(this));
            row.setSingleLine(true);
            row.setEllipsize(android.text.TextUtils.TruncateAt.END);
            row.setPadding(Ui.dp(this, 14), Ui.dp(this, 12),
                    Ui.dp(this, 14), Ui.dp(this, 12));
            row.setBackground(keyBackground(false));
            LinearLayout.LayoutParams params =
                    new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT);
            int margin = Ui.dp(this, 3);
            params.setMargins(margin, margin, margin, margin);
            row.setLayoutParams(params);
            row.setClickable(true);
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
        actions.addView(key("清空剪贴板历史", 2f, () -> {
            prefs.edit().remove("clip_history").apply();
            rebuildBody();
        }));
        actions.addView(key("存为常用语", 2f, () -> {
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
        actions.addView(key("把剪贴板存为常用语", 2f, () -> {
            String current = currentClipboard();
            if (!current.isEmpty()) addCustomPhrase(current);
            statusText = current.isEmpty() ? "剪贴板为空" : "已添加";
            rebuildBody();
            updateCandidates();
        }));
        pad.addView(actions);
        List<String> items = new ArrayList<>(customPhrases());
        for (String phrase : ImeDictionary.DEFAULT_PHRASES) {
            if (!items.contains(phrase)) items.add(phrase);
        }
        pad.addView(listPad(items, "暂无常用语", true));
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
        // Component （偏旁） chips.
        HorizontalScrollView scroll = new HorizontalScrollView(this);
        scroll.setHorizontalScrollBarEnabled(false);
        LinearLayout chips = new LinearLayout(this);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        for (String component : ImeDictionary.COMPONENTS.keySet()) {
            TextView chip = toolButton(component, () -> {
                handComponent = component.equals(handComponent)
                        ? "" : component;
                updateCandidates();
            });
            if (component.equals(handComponent)) {
                chip.setBackground(keyBackground(true));
            }
            chips.addView(chip);
        }
        scroll.addView(chips);
        pad.addView(scroll);
        LinearLayout actions = keyRow();
        actions.addView(key("清除", 1.5f, () -> {
            if (handView != null) handView.clear();
            handComponent = "";
            rebuildBody();
            updateCandidates();
        }));
        actions.addView(key("拼音找字", 1.5f,
                () -> switchMode(MODE_PINYIN)));
        actions.addView(deleteKey(1.5f));
        actions.addView(key("换行", 1.5f, this::onEnter, true));
        pad.addView(actions);
        return pad;
    }

    private View settingsPad() {
        LinearLayout pad = new LinearLayout(this);
        pad.setOrientation(LinearLayout.VERTICAL);
        LinearLayout height = keyRow();
        height.addView(key("高度 －", 1.5f, () -> adjustHeight(-0.1f)));
        height.addView(key("高度 " + Math.round(heightScale * 100)
                + "%", 2f, () -> {
        }, true));
        height.addView(key("高度 ＋", 1.5f, () -> adjustHeight(0.1f)));
        pad.addView(height);
        LinearLayout layouts = keyRow();
        layouts.addView(key("普通", 1f, () -> setLayout(LAYOUT_NORMAL),
                layoutMode == LAYOUT_NORMAL));
        layouts.addView(key("单手左", 1f, () -> setLayout(LAYOUT_LEFT),
                layoutMode == LAYOUT_LEFT));
        layouts.addView(key("单手右", 1f, () -> setLayout(LAYOUT_RIGHT),
                layoutMode == LAYOUT_RIGHT));
        layouts.addView(key("悬浮", 1f, () -> setLayout(LAYOUT_FLOAT),
                layoutMode == LAYOUT_FLOAT));
        pad.addView(layouts);
        LinearLayout floating = keyRow();
        floating.addView(key("悬浮上移", 1.5f, () -> adjustFloat(16)));
        floating.addView(key("悬浮下移", 1.5f, () -> adjustFloat(-16)));
        floating.addView(key("打开 YANG", 1.5f, this::openYang, true));
        pad.addView(floating);
        LinearLayout system = keyRow();
        system.addView(key("输入法设置", 1.5f, () -> {
            try {
                Intent intent = new Intent(
                        Settings.ACTION_INPUT_METHOD_SETTINGS);
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(intent);
            } catch (Throwable ignored) {
            }
        }));
        system.addView(key("切换输入法", 1.5f, () -> {
            InputMethodManager imm = (InputMethodManager)
                    getSystemService(INPUT_METHOD_SERVICE);
            if (imm != null) imm.showInputMethodPicker();
        }));
        system.addView(key("返回键盘", 1.5f,
                () -> switchMode(MODE_PINYIN), true));
        pad.addView(system);
        // 离线语音模型管理：二选一按需下载（不进安装包），
        // 未下载时语音键走系统识别兜底。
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
        header.setTextColor(Ui.muted(this));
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
                    3f, () -> voiceModels.select(id), selected));
            section.addView(title);
            TextView detail = new TextView(this);
            detail.setText(spec.tagline);
            detail.setTextSize(11);
            detail.setTextColor(Ui.muted(this));
            detail.setPadding(Ui.dp(this, 8), 0,
                    Ui.dp(this, 8), Ui.dp(this, 2));
            section.addView(detail);
            LinearLayout actions = keyRow();
            if (voiceModels.isBusy(id)) {
                actions.addView(key("取消", 1f,
                        () -> voiceModels.cancel()));
            } else if (voiceModels.isReady(id)) {
                if (!selected) {
                    actions.addView(key("选用", 1f,
                            () -> voiceModels.select(id), true));
                }
                actions.addView(key("校验", 1f,
                        () -> voiceModels.verify(id)));
                actions.addView(key("删除", 1f,
                        () -> voiceModels.delete(id)));
            } else {
                actions.addView(key("下载", 1f,
                        () -> voiceModels.download(id), true));
            }
            section.addView(actions);
        }
        return section;
    }

    private void adjustHeight(float delta) {
        heightScale = Math.max(0.75f,
                Math.min(1.45f, heightScale + delta));
        prefs.edit().putFloat("height", heightScale).apply();
        setInputView(buildRoot());
    }

    private void setLayout(int value) {
        layoutMode = value;
        prefs.edit().putInt("layout", layoutMode).apply();
        statusText = layoutName();
        setInputView(buildRoot());
    }

    private void adjustFloat(int deltaDp) {
        floatBottomDp = Math.max(0,
                Math.min(320, floatBottomDp + deltaDp));
        if (layoutMode != LAYOUT_FLOAT) layoutMode = LAYOUT_FLOAT;
        prefs.edit().putInt("float_bottom", floatBottomDp)
                .putInt("layout", layoutMode).apply();
        setInputView(buildRoot());
    }

    // ------------------------------------------------------------ input logic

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

    private void onLetter(char c) {
        if (mode == MODE_PINYIN) {
            composing.append(c);
            setComposing(composing.toString());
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
        if (composing.length() > 0) commitFirstCandidate();
        commit(text);
        currentWord.setLength(0);
        updateCandidates();
    }

    private void onSpace() {
        if (composing.length() > 0) {
            commitFirstCandidate();
            return;
        }
        commit(" ");
        currentWord.setLength(0);
        updateCandidates();
    }

    private void onEnter() {
        if (composing.length() > 0) {
            commitFirstCandidate();
            return;
        }
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) return;
        EditorInfo info = getCurrentInputEditorInfo();
        int action = info == null ? EditorInfo.IME_ACTION_NONE
                : info.imeOptions & EditorInfo.IME_MASK_ACTION;
        if (action != EditorInfo.IME_ACTION_NONE
                && action != EditorInfo.IME_ACTION_UNSPECIFIED) {
            ic.performEditorAction(action);
        } else {
            ic.sendKeyEvent(new KeyEvent(
                    KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER));
            ic.sendKeyEvent(new KeyEvent(
                    KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER));
        }
        currentWord.setLength(0);
    }

    private void onDelete() {
        if (composing.length() > 0) {
            composing.deleteCharAt(composing.length() - 1);
            setComposing(composing.toString());
            updateCandidates();
            return;
        }
        InputConnection ic = getCurrentInputConnection();
        if (ic != null) ic.deleteSurroundingText(1, 0);
        if (currentWord.length() > 0) {
            currentWord.deleteCharAt(currentWord.length() - 1);
        }
        updateCandidates();
    }

    private void commitFirstCandidate() {
        List<String> candidates =
                ImeDictionary.pinyinCandidates(composing.toString());
        if (!candidates.isEmpty()) {
            commitCandidate(candidates.get(0));
        } else {
            commit(composing.toString());
            composing.setLength(0);
            setComposing("");
            updateCandidates();
        }
    }

    private void commitCandidate(String candidate) {
        composing.setLength(0);
        commit(candidate);
        setComposing("");
        updateCandidates();
    }

    private void commit(String text) {
        InputConnection ic = getCurrentInputConnection();
        if (ic != null) ic.commitText(text, 1);
    }

    private void setComposing(String text) {
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) return;
        if (text.isEmpty()) {
            ic.finishComposingText();
        } else {
            ic.setComposingText(text, 1);
        }
    }

    private void updateCandidates() {
        if (candidateRow == null || statusView == null) return;
        candidateRow.removeAllViews();
        List<String> candidates = new ArrayList<>();
        String status = statusText;
        if (mode == MODE_PINYIN && composing.length() > 0) {
            status = composing.toString();
            candidates = ImeDictionary.pinyinCandidates(
                    composing.toString());
        } else if (mode == MODE_EN && currentWord.length() > 0) {
            status = currentWord.toString();
            candidates = ImeDictionary.englishCandidates(
                    currentWord.toString());
        } else if (mode == MODE_HAND) {
            int strokes = handView == null ? 0 : handView.strokeCount();
            status = strokes > 0 ? strokes + " 画"
                    + (handComponent.isEmpty()
                            ? "" : " · " + handComponent)
                    : handComponent.isEmpty()
                            ? "写字或选偏旁找字" : handComponent;
            candidates = ImeDictionary.strokeCandidates(
                    strokes, handComponent);
        } else if (status.isEmpty()) {
            status = mode == MODE_PINYIN ? "拼音" : layoutName();
        }
        statusView.setText(status);
        for (String candidate : candidates) {
            TextView chip = new TextView(this);
            chip.setText(candidate);
            chip.setTextSize(17);
            chip.setTextColor(Ui.ink(this));
            chip.setGravity(Gravity.CENTER);
            chip.setPadding(Ui.dp(this, 12), Ui.dp(this, 6),
                    Ui.dp(this, 12), Ui.dp(this, 6));
            chip.setBackground(keyBackground(false));
            LinearLayout.LayoutParams params =
                    new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT);
            params.setMargins(Ui.dp(this, 2), Ui.dp(this, 2),
                    Ui.dp(this, 2), Ui.dp(this, 2));
            chip.setLayoutParams(params);
            chip.setClickable(true);
            chip.setOnClickListener(v -> {
                if (mode == MODE_EN) {
                    // Replace the typed prefix with the word.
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
            candidateRow.addView(chip);
        }
    }

    // ------------------------------------------------------------ voice

    private void toggleVoice() {
        if (listening) {
            stopVoice();
            statusText = "";
            setInputView(buildRoot());
            return;
        }
        // 离线入口路由：所选模型已下载且 sherpa-onnx
        // 推理运行时已接入时走离线（接入点见
        // VoiceModelManager.RUNTIME_LINKED）；未下载/
        // 引擎未接入走系统识别兜底，状态栏如实标注。
        boolean offlineReady = voiceModels.isReady(
                voiceModels.selectedId())
                && VoiceModelManager.RUNTIME_LINKED;
        if (!offlineReady) {
            statusText = voiceModels.engineDescription();
            updateCandidates();
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            statusText = "系统语音识别不可用";
            updateCandidates();
            return;
        }
        if (recognizer == null) {
            recognizer = SpeechRecognizer
                    .createSpeechRecognizer(this);
            recognizer.setRecognitionListener(new RecognitionListener() {
                @Override
                public void onReadyForSpeech(Bundle params) {
                    statusText = "请说话…";
                    updateCandidates();
                }

                @Override
                public void onBeginningOfSpeech() {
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
                    statusText = "语音识别失败，可重试";
                    setInputView(buildRoot());
                }

                @Override
                public void onResults(Bundle results) {
                    listening = false;
                    ArrayList<String> texts = results
                            .getStringArrayList(SpeechRecognizer
                                    .RESULTS_RECOGNITION);
                    if (texts != null && !texts.isEmpty()) {
                        commit(texts.get(0));
                    }
                    statusText = "";
                    setInputView(buildRoot());
                }

                @Override
                public void onPartialResults(Bundle partialResults) {
                    ArrayList<String> texts = partialResults
                            .getStringArrayList(SpeechRecognizer
                                    .RESULTS_RECOGNITION);
                    if (texts != null && !texts.isEmpty()) {
                        statusText = texts.get(0);
                        updateCandidates();
                    }
                }

                @Override
                public void onEvent(int eventType, Bundle params) {
                }
            });
        }
        Intent intent = new Intent(
                RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE,
                Locale.SIMPLIFIED_CHINESE.toLanguageTag());
        intent.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
        intent.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3);
        try {
            recognizer.startListening(intent);
            listening = true;
            statusText = "请说话…";
            setInputView(buildRoot());
        } catch (Throwable ignored) {
            listening = false;
            statusText = "语音识别启动失败";
            updateCandidates();
        }
    }

    private void stopVoice() {
        if (recognizer != null && listening) {
            try {
                recognizer.stopListening();
            } catch (Throwable ignored) {
            }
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
            paint.setColor(Ui.ink(context));
            setBackground(keyBackground(false));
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
            // 田字格 guides.
            Paint guide = new Paint();
            guide.setColor(Ui.withAlpha(Ui.muted(getContext()), 0x55));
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
