package com.clipspeak;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.Bundle;
import android.speech.tts.TextToSpeech;
import android.widget.Toast;

/**
 * Grabs focus for a moment (required to read the clipboard on Android 10+),
 * speaks the clipboard text with the shared TTS engine, then closes itself.
 */
public class ReaderActivity extends Activity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // Wait briefly so this activity actually owns window focus before
        // touching the clipboard.
        getWindow().getDecorView().postDelayed(this::readAndFinish, 120);
    }

    private void readAndFinish() {
        String text = readClipboard();
        if (text.isEmpty()) {
            Toast.makeText(this, "Clipboard is empty - select text and tap Copy first",
                    Toast.LENGTH_LONG).show();
        } else if (MainActivity.tts != null && MainActivity.ttsReady) {
            MainActivity.tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "clipspeak");
        } else {
            Toast.makeText(this, "Voice engine is not ready", Toast.LENGTH_SHORT).show();
        }
        finish();
    }

    private String readClipboard() {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm == null || !cm.hasPrimaryClip()) {
            return "";
        }
        ClipData cd = cm.getPrimaryClip();
        if (cd == null || cd.getItemCount() == 0) {
            return "";
        }
        CharSequence cs = cd.getItemAt(0).coerceToText(this);
        return cs == null ? "" : cs.toString().trim();
    }
}
