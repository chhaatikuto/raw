package com.example.rawcam;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.drawable.GradientDrawable;
import android.view.View;

/** RawCam's own look: flat black panels, line icons and a morphing shutter. */
final class Style {
    static final int ACCENT = 0xffffd60a;

    /** Flat fill: cheap to draw and black pixels stay off on OLED screens. */
    void panel(View view, float radius, boolean selected) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(selected ? ACCENT : 0xff161616);
        shape.setCornerRadius(radius);
        view.setBackground(shape);
    }

    static final int FLASH = 0, MORE = 1, FLIP = 2;

    /** A small line icon in a dark circle. */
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
