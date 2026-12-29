package com.clipspeak;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.os.SystemClock;
import android.view.View;

/**
 * The floating bubble: an original paperclip character, or the user's own
 * picture in a ring. The colour shows the state: blue waiting, orange ready
 * to read, green reading, red with a cross when lifting the finger cancels.
 *
 * Drawn in a 100x100 box scaled to the view. Animates only while ready or
 * reading; when waiting it redraws just for an occasional blink.
 */
public class MascotView extends View {

    static final int IDLE = 0, ARMED = 1, SPEAKING = 2, CANCEL = 3;

    private static final int[] STATE_COLOR = {0xFF1E88E5, 0xFFFB8C00, 0xFF43A047, 0xFFD32F2F};
    private static final int INK = 0xFF1E2A35;

    private int state = IDLE;
    private long stateStart = SystemClock.uptimeMillis();
    private long nextBlink = stateStart + 2500;
    private long blinkEnd;
    private Bitmap photo;

    private final Paint disc = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint wire = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ink = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint shine = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint img = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Path clip = new Path();
    private final Path photoMask = new Path();
    private final RectF r = new RectF();

    public MascotView(Context c) {
        super(c);
        wire.setStyle(Paint.Style.STROKE);
        wire.setStrokeWidth(5.5f);
        wire.setStrokeCap(Paint.Cap.ROUND);
        wire.setStrokeJoin(Paint.Join.ROUND);
        wire.setColor(0xFFF5F7FA);
        ink.setColor(INK);
        line.setStyle(Paint.Style.STROKE);
        line.setStrokeCap(Paint.Cap.ROUND);
        shine.setColor(0xFFFFFFFF);

        // A paperclip standing upright: four legs joined by three U-turns.
        clip.moveTo(44, 50);
        clip.lineTo(44, 72);
        clip.arcTo(new RectF(44, 65, 58, 79), 180, -180);   // small bottom turn
        clip.lineTo(58, 26);
        clip.arcTo(new RectF(32, 13, 58, 39), 0, -180);     // top turn
        clip.lineTo(32, 76);
        clip.arcTo(new RectF(32, 58, 68, 94), 180, -180);   // big bottom turn
        clip.lineTo(68, 32);

        photoMask.addCircle(50, 50, 44, Path.Direction.CW);
    }

    void setState(int s) {
        if (s == state) return;
        state = s;
        stateStart = SystemClock.uptimeMillis();
        invalidate();
    }

    void setPhoto(Bitmap b) {
        photo = b;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas c) {
        long t = SystemClock.uptimeMillis();
        float s = getWidth() / 100f;
        c.save();
        c.scale(s, s);
        if (state == CANCEL) drawCancel(c);
        else if (photo != null) drawPhoto(c, t);
        else drawClip(c, t);
        c.restore();
        scheduleNext(t);
    }

    private void scheduleNext(long t) {
        if (state == CANCEL) return;              // a still picture
        if (state != IDLE) {
            postInvalidateOnAnimation();
            return;
        }
        if (t >= nextBlink) {
            blinkEnd = nextBlink + 160;
            nextBlink = t + 3500 + (long) (Math.random() * 2500);
        }
        if (t < blinkEnd) postInvalidateOnAnimation();
        else postInvalidateDelayed(Math.max(16, Math.min(nextBlink, blinkEnd + 16) - t));
    }

    private boolean blinking(long t) {
        return t < blinkEnd && t >= blinkEnd - 160;
    }

    // ---------------------------------------------------------------- paperclip

    private void drawClip(Canvas c, long t) {
        disc.setColor(STATE_COLOR[state]);
        c.drawCircle(50, 50, 48, disc);

        float rot = 0, dy = 0;
        if (state == ARMED) {
            float in = Math.min(1f, (t - stateStart) / 220f);
            rot = -14f * in + 2.5f * (float) Math.sin(t / 110.0);   // leans toward the page
        } else if (state == SPEAKING) {
            dy = -2.5f * (float) Math.abs(Math.sin(t / 170.0));    // bounces while talking
            rot = 3f * (float) Math.sin(t / 320.0);
        }

        c.save();
        c.translate(0, dy - 4);   // lift the clip off the circle's bottom edge
        c.rotate(rot, 50, 92);
        c.drawPath(clip, wire);

        // Eyes sit inside the top loop.
        boolean blink = state == IDLE && blinking(t);
        float ry = blink ? 0.7f : (state == ARMED ? 6.4f : 5.4f);
        float rx = state == ARMED ? 4.6f : 4.1f;
        float lookX = state == ARMED ? -1.2f : 0f, lookY = state == ARMED ? 1.2f : 0f;
        for (float ex : new float[]{40f, 50f}) {
            r.set(ex - rx + lookX, 28 - ry + lookY, ex + rx + lookX, 28 + ry + lookY);
            c.drawOval(r, ink);
            if (!blink) c.drawCircle(ex + lookX + 1.3f, 26f + lookY - (ry - 5.4f), 1.4f, shine);
        }

        // Mouth.
        line.setColor(INK);
        line.setStrokeWidth(2f);
        if (state == IDLE) {
            r.set(42, 36, 48, 42);
            c.drawArc(r, 20, 140, false, line);
        } else if (state == ARMED) {
            c.drawCircle(45, 41, 1.8f, ink);
        } else {
            float open = 1f + 2.4f * (float) Math.abs(Math.sin(t / 85.0));
            r.set(42, 41 - open, 48, 41 + open);
            c.drawOval(r, ink);
        }
        c.restore();

        if (state == SPEAKING) drawWaves(c, t, 80);
    }

    private void drawCancel(Canvas c) {
        disc.setColor(STATE_COLOR[CANCEL]);
        c.drawCircle(50, 50, 48, disc);
        line.setColor(0xFFFFFFFF);
        line.setStrokeWidth(8f);
        c.drawLine(33, 33, 67, 67, line);
        c.drawLine(67, 33, 33, 67, line);
    }

    private void drawWaves(Canvas c, long t, float x) {
        line.setColor(0xFFFFFFFF);
        line.setStrokeWidth(2.6f);
        for (int i = 0; i < 2; i++) {
            double phase = (t / 1000.0 + i * 0.25) * Math.PI * 2;
            line.setAlpha((int) (60 + 195 * (0.5 + 0.5 * Math.sin(phase))));
            float w = 5 + i * 5;
            r.set(x + i * 5 - w, 50 - 7 - i * 6, x + i * 5 + w, 50 + 7 + i * 6);
            c.drawArc(r, -60, 120, false, line);
        }
        line.setAlpha(255);
    }

    // -------------------------------------------------------------------- photo

    private void drawPhoto(Canvas c, long t) {
        float scale = 1f, rot = 0f;
        if (state == ARMED) rot = 6f * (float) Math.sin(t / 110.0);
        else if (state == SPEAKING) scale = 1f + 0.05f * (float) Math.abs(Math.sin(t / 170.0));

        c.save();
        c.rotate(rot, 50, 50);
        c.scale(scale, scale, 50, 50);
        c.save();
        c.clipPath(photoMask);
        r.set(6, 6, 94, 94);
        c.drawBitmap(photo, null, r, img);
        c.restore();
        line.setColor(STATE_COLOR[state]);
        line.setStrokeWidth(6f);
        c.drawCircle(50, 50, 45, line);
        c.restore();
    }
}
