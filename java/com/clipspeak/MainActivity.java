package com.clipspeak;

import android.app.Activity;
import android.content.Intent;
import android.content.Context;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.speech.tts.TextToSpeech;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.Locale;

/**
 * ClipSpeak: a floating bubble that reads the clipboard aloud.
 *
 * Flow: select text in any app (e.g. Brave reading mode) -> tap Copy ->
 * tap the floating bubble -> the default TTS engine reads it aloud.
 * Tap the bubble again to stop.
 *
 * No accessibility service, no intrusive permissions: only the overlay
 * permission (one-time grant) is needed.
 */
public class MainActivity extends Activity {

    private static final int REQ_OVERLAY = 1001;

    /** Shared TTS engine instance, used by both activities. */
    static TextToSpeech tts;
    static boolean ttsReady = false;

    private WindowManager wm;
    private TextView bubble;
    private WindowManager.LayoutParams bubbleParams;
    private boolean bubbleShown = false;

    private float touchStartRawX, touchStartRawY;
    private int startX, startY;
    private boolean dragged;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);

        if (tts == null) {
            tts = new TextToSpeech(this, status -> {
                if (status == TextToSpeech.SUCCESS) {
                    int r = tts.setLanguage(Locale.getDefault());
                    ttsReady = (r != TextToSpeech.LANG_MISSING_DATA
                            && r != TextToSpeech.LANG_NOT_SUPPORTED);
                }
            });
        }

        setContentView(buildUi());
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Rebuild the button state after returning from the permission screen.
        setContentView(buildUi());
        if (Settings.canDrawOverlays(this) && !bubbleShown) {
            showBubble();
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (bubbleShown) {
            try {
                wm.removeView(bubble);
            } catch (Exception ignored) {
            }
            bubbleShown = false;
        }
        if (tts != null) {
            tts.shutdown();
            tts = null;
            ttsReady = false;
        }
    }

    private View buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(24), dp(24), dp(24), dp(24));

        TextView title = new TextView(this);
        title.setText("ClipSpeak");
        title.setTextSize(22);

        TextView desc = new TextView(this);
        desc.setText("1. Select text (e.g. in Brave reading mode)\n"
                + "2. Tap Copy\n"
                + "3. Tap the floating \uD83D\uDD0A bubble to hear it read aloud\n"
                + "4. Tap the bubble again to stop\n\n"
                + "The bubble floats over every app. Drag it to move it.");
        desc.setTextSize(14);
        desc.setPadding(0, dp(12), 0, dp(16));

        Button action = new Button(this);
        if (Settings.canDrawOverlays(this)) {
            action.setText("Start floating button");
            action.setOnClickListener(v -> showBubble());
        } else {
            action.setText("Grant overlay permission");
            action.setOnClickListener(v -> {
                Intent i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + getPackageName()));
                startActivityForResult(i, REQ_OVERLAY);
            });
        }

        root.addView(title);
        root.addView(desc);
        root.addView(action);
        return root;
    }

    private void showBubble() {
        if (bubbleShown || !Settings.canDrawOverlays(this)) {
            return;
        }

        bubble = new TextView(this);
        bubble.setText("\uD83D\uDD0A");
        bubble.setTextSize(20);
        bubble.setTextColor(0xFFFFFFFF);
        bubble.setGravity(Gravity.CENTER);

        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(0xFF1E88E5);
        bubble.setBackground(bg);

        int size = dp(56);
        bubbleParams = new WindowManager.LayoutParams(
                size, size,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT);
        bubbleParams.gravity = Gravity.TOP | Gravity.END;
        bubbleParams.x = dp(12);
        bubbleParams.y = dp(140);

        bubble.setOnTouchListener((v, ev) -> {
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    dragged = false;
                    touchStartRawX = ev.getRawX();
                    touchStartRawY = ev.getRawY();
                    startX = bubbleParams.x;
                    startY = bubbleParams.y;
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (Math.abs(ev.getRawX() - touchStartRawX) > dp(8)
                            || Math.abs(ev.getRawY() - touchStartRawY) > dp(8)) {
                        dragged = true;
                        bubbleParams.x = startX + (int) (ev.getRawX() - touchStartRawX);
                        bubbleParams.y = startY + (int) (ev.getRawY() - touchStartRawY);
                        wm.updateViewLayout(bubble, bubbleParams);
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                    if (!dragged) {
                        onBubbleTap();
                    }
                    return true;
            }
            return false;
        });

        wm.addView(bubble, bubbleParams);
        bubbleShown = true;
        Toast.makeText(this, "Bubble is up. Select text, Copy, then tap it.", Toast.LENGTH_LONG).show();
    }

    private void onBubbleTap() {
        if (tts != null && tts.isSpeaking()) {
            tts.stop();
            return;
        }
        if (!ttsReady) {
            Toast.makeText(this, "Voice engine is still loading, try again", Toast.LENGTH_SHORT).show();
            return;
        }
        // ReaderActivity briefly takes focus (required to read the clipboard on
        // Android 10+), reads it aloud, and closes itself.
        startActivity(new Intent(this, ReaderActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION));
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
