package org.leantavern;

import android.content.Context;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * Message text as a column of text views, one per piece from {@link Markup#cut}. As a reply grows,
 * only its last piece is rendered, laid out and drawn again: one view for all of it would redo the
 * whole text each time, which slows down as it gets longer.
 */
final class Pieces extends LinearLayout {
    /** At least this much text per piece, cut at the next line end. */
    private static final int SIZE = 1500;

    /** A piece of text and how it's shown; {@code live}: the end of text still arriving. */
    record Piece(String source, int breaks, boolean live, CharSequence shown) {}

    private final Supplier<TextView> make;
    private List<Piece> shown = List.of();

    /** {@code make}: a text view for one piece, all made the same way. */
    Pieces(Context c, Supplier<TextView> make) {
        super(c);
        setOrientation(VERTICAL);
        this.make = make;
        addView(make.get(), Ui.fill());
    }

    /**
     * {@code text} as pieces, formatted and then {@code measure}d; those already in {@code before}
     * are taken from it. Safe off the UI thread.
     */
    static List<Piece> render(String text, boolean live, List<Piece> before, UnaryOperator<CharSequence> measure) {
        List<Markup.Cut> cuts = Markup.cut(text, SIZE);
        List<Piece> pieces = new ArrayList<>(cuts.size());
        for (int i = 0; i < cuts.size(); i++) {
            Markup.Cut cut = cuts.get(i);
            boolean last = live && i == cuts.size() - 1;
            Piece old = i < before.size() ? before.get(i) : null;
            int length = cut.to() - cut.from();
            if (old != null && old.live == last && old.breaks == cut.breaks() && old.source.length() == length
                    && text.regionMatches(cut.from(), old.source, 0, length)) {
                pieces.add(old);
                continue;
            }
            String source = text.substring(cut.from(), cut.to());
            pieces.add(new Piece(source, cut.breaks(), last, measure.apply(Markup.format(source, last))));
        }
        return pieces;
    }

    /** Text formatted on the spot, for short text or when nothing was rendered ahead. */
    void show(String text, boolean live) {
        show(render(text, live, shown, s -> s));
    }

    /** Puts pieces on screen, leaving the views of those already there alone. */
    void show(List<Piece> pieces) {
        if (pieces == shown) return;
        for (int i = 0; i < pieces.size(); i++) {
            Piece piece = pieces.get(i);
            if (i < shown.size() && shown.get(i) == piece) continue;
            if (i == getChildCount()) addView(make.get(), Ui.fill());
            TextView view = (TextView) getChildAt(i);
            Markup.show(view, piece.shown);
            LayoutParams lp = (LayoutParams) view.getLayoutParams();
            int gap = gap(view, piece.breaks);
            if (lp.topMargin != gap) {
                lp.topMargin = gap;
                view.setLayoutParams(lp);
            }
        }
        if (getChildCount() > pieces.size()) removeViews(pieces.size(), getChildCount() - pieces.size());
        shown = pieces;
    }

    List<Piece> shown() {
        return shown;
    }

    /** The first piece's view, whose text metrics all of them share. */
    TextView first() {
        return (TextView) getChildAt(0);
    }

    /**
     * The space the line ends before a piece take in one text: the spacing under the line before
     * (a view's last line has none), then a paragraph gap for each blank line.
     */
    private static int gap(TextView view, int breaks) {
        if (breaks == 0) return 0;
        float line = view.getPaint().getFontMetricsInt(null), spacing = view.getLineSpacingMultiplier();
        return Math.round(line * (spacing - 1) + (breaks - 1) * Markup.PARAGRAPH_GAP_SIZE * line * spacing);
    }
}
