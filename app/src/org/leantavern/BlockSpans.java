package org.leantavern;

import android.content.res.Resources;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.text.Layout;
import android.text.style.LeadingMarginSpan;
import android.text.style.LineBackgroundSpan;
import android.text.style.QuoteSpan;

/** How markdown's line blocks look in message text: rules, list items and quotes. */
final class BlockSpans {
    private BlockSpans() {}

    private static final float DENSITY = Resources.getSystem().getDisplayMetrics().density;
    private static final int INDENT = Math.round(16 * DENSITY), STRIPE = Math.round(3 * DENSITY),
            QUOTE_GAP = Math.round(8 * DENSITY);
    private static final float LINE = Math.max(1, DENSITY);

    /** A {@code ---} line: a thin line across, on a line of its own. */
    static final class Rule implements LineBackgroundSpan {
        @Override
        public void drawBackground(Canvas canvas, Paint p, int left, int right, int top, int baseline, int bottom,
                CharSequence text, int start, int end, int lineNumber) {
            int color = p.getColor();
            p.setColor(Fluff.WHITE30);
            float mid = (top + bottom) / 2f;
            canvas.drawRect(left, mid - LINE / 2, right, mid + LINE / 2, p);
            p.setColor(color);
        }
    }

    /** A {@code - item}: a bullet in the margin, wrapped lines kept clear of it; {@code depth}: nesting. */
    static final class Bullet implements LeadingMarginSpan {
        private final int depth;

        Bullet(int depth) {
            this.depth = depth;
        }

        @Override
        public int getLeadingMargin(boolean first) {
            return (depth + 1) * INDENT;
        }

        @Override
        public void drawLeadingMargin(Canvas c, Paint p, int x, int dir, int top, int baseline, int bottom,
                CharSequence text, int start, int end, boolean first, Layout layout) {
            if (!first) return;
            String bullet = depth == 0 ? "•" : "◦";
            float width = p.measureText(bullet), inset = depth * INDENT + (INDENT - width) / 3;
            c.drawText(bullet, dir > 0 ? x + inset : x - inset - width, baseline, p);
        }
    }

    /** A {@code > quote}: a stripe down its side. */
    static QuoteSpan quote() {
        return new QuoteSpan(Fluff.EM, STRIPE, QUOTE_GAP);
    }
}
