package org.leantavern;

import android.content.res.Resources;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.text.Layout;
import android.text.Spanned;
import android.text.style.LeadingMarginSpan;
import android.text.style.LineBackgroundSpan;
import android.text.style.LineHeightSpan;
import android.view.MotionEvent;
import android.widget.TextView;

import java.util.function.Consumer;

/**
 * A fenced code block's box inside message text: its label line on top, with the copy icon in the
 * right corner (like SillyTavern's), then the code. Spans the label line through the code's last line.
 */
final class CodeBlock implements LineBackgroundSpan, LeadingMarginSpan, LineHeightSpan {
    private static final float DENSITY = Resources.getSystem().getDisplayMetrics().density;
    private static final int MARGIN = Math.round(6 * DENSITY), PAD = Math.round(8 * DENSITY);
    private static final float RADIUS = 5 * DENSITY;
    /** The copy icon's touch area, from the right edge. */
    private static final float BUTTON = 44 * DENSITY;

    final String code;

    CodeBlock(String code) {
        this.code = code;
    }

    /** Copies a block's code when its copy icon is tapped; other touches go on as before. */
    static void onCopy(TextView view, Consumer<String> copy) {
        view.setOnTouchListener((v, e) -> {
            CodeBlock block = at(view, e.getX(), e.getY());
            if (block != null && e.getActionMasked() == MotionEvent.ACTION_UP) copy.accept(block.code);
            return block != null;
        });
    }

    private static CodeBlock at(TextView view, float x, float y) {
        Layout layout = view.getLayout();
        if (layout == null || !(view.getText() instanceof Spanned text)) return null;
        x -= view.getTotalPaddingLeft();
        y -= view.getTotalPaddingTop() - view.getScrollY();
        if (x < layout.getWidth() - BUTTON || y < 0 || y > layout.getHeight()) return null;
        int start = layout.getLineStart(layout.getLineForVertical((int) y));
        for (CodeBlock block : text.getSpans(start, start, CodeBlock.class)) {
            if (text.getSpanStart(block) == start) return block;
        }
        return null;
    }

    private static boolean first(CharSequence text, int start, Object span) {
        return text instanceof Spanned s && s.getSpanStart(span) == start;
    }

    private static boolean last(CharSequence text, int end, Object span) {
        return text instanceof Spanned s && s.getSpanEnd(span) <= end;
    }

    @Override
    public void chooseHeight(CharSequence text, int start, int end, int spanstartv, int lineHeight,
            Paint.FontMetricsInt fm) {
        if (first(text, start, this)) {
            fm.top -= MARGIN;
            fm.ascent -= MARGIN;
        }
        if (last(text, end, this)) {
            fm.bottom += PAD + MARGIN;
            fm.descent += PAD + MARGIN;
        }
    }

    @Override
    public int getLeadingMargin(boolean first) {
        return PAD;
    }

    @Override
    public void drawLeadingMargin(Canvas c, Paint p, int x, int dir, int top, int baseline, int bottom,
            CharSequence text, int start, int end, boolean first, Layout layout) {}

    @Override
    public void drawBackground(Canvas canvas, Paint p, int left, int right, int top, int baseline, int bottom,
            CharSequence text, int start, int end, int lineNumber) {
        boolean first = first(text, start, this), last = last(text, end, this);
        float from = first ? top + MARGIN : top, to = last ? bottom - MARGIN : bottom;
        int color = p.getColor();
        p.setColor(St.BLACK30);
        // Rounded only at the block's own top and bottom: lines in between join up.
        RectF box = new RectF(left, first ? from : from - RADIUS, right, last ? to : to + RADIUS);
        canvas.save();
        canvas.clipRect(left, from, right, to);
        canvas.drawRoundRect(box, RADIUS, RADIUS, p);
        canvas.restore();
        if (first) {
            Typeface typeface = p.getTypeface();
            float size = p.getTextSize();
            p.setTypeface(St.icons());
            p.setTextSize(size * 0.8f);
            p.setColor(St.EM);
            String icon = String.valueOf(Icon.COPY);
            canvas.drawText(icon, right - PAD - p.measureText(icon), baseline, p);
            p.setTypeface(typeface);
            p.setTextSize(size);
        }
        p.setColor(color);
    }
}
