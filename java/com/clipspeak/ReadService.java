package com.clipspeak;

import android.accessibilityservice.AccessibilityService;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Parcelable;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import android.widget.Toast;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * ClipSpeak's background engine.
 *
 * Owns the floating bubble, the TTS voice and the "tap to read" mode, so it
 * keeps working after the settings screen is closed.
 *
 * Bubble tap:        arm tap-to-read (bubble turns orange); the next tap
 *                    anywhere reads the paragraph under the finger, then stops.
 *                    Tap the bubble while armed to cancel, while speaking to stop.
 * Bubble long-press: open the ClipSpeak app.
 */
public class ReadService extends AccessibilityService {

    static final String TAG = "ClipSpeak";
    static final String PREFS = "clipspeak";
    static final String PREF_RATE = "rate";
    static final float DEFAULT_RATE = 1.0f;

    static final String PREF_HIDDEN = "hidden";
    static final String PREF_LOOK = "look";
    static final String LOOK_CLIP = "clip";
    static final String LOOK_PHOTO = "photo";
    /** The user's picture, cropped and shrunk, in the app's private storage. */
    static final String PHOTO_FILE = "bubble.png";

    /** The running service, or null when it is switched off. */
    static ReadService instance;

    private final Handler main = new Handler(Looper.getMainLooper());
    private WindowManager wm;
    private TextToSpeech tts;
    private boolean ttsReady;

    private MascotView bubble;
    private WindowManager.LayoutParams bubbleParams;
    private View catcher;
    private boolean armed;
    private boolean speaking;

    /** Drag-to-close target shown at the bottom while the bubble is dragged. */
    private CloseTarget closeTarget;
    private boolean overClose;
    private final int[] loc = new int[2];

    private float downRawX, downRawY;
    private int startX, startY;
    private boolean dragged, longPressed;
    private final Runnable longPress = () -> {
        longPressed = true;
        openApp();
    };

    // ---------------------------------------------------------------- lifecycle

    @Override
    protected void onServiceConnected() {
        instance = this;
        wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
        tts = new TextToSpeech(this, status -> {
            if (status == TextToSpeech.SUCCESS) {
                int r = tts.setLanguage(Locale.getDefault());
                ttsReady = r != TextToSpeech.LANG_MISSING_DATA
                        && r != TextToSpeech.LANG_NOT_SUPPORTED;
                tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                    @Override public void onStart(String id) { main.post(() -> setSpeaking(true)); }
                    @Override public void onDone(String id) {
                        Log.d(TAG, "onDone " + id);
                        if (id.endsWith(":last")) main.post(() -> setSpeaking(false));
                    }
                    @Override public void onError(String id) { main.post(() -> setSpeaking(false)); }
                    @Override public void onStop(String id, boolean interrupted) {
                        main.post(() -> setSpeaking(false));
                    }
                });
            }
            Log.d(TAG, "TTS init status=" + status + " ready=" + ttsReady);
        });
        showBubble();
        ClipTile.refresh(this);
        Log.d(TAG, "service connected");
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // Nothing to do: the screen is only read on demand, after a tap.
    }

    @Override
    public void onInterrupt() {
        if (tts != null) tts.stop();
    }

    @Override
    public void onDestroy() {
        disarm();
        if (bubbleAttached) {
            try { wm.removeView(bubble); } catch (Exception ignored) { }
            bubbleAttached = false;
        }
        bubble = null;
        instance = null;
        ClipTile.refresh(this);
        if (tts != null) {
            tts.shutdown();
            tts = null;
        }
        instance = null;
        super.onDestroy();
    }

    // ------------------------------------------------------------------- bubble

    private void showBubble() {
        bubble = new MascotView(this);
        refreshLook();

        int size = dp(64);
        bubbleParams = new WindowManager.LayoutParams(size, size,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT);
        bubbleParams.gravity = Gravity.TOP | Gravity.END;
        bubbleParams.x = dp(12);
        bubbleParams.y = dp(140);

        bubble.setOnTouchListener((v, ev) -> {
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    dragged = false;
                    longPressed = false;
                    downRawX = ev.getRawX();
                    downRawY = ev.getRawY();
                    startX = bubbleParams.x;
                    startY = bubbleParams.y;
                    main.postDelayed(longPress, 600);
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (dragged || Math.abs(ev.getRawX() - downRawX) > dp(8)
                            || Math.abs(ev.getRawY() - downRawY) > dp(8)) {
                        if (!dragged) {
                            dragged = true;
                            main.removeCallbacks(longPress);
                            showCloseTarget();
                        }
                        // Gravity END: x grows leftwards.
                        bubbleParams.x = startX - (int) (ev.getRawX() - downRawX);
                        bubbleParams.y = startY + (int) (ev.getRawY() - downRawY);
                        wm.updateViewLayout(bubble, bubbleParams);
                        updateOverClose(ev.getRawX(), ev.getRawY());
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    main.removeCallbacks(longPress);
                    boolean close = dragged && overClose && ev.getActionMasked() == MotionEvent.ACTION_UP;
                    hideCloseTarget();
                    if (close) {
                        hideBubble();
                    } else if (!dragged && !longPressed && ev.getActionMasked() == MotionEvent.ACTION_UP) {
                        onBubbleTap();
                    }
                    return true;
            }
            return false;
        });
        if (!isHidden()) attachBubble();
    }

    // ------------------------------------------------------------- hide / show

    private boolean bubbleAttached;

    static boolean isHidden(Context c) {
        return c.getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(PREF_HIDDEN, false);
    }

    boolean isHidden() {
        return isHidden(this);
    }

    private void attachBubble() {
        if (bubbleAttached || bubble == null) return;
        wm.addView(bubble, bubbleParams);
        bubbleAttached = true;
    }

    /** Put the paperclip away. The reader stays enabled, idle, reading nothing. */
    void hideBubble() {
        stopSpeaking();
        disarm();
        if (bubbleAttached) {
            try { wm.removeView(bubble); } catch (Exception ignored) { }
            bubbleAttached = false;
        }
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(PREF_HIDDEN, true).apply();
        Toast.makeText(this, "Paperclip hidden. Bring it back from the ClipSpeak tile "
                + "(swipe down from the top) or the app.", Toast.LENGTH_LONG).show();
        ClipTile.refresh(this);
        Log.d(TAG, "bubble hidden");
    }

    void showBubbleAgain() {
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(PREF_HIDDEN, false).apply();
        attachBubble();
        ClipTile.refresh(this);
        Log.d(TAG, "bubble shown");
    }

    private void onBubbleTap() {
        if (speaking || (tts != null && tts.isSpeaking())) {
            stopSpeaking();
        } else if (armed) {
            disarm();
        } else {
            arm();
        }
    }

    // -------------------------------------------------------------- turning off

    /**
     * Switch the reader off completely, exactly like the switch in
     * Settings -> Accessibility. Turn it back on from the ClipSpeak app.
     */
    void turnOff() {
        stopSpeaking();
        disarm();
        // Next time it is turned on, the paperclip shows straight away.
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(PREF_HIDDEN, false).apply();
        Toast.makeText(this, "ClipSpeak is off. Open the ClipSpeak app to turn it back on.",
                Toast.LENGTH_LONG).show();
        Log.d(TAG, "turned off by user");
        disableSelf();
    }

    private void showCloseTarget() {
        if (closeTarget != null) return;
        closeTarget = new CloseTarget(this);
        int size = dp(72);
        WindowManager.LayoutParams p = new WindowManager.LayoutParams(size, size,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                PixelFormat.TRANSLUCENT);
        p.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        p.y = dp(64);
        wm.addView(closeTarget, p);
        overClose = false;
    }

    private void hideCloseTarget() {
        if (closeTarget != null) {
            try { wm.removeView(closeTarget); } catch (Exception ignored) { }
            closeTarget = null;
        }
        overClose = false;
    }

    /** Is the finger over the close target? Highlights it when it is. */
    private void updateOverClose(float rawX, float rawY) {
        if (closeTarget == null || closeTarget.getWidth() == 0) return;
        closeTarget.getLocationOnScreen(loc);
        float cx = loc[0] + closeTarget.getWidth() / 2f;
        float cy = loc[1] + closeTarget.getHeight() / 2f;
        boolean over = Math.hypot(rawX - cx, rawY - cy) < dp(64);
        if (over != overClose) {
            overClose = over;
            closeTarget.setActive(over);
            if (over) bubble.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
        }
    }

    /** A dark circle with an X; turns red and grows when the bubble is over it. */
    static final class CloseTarget extends View {
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint cross = new Paint(Paint.ANTI_ALIAS_FLAG);
        private boolean active;

        CloseTarget(Context c) {
            super(c);
            cross.setColor(0xFFFFFFFF);
            cross.setStyle(Paint.Style.STROKE);
            cross.setStrokeCap(Paint.Cap.ROUND);
        }

        void setActive(boolean a) {
            active = a;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight();
            float r = Math.min(w, h) / 2f * (active ? 1f : 0.8f);
            fill.setColor(active ? 0xF0D32F2F : 0xCC263238);
            c.drawCircle(w / 2, h / 2, r, fill);
            float a = r * 0.35f;
            cross.setStrokeWidth(r * 0.12f);
            c.drawLine(w / 2 - a, h / 2 - a, w / 2 + a, h / 2 + a, cross);
            c.drawLine(w / 2 + a, h / 2 - a, w / 2 - a, h / 2 + a, cross);
        }
    }

    /** Show the bubble's state: waiting, ready to read, or reading. */
    private void updateBubble() {
        if (bubble == null) return;
        bubble.setState(armed ? MascotView.ARMED : speaking ? MascotView.SPEAKING : MascotView.IDLE);
    }

    private void setSpeaking(boolean s) {
        speaking = s;
        updateBubble();
    }

    /** Apply the "Bubble look" setting: the paperclip, or the user's picture. */
    void refreshLook() {
        if (bubble == null) return;
        boolean usePhoto = LOOK_PHOTO.equals(getSharedPreferences(PREFS, MODE_PRIVATE)
                .getString(PREF_LOOK, LOOK_CLIP));
        File f = new File(getFilesDir(), PHOTO_FILE);
        bubble.setPhoto(usePhoto && f.exists() ? BitmapFactory.decodeFile(f.getPath()) : null);
    }

    // ---------------------------------------------------------- tap-to-read mode

    /** Lay a transparent full-screen catcher over everything for one tap. */
    private void arm() {
        if (armed) return;
        catcher = new View(this);
        catcher.setBackgroundColor(0x14FB8C00); // faint orange tint: "tap a paragraph"
        WindowManager.LayoutParams p = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        catcher.setOnTouchListener((v, ev) -> {
            if (ev.getActionMasked() == MotionEvent.ACTION_UP) {
                int x = (int) ev.getRawX();
                int y = (int) ev.getRawY();
                disarm();
                // Let the catcher window disappear before reading the screen.
                main.postDelayed(() -> readAt(x, y), 60);
            }
            return true;
        });
        wm.addView(catcher, p);
        // Keep the bubble above the catcher so it can still cancel.
        wm.removeView(bubble);
        wm.addView(bubble, bubbleParams);
        armed = true;
        updateBubble();
        Log.d(TAG, "armed");
    }

    private void disarm() {
        if (catcher != null) {
            try { wm.removeView(catcher); } catch (Exception ignored) { }
            catcher = null;
        }
        armed = false;
        updateBubble();
    }

    /** Public entry point for adb testing and for the tap catcher. */
    void readAt(int x, int y) {
        String text;
        long t0 = System.currentTimeMillis();
        try {
            text = ParagraphFinder.paragraphAt(this, x, y);
        } catch (Exception e) {
            Log.e(TAG, "reading the screen failed", e);
            text = "";
        }
        // Never log the text itself: it can be anything that was on screen.
        Log.d(TAG, "tap " + x + "," + y + " -> paragraph of " + text.length() + " chars in "
                + (System.currentTimeMillis() - t0) + " ms");
        if (text.isEmpty()) {
            Toast.makeText(this, "No text under your finger", Toast.LENGTH_SHORT).show();
        } else {
            speak(text);
        }
    }

    // --------------------------------------------------------------------- voice

    static float savedRate(Context c) {
        return c.getSharedPreferences(PREFS, MODE_PRIVATE).getFloat(PREF_RATE, DEFAULT_RATE);
    }

    void speak(String text) {
        if (tts == null || !ttsReady) {
            Toast.makeText(this, "Voice engine is still loading, try again", Toast.LENGTH_SHORT).show();
            return;
        }
        tts.setSpeechRate(savedRate(this));
        List<String> chunks = chunk(text, Math.max(500, TextToSpeech.getMaxSpeechInputLength() - 100));
        for (int i = 0; i < chunks.size(); i++) {
            String id = "cs" + System.nanoTime() + (i == chunks.size() - 1 ? ":last" : "");
            tts.speak(chunks.get(i), i == 0 ? TextToSpeech.QUEUE_FLUSH : TextToSpeech.QUEUE_ADD, null, id);
        }
        setSpeaking(true);
    }

    void stopSpeaking() {
        if (tts != null) tts.stop();
        setSpeaking(false);
    }

    /** Split long text at sentence ends so each piece fits the TTS input limit. */
    static List<String> chunk(String text, int max) {
        List<String> out = new ArrayList<>();
        String rest = text;
        while (rest.length() > max) {
            int cut = Math.max(rest.lastIndexOf(". ", max), rest.lastIndexOf('\n', max));
            if (cut < max / 2) cut = rest.lastIndexOf(' ', max);
            if (cut <= 0) cut = max;
            out.add(rest.substring(0, cut + 1).trim());
            rest = rest.substring(cut + 1);
        }
        if (!rest.trim().isEmpty()) out.add(rest.trim());
        return out;
    }

    /** Long-press on the bubble: open the ClipSpeak app (settings). */
    private void openApp() {
        if (bubble != null) bubble.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
        disarm();
        startActivity(new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED));
        Log.d(TAG, "long-press: opened app");
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    // ------------------------------------------------------- screen text lookup

    /** Turns a screen point into the paragraph of text drawn there. */
    static final class ParagraphFinder {

        static String paragraphAt(AccessibilityService s, int x, int y) {
            AccessibilityNodeInfo root = rootAt(s, x, y);
            if (root == null) return "";
            AccessibilityNodeInfo best = smallestTextNodeAt(root, x, y);
            if (best == null) return "";
            AccessibilityNodeInfo para = paragraphOf(best);
            if (para != best) {
                // Browsers split a paragraph into pieces at every link: join them.
                return clean(joinedText(para));
            }
            return clean(pickParagraph(best, textOf(best), x, y));
        }

        /**
         * Climb from the tapped text piece to its paragraph. A piece belongs to a
         * bigger paragraph when a sibling shares a line with it (inline text, as
         * in web pages). Stacked blocks, like Claude's paragraphs, never share a
         * line, so the climb stops there.
         */
        private static AccessibilityNodeInfo paragraphOf(AccessibilityNodeInfo node) {
            Rect nr = new Rect();
            Rect cr = new Rect();
            for (int guard = 0; guard < 12; guard++) {
                AccessibilityNodeInfo p = node.getParent();
                if (p == null) break;
                String pt = textOf(p);
                if (!pt.isEmpty()) {
                    if (pt.equals(textOf(node))) { node = p; continue; } // link wrapper
                    break;
                }
                node.getBoundsInScreen(nr);
                boolean inline = false;
                for (int i = 0; i < p.getChildCount() && !inline; i++) {
                    AccessibilityNodeInfo c = p.getChild(i);
                    if (c == null || c.equals(node)) continue;
                    c.getBoundsInScreen(cr);
                    inline = cr.top < nr.bottom && nr.top < cr.bottom && hasText(c);
                }
                if (!inline) break;
                node = p;
            }
            return node;
        }

        private static boolean hasText(AccessibilityNodeInfo n) {
            if (!textOf(n).trim().isEmpty()) return true;
            for (int i = 0; i < n.getChildCount(); i++) {
                AccessibilityNodeInfo c = n.getChild(i);
                if (c != null && hasText(c)) return true;
            }
            return false;
        }

        /** Text of the innermost text pieces under a node, in reading order. */
        private static String joinedText(AccessibilityNodeInfo n) {
            StringBuilder sb = new StringBuilder();
            appendLeaves(n, sb);
            return sb.toString();
        }

        private static void appendLeaves(AccessibilityNodeInfo n, StringBuilder sb) {
            boolean childHasText = false;
            for (int i = 0; i < n.getChildCount(); i++) {
                AccessibilityNodeInfo c = n.getChild(i);
                if (c != null && hasText(c)) {
                    childHasText = true;
                    appendLeaves(c, sb);
                }
            }
            if (!childHasText) {
                String t = textOf(n);
                if (t.isEmpty() || t.matches("\\s*\\[\\d+\\]\\s*")) return;  // skip citation marks
                // Web runs carry their own spaces; separate cells/blocks that do not.
                if (sb.length() > 0 && !Character.isWhitespace(sb.charAt(sb.length() - 1))
                        && !Character.isWhitespace(t.charAt(0)) && ".,;:!?)]".indexOf(t.charAt(0)) < 0) {
                    sb.append(' ');
                }
                sb.append(t);
            }
        }

        /** Root of the topmost app window under the point (skipping our overlays). */
        private static AccessibilityNodeInfo rootAt(AccessibilityService s, int x, int y) {
            Rect r = new Rect();
            for (AccessibilityWindowInfo w : s.getWindows()) {   // top-most first
                if (w.getType() == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) continue;
                w.getBoundsInScreen(r);
                if (!r.contains(x, y)) continue;
                AccessibilityNodeInfo root = w.getRoot();
                if (root != null) return root;
            }
            return s.getRootInActiveWindow();
        }

        /** Depth-first: the smallest node holding text whose bounds contain the point. */
        private static AccessibilityNodeInfo smallestTextNodeAt(AccessibilityNodeInfo root, int x, int y) {
            AccessibilityNodeInfo best = null;
            long bestArea = Long.MAX_VALUE;
            Rect r = new Rect();
            // Web pages (Brave, Chrome, in-app browsers) report container bounds that
            // do not cover their content, so inside a WebView every node is visited
            // and only text nodes are matched against the tap point.
            ArrayList<AccessibilityNodeInfo> stack = new ArrayList<>();
            ArrayList<Boolean> inWeb = new ArrayList<>();
            stack.add(root);
            inWeb.add(false);
            int visited = 0;
            while (!stack.isEmpty() && visited < 6000) {
                AccessibilityNodeInfo n = stack.remove(stack.size() - 1);
                boolean web = inWeb.remove(inWeb.size() - 1);
                if (n == null) continue;
                visited++;
                n.getBoundsInScreen(r);
                boolean inside = r.contains(x, y);
                if (!inside && !web) continue;
                boolean childWeb = web || "android.webkit.WebView".contentEquals(
                        n.getClassName() == null ? "" : n.getClassName());
                for (int i = 0; i < n.getChildCount(); i++) {
                    stack.add(n.getChild(i));
                    inWeb.add(childWeb);
                }
                if (!inside) continue;
                if (!textOf(n).trim().isEmpty()) {
                    long area = (long) r.width() * r.height();
                    if (area <= bestArea) {
                        best = n;
                        bestArea = area;
                    }
                }
            }
            Log.d(TAG, "search: visited=" + visited + " best=" + (best == null ? null : best.getClassName()));
            return best;
        }

        static String textOf(AccessibilityNodeInfo n) {
            CharSequence t = n.getText();
            if (t == null || t.length() == 0) t = n.getContentDescription();
            return t == null ? "" : t.toString();
        }

        /** If the node holds several paragraphs, keep only the one under the point. */
        private static String pickParagraph(AccessibilityNodeInfo n, String text, int x, int y) {
            if (text.indexOf('\n') < 0) return text;
            int idx = charIndexAt(n, text.length(), x, y);
            if (idx < 0) {
                // No per-character positions: estimate from the vertical position.
                Rect r = new Rect();
                n.getBoundsInScreen(r);
                float f = r.height() > 0 ? (y - r.top) / (float) r.height() : 0f;
                idx = Math.min(text.length() - 1, Math.max(0, (int) (f * text.length())));
                Log.d(TAG, "char index estimated: " + idx);
            }
            // Every line is its own paragraph: apps wrap long lines softly, so a
            // hard line break means a new paragraph or a new bullet item.
            while (idx > 0 && text.charAt(idx) == '\n') idx--;   // tapped a gap: take the line above
            int start = text.lastIndexOf('\n', idx);
            start = start < 0 ? 0 : start + 1;
            int end = text.indexOf('\n', idx);
            if (end < 0) end = text.length();
            if (start >= end) return text;
            return text.substring(start, end);
        }

        /** Character under the point, from the per-character boxes the app reports. */
        private static int charIndexAt(AccessibilityNodeInfo n, int len, int x, int y) {
            String key = AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_KEY;
            List<String> avail = n.getAvailableExtraData();
            if (avail == null || !avail.contains(key)) return -1;
            final int step = 500;
            int nearest = -1;
            float nearestDist = Float.MAX_VALUE;
            for (int from = 0; from < len; from += step) {
                Bundle args = new Bundle();
                args.putInt(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_ARG_START_INDEX, from);
                args.putInt(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_ARG_LENGTH,
                        Math.min(step, len - from));
                if (!n.refreshWithExtraData(key, args)) return nearest;
                Parcelable[] boxes = n.getExtras().getParcelableArray(key);
                if (boxes == null) return nearest;
                for (int i = 0; i < boxes.length; i++) {
                    if (!(boxes[i] instanceof RectF)) continue;
                    RectF b = (RectF) boxes[i];
                    if (b.contains(x, y)) return from + i;
                    // Same line, closest horizontally: covers taps between words.
                    if (y >= b.top && y <= b.bottom) {
                        float d = Math.abs(b.centerX() - x);
                        if (d < nearestDist) {
                            nearestDist = d;
                            nearest = from + i;
                        }
                    }
                }
            }
            return nearest;
        }

        /** Drop markdown symbols the voice would otherwise read out. */
        static String clean(String s) {
            return s.replaceAll("\\[\\d+\\]", " ")        // citation marks: [1][2]
                    .replaceAll("[*_`#>]+", " ")
                    .replaceAll("\\s+", " ")
                    .trim();
        }
    }
}
