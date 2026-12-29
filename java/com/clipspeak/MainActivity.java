package com.clipspeak;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.MediaStore;
import android.provider.Settings;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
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
    private static final int REQ_PICTURE = 7;
    private static final int PHOTO_PX = 256;

    private static final String SAMPLE =
            "This is ClipSpeak reading at the speed you picked. "
                    + "Tap the bubble, then press a paragraph to hear it.";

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

        if (on) {
            boolean hidden = ReadService.instance.isHidden();
            Button toggle = new Button(this);
            toggle.setText(hidden ? "Show the paperclip" : "Hide the paperclip");
            toggle.setOnClickListener(v -> {
                ReadService s = ReadService.instance;
                if (s == null) return;
                if (s.isHidden()) s.showBubbleAgain();
                else s.hideBubble();
                setContentView(buildUi());
            });
            root.addView(toggle);
            TextView tip = new TextView(this);
            tip.setText("Quick ways: drag the paperclip onto the ✕ at the bottom to hide it. "
                    + "Add the ClipSpeak tile to your swipe-down Quick Settings panel "
                    + "(pencil icon) to show or hide it with one tap.");
            tip.setTextSize(13);
            tip.setPadding(0, dp(4), 0, dp(8));
            root.addView(tip);
            Button off = new Button(this);
            off.setText("Turn off completely");
            off.setOnClickListener(v -> {
                if (ReadService.instance != null) ReadService.instance.turnOff();
                // The service stops a moment later; then show the OFF state.
                root.postDelayed(() -> setContentView(buildUi()), 400);
            });
            root.addView(off);
        } else {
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

        Button copied = new Button(this);
        copied.setText("Read what I copied");
        copied.setOnClickListener(v -> {
            // ReaderActivity reads the clipboard (needs focus on Android 10+) and speaks it.
            startActivity(new Intent(this, ReaderActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION));
        });
        root.addView(copied);

        // ---- bubble look
        TextView lookLabel = new TextView(this);
        boolean photo = ReadService.LOOK_PHOTO.equals(prefs().getString(
                ReadService.PREF_LOOK, ReadService.LOOK_CLIP));
        lookLabel.setText("Bubble look: " + (photo ? "my picture" : "paperclip"));
        lookLabel.setTextSize(18);
        lookLabel.setPadding(0, dp(24), 0, dp(4));
        root.addView(lookLabel);

        LinearLayout lookRow = new LinearLayout(this);
        lookRow.setOrientation(LinearLayout.HORIZONTAL);
        Button clipBtn = new Button(this);
        clipBtn.setText("Paperclip");
        clipBtn.setOnClickListener(v -> setLook(ReadService.LOOK_CLIP));
        Button photoBtn = new Button(this);
        photoBtn.setText("My picture…");
        photoBtn.setOnClickListener(v -> pickPicture());
        lookRow.addView(clipBtn);
        lookRow.addView(photoBtn);
        root.addView(lookRow);

        // ---- how to use
        TextView how = new TextView(this);
        how.setText("How to use\n\n"
                + "• Tap the paperclip bubble: it turns orange.\n"
                + "• Press a paragraph on screen: it lights up, showing what will be read.\n"
                + "• Slide your finger to light up more paragraphs.\n"
                + "• Lift your finger: the lit text is read aloud, then it stops.\n"
                + "• Changed your mind? Slide back onto the bubble (red ✕) and lift.\n"
                + "• The paragraph being read stays lit, and music is turned down meanwhile.\n"
                + "• Tap the bubble while it is green to stop reading.\n"
                + "• Long-press the bubble to open this app.\n"
                + "• Drag the bubble to move it.\n\n"
                + "Speed changes apply from the next paragraph.");
        how.setTextSize(14);
        how.setPadding(0, dp(24), 0, 0);
        root.addView(how);
        return root;
    }

    // ------------------------------------------------------------ bubble look

    private SharedPreferences prefs() {
        return getSharedPreferences(ReadService.PREFS, MODE_PRIVATE);
    }

    private void setLook(String look) {
        prefs().edit().putString(ReadService.PREF_LOOK, look).apply();
        if (ReadService.instance != null) ReadService.instance.refreshLook();
        setContentView(buildUi());
    }

    /** Android's own picker: no storage permission needed. */
    private void pickPicture() {
        Intent i = Build.VERSION.SDK_INT >= 33
                ? new Intent(MediaStore.ACTION_PICK_IMAGES)
                : new Intent(Intent.ACTION_GET_CONTENT).setType("image/*");
        startActivityForResult(i, REQ_PICTURE);
    }

    @Override
    protected void onActivityResult(int req, int result, Intent data) {
        super.onActivityResult(req, result, data);
        if (req != REQ_PICTURE || result != RESULT_OK || data == null || data.getData() == null) return;
        try {
            savePicture(data.getData());
            setLook(ReadService.LOOK_PHOTO);
        } catch (Exception e) {
            Toast.makeText(this, "Could not use that picture", Toast.LENGTH_SHORT).show();
        }
    }

    /** Crop the picture to a square, shrink it and keep a private copy. */
    private void savePicture(Uri uri) throws Exception {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            BitmapFactory.decodeStream(in, null, o);
        }
        int sample = 1;
        while (Math.min(o.outWidth, o.outHeight) / (sample * 2) >= PHOTO_PX) sample *= 2;
        o = new BitmapFactory.Options();
        o.inSampleSize = sample;
        Bitmap b;
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            b = BitmapFactory.decodeStream(in, null, o);
        }
        if (b == null) throw new IllegalArgumentException("not an image");
        int side = Math.min(b.getWidth(), b.getHeight());
        Bitmap square = Bitmap.createBitmap(b, (b.getWidth() - side) / 2, (b.getHeight() - side) / 2, side, side);
        Bitmap small = Bitmap.createScaledBitmap(square, PHOTO_PX, PHOTO_PX, true);
        try (FileOutputStream out = new FileOutputStream(new File(getFilesDir(), ReadService.PHOTO_FILE))) {
            small.compress(Bitmap.CompressFormat.PNG, 100, out);
        }
    }

    private static String label(float r) {
        return String.format(Locale.US, "Reading speed: %.2fx", r);
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
