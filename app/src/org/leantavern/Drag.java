package org.leantavern;

import android.annotation.SuppressLint;
import android.view.MotionEvent;
import android.view.View;
import android.widget.LinearLayout;

/** Reordering a list's rows by dragging their grip. */
final class Drag {
    private Drag() {}

    /**
     * Dragging {@code row} by {@code grip}: the row follows the finger, and passing half of a
     * neighbor swaps them. The neighbor moves rather than the row, so the drag isn't interrupted.
     * {@code dropped} runs when the finger lifts, with the rows in their new order.
     */
    @SuppressLint("ClickableViewAccessibility")
    static void reorder(View grip, View row, LinearLayout rows, Runnable dropped) {
        float[] last = new float[1];
        grip.setOnTouchListener((v, e) -> {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN -> {
                    v.getParent().requestDisallowInterceptTouchEvent(true);
                    last[0] = e.getRawY();
                    row.setBackground(Ui.box(row.getContext(), Fluff.WHITE30, 5));
                    row.setElevation(Ui.dp(row.getContext(), 4));
                }
                case MotionEvent.ACTION_MOVE -> {
                    float dy = row.getTranslationY() + e.getRawY() - last[0];
                    last[0] = e.getRawY();
                    int i = rows.indexOfChild(row);
                    View next = rows.getChildAt(i + 1);
                    View prev = i > 0 ? rows.getChildAt(i - 1) : null;
                    if (next != null && dy > next.getHeight() / 2f) {
                        rows.removeView(next);
                        rows.addView(next, i);
                        dy -= next.getHeight();
                    } else if (prev != null && dy < -prev.getHeight() / 2f) {
                        rows.removeView(prev);
                        rows.addView(prev, i);
                        dy += prev.getHeight();
                    }
                    row.setTranslationY(dy);
                }
                case MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    row.animate().translationY(0).setDuration(Anim.reduced ? 0 : Anim.FAST).start();
                    row.setBackground(null);
                    row.setElevation(0);
                    dropped.run();
                }
                default -> {}
            }
            return true;
        });
    }
}
