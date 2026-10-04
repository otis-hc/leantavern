package org.leantavern;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;

/**
 * SillyTavern's range input: a thin light track and a dark round thumb with a light ring, brighter
 * while held. A sideways drag moves it; a vertical one scrolls the page instead.
 */
final class Slider extends View {
    interface Listener {
        void changed(double value);
    }

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF track = new RectF();
    private final double min, max, step;
    private final int slop;
    private double value;
    private Listener listener;
    private float downX, downY;
    private boolean dragging;

    Slider(Context c, double min, double max, double step, double value) {
        super(c);
        this.min = min;
        this.max = max;
        this.step = step;
        this.value = clamp(value);
        slop = ViewConfiguration.get(c).getScaledTouchSlop();
    }

    double value() {
        return value;
    }

    void setValue(double v, boolean notify) {
        v = clamp(v);
        if (v == value) return;
        value = v;
        invalidate();
        if (notify && listener != null) listener.changed(v);
    }

    void setListener(Listener l) {
        listener = l;
    }

    private double clamp(double v) {
        if (step > 0) v = min + Math.round((v - min) / step) * step;
        return Math.max(min, Math.min(max, v));
    }

    private float thumbRadius() {
        return Ui.dp(getContext(), 9);
    }

    @Override
    protected void onMeasure(int w, int h) {
        // Taller than it looks, so it's easy to hit.
        setMeasuredDimension(MeasureSpec.getSize(w), Ui.dp(getContext(), 32));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float r = thumbRadius();
        float cy = getHeight() / 2f;
        float half = Ui.dp(getContext(), 2.5f);
        // The theme's text color at 75% brightness, 125% while held.
        int body = dragging ? 0xFFFFFFF5 : 0xFFA5A59E;
        track.set(r, cy - half, getWidth() - r, cy + half);
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(body);
        canvas.drawRoundRect(track, half, half, paint);
        float x = r + (float) ((value - min) / (max - min)) * (getWidth() - 2 * r);
        paint.setColor(0xFF1E1E1E);
        canvas.drawCircle(x, cy, r, paint);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(Ui.dp(getContext(), 2));
        paint.setColor(body);
        canvas.drawCircle(x, cy, r - Ui.dp(getContext(), 1), paint);
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (!isEnabled()) return false;
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN -> {
                downX = e.getX();
                downY = e.getY();
                dragging = false;
            }
            case MotionEvent.ACTION_MOVE -> {
                if (!dragging) {
                    float dx = Math.abs(e.getX() - downX);
                    float dy = Math.abs(e.getY() - downY);
                    if (dy > slop && dy > dx) return false;
                    if (dx <= slop) return true;
                    dragging = true;
                    getParent().requestDisallowInterceptTouchEvent(true);
                }
                follow(e.getX());
            }
            case MotionEvent.ACTION_UP -> {
                if (!dragging) follow(e.getX());
                dragging = false;
                invalidate();
            }
            case MotionEvent.ACTION_CANCEL -> {
                dragging = false;
                invalidate();
            }
            default -> {}
        }
        return true;
    }

    private void follow(float x) {
        float r = thumbRadius();
        float f = Math.max(0, Math.min(1, (x - r) / (getWidth() - 2 * r)));
        setValue(min + f * (max - min), true);
        invalidate();
    }
}
