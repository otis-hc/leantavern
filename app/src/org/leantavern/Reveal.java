package org.leantavern;

import android.content.Context;
import android.view.View;
import android.widget.FrameLayout;

/**
 * Keeps its content at full height and shows only as much as it's given, so a slide uncovers the
 * content instead of squashing it.
 */
final class Reveal extends FrameLayout {
    Reveal(Context c, View content) {
        super(c);
        addView(content, new LayoutParams(-1, -2));
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
        setMeasuredDimension(getMeasuredWidth(), resolveSize(getMeasuredHeight(), heightSpec));
    }
}
