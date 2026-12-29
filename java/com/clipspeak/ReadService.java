package com.clipspeak;

import android.accessibilityservice.AccessibilityService;
import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.Parcelable;
import android.os.SystemClock;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.util.Log;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import android.widget.Toast;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * ClipSpeak's background engine.
 *
 * Owns the floating bubble, the TTS voice and the "tap to read" mode, so it
 * keeps working after the settings screen is closed.
 *
 * Bubble tap:        arm (bubble turns orange). Press a paragraph: it lights
 *                    up, showing what will be read. Slide the finger to take
 *                    in more paragraphs. Lift: the lit text is read, then it stops.
 *                    Slide back onto the bubble and lift to cancel.
 *                    Tap the bubble while armed to cancel, while speaking to stop.
 * While reading:     the paragraph being spoken stays lit, and music is turned down.
 * Lock screen:       the bubble is never shown there.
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
    private boolean armed;
    private boolean speaking;

    /** Full-screen sheet shown while armed: catches the finger, paints the pick. */
    private HighlightView catcher;
    private WindowManager.LayoutParams catcherParams;
    /** The mark left on screen while reading: the paragraph being spoken. Takes no touches. */
    private HighlightView mark;

    /** Reads the screen off the main thread, so the highlight never stutters. */
    private HandlerThread workerThread;
    private Handler worker;
    /** Newest screen read asked for; older ones still running give up. */
    private volatile int wantSeq;
    private boolean reading;
    /** The paragraphs on screen, as last read. Dropped when disarmed. */
    private ScreenText.Snapshot snap;

    /** The finger on the sheet: where it went down, where it is, what it picked. */
    private boolean pressed, lifted;
    private int pressX, pressY, fingerX, fingerY;
    private ScreenText.Win pickWin;
    private int anchor = -1, current = -1;
    /** The finger slid back onto the bubble: lifting now cancels. */
    private boolean overBubble;

    /** What is being read aloud now, or null. */
    private Session session;
    private int lastSession;

    /** The screen is off or locked: nothing of ours may show. */
    private boolean locked;
    private final BroadcastReceiver screenState = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            // The keyguard can come seconds after the screen goes off, so off counts as locked.
            syncLock(Intent.ACTION_SCREEN_OFF.equals(i.getAction()));
        }
    };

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
        workerThread = new HandlerThread("clipspeak-screen");
        workerThread.start();
        worker = new Handler(workerThread.getLooper());
        tts = new TextToSpeech(this, status -> {
            if (status == TextToSpeech.SUCCESS) {
                int r = tts.setLanguage(Locale.getDefault());
                ttsReady = r != TextToSpeech.LANG_MISSING_DATA
                        && r != TextToSpeech.LANG_NOT_SUPPORTED;
                tts.setAudioAttributes(VOICE);
                tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                    @Override public void onStart(String id) { main.post(() -> chunkStarted(id)); }
                    @Override public void onDone(String id) { main.post(() -> chunkEnded(id, "done")); }
                    @Override public void onError(String id) { main.post(() -> chunkEnded(id, "error")); }
                    @Override public void onStop(String id, boolean interrupted) {
                        main.post(() -> chunkStopped(id));
                    }
                });
            }
            Log.d(TAG, "TTS init status=" + status + " ready=" + ttsReady);
        });
        IntentFilter f = new IntentFilter(Intent.ACTION_SCREEN_OFF);
        f.addAction(Intent.ACTION_SCREEN_ON);
        f.addAction(Intent.ACTION_USER_PRESENT);
        registerReceiver(screenState, f);         // only Android itself can send these
        showBubble();
        syncLock(false);
        ClipTile.refresh(this);
        Log.d(TAG, "service connected");
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // Nothing to do: the screen is only read on demand, while armed.
    }

    @Override
    public void onInterrupt() {
        stopSpeaking();
    }

    @Override
    public void onDestroy() {
        try { unregisterReceiver(screenState); } catch (Exception ignored) { }
        main.removeCallbacks(longPress);
        stopSpeaking();
        disarm();
        removeMark();
        hideCloseTarget();
        detachBubble();
        bubble = null;
        instance = null;
        ClipTile.refresh(this);
        if (workerThread != null) {
            workerThread.quitSafely();
            workerThread = null;
        }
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
            if (!bubbleAttached) return true;     // the phone locked under the finger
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
        if (bubbleAttached || bubble == null || locked || isHidden()) return;
        wm.addView(bubble, bubbleParams);
        bubbleAttached = true;
    }

    private void detachBubble() {
        if (!bubbleAttached) return;
        try { wm.removeView(bubble); } catch (Exception ignored) { }
        bubbleAttached = false;
    }

    /**
     * Keep everything of ours off the lock screen. What is being read goes on:
     * the screen also turns off by itself during a long read.
     */
    private void syncLock(boolean screenOff) {
        boolean now = screenOff || getSystemService(KeyguardManager.class).isKeyguardLocked();
        if (now != locked) Log.d(TAG, now ? "locked: bubble away" : "unlocked");
        locked = now;
        if (locked) {
            main.removeCallbacks(longPress);
            disarm();
            removeMark();
            hideCloseTarget();
            detachBubble();
        } else {
            attachBubble();
        }
    }

    /** Put the paperclip away. The reader stays enabled, idle, reading nothing. */
    void hideBubble() {
        stopSpeaking();
        disarm();
        detachBubble();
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
        bubble.setState(armed && overBubble ? MascotView.CANCEL : armed ? MascotView.ARMED : speaking ? MascotView.SPEAKING : MascotView.IDLE);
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

    // ------------------------------------------------- press, slide, lift to read

    /** Lay a see-through sheet over everything for one press. */
    private void arm() {
        if (armed) return;
        syncLock(false);
        if (locked || !bubbleAttached) return;    // never read the lock screen
        removeMark();
        catcher = new HighlightView(this);
        catcherParams = sheetParams();
        final HighlightView sheet = catcher;
        sheet.setOnTouchListener((v, ev) -> {
            if (armed && sheet == catcher) onSheetTouch(ev);
            return true;
        });
        wm.addView(catcher, catcherParams);
        // Keep the bubble above the sheet so it can still cancel.
        wm.removeView(bubble);
        wm.addView(bubble, bubbleParams);
        armed = true;
        updateBubble();
        // Read the screen now, so the first touch can light up at once.
        requestScreen();
        Log.d(TAG, "armed");
    }

    /** A window over the whole screen. */
    private static WindowManager.LayoutParams sheetParams() {
        return new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
    }

    private void disarm() {
        endArmed(false);
    }

    /** Leave armed mode. With keepPick, the sheet stays as the mark shown while reading. */
    private void endArmed(boolean keepPick) {
        wantSeq++;                 // a screen read still running is no longer wanted
        reading = false;
        snap = null;
        pickWin = null;
        anchor = current = -1;
        pressed = lifted = overBubble = false;
        if (catcher != null) {
            final HighlightView v = catcher;
            catcher = null;
            if (keepPick) {
                // Hand the screen back at once: the sheet stops taking touches.
                removeMark();
                mark = v;
                v.setTint(false);
                catcherParams.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
                try { wm.updateViewLayout(v, catcherParams); } catch (Exception ignored) { }
            } else {
                try { wm.removeView(v); } catch (Exception ignored) { }
            }
        }
        armed = false;
        updateBubble();
    }

    private void removeMark() {
        if (mark == null) return;
        HighlightView v = mark;
        mark = null;
        try { wm.removeView(v); } catch (Exception ignored) { }
    }

    /** The reading is over: let the mark fade away. */
    private void fadeMark() {
        if (mark == null) return;
        final HighlightView v = mark;
        v.animate().alpha(0f).setDuration(350).withEndAction(() -> { if (mark == v) removeMark(); });
    }

    /** Is this point on the bubble? */
    private boolean onBubble(int x, int y) {
        if (!bubbleAttached) return false;
        bubble.getLocationOnScreen(loc);
        return x >= loc[0] && x < loc[0] + bubble.getWidth()
                && y >= loc[1] && y < loc[1] + bubble.getHeight();
    }

    /** Follow the finger. On the bubble nothing is lit; off it again, the pick comes back. */
    private void moveTo(int x, int y) {
        fingerX = x;
        fingerY = y;
        boolean over = onBubble(x, y);
        if (over == overBubble) {
            pick(true);
            return;
        }
        overBubble = over;
        updateBubble();
        if (over) {
            catcher.setRects(Collections.<Rect>emptyList());
            catcher.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
        } else {
            pick(true);
            paintPick();
        }
    }

    private void onSheetTouch(MotionEvent ev) {
        int x = (int) ev.getRawX();
        int y = (int) ev.getRawY();
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                pressed = true;
                lifted = overBubble = false;
                pressX = fingerX = x;
                pressY = fingerY = y;
                pickWin = null;
                anchor = current = -1;
                pick(true);                       // at once, from the read made when armed
                if (!reading) requestScreen();    // and read again, in case the screen changed
                break;
            case MotionEvent.ACTION_MOVE:
                if (!pressed) break;
                moveTo(x, y);
                break;
            case MotionEvent.ACTION_UP:
                if (!pressed) break;
                moveTo(x, y);
                if (overBubble) {
                    Log.d(TAG, "slid back to the bubble: cancelled");
                    disarm();
                    break;
                }
                lifted = true;
                if (!reading) readPick();         // else: as soon as the fresh read arrives
                break;
            case MotionEvent.ACTION_CANCEL:
                pressed = lifted = overBubble = false;
                updateBubble();
                pickWin = null;
                anchor = current = -1;
                if (catcher != null) catcher.setRects(Collections.<Rect>emptyList());
                break;
        }
    }

    /** Read the paragraphs on screen in the background; onScreen() gets the result. */
    private void requestScreen() {
        final int seq = ++wantSeq;
        reading = true;
        worker.post(() -> {
            long t0 = SystemClock.uptimeMillis();
            ScreenText.Snapshot s = null;
            try {
                s = ScreenText.read(this, seq);
            } catch (Exception e) {
                Log.e(TAG, "reading the screen failed", e);
                s = new ScreenText.Snapshot();
            }
            if (s == null) return;                // given up: a newer read was asked for
            // Never log the text itself: it can be anything that was on screen.
            Log.d(TAG, "screen: " + s.blockCount() + " paragraphs, " + s.visited + " nodes in "
                    + (SystemClock.uptimeMillis() - t0) + " ms" + (s.cutShort ? " (cut short)" : ""));
            final ScreenText.Snapshot out = s;
            main.post(() -> onScreen(seq, out));
        });
    }

    private void onScreen(int seq, ScreenText.Snapshot s) {
        if (!armed || seq != wantSeq) return;
        reading = false;
        snap = s;
        if (!pressed) return;
        // The finger is already down: pick again on the fresh read.
        pickWin = null;
        anchor = current = -1;
        pick(false);
        if (lifted) readPick();
    }

    /**
     * Work out what the finger has picked: every paragraph from the one it
     * went down on to the one it is on now. Repaints when the pick changes.
     */
    private void pick(boolean tick) {
        if (snap == null || !pressed || catcher == null || overBubble) return;
        if (pickWin == null) pickWin = snap.winAt(pressX, pressY);
        if (pickWin == null) return;
        int slop = dp(24);
        int a = anchor >= 0 ? anchor : pickWin.blockAt(pressX, pressY, slop);
        int c = pickWin.blockAt(fingerX, fingerY, slop);
        if (a < 0) a = c;                         // went down on a blank spot: start at the first text met
        if (c < 0) c = current >= 0 ? current : a; // between paragraphs: keep the last one
        if (a == anchor && c == current) return;
        anchor = a;
        current = c;
        paintPick();
        if (tick) catcher.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
    }

    private void paintPick() {
        ArrayList<Rect> rects = new ArrayList<>();
        for (ScreenText.Block b : picked()) rects.add(b.rect);
        catcher.setRects(rects);
    }

    private List<ScreenText.Block> picked() {
        ArrayList<ScreenText.Block> out = new ArrayList<>();
        if (pickWin == null || anchor < 0 || current < 0) return out;
        int lo = Math.min(anchor, current), hi = Math.max(anchor, current);
        for (int i = lo; i <= hi; i++) {
            ScreenText.Block b = pickWin.blocks.get(i);
            // Between two paragraphs, skip buttons and pictures that only carry a label.
            if (b.label && i != anchor && i != current) continue;
            out.add(b);
        }
        return out;
    }

    /** The finger lifted: read what is lit, and leave armed mode. */
    private void readPick() {
        List<ScreenText.Block> blocks = picked();
        ArrayList<String> texts = new ArrayList<>();
        int chars = 0;
        for (ScreenText.Block b : blocks) {
            texts.add(b.text);
            chars += b.text.length();
        }
        // Never log the text itself: it can be anything that was on screen.
        Log.d(TAG, "lift " + fingerX + "," + fingerY + " -> " + texts.size()
                + " paragraphs, " + chars + " chars");
        if (texts.isEmpty()) {
            disarm();
            Toast.makeText(this, "No text under your finger", Toast.LENGTH_SHORT).show();
        } else {
            endArmed(true);
            speak(texts, blocks);
        }
    }

    /** The see-through sheet: a faint tint, plus a highlighter mark over the picked paragraphs. */
    static final class HighlightView extends View {
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint edge = new Paint(Paint.ANTI_ALIAS_FLAG);
        /** The picked paragraphs merged into one shape, in screen pixels. */
        private final Path mark = new Path();
        private final Path one = new Path();
        private final RectF box = new RectF();
        private final int[] origin = new int[2];
        private final float padX, padY, radius;
        private boolean tint = true;
        private List<Rect> shown = Collections.emptyList();

        HighlightView(Context c) {
            super(c);
            float d = c.getResources().getDisplayMetrics().density;
            padX = 3 * d;
            padY = d;
            radius = 5 * d;
            fill.setColor(0x52FFD600);            // highlighter yellow
            edge.setColor(0xFFFB8C00);            // the armed orange
            edge.setStyle(Paint.Style.STROKE);
            edge.setStrokeWidth(1.5f * d);
        }

        /** Screen rectangles of the picked paragraphs. Touching ones run together into one mark. */
        void setRects(List<Rect> rects) {
            if (rects.equals(shown)) return;
            shown = new ArrayList<>(rects);
            mark.rewind();
            for (Rect r : rects) {
                box.set(r.left - padX, r.top - padY, r.right + padX, r.bottom + padY);
                one.rewind();
                one.addRoundRect(box, radius, radius, Path.Direction.CW);
                mark.op(one, Path.Op.UNION);
            }
            invalidate();
        }

        void setTint(boolean t) {
            tint = t;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas c) {
            if (tint) c.drawColor(0x14FB8C00);    // faint orange: "press a paragraph"
            if (mark.isEmpty()) return;
            getLocationOnScreen(origin);
            c.translate(-origin[0], -origin[1]);
            c.drawPath(mark, fill);
            c.drawPath(mark, edge);
        }
    }

    // --------------------------------------------------------------------- voice

    static float savedRate(Context c) {
        return c.getSharedPreferences(PREFS, MODE_PRIVATE).getFloat(PREF_RATE, DEFAULT_RATE);
    }

    private static final AudioAttributes VOICE = new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build();

    /**
     * Asks Android to turn other sound down (not off) for as long as we read.
     * Not marked as speech: on a Samsung A73 (Android 16) such a request is
     * granted, but the music app is never told to turn down.
     */
    private final AudioFocusRequest quiet =
            new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA).build())
                    .setOnAudioFocusChangeListener(this::onFocusChange, main)
                    .build();

    private void onFocusChange(int change) {
        Log.d(TAG, "audio focus change " + change);
        if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
            stopSpeaking();                       // a call or a voice note
        } else if (change == AudioManager.AUDIOFOCUS_LOSS) {
            // Music players ask again at every new song: read on, and turn the new song down too.
            main.removeCallbacks(quietAgain);
            main.postDelayed(quietAgain, 300);
        }
        // A notification beep (CAN_DUCK) changes nothing.
    }

    private final Runnable quietAgain = () -> {
        if (session != null) askQuiet();
    };

    private void askQuiet() {
        int got = getSystemService(AudioManager.class).requestAudioFocus(quiet);
        Log.d(TAG, "audio focus " + (got == AudioManager.AUDIOFOCUS_REQUEST_GRANTED ? "granted" : "refused"));
    }

    /** One reading, from the first word to the last. */
    private static final class Session {
        final int id;
        /** The pieces handed to the voice, and the paragraph each one belongs to. */
        final List<String> chunks = new ArrayList<>();
        final List<Integer> blockOf = new ArrayList<>();
        /** The paragraphs on screen; null when the text did not come from the screen. */
        final List<ScreenText.Block> blocks;
        /** The paragraph being spoken, or -1 before the first word. */
        int lit = -1;
        boolean tracking;
        long lastAlive = SystemClock.uptimeMillis();

        Session(int id, List<ScreenText.Block> blocks) {
            this.id = id;
            this.blocks = blocks;
            if (blocks == null) return;
            // Let go of the rest of the screen: keep only the picked paragraphs' own nodes.
            for (ScreenText.Block b : blocks) for (ScreenText.Node n : b.parts) n.parent = null;
        }
    }

    void speak(String text) {
        speak(Collections.singletonList(text), null);
    }

    /**
     * Read paragraphs one after the other, each as its own utterance. With
     * blocks (one per paragraph), the one being spoken stays lit on screen.
     */
    private void speak(List<String> paragraphs, List<ScreenText.Block> blocks) {
        stopSpeaking();
        if (tts == null || !ttsReady) {
            Toast.makeText(this, "Voice engine is still loading, try again", Toast.LENGTH_SHORT).show();
            return;
        }
        int max = Math.max(500, TextToSpeech.getMaxSpeechInputLength() - 100);
        Session s = new Session(++lastSession, blocks);
        for (int i = 0; i < paragraphs.size(); i++) {
            for (String c : chunk(paragraphs.get(i), max)) {
                s.chunks.add(c);
                s.blockOf.add(i);
            }
        }
        if (s.chunks.isEmpty()) {
            fadeMark();
            return;
        }
        if (mark != null && blocks != null) {     // stopSpeaking() began fading it: keep it
            mark.animate().cancel();
            mark.setAlpha(1f);
        }
        session = s;
        askQuiet();
        tts.setSpeechRate(savedRate(this));
        for (int i = 0; i < s.chunks.size(); i++) {
            int r = tts.speak(s.chunks.get(i), i == 0 ? TextToSpeech.QUEUE_FLUSH : TextToSpeech.QUEUE_ADD,
                    null, "cs:" + s.id + ":" + i);
            if (r != TextToSpeech.SUCCESS) {
                Log.w(TAG, "the voice engine refused the text");
                stopSpeaking();
                return;
            }
        }
        setSpeaking(true);
        main.postDelayed(tick, TICK_MS);
    }

    void stopSpeaking() {
        if (tts != null) tts.stop();
        finishReading();
    }

    /** Every reading ends here, however it ends: the music comes back up, the mark goes. */
    private void finishReading() {
        main.removeCallbacks(tick);
        main.removeCallbacks(quietAgain);
        if (session != null) {
            session = null;
            getSystemService(AudioManager.class).abandonAudioFocusRequest(quiet);
            Log.d(TAG, "reading over");
        }
        setSpeaking(false);
        fadeMark();
    }

    /** The chunk number in an utterance id, or -1 when it belongs to an earlier reading. */
    private int chunkOf(String id) {
        String[] p = id.split(":");
        return session != null && p.length == 3 && p[1].equals(String.valueOf(session.id))
                ? Integer.parseInt(p[2]) : -1;
    }

    private void chunkStarted(String id) {
        int i = chunkOf(id);
        if (i < 0) return;
        setSpeaking(true);
        session.lit = session.blockOf.get(i);
        track();
    }

    private void chunkEnded(String id, String how) {
        int i = chunkOf(id);
        if (i < 0) return;
        boolean last = i == session.chunks.size() - 1;
        Log.d(TAG, "chunk " + (i + 1) + "/" + session.chunks.size() + " " + how);
        if (last) finishReading();
    }

    private void chunkStopped(String id) {
        if (chunkOf(id) >= 0) finishReading();
    }

    private static final long TICK_MS = 200;
    private static final long SILENT_MS = 5000;

    /** While reading: keep the mark on its paragraph, and notice a voice engine that died. */
    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            Session s = session;
            if (s == null || tts == null) return;
            long now = SystemClock.uptimeMillis();
            if (now - s.lastAlive > 1000) {
                if (tts.isSpeaking()) {
                    s.lastAlive = now;
                } else if (now - s.lastAlive > SILENT_MS) {
                    Log.w(TAG, "the voice engine went silent");
                    stopSpeaking();               // or the music would stay turned down
                    return;
                }
            }
            track();
            main.postDelayed(this, TICK_MS);
        }
    };

    /**
     * Find where the paragraph being spoken is now (the page may have been
     * scrolled) and light it. Only that paragraph's own nodes are asked again,
     * never the rest of the screen.
     */
    private void track() {
        final Session s = session;
        if (s == null || s.blocks == null || s.lit < 0 || s.tracking || locked || armed) return;
        s.tracking = true;
        final int lit = s.lit;
        worker.post(() -> {
            Rect at = null;
            try {
                at = s.blocks.get(lit).locate(this);
            } catch (Exception e) {
                Log.w(TAG, "lost the paragraph", e);
            }
            final Rect r = at;
            main.post(() -> {
                s.tracking = false;
                if (s != session || locked || armed) return;
                if (lit != s.lit) {               // the voice moved on meanwhile
                    track();
                    return;
                }
                if (mark == null) {
                    if (r == null) return;
                    mark = new HighlightView(this);
                    mark.setTint(false);
                    WindowManager.LayoutParams p = sheetParams();
                    p.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
                    wm.addView(mark, p);
                }
                mark.setRects(r == null ? Collections.<Rect>emptyList() : Collections.singletonList(r));
            });
        });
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

    int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    // ------------------------------------------------------- screen text lookup

    /**
     * Reads the paragraphs drawn on screen: for each, its words and its
     * rectangle. One read copies the accessibility tree of every app window
     * into plain objects, then works on the copy, so each node is fetched once.
     */
    static final class ScreenText {

        /** A read stops after this many nodes or this long, and keeps what it has. */
        private static final int MAX_NODES = 20000;
        private static final long MAX_MS = 1500;
        private static final int MAX_DEPTH = 250;

        /**
         * Extras Chromium (Brave, Chrome, in-app browsers) adds to each web node:
         * its top and bottom before clipping to the visible page, and its CSS display.
         */
        private static final String WEB_TOP = "AccessibilityNodeInfo.unclippedTop";
        private static final String WEB_BOTTOM = "AccessibilityNodeInfo.unclippedBottom";
        private static final String WEB_DISPLAY = "AccessibilityNodeInfo.cssDisplay";
        private static final List<String> BLOCK_DISPLAYS = java.util.Arrays.asList(
                "block", "flow-root", "list-item", "flex", "grid", "table", "table-caption",
                "table-row", "table-row-group", "table-header-group", "table-footer-group");

        /** One paragraph on screen. */
        static final class Block {
            /** Cleaned, ready to speak. */
            final String text;
            /** Where it is drawn, in screen pixels. */
            final Rect rect;
            /** A button's or picture's description, not written text. */
            final boolean label;

            /** The text nodes it came from, with the text each held, to find it again after a scroll. */
            final List<Node> parts;
            /** For one line of a longer text: its characters. Otherwise -1. */
            final int from, to;

            Block(String text, Rect rect, boolean label, List<Node> parts, int from, int to) {
                this.text = text;
                this.rect = rect;
                this.label = label;
                this.parts = parts;
                this.from = from;
                this.to = to;
            }

            /** Where the paragraph is on screen now. Null when it is out of view, covered or gone. */
            Rect locate(ReadService svc) {
                Rect all = new Rect(), r = new Rect(), bounds = new Rect();
                List<AccessibilityWindowInfo> windows = svc.getWindows();
                int winId = parts.get(0).live.getWindowId();
                boolean found = false;
                for (AccessibilityWindowInfo w : windows) {
                    if (w.getId() != winId) continue;
                    w.getBoundsInScreen(bounds);
                    found = true;
                }
                if (!found) return null;
                for (Node n : parts) {
                    AccessibilityNodeInfo i = n.live;
                    if (!i.refresh()) continue;
                    // Lists reuse their rows: the node may hold other text by now.
                    if (!textOf(i).startsWith(n.text)) continue;
                    if (!n.web && !i.isVisibleToUser()) continue;
                    i.getBoundsInScreen(r);
                    if (from >= 0 && !lineBox(i, n.text.length(), r)) continue;
                    if (r.intersect(bounds)) all.union(r);
                }
                if (all.height() < svc.dp(4)) return null;
                // Another app, a dialog or the notification shade may be on top of it.
                for (AccessibilityWindowInfo w : windows) {        // top-most first
                    if (w.getType() == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) continue;
                    w.getBoundsInScreen(r);
                    if (r.contains(all.centerX(), all.centerY())) return w.getId() == winId ? all : null;
                }
                return null;
            }

            /** Narrow a text view's box to this line. False when the line is out of view. */
            private boolean lineBox(AccessibilityNodeInfo i, int len, Rect r) {
                List<String> avail = i.getAvailableExtraData();
                if (avail == null || !avail.contains(CHAR_BOXES)) {
                    int top = r.top, h = r.height();
                    r.top = top + (int) ((long) h * from / len);
                    r.bottom = top + (int) ((long) h * to / len);
                    return true;
                }
                RectF[] boxes = charBoxes(i, from, to);
                return boxes != null && fitLines(boxes, 0, boxes.length, r);
            }
        }

        /** The paragraphs of one app window, in reading order. */
        static final class Win {
            final Rect bounds = new Rect();
            final ArrayList<Block> blocks = new ArrayList<>();

            /** The paragraph at a point: the smallest one holding it, else the nearest within slop. -1 for none. */
            int blockAt(int x, int y, int slop) {
                int best = -1;
                long bestArea = Long.MAX_VALUE;
                for (int i = 0; i < blocks.size(); i++) {
                    Rect r = blocks.get(i).rect;
                    if (!r.contains(x, y)) continue;
                    long area = (long) r.width() * r.height();
                    if (area <= bestArea) {
                        best = i;
                        bestArea = area;
                    }
                }
                if (best >= 0) return best;
                long bestDist = (long) slop * slop;
                for (int i = 0; i < blocks.size(); i++) {
                    Rect r = blocks.get(i).rect;
                    long dx = Math.max(0, Math.max(r.left - x, x - r.right));
                    long dy = Math.max(0, Math.max(r.top - y, y - r.bottom));
                    long dist = dx * dx + dy * dy;
                    if (dist <= bestDist) {
                        best = i;
                        bestDist = dist;
                    }
                }
                return best;
            }
        }

        /** Everything readable on screen at one moment; windows top-most first. */
        static final class Snapshot {
            final ArrayList<Win> wins = new ArrayList<>();
            int visited;
            boolean cutShort;

            /** The top-most app window under a point (our own overlays are never in the list). */
            Win winAt(int x, int y) {
                for (Win w : wins) if (w.bounds.contains(x, y)) return w;
                return null;
            }

            int blockCount() {
                int n = 0;
                for (Win w : wins) n += w.blocks.size();
                return n;
            }
        }

        /** A plain copy of one accessibility node. Nodes without text anywhere below are not kept. */
        private static final class Node {
            Node parent;
            /** Children holding text, in order; null for a text piece with none. */
            ArrayList<Node> kids;
            /** The live node, kept only where character positions will be asked for. */
            AccessibilityNodeInfo info;
            /** The live node of a text piece, to ask later where it went. */
            AccessibilityNodeInfo live;
            String text = "";
            /** The text is a content description or a picture's name, not written text. */
            boolean label;
            boolean visible;
            /** Part of a web page. */
            boolean web;
            /** Already part of a paragraph. */
            boolean used;
            /** A web block (a paragraph, a list item): never shares a line with its neighbours. */
            boolean block;
            /** The box as drawn: on web pages, clipped to the visible page. */
            final Rect r = new Rect();
            /** Top and bottom of the whole box, also where it runs off screen. */
            int top, bottom;
        }

        private final ReadService svc;
        private final int seq;
        private final long deadline = SystemClock.uptimeMillis() + MAX_MS;
        private int visited;
        private boolean cutShort;
        private Rect winBounds;
        private boolean joinedLabel;
        /** Two web pieces sit on one line when their boxes overlap by at least this much. */
        private final int lineOverlap;

        private ScreenText(ReadService svc, int seq) {
            this.svc = svc;
            this.seq = seq;
            this.lineOverlap = svc.dp(8);
        }

        /** Read the screen. Null when a newer read was asked for meanwhile. */
        static Snapshot read(ReadService svc, int seq) {
            ScreenText st = new ScreenText(svc, seq);
            Snapshot out = new Snapshot();
            for (AccessibilityWindowInfo w : svc.getWindows()) {   // top-most first
                if (w.getType() == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) continue;
                AccessibilityNodeInfo root = w.getRoot();
                if (root == null) continue;
                Win win = new Win();
                w.getBoundsInScreen(win.bounds);
                st.readWindow(root, win);
                out.wins.add(win);
                if (st.stale()) return null;
            }
            if (out.wins.isEmpty()) {
                AccessibilityNodeInfo root = svc.getRootInActiveWindow();
                if (root != null) {
                    Win win = new Win();
                    root.getBoundsInScreen(win.bounds);
                    st.readWindow(root, win);
                    out.wins.add(win);
                }
            }
            if (st.stale()) return null;
            out.visited = st.visited;
            out.cutShort = st.cutShort;
            return out;
        }

        private boolean stale() {
            return svc.wantSeq != seq;
        }

        private void readWindow(AccessibilityNodeInfo root, Win win) {
            winBounds = win.bounds;
            Node top = copy(root, null, false, 0);
            if (top != null) collect(top, win);
        }

        /** Copy a node and what is under it. Null when it holds no text, or is off screen. */
        private Node copy(AccessibilityNodeInfo info, Node parent, boolean web, int depth) {
            if (info == null) return null;
            if (visited >= MAX_NODES || depth > MAX_DEPTH || stale()
                    || SystemClock.uptimeMillis() > deadline) {
                cutShort = true;
                return null;
            }
            visited++;
            Node n = new Node();
            n.parent = parent;
            info.getBoundsInScreen(n.r);
            boolean onScreen = !n.r.isEmpty() && Rect.intersects(n.r, winBounds);
            // Web pages (Brave, Chrome, in-app browsers) report container bounds that
            // do not cover their content, so inside a WebView nothing is skipped.
            if (!web && !onScreen) return null;
            n.visible = onScreen && (web || info.isVisibleToUser());
            n.top = n.r.top;
            n.bottom = n.r.bottom;
            n.web = web;
            if (web) {
                Bundle ex = info.getExtras();
                n.top = ex.getInt(WEB_TOP, n.top);
                n.bottom = ex.getInt(WEB_BOTTOM, n.bottom);
                CharSequence display = ex.getCharSequence(WEB_DISPLAY);
                n.block = display != null && BLOCK_DISPLAYS.contains(display.toString());
            }
            String cls = info.getClassName() == null ? "" : info.getClassName().toString();
            CharSequence t = info.getText();
            if (t == null || t.length() == 0) {
                t = info.getContentDescription();
                n.label = true;
            }
            // A picture's text is its description or, on web pages, its file name.
            if (cls.equals("android.widget.Image") || cls.equals("android.widget.ImageView")) n.label = true;
            if (t != null) n.text = t.toString();
            boolean ownText = !n.text.trim().isEmpty();
            boolean childWeb = web || cls.equals("android.webkit.WebView");
            int count = info.getChildCount();
            for (int i = 0; i < count; i++) {
                Node k = copy(info.getChild(i), n, childWeb, depth + 1);
                if (k == null) continue;
                if (n.kids == null) n.kids = new ArrayList<>();
                n.kids.add(k);
            }
            if (n.kids == null && !ownText) return null;
            if (n.kids == null) n.live = info;
            // Lines inside one text view are told apart by character positions.
            if (n.kids == null && n.text.indexOf('\n') >= 0) n.info = info;
            return n;
        }

        /** Walk the copy in reading order and add its paragraphs to the window. */
        private void collect(Node n, Win win) {
            if (n.kids != null) {
                for (Node k : n.kids) collect(k, win);
                return;
            }
            if (n.used) return;
            List<Node> para = paragraphOf(n);
            if (para.size() > 1 || para.get(0) != n) {
                // Browsers split a paragraph into pieces at every link: join them.
                StringBuilder sb = new StringBuilder();
                Rect all = new Rect();
                joinedLabel = true;
                ArrayList<Node> parts = new ArrayList<>();
                for (Node part : para) join(part, sb, all, parts);
                add(win, clean(sb.toString()), all, joinedLabel, parts, -1, -1);
            } else if (n.visible) {
                n.used = true;
                if (n.info != null) addLines(n, win);
                else add(win, clean(n.text), n.r, n.label, Collections.singletonList(n), -1, -1);
            }
        }

        /**
         * The paragraph a text piece belongs to: the piece itself, a node above
         * it, or a run of neighbours. Pieces belong together when they share a
         * line: inline text in web pages, a row of labels in apps. Stacked
         * blocks, like Claude's paragraphs, never share a line, so the climb
         * stops there.
         */
        private List<Node> paragraphOf(Node node) {
            for (int guard = 0; guard < 12; guard++) {
                Node p = node.parent;
                if (p == null) break;
                if (!p.text.isEmpty()) {
                    if (p.text.equals(node.text)) { node = p; continue; } // link wrapper
                    break;
                }
                if (node.block || p.kids.size() == 1) break;
                List<Node> mates = node.web ? flowMates(p, node) : rowMates(p, node);
                if (mates.size() == 1) break;
                if (mates.size() < p.kids.size()) return mates;   // only part of the parent
                node = p;
            }
            return Collections.singletonList(node);
        }

        /**
         * Web pages: text flows through neighbouring pieces until a block (a
         * paragraph, a list item, a table row) starts. Browsers split the flow
         * at every link, and a line can end exactly between two pieces, so the
         * whole run is taken once any two neighbours in it sit on one line.
         */
        private List<Node> flowMates(Node p, Node node) {
            List<Node> kids = p.kids;
            int at = kids.indexOf(node), from = at, to = at;
            while (from > 0 && !kids.get(from - 1).block) from--;
            while (to < kids.size() - 1 && !kids.get(to + 1).block) to++;
            for (int i = from; i < to; i++) {
                Node a = kids.get(i), b = kids.get(i + 1);
                if (Math.min(a.bottom, b.bottom) - Math.max(a.top, b.top) >= lineOverlap) {
                    return kids.subList(from, to + 1);
                }
            }
            return Collections.singletonList(node);
        }

        /**
         * Apps: a paragraph is one text view, so only labels placed side by side
         * on a line are joined (a row of buttons, a name and its value). A tall
         * neighbour that merely runs alongside does not count.
         */
        private static List<Node> rowMates(Node p, Node node) {
            ArrayList<Node> out = new ArrayList<>();
            for (Node c : p.kids) {
                int overlap = Math.min(c.bottom, node.bottom) - Math.max(c.top, node.top);
                int taller = Math.max(c.bottom - c.top, node.bottom - node.top);
                if (c == node || (overlap > 0 && 2 * overlap >= taller)) out.add(c);
            }
            return out;
        }

        /** Text of the innermost text pieces under a node, in reading order, and the box around them. */
        private void join(Node n, StringBuilder sb, Rect all, List<Node> parts) {
            if (n.kids != null) {
                for (Node k : n.kids) join(k, sb, all, parts);
                return;
            }
            if (n.used) return;
            n.used = true;
            String t = n.text;
            if (t.isEmpty() || t.matches("\\s*\\[\\d+\\]\\s*")) return;  // skip citation marks
            // Web runs carry their own spaces; separate cells/blocks that do not.
            if (sb.length() > 0 && !Character.isWhitespace(sb.charAt(sb.length() - 1))
                    && !Character.isWhitespace(t.charAt(0)) && ".,;:!?)]".indexOf(t.charAt(0)) < 0) {
                sb.append(' ');
            }
            sb.append(t);
            parts.add(n);
            if (!n.label) joinedLabel = false;
            if (n.visible) all.union(n.r);
        }

        /**
         * A text view holding several lines, like a bullet list: apps wrap long
         * lines softly, so every hard line break starts a new paragraph or bullet.
         */
        private void addLines(Node n, Win win) {
            String text = n.text;
            int len = text.length();
            RectF[] boxes = charBoxes(n.info, 0, len);
            if (boxes == null) Log.d(TAG, "line positions estimated");
            for (int start = 0, end; start < len; start = end + 1) {
                end = text.indexOf('\n', start);
                if (end < 0) end = len;
                String line = clean(text.substring(start, end));
                if (line.isEmpty()) continue;
                Rect r = new Rect(n.r);
                if (boxes != null) {
                    if (!fitLines(boxes, start, end, r)) continue;    // scrolled out of view
                } else {
                    // No per-character positions: share the box out by text length.
                    r.top = n.r.top + (int) ((long) n.r.height() * start / len);
                    r.bottom = n.r.top + (int) ((long) n.r.height() * end / len);
                }
                add(win, line, r, n.label, Collections.singletonList(n), start, end);
            }
        }

        /** Shrink a box, top and bottom, to the characters from start to end. False when none is drawn. */
        private static boolean fitLines(RectF[] boxes, int start, int end, Rect r) {
            float t = Float.MAX_VALUE, b = -Float.MAX_VALUE;
            for (int i = start; i < end; i++) {
                if (boxes[i] == null) continue;
                t = Math.min(t, boxes[i].top);
                b = Math.max(b, boxes[i].bottom);
            }
            if (t >= b) return false;
            r.top = Math.max(r.top, (int) Math.floor(t));
            r.bottom = Math.min(r.bottom, (int) Math.ceil(b));
            return r.top < r.bottom;
        }

        private static void add(Win win, String text, Rect r, boolean label, List<Node> parts, int from, int to) {
            if (text.isEmpty() || r.isEmpty() || parts.isEmpty()) return;
            Rect shown = new Rect(r);
            if (!shown.intersect(win.bounds)) return;
            win.blocks.add(new Block(text, shown, label, parts, from, to));
        }

        private static final String CHAR_BOXES = AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_KEY;

        /** Where the characters from start to end are drawn, as the app reports it. Null when it does not say. */
        private static RectF[] charBoxes(AccessibilityNodeInfo n, int start, int end) {
            List<String> avail = n.getAvailableExtraData();
            if (avail == null || !avail.contains(CHAR_BOXES) || end - start > 20000) return null;
            RectF[] out = new RectF[end - start];
            boolean any = false;
            final int step = 500;
            for (int from = start; from < end; from += step) {
                Bundle args = new Bundle();
                args.putInt(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_ARG_START_INDEX, from);
                args.putInt(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_ARG_LENGTH,
                        Math.min(step, end - from));
                if (!n.refreshWithExtraData(CHAR_BOXES, args)) return null;
                Parcelable[] boxes = n.getExtras().getParcelableArray(CHAR_BOXES);
                if (boxes == null) return null;
                for (int i = 0; i < boxes.length && from + i < end; i++) {
                    if (boxes[i] instanceof RectF && !((RectF) boxes[i]).isEmpty()) {
                        out[from - start + i] = (RectF) boxes[i];
                        any = true;
                    }
                }
            }
            return any ? out : null;
        }

        /** A node's text, or else its description. */
        private static String textOf(AccessibilityNodeInfo i) {
            CharSequence t = i.getText();
            if (t == null || t.length() == 0) t = i.getContentDescription();
            return t == null ? "" : t.toString();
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
