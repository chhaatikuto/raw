package com.example.rawcam;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.view.View;

import java.util.ArrayList;
import java.util.List;

/** RawCam's own look: frosted panels, line icons and a morphing shutter. */
final class Style {
    static final int ACCENT = 0xffffd60a;

    private Bitmap backdrop;
    private View preview;
    private final List<View> panels = new ArrayList<>();

    void update(Bitmap blurred, View previewView) {
        backdrop = blurred;
        preview = previewView;
        for (View v : panels) if (v.isShown()) v.invalidate();
    }

    void frost(View view, float radius, boolean selected) {
        view.setBackground(new Glass(view, radius, selected));
        if (!panels.contains(view)) panels.add(view);
    }

    void forget(View view) {
        panels.remove(view);
    }

    private final class Glass extends Drawable {
        private final View host;
        private final float radius;
        private final boolean selected;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private final RectF box = new RectF();

        Glass(View host, float radius, boolean selected) {
            this.host = host;
            this.radius = radius;
            this.selected = selected;
        }

        @Override
        public void draw(Canvas canvas) {
            box.set(getBounds());
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(0xff000000);
            if (backdrop != null && preview != null) {
                // Show the part of the blurred picture that lies behind this panel.
                int[] at = new int[2], pv = new int[2];
                host.getLocationInWindow(at);
                preview.getLocationInWindow(pv);
                float cx = at[0] + host.getWidth() / 2f, cy = at[1] + host.getHeight() / 2f;
                boolean over = cx > pv[0] && cx < pv[0] + preview.getWidth()
                        && cy > pv[1] && cy < pv[1] + preview.getHeight();
                View area = over ? preview : host.getRootView();
                float left = over ? pv[0] : 0, top = over ? pv[1] : 0;
                BitmapShader shader = new BitmapShader(backdrop, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
                Matrix m = new Matrix();
                m.setScale((float) area.getWidth() / backdrop.getWidth(),
                        (float) area.getHeight() / backdrop.getHeight());
                m.postTranslate(left - at[0], top - at[1]);
                shader.setLocalMatrix(m);
                paint.setShader(shader);
            }
            canvas.drawRoundRect(box, radius, radius, paint);
            paint.setShader(null);
            paint.setColor(selected ? 0xe6ffd60a : 0x59202024);
            canvas.drawRoundRect(box, radius, radius, paint);
            // Bright upper rim, like light on the edge of glass.
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(2.5f);
            paint.setShader(new LinearGradient(0, box.top, 0, box.bottom, 0x90ffffff, 0x14ffffff,
                    Shader.TileMode.CLAMP));
            box.inset(1.5f, 1.5f);
            canvas.drawRoundRect(box, radius, radius, paint);
            paint.setShader(null);
        }

        @Override public void setAlpha(int alpha) { }
        @Override public void setColorFilter(ColorFilter filter) { }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }

    static final int FLASH = 0, MORE = 1, FLIP = 2;

    /** A small line icon in a frosted circle. */
    static final class Icon extends View {
        private final int kind;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private boolean on;
        private String badge = "";

        Icon(Context context, int kind) {
            super(context);
            this.kind = kind;
        }

        void set(boolean active, String label) {
            on = active;
            badge = label;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float s = Math.min(getWidth(), getHeight()) / 44f;
            canvas.translate(getWidth() / 2f - 22 * s, getHeight() / 2f - 22 * s);
            canvas.scale(s, s);
            paint.setColor(on ? ACCENT : 0xffffffff);
            paint.setStrokeWidth(2);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStyle(Paint.Style.STROKE);
            if (kind == FLASH) {
                Path bolt = new Path();
                bolt.moveTo(24, 11);
                bolt.lineTo(15, 24);
                bolt.lineTo(21, 24);
                bolt.lineTo(20, 33);
                bolt.lineTo(29, 20);
                bolt.lineTo(23, 20);
                bolt.close();
                paint.setStyle(on ? Paint.Style.FILL_AND_STROKE : Paint.Style.STROKE);
                canvas.drawPath(bolt, paint);
                paint.setStyle(Paint.Style.FILL);
                paint.setTextSize(9);
                canvas.drawText(badge, 28, 34, paint);
            } else if (kind == MORE) {
                paint.setStyle(Paint.Style.FILL);
                for (int x = 14; x <= 30; x += 8) canvas.drawCircle(x, 22, 2.4f, paint);
            } else {
                RectF ring = new RectF(13, 13, 31, 31);
                canvas.drawArc(ring, 200, 130, false, paint);
                canvas.drawArc(ring, 20, 130, false, paint);
                canvas.drawLine(30, 18, 30, 13, paint);
                canvas.drawLine(30, 18, 25, 18, paint);
                canvas.drawLine(14, 26, 14, 31, paint);
                canvas.drawLine(14, 26, 19, 26, paint);
            }
        }
    }

    /** White for photo, red for video; the red disc turns into a square while recording. */
    static final class Shutter extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private boolean video;
        private float morph;
        private ValueAnimator animator;

        Shutter(Context context) {
            super(context);
        }

        void set(boolean isVideo, boolean recording) {
            video = isVideo;
            if (animator != null) animator.cancel();
            animator = ValueAnimator.ofFloat(morph, recording ? 1 : 0);
            animator.setDuration(220);
            animator.addUpdateListener(a -> {
                morph = (float) a.getAnimatedValue();
                invalidate();
            });
            animator.start();
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float c = getWidth() / 2f, outer = c * 0.94f;
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(c * 0.09f);
            paint.setColor(0xffffffff);
            canvas.drawCircle(c, c, outer, paint);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(video ? 0xffff453a : 0xffffffff);
            float half = outer * (0.83f - 0.43f * morph);
            float corner = half * (1 - 0.72f * morph);
            canvas.drawRoundRect(c - half, c - half, c + half, c + half, corner, corner, paint);
        }
    }
}
