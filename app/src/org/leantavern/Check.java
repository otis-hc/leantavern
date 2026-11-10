package org.leantavern;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.view.View;

/**
 * A checkbox: a light square with a dark tick that scales in from its corner; or, as a
 * radio button, a light circle with a dark dot that scales in from its center.
 */
final class Check extends View {
    interface Listener {
        void changed(boolean checked);
    }

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF box = new RectF();
    private final Path tick = new Path();
    private final int size;
    private final boolean round;
    private boolean checked;
    /** The tick's scale, 0..1. */
    private float tickScale;
    private ValueAnimator animation;
    private Listener listener;

    Check(Context c, boolean checked) {
        this(c, checked, false);
    }

    Check(Context c, boolean checked, boolean round) {
        super(c);
        this.round = round;
        this.checked = checked;
        tickScale = checked ? 1 : 0;
        size = Ui.dp(c, Fluff.FONT);
        setOnClickListener(v -> setChecked(!this.checked, true));
    }

    boolean isChecked() {
        return checked;
    }

    void setChecked(boolean value, boolean notify) {
        if (checked == value) return;
        checked = value;
        if (animation != null) animation.cancel();
        animation = ValueAnimator.ofFloat(tickScale, value ? 1 : 0);
        animation.setDuration(Anim.reduced ? 0 : Anim.FAST);
        animation.addUpdateListener(a -> {
            tickScale = (Float) a.getAnimatedValue();
            invalidate();
        });
        animation.start();
        if (notify && listener != null) listener.changed(value);
    }

    void setListener(Listener l) {
        listener = l;
    }

    Listener listener() {
        return listener;
    }

    @Override
    protected void onMeasure(int w, int h) {
        setMeasuredDimension(size, size);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float r = Ui.dp(getContext(), 3);
        float stroke = Math.max(1, Ui.dp(getContext(), 1));
        box.set(stroke / 2, stroke / 2, size - stroke / 2, size - stroke / 2);
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(Fluff.BODY);
        if (round) r = size / 2f;
        canvas.drawRoundRect(box, r, r, paint);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(stroke);
        paint.setColor(Fluff.BORDER);
        canvas.drawRoundRect(box, r, r, paint);
        if (round && tickScale > 0) {
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(0xFF1E1E1E);
            canvas.drawCircle(size / 2f, size / 2f, size * 0.25f * tickScale, paint);
        } else if (tickScale > 0) {
            canvas.save();
            canvas.scale(tickScale, tickScale, size * 0.22f, size * 0.72f);
            tick.reset();
            tick.moveTo(size * 0.22f, size * 0.52f);
            tick.lineTo(size * 0.42f, size * 0.72f);
            tick.lineTo(size * 0.78f, size * 0.30f);
            paint.setStrokeWidth(size * 0.16f);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            paint.setColor(0xFF1E1E1E);
            canvas.drawPath(tick, paint);
            canvas.restore();
        }
    }
}
