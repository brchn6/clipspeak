package com.clipspeak;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.provider.Settings;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.util.Locale;

/**
 * ClipSpeak settings: reading speed and whether the background reader is on.
 * The bubble and the voice live in ReadService, so closing this screen
 * changes nothing.
 */
public class MainActivity extends Activity {

    private static final float MIN_RATE = 0.5f;
    private static final float MAX_RATE = 3.0f;
    private static final float STEP = 0.05f;

    private static final String SAMPLE =
            "This is ClipSpeak reading at the speed you picked. "
                    + "Tap the bubble, then tap a paragraph to hear it.";

    @Override
    protected void onResume() {
        super.onResume();
        setContentView(buildUi());
    }

    private LinearLayout buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(24), dp(32), dp(24), dp(24));

        TextView title = new TextView(this);
        title.setText("ClipSpeak");
        title.setTextSize(24);
        root.addView(title);

        boolean on = ReadService.instance != null;
        TextView status = new TextView(this);
        status.setText(on ? "● Reader is ON" : "● Reader is OFF");
        status.setTextColor(on ? 0xFF2E7D32 : 0xFFC62828);
        status.setTextSize(16);
        status.setPadding(0, dp(12), 0, dp(4));
        root.addView(status);

        if (!on) {
            Button enable = new Button(this);
            enable.setText("Turn on the reader");
            enable.setOnClickListener(v -> {
                Toast.makeText(this, "Open \"Installed apps\" -> ClipSpeak -> On",
                        Toast.LENGTH_LONG).show();
                startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
            });
            root.addView(enable);
        }

        // ---- speed
        TextView speedLabel = new TextView(this);
        speedLabel.setTextSize(18);
        speedLabel.setPadding(0, dp(24), 0, dp(4));
        root.addView(speedLabel);

        SeekBar speed = new SeekBar(this);
        int steps = Math.round((MAX_RATE - MIN_RATE) / STEP);
        speed.setMax(steps);
        float rate = ReadService.savedRate(this);
        speed.setProgress(Math.round((rate - MIN_RATE) / STEP));
        speedLabel.setText(label(rate));
        speed.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean user) {
                float r = MIN_RATE + p * STEP;
                speedLabel.setText(label(r));
                getSharedPreferences(ReadService.PREFS, MODE_PRIVATE).edit()
                        .putFloat(ReadService.PREF_RATE, r).apply();
            }
            @Override public void onStartTrackingTouch(SeekBar s) { }
            @Override public void onStopTrackingTouch(SeekBar s) { }
        });
        root.addView(speed);

        Button test = new Button(this);
        test.setText("Test this speed");
        test.setOnClickListener(v -> {
            if (ReadService.instance == null) {
                Toast.makeText(this, "Turn on the reader first", Toast.LENGTH_SHORT).show();
            } else {
                ReadService.instance.speak(SAMPLE);
            }
        });
        root.addView(test);

        // ---- how to use
        TextView how = new TextView(this);
        how.setText("How to use\n\n"
                + "• Tap the 🔊 bubble: it turns orange.\n"
                + "• Tap any paragraph on screen: it is read aloud, then stops.\n"
                + "• Tap the bubble while it is green to stop reading.\n"
                + "• Long-press the bubble to read what you copied.\n"
                + "• Drag the bubble to move it.\n\n"
                + "Speed changes apply from the next paragraph.");
        how.setTextSize(14);
        how.setPadding(0, dp(24), 0, 0);
        root.addView(how);
        return root;
    }

    private static String label(float r) {
        return String.format(Locale.US, "Reading speed: %.2fx", r);
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
