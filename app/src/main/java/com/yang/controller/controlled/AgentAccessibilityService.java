package com.yang.controller.controlled;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.graphics.Bitmap;
import android.graphics.Path;
import android.graphics.Rect;
import android.hardware.HardwareBuffer;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Display;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** 无障碍操作：智能体指令的快速执行层。读节点树、按文字
 *  点击、滚动查找之外，还做手势点击/滑动（dispatchGesture）、
 *  全局按键（performGlobalAction）、节点输入（setText/粘贴）
 *  和无障碍截图（takeScreenshot，API 30+），全部毫秒级，
 *  不再为每条指令走 ADB shell。不记录、不上传任何界面
 *  内容——快照只在 AgentControl 执行一条指令期间存在。
 *  用户在系统无障碍设置里开启（状态页强引导 + ADB 自动
 *  授予）；未开启时 AgentControl 回退 ADB/uiautomator
 *  dump，功能不受影响，只是慢。
 *
 *  The system binds this service; {@link #instance} is the
 *  live handle AgentControl queries. Every entry catches
 *  Throwable and reports failure as false/null: a broken
 *  node tree or a refused gesture must degrade to the ADB
 *  fallback, never crash the shell app. Blocking entries
 *  (gesture/screenshot latches) run on AgentControl's
 *  executor thread, never the main thread. */
public class AgentAccessibilityService extends AccessibilityService {

    private static volatile AgentAccessibilityService instance;
    /** Package of the last window event, a foreground hint when
     *  the root node carries no package name. */
    private static volatile String lastPackage = "";

    private static final int MAX_VISITED = 2500;
    private static final int MAX_DEPTH = 60;

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        try {
            if (event != null && event.getPackageName() != null) {
                lastPackage = event.getPackageName().toString();
            }
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onInterrupt() {
    }

    @Override
    public boolean onUnbind(android.content.Intent intent) {
        if (instance == this) instance = null;
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        if (instance == this) instance = null;
        super.onDestroy();
    }

    /** True while the system has this service bound (the user
     *  enabled it and it has not been killed). */
    static boolean isConnected() {
        return instance != null;
    }

    /** Current window's labelled/clickable/scrollable nodes,
     *  or null when the service is off or no root is exposed
     *  (caller falls back to uiautomator dump). Screen size is
     *  filled in by AgentControl. */
    static AgentControl.UiSnapshot snapshot() {
        AgentAccessibilityService service = instance;
        if (service == null) return null;
        AccessibilityNodeInfo root = null;
        try {
            root = service.getRootInActiveWindow();
            if (root == null) return null;
            AgentControl.UiSnapshot snapshot =
                    new AgentControl.UiSnapshot();
            CharSequence pkg = root.getPackageName();
            snapshot.foregroundPackage = pkg != null
                    ? pkg.toString() : lastPackage;
            int[] visited = {0};
            collect(root, 0, visited, snapshot.nodes);
            return snapshot;
        } catch (Throwable e) {
            return null;
        } finally {
            recycle(root);
        }
    }

    private static void collect(AccessibilityNodeInfo node, int depth,
                                int[] visited,
                                List<AgentControl.UiNode> out) {
        if (node == null || depth > MAX_DEPTH
                || visited[0] >= MAX_VISITED) {
            return;
        }
        visited[0]++;
        try {
            AgentControl.UiNode item = toUiNode(node);
            boolean labelled = !item.text.trim().isEmpty()
                    || !item.desc.trim().isEmpty();
            if ((labelled || item.clickable || item.scrollable
                    || item.editable)
                    && out.size() < 600) {
                out.add(item);
            }
        } catch (Throwable ignored) {
        }
        int children;
        try {
            children = node.getChildCount();
        } catch (Throwable e) {
            return;
        }
        for (int i = 0; i < children; i++) {
            AccessibilityNodeInfo child = null;
            try {
                child = node.getChild(i);
                if (child != null) {
                    collect(child, depth + 1, visited, out);
                }
            } catch (Throwable ignored) {
            } finally {
                recycle(child);
            }
        }
    }

    private static AgentControl.UiNode toUiNode(
            AccessibilityNodeInfo node) {
        AgentControl.UiNode item = new AgentControl.UiNode();
        CharSequence text = node.getText();
        item.text = text == null ? "" : text.toString();
        CharSequence desc = node.getContentDescription();
        item.desc = desc == null ? "" : desc.toString();
        if (item.desc.isEmpty()) {
            try {
                CharSequence hint = node.getHintText();
                if (hint != null) item.desc = hint.toString();
            } catch (Throwable ignored) {
            }
        }
        Rect bounds = new Rect();
        node.getBoundsInScreen(bounds);
        item.left = bounds.left;
        item.top = bounds.top;
        item.right = bounds.right;
        item.bottom = bounds.bottom;
        item.clickable = node.isClickable();
        item.scrollable = node.isScrollable();
        item.enabled = node.isEnabled();
        try {
            item.editable = node.isEditable();
            item.focused = node.isFocused();
        } catch (Throwable ignored) {
        }
        return item;
    }

    /** Click the best-matching label's node (or its clickable
     *  ancestor) with ACTION_CLICK. Same ranking as
     *  AgentControl.findByText: exact beats contains,
     *  clickable beats not, smaller beats bigger.
     *  @return true when a click action was performed. */
    static boolean clickByText(String query, boolean exact) {
        AgentAccessibilityService service = instance;
        if (service == null || query == null) return false;
        String wanted = query.trim();
        if (wanted.isEmpty()) return false;
        AccessibilityNodeInfo root = null;
        List<AccessibilityNodeInfo> candidates = new ArrayList<>();
        try {
            root = service.getRootInActiveWindow();
            if (root == null) return false;
            int[] visited = {0};
            collectMatches(root, 0, visited, wanted, exact,
                    candidates);
            AccessibilityNodeInfo best = null;
            long bestScore = Long.MAX_VALUE;
            for (AccessibilityNodeInfo candidate : candidates) {
                long score = score(candidate, wanted, exact);
                if (score < bestScore) {
                    bestScore = score;
                    best = candidate;
                }
            }
            if (best == null) return false;
            return clickNodeOrAncestor(best);
        } catch (Throwable e) {
            return false;
        } finally {
            for (AccessibilityNodeInfo candidate : candidates) {
                recycle(candidate);
            }
            recycle(root);
        }
    }

    /** Keeps matching nodes alive in {@code out} (caller
     *  recycles); every other node is recycled on the way. */
    private static void collectMatches(AccessibilityNodeInfo node,
                                       int depth, int[] visited,
                                       String wanted, boolean exact,
                                       List<AccessibilityNodeInfo> out) {
        if (node == null || depth > MAX_DEPTH
                || visited[0] >= MAX_VISITED) {
            return;
        }
        visited[0]++;
        boolean keep = false;
        try {
            keep = node.isEnabled()
                    && matchRank(node, wanted, exact)
                            != Integer.MAX_VALUE
                    && out.size() < 64;
        } catch (Throwable ignored) {
        }
        if (keep) out.add(node);
        int children = 0;
        try {
            children = node.getChildCount();
        } catch (Throwable ignored) {
        }
        for (int i = 0; i < children; i++) {
            AccessibilityNodeInfo child = null;
            try {
                child = node.getChild(i);
                if (child != null) {
                    // collectMatches takes ownership: it either
                    // keeps the child in out or recycles it.
                    collectMatchesOwned(child, depth + 1, visited,
                            wanted, exact, out);
                    child = null;
                }
            } catch (Throwable ignored) {
            } finally {
                recycle(child);
            }
        }
    }

    private static void collectMatchesOwned(
            AccessibilityNodeInfo node, int depth, int[] visited,
            String wanted, boolean exact,
            List<AccessibilityNodeInfo> out) {
        int before = out.size();
        collectMatches(node, depth, visited, wanted, exact, out);
        // collectMatches kept the node iff it appended it.
        boolean kept = out.size() > before && out.get(before) == node;
        if (!kept) recycle(node);
    }

    private static int matchRank(AccessibilityNodeInfo node,
                                 String wanted, boolean exact) {
        int rank = rankOf(node.getText(), wanted, exact);
        rank = Math.min(rank,
                rankOf(node.getContentDescription(), wanted, exact));
        if (rank == Integer.MAX_VALUE) {
            try {
                rank = rankOf(node.getHintText(), wanted, exact);
            } catch (Throwable ignored) {
            }
        }
        return rank;
    }

    private static int rankOf(CharSequence label, String wanted,
                              boolean exact) {
        if (label == null) return Integer.MAX_VALUE;
        String trimmed = label.toString().trim();
        if (trimmed.isEmpty()) return Integer.MAX_VALUE;
        if (trimmed.equals(wanted)) return 0;
        if (!exact && trimmed.contains(wanted)) return 1;
        return Integer.MAX_VALUE;
    }

    private static long score(AccessibilityNodeInfo node,
                              String wanted, boolean exact) {
        Rect bounds = new Rect();
        try {
            node.getBoundsInScreen(bounds);
        } catch (Throwable ignored) {
        }
        long area = (long) Math.max(0, bounds.width())
                * Math.max(0, bounds.height());
        return (long) matchRank(node, wanted, exact)
                * 1_000_000_000_000L
                + (node.isClickable() ? 0 : 500_000_000_000L)
                + Math.min(area, 499_999_999_999L);
    }

    private static boolean clickNodeOrAncestor(
            AccessibilityNodeInfo node) {
        AccessibilityNodeInfo current = node;
        boolean owned = false;
        try {
            for (int depth = 0; current != null && depth < 12;
                 depth++) {
                try {
                    if (current.isClickable() && current.isEnabled()
                            && current.performAction(
                                    AccessibilityNodeInfo
                                            .ACTION_CLICK)) {
                        return true;
                    }
                } catch (Throwable ignored) {
                }
                AccessibilityNodeInfo parent = null;
                try {
                    parent = current.getParent();
                } catch (Throwable ignored) {
                }
                if (owned) recycle(current);
                current = parent;
                owned = parent != null;
            }
            return false;
        } finally {
            if (owned) recycle(current);
        }
    }

    /** Scroll the largest scrollable node forward (scroll-
     *  search for a label below the fold).
     *  @return true when a scroll action was performed. */
    static boolean scrollForward() {
        AgentAccessibilityService service = instance;
        if (service == null) return false;
        AccessibilityNodeInfo root = null;
        List<AccessibilityNodeInfo> scrollables = new ArrayList<>();
        try {
            root = service.getRootInActiveWindow();
            if (root == null) return false;
            int[] visited = {0};
            collectScrollables(root, 0, visited, scrollables);
            AccessibilityNodeInfo best = null;
            long bestArea = -1;
            for (AccessibilityNodeInfo node : scrollables) {
                Rect bounds = new Rect();
                try {
                    node.getBoundsInScreen(bounds);
                } catch (Throwable ignored) {
                }
                long area = (long) Math.max(0, bounds.width())
                        * Math.max(0, bounds.height());
                if (area > bestArea) {
                    bestArea = area;
                    best = node;
                }
            }
            if (best == null) return false;
            return best.performAction(
                    AccessibilityNodeInfo.ACTION_SCROLL_FORWARD);
        } catch (Throwable e) {
            return false;
        } finally {
            for (AccessibilityNodeInfo node : scrollables) {
                recycle(node);
            }
            recycle(root);
        }
    }

    private static void collectScrollables(
            AccessibilityNodeInfo node, int depth, int[] visited,
            List<AccessibilityNodeInfo> out) {
        if (node == null || depth > MAX_DEPTH
                || visited[0] >= MAX_VISITED) {
            return;
        }
        visited[0]++;
        boolean keep = false;
        try {
            keep = node.isScrollable() && node.isEnabled()
                    && out.size() < 32;
        } catch (Throwable ignored) {
        }
        if (keep) out.add(node);
        int children = 0;
        try {
            children = node.getChildCount();
        } catch (Throwable ignored) {
        }
        for (int i = 0; i < children; i++) {
            AccessibilityNodeInfo child = null;
            try {
                child = node.getChild(i);
                if (child != null) {
                    int before = out.size();
                    collectScrollables(child, depth + 1, visited, out);
                    boolean kept = out.size() > before
                            && out.get(before) == child;
                    if (!kept) recycle(child);
                    child = null;
                }
            } catch (Throwable ignored) {
            } finally {
                recycle(child);
            }
        }
    }

    // ---------------------------------------------------- execution
    // The de-ADB fast path: gestures, global keys, node text
    // input and screenshots, all in-process. Every method
    // returns false/null when the service is off or the system
    // refuses, so AgentControl can fall back to ADB.

    /** Gesture tap at a pixel point. Blocks until the system
     *  reports completion/cancellation (cap 2s). */
    static boolean tapAt(int x, int y) {
        Path path = new Path();
        path.moveTo(x, y);
        // A zero-length stroke can be rejected; 1px still taps.
        path.lineTo(x + 1, y + 1);
        return dispatch(path, 0, 60, 2000);
    }

    /** Gesture swipe between pixel points over durationMs. */
    static boolean swipeAt(int x1, int y1, int x2, int y2,
                           long durationMs) {
        long duration = Math.max(80, Math.min(2000, durationMs));
        Path path = new Path();
        path.moveTo(x1, y1);
        path.lineTo(x2, y2);
        return dispatch(path, 0, duration, duration + 2000);
    }

    /** One continuous stroke through many pixel points
     *  (draw fallback / drag fallback / lockscreen pattern).
     *  The system interpolates along the Path over
     *  durationMs, so sparse points still draw smooth lines.
     *  Note some handwriting canvases (Honor Notes) ignore
     *  accessibility strokes — AgentControl tries ADB
     *  motionevent first for draw/drag and only lands here
     *  when ADB is unavailable. */
    static boolean pathGesture(int[][] points, long durationMs) {
        if (points == null || points.length == 0) return false;
        long duration = Math.max(80, Math.min(10000, durationMs));
        Path path = new Path();
        path.moveTo(points[0][0], points[0][1]);
        for (int i = 1; i < points.length; i++) {
            path.lineTo(points[i][0], points[i][1]);
        }
        if (points.length == 1) {
            // Zero-length stroke can be rejected; 1px dot.
            path.lineTo(points[0][0] + 1, points[0][1] + 1);
        }
        return dispatch(path, 0, duration, duration + 3000);
    }

    /** Long press: a same-point stroke held durationMs. */
    static boolean longPressAt(int x, int y, long durationMs) {
        long duration = Math.max(200, Math.min(10000, durationMs));
        Path path = new Path();
        path.moveTo(x, y);
        path.lineTo(x + 1, y + 1);
        return dispatch(path, 0, duration, duration + 3000);
    }

    /** Double tap: two short strokes, second starting 120ms
     *  after the first starts (inside the system's double-tap
     *  window, past its minimum interval). */
    static boolean doubleTapAt(int x, int y) {
        Path first = new Path();
        first.moveTo(x, y);
        first.lineTo(x + 1, y + 1);
        Path second = new Path();
        second.moveTo(x, y);
        second.lineTo(x + 1, y + 1);
        try {
            GestureDescription gesture =
                    new GestureDescription.Builder()
                            .addStroke(new GestureDescription
                                    .StrokeDescription(first, 0, 50))
                            .addStroke(new GestureDescription
                                    .StrokeDescription(
                                            second, 120, 50))
                            .build();
            return dispatch(gesture, 2500);
        } catch (Throwable e) {
            return false;
        }
    }

    /** Two-finger pinch / rotate around a centre: fingers
     *  start opposite each other at radius rStart, end at
     *  rEnd (ratio = scale) rotated by angleDeg (positive =
     *  clockwise on screen, y-axis down). Radius is
     *  geometric-interpolated and the sweep segmented so
     *  the gesture reads as a continuous pinch/rotate, not
     *  two straight swipes. Caller clamps radii to stay
     *  on screen. */
    static boolean pinchAt(int cx, int cy, double rStart,
                           double rEnd, double angleDeg,
                           long durationMs) {
        long duration = Math.max(150, Math.min(3000, durationMs));
        int segments = 24;
        Path[] fingers = {new Path(), new Path()};
        for (int finger = 0; finger < 2; finger++) {
            double base = finger * Math.PI;
            for (int i = 0; i <= segments; i++) {
                double t = (double) i / segments;
                double radius = rStart * Math.pow(
                        rEnd / Math.max(1.0, rStart), t);
                // Symmetric sweep: -angle/2 .. +angle/2.
                double theta = base + Math.toRadians(
                        angleDeg * (t - 0.5));
                float x = (float) (cx + radius * Math.cos(theta));
                float y = (float) (cy + radius * Math.sin(theta));
                if (i == 0) {
                    fingers[finger].moveTo(x, y);
                } else {
                    fingers[finger].lineTo(x, y);
                }
            }
        }
        try {
            GestureDescription gesture =
                    new GestureDescription.Builder()
                            .addStroke(new GestureDescription
                                    .StrokeDescription(
                                            fingers[0], 0, duration))
                            .addStroke(new GestureDescription
                                    .StrokeDescription(
                                            fingers[1], 0, duration))
                            .build();
            return dispatch(gesture, duration + 3000);
        } catch (Throwable e) {
            return false;
        }
    }

    private static boolean dispatch(Path path, long startMs,
                                    long durationMs,
                                    long waitMs) {
        try {
            GestureDescription gesture =
                    new GestureDescription.Builder()
                            .addStroke(new GestureDescription
                                    .StrokeDescription(
                                            path, startMs,
                                            durationMs))
                            .build();
            return dispatch(gesture, waitMs);
        } catch (Throwable e) {
            return false;
        }
    }

    /** Dispatch one built gesture and block (bounded by
     *  waitMs) for the system's completion callback. */
    private static boolean dispatch(GestureDescription gesture,
                                    long waitMs) {
        AgentAccessibilityService service = instance;
        if (service == null) return false;
        try {
            CountDownLatch done = new CountDownLatch(1);
            AtomicBoolean ok = new AtomicBoolean(false);
            boolean accepted = service.dispatchGesture(gesture,
                    new GestureResultCallback() {
                        @Override
                        public void onCompleted(
                                GestureDescription description) {
                            ok.set(true);
                            done.countDown();
                        }

                        @Override
                        public void onCancelled(
                                GestureDescription description) {
                            done.countDown();
                        }
                    }, new Handler(Looper.getMainLooper()));
            if (!accepted) return false;
            return done.await(waitMs, TimeUnit.MILLISECONDS)
                    && ok.get();
        } catch (Throwable e) {
            return false;
        }
    }

    /** Global key action (back/home/recents/lock/...).
     *  @param action AccessibilityService.GLOBAL_ACTION_* */
    static boolean globalAction(int action) {
        AgentAccessibilityService service = instance;
        if (service == null) return false;
        try {
            return service.performGlobalAction(action);
        } catch (Throwable e) {
            return false;
        }
    }

    /** Foreground package from the live window (root package,
     *  else the last window event's). "" when unknown/off. */
    static String foregroundPackage() {
        AgentAccessibilityService service = instance;
        if (service == null) return "";
        AccessibilityNodeInfo root = null;
        try {
            root = service.getRootInActiveWindow();
            if (root != null && root.getPackageName() != null) {
                return root.getPackageName().toString();
            }
        } catch (Throwable ignored) {
        } finally {
            recycle(root);
        }
        return lastPackage;
    }

    /** Set/append text on the focused editable node.
     *  Append (the default) preserves what is already there,
     *  matching the old paste-at-cursor semantics as closely
     *  as a node action can; a showing hint is not content.
     *  @return true when ACTION_SET_TEXT was performed. */
    static boolean setFocusedText(String text, boolean replace) {
        AgentAccessibilityService service = instance;
        if (service == null || text == null) return false;
        AccessibilityNodeInfo node = null;
        try {
            node = service.findFocus(
                    AccessibilityNodeInfo.FOCUS_INPUT);
            if (node == null || !node.isEnabled()) return false;
            boolean canSet = node.isEditable();
            if (!canSet) {
                for (AccessibilityNodeInfo.AccessibilityAction
                        action : node.getActionList()) {
                    if (action.getId()
                            == AccessibilityNodeInfo
                                    .ACTION_SET_TEXT) {
                        canSet = true;
                        break;
                    }
                }
            }
            if (!canSet) return false;
            String value = text;
            if (!replace) {
                CharSequence current = node.getText();
                boolean hint = false;
                try {
                    hint = node.isShowingHintText();
                } catch (Throwable ignored) {
                }
                if (current != null && !hint
                        && current.length() > 0) {
                    value = current.toString() + text;
                }
            }
            Bundle args = new Bundle();
            args.putCharSequence(AccessibilityNodeInfo
                    .ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value);
            return node.performAction(
                    AccessibilityNodeInfo.ACTION_SET_TEXT, args);
        } catch (Throwable e) {
            return false;
        } finally {
            recycle(node);
        }
    }

    /** Paste the clipboard into the focused node
     *  (ACTION_PASTE), the node-level twin of KEYCODE_PASTE. */
    static boolean pasteFocused() {
        AgentAccessibilityService service = instance;
        if (service == null) return false;
        AccessibilityNodeInfo node = null;
        try {
            node = service.findFocus(
                    AccessibilityNodeInfo.FOCUS_INPUT);
            return node != null && node.isEnabled()
                    && node.performAction(
                            AccessibilityNodeInfo.ACTION_PASTE);
        } catch (Throwable e) {
            return false;
        } finally {
            recycle(node);
        }
    }

    /** Accessibility screenshot (API 30+, needs
     *  canTakeScreenshot in the service config) as a plain
     *  ARGB bitmap the caller scales/compresses/recycles.
     *  Null when off, too old, rate-limited by the system
     *  (it allows roughly one per second) or refused —
     *  caller falls back to ADB screencap. */
    static Bitmap screenshotBitmap() {
        return screenshotBitmap(0);
    }

    /** @param targetWidth when >0, scale the hardware bitmap
     *  down before the software copy (copying 1200x2640
     *  ARGB just to shrink it to 540 wide was the bulk of
     *  screenshot time); any failure falls back to the
     *  full-size copy. Returned bitmap may already be at
     *  target width; caller scales only if still wider. */
    static Bitmap screenshotBitmap(int targetWidth) {
        AgentAccessibilityService service = instance;
        if (service == null
                || Build.VERSION.SDK_INT < 30) {
            return null;
        }
        try {
            CountDownLatch done = new CountDownLatch(1);
            AtomicReference<Bitmap> result =
                    new AtomicReference<>();
            service.takeScreenshot(Display.DEFAULT_DISPLAY,
                    Runnable::run,
                    new TakeScreenshotCallback() {
                        @Override
                        public void onSuccess(
                                ScreenshotResult shot) {
                            HardwareBuffer buffer = null;
                            Bitmap wrapped = null;
                            try {
                                buffer = shot.getHardwareBuffer();
                                wrapped = Bitmap
                                        .wrapHardwareBuffer(buffer,
                                                shot.getColorSpace());
                                if (wrapped != null) {
                                    Bitmap scaled = null;
                                    if (targetWidth > 0
                                            && wrapped.getWidth()
                                                    > targetWidth) {
                                        try {
                                            int height = Math.max(1,
                                                    Math.round(wrapped
                                                            .getHeight()
                                                            * (float)
                                                                    targetWidth
                                                            / wrapped
                                                                    .getWidth()));
                                            scaled = Bitmap
                                                    .createScaledBitmap(
                                                            wrapped,
                                                            targetWidth,
                                                            height,
                                                            false);
                                        } catch (Throwable ignored) {
                                            scaled = null;
                                        }
                                    }
                                    // Hardware bitmaps cannot be
                                    // JPEG-compressed reliably;
                                    // copy to software pixels.
                                    Bitmap source = scaled != null
                                            ? scaled : wrapped;
                                    result.set(source.copy(
                                            Bitmap.Config
                                                    .ARGB_8888,
                                            false));
                                    if (scaled != null
                                            && scaled != wrapped) {
                                        scaled.recycle();
                                    }
                                }
                            } catch (Throwable ignored) {
                            } finally {
                                if (wrapped != null) {
                                    wrapped.recycle();
                                }
                                if (buffer != null) {
                                    buffer.close();
                                }
                                done.countDown();
                            }
                        }

                        @Override
                        public void onFailure(int errorCode) {
                            done.countDown();
                        }
                    });
            if (!done.await(5, TimeUnit.SECONDS)) return null;
            return result.get();
        } catch (Throwable e) {
            return null;
        }
    }

    @SuppressWarnings("deprecation") // recycle: pre-33 idiom, harmless after
    private static void recycle(AccessibilityNodeInfo node) {
        if (node == null) return;
        try {
            node.recycle();
        } catch (Throwable ignored) {
        }
    }
}
