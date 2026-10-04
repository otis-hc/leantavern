package org.leantavern;

import android.content.Context;
import android.view.View;
import android.view.ViewGroup;

/**
 * Children left to right, wrapping onto new lines ({@code flex-wrap: wrap}), with a gap between;
 * each line pushed to the right with {@code end} ({@code justify-content: flex-end}).
 */
final class Flow extends ViewGroup {
    private final int gap;
    private final boolean end;

    Flow(Context c) {
        this(c, false);
    }

    Flow(Context c, boolean end) {
        super(c);
        this.end = end;
        gap = Ui.dp(c, 4);
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int width = MeasureSpec.getSize(widthSpec) - getPaddingLeft() - getPaddingRight();
        int x = 0;
        int y = 0;
        int line = 0;
        for (int i = 0; i < getChildCount(); i++) {
            View child = getChildAt(i);
            if (child.getVisibility() == GONE) continue;
            child.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.AT_MOST),
                    MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
            if (x > 0 && x + child.getMeasuredWidth() > width) {
                x = 0;
                y += line + gap;
                line = 0;
            }
            x += child.getMeasuredWidth() + gap;
            line = Math.max(line, child.getMeasuredHeight());
        }
        setMeasuredDimension(MeasureSpec.getSize(widthSpec), y + line + getPaddingTop() + getPaddingBottom());
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        int width = r - l - getPaddingLeft() - getPaddingRight();
        int y = 0;
        int i = 0;
        while (i < getChildCount()) {
            // One line: as many children as fit.
            int first = i;
            int used = 0;
            int line = 0;
            for (; i < getChildCount(); i++) {
                View child = getChildAt(i);
                if (child.getVisibility() == GONE) continue;
                int w = child.getMeasuredWidth();
                if (used > 0 && used + w > width) break;
                used += w + gap;
                line = Math.max(line, child.getMeasuredHeight());
            }
            int x = end ? Math.max(0, width - (used - gap)) : 0;
            for (int k = first; k < i; k++) {
                View child = getChildAt(k);
                if (child.getVisibility() == GONE) continue;
                int w = child.getMeasuredWidth();
                child.layout(getPaddingLeft() + x, getPaddingTop() + y, getPaddingLeft() + x + w,
                        getPaddingTop() + y + child.getMeasuredHeight());
                x += w + gap;
            }
            y += line + gap;
        }
    }
}
