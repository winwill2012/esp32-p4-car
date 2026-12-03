package io.welinklab.p4car;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.view.MotionEvent;
import android.view.View;
import android.view.animation.DecelerateInterpolator;

import java.util.function.IntConsumer;

final class JoystickView extends View {
    private static final int HEARTBEAT_MS = 75;
    private static final float DEAD_ZONE = .045f;
    private static final float TRACK_ASPECT = 1.65f;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF trackBounds = new RectF();
    private final Path chevron = new Path();
    private final boolean vertical;
    private final int accent;
    private final IntConsumer change;
    private final Runnable pulse = this::sendPulse;
    private int pointer = MotionEvent.INVALID_POINTER_ID;
    private float displacement;
    private int position;
    private boolean translucent;
    private float axisRadius, crossRadius, knobRadius, travel;
    private RadialGradient thumbShade, idleThumbShade, disabledThumbShade;
    private ValueAnimator recenter;
    private float releaseGlow;

    JoystickView(Context context, boolean vertical, String description, IntConsumer change) {
        super(context);
        this.vertical = vertical;
        this.change = change;
        accent = vertical ? 0xfff5bb70 : 0xff82efe3;
        setContentDescription(description);
        setClickable(true);
    }

    void setTranslucent(boolean next) {
        translucent = next;
        invalidate();
    }

    @Override protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        super.onSizeChanged(width, height, oldWidth, oldHeight);
        float axis = vertical ? height : width;
        float cross = vertical ? width : height;
        axisRadius = Math.max(0, Math.min(axis / 2f - 2f, (cross / 2f - 2f) * TRACK_ASPECT));
        crossRadius = axisRadius / TRACK_ASPECT;
        knobRadius = crossRadius * .41f;
        travel = axisRadius - knobRadius - crossRadius * .10f;
        if (knobRadius > 0) {
            thumbShade = new RadialGradient(-knobRadius * .25f, -knobRadius * .28f, knobRadius * 1.6f,
                    new int[] {tint(155), 0xb5224447, 0xdb0c1c23}, null, Shader.TileMode.CLAMP);
            idleThumbShade = new RadialGradient(-knobRadius * .30f, -knobRadius * .37f, knobRadius * 1.4f,
                    0xffa9dfca, 0xff4e8672, Shader.TileMode.CLAMP);
            disabledThumbShade = new RadialGradient(-knobRadius * .30f, -knobRadius * .37f, knobRadius * 1.4f,
                    0xfff1f5f3, 0xffc4d4ce, Shader.TileMode.CLAMP);
        }
        if (pointer != MotionEvent.INVALID_POINTER_ID) release();
        if (recenter != null) recenter.cancel();
        displacement = 0;
        releaseGlow = 0;
    }

    @Override protected void onDraw(Canvas canvas) {
        if (travel <= 0) return;
        canvas.save();
        canvas.translate(getWidth() / 2f, getHeight() / 2f);
        if (vertical) canvas.rotate(-90f);
        float thumb = displacement * travel;
        float glow = isPressed() ? .4f + Math.abs(displacement) * .6f : releaseGlow;
        drawTrack(canvas, thumb, glow);
        canvas.translate(thumb, 0);
        drawThumb(canvas, glow);
        canvas.restore();
    }

    private void drawTrack(Canvas canvas, float thumb, float glow) {
        boolean enabled = isEnabled();
        float radius = crossRadius;
        float halfHeight = radius * .62f;
        float corner = radius * .29f;
        trackBounds.set(-axisRadius, -halfHeight, axisRadius, halfHeight);

        paint.setStyle(Paint.Style.FILL);
        paint.setColor(translucent ? 0x41101c23 : enabled ? 0xff19352f : 0xffdfe9e4);
        canvas.drawRoundRect(trackBounds, corner, corner, paint);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(Math.max(1f, radius * .032f));
        paint.setColor(translucent ? tint(enabled ? 105 : 50) : enabled ? 0xff527269 : 0xffadbfba);
        canvas.drawRoundRect(trackBounds, corner, corner, paint);

        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeWidth(radius * .095f);
        paint.setColor(translucent ? 0x904e6c71 : enabled ? 0xff567971 : 0xffa9bdb7);
        canvas.drawLine(-travel, 0, travel, 0, paint);

        paint.setStrokeWidth(radius * .031f);
        paint.setColor(translucent ? tint(enabled ? 116 : 52) : enabled ? 0xff8bb0a7 : 0xff8fa8a0);
        for (int step = -2; step <= 2; step++) {
            float marker = travel * step / 3f;
            float markerHalfHeight = radius * (step == 0 ? .27f : .16f);
            canvas.drawLine(marker, -markerHalfHeight, marker, markerHalfHeight, paint);
        }

        if (glow > 0f && enabled) {
            paint.setColor(tint(translucent ? (int) (75 + 155 * glow) : 228));
            paint.setStrokeWidth(radius * .10f);
            canvas.drawLine(0, 0, thumb, 0, paint);
        }
        for (int side = -1; side <= 1; side += 2) {
            float tip = (axisRadius - radius * .17f) * side;
            float back = tip - radius * .14f * side;
            chevron.rewind();
            chevron.moveTo(back, -radius * .108f);
            chevron.lineTo(tip, 0);
            chevron.lineTo(back, radius * .108f);
            paint.setStrokeWidth(radius * .048f);
            paint.setColor(tint(enabled && displacement * side > DEAD_ZONE ? 235 : enabled ? 149 : 70));
            canvas.drawPath(chevron, paint);
        }
        paint.setStrokeCap(Paint.Cap.BUTT);
    }

    private void drawThumb(Canvas canvas, float glow) {
        boolean enabled = isEnabled();
        paint.setStyle(Paint.Style.FILL);
        if (glow > 0f && enabled) {
            paint.setColor(tint((int) (58 * glow)));
            canvas.drawCircle(0, 0, knobRadius + crossRadius * .095f, paint);
        }

        paint.setColor(0xffffffff);
        paint.setShader(translucent ? thumbShade : enabled ? idleThumbShade : disabledThumbShade);
        if (translucent) paint.setAlpha(enabled ? (int) (180 + 75 * glow) : 95);
        canvas.drawCircle(0, 0, knobRadius, paint);
        paint.setShader(null);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(Math.max(1f, crossRadius * .034f));
        paint.setColor(translucent ? tint(enabled ? (int) (129 + 110 * glow) : 62)
                : enabled ? 0xffa9d8cb : 0xffb5c7c0);
        canvas.drawCircle(0, 0, knobRadius, paint);

        paint.setStrokeWidth(Math.max(1f, crossRadius * .027f));
        for (int step = -1; step <= 1; step++) {
            float offset = step * knobRadius * .27f;
            canvas.drawLine(offset, -knobRadius * .32f, offset, knobRadius * .32f, paint);
        }
    }

    private int tint(int alpha) { return (alpha << 24) | (accent & 0xffffff); }

    @Override public boolean onTouchEvent(MotionEvent event) {
        if (!isEnabled()) return false;
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                if (recenter != null) recenter.cancel();
                releaseGlow = 0;
                setPressed(true);
                getParent().requestDisallowInterceptTouchEvent(true);
                pointer = event.getPointerId(0);
                update(event, 0);
                postDelayed(pulse, HEARTBEAT_MS);
                return true;
            case MotionEvent.ACTION_MOVE:
                int index = event.findPointerIndex(pointer);
                if (index >= 0) update(event, index);
                else release();
                return true;
            case MotionEvent.ACTION_POINTER_UP:
                if (event.getPointerId(event.getActionIndex()) == pointer) release();
                return true;
            case MotionEvent.ACTION_UP:
                release();
                performClick();
                return true;
            case MotionEvent.ACTION_CANCEL:
                release();
                return true;
            default: return true;
        }
    }

    private void update(MotionEvent event, int index) {
        float delta = vertical ? getHeight() / 2f - event.getY(index) : event.getX(index) - getWidth() / 2f;
        float scale = Math.max(1f, travel);
        displacement = Math.max(-1f, Math.min(1f, delta / scale));
        float magnitude = Math.abs(displacement);
        int next = magnitude <= DEAD_ZONE ? 0 : Math.round(Math.copySign(
                (magnitude - DEAD_ZONE) / (1f - DEAD_ZONE), displacement) * 100);
        if (next != position) {
            position = next;
            change.accept(position);
        }
        invalidate();
    }

    private void sendPulse() {
        if (pointer == MotionEvent.INVALID_POINTER_ID) return;
        change.accept(position);
        postDelayed(pulse, HEARTBEAT_MS);
    }

    void release() {
        boolean active = pointer != MotionEvent.INVALID_POINTER_ID || position != 0;
        pointer = MotionEvent.INVALID_POINTER_ID;
        position = 0;
        setPressed(false);
        removeCallbacks(pulse);
        if (active) change.accept(0);
        if (active && translucent && isShown()) {
            // Animate the knob only. The neutral command has already been sent.
            float start = displacement;
            recenter = ValueAnimator.ofFloat(1f, 0f);
            recenter.setDuration(165);
            recenter.setInterpolator(new DecelerateInterpolator());
            recenter.addUpdateListener(animation -> {
                float remaining = (float) animation.getAnimatedValue();
                displacement = start * remaining;
                releaseGlow = .65f * remaining;
                invalidate();
            });
            recenter.start();
        } else {
            if (recenter != null) recenter.cancel();
            displacement = 0;
            releaseGlow = 0;
        }
        invalidate();
    }

    @Override public boolean performClick() { super.performClick(); return true; }
}
