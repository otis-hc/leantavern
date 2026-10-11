package org.leantavern;

import android.text.SpannableString;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.text.style.TypefaceSpan;

/**
 * The subset of SillyTavern's message markdown that roleplay text uses: {@code *actions*} in the italics
 * color, {@code "speech"} in the quote color, {@code **bold**} and {@code `code`}. Never HTML: text from a
 * model or a card is only ever drawn as text.
 */
final class Markup {
    private Markup() {}

    private static final int ITALIC = 1, BOLD = 2, QUOTE = 4, CODE = 8;
    private static final float PARAGRAPH_GAP_SIZE = 0.35f;

    static CharSequence format(String text) {
        return format(text, false);
    }

    /**
     * {@code live}: the text is still arriving, so a marker still waiting for its pair styles the rest
     * instead of showing as a symbol and jumping away when the pair comes.
     */
    static CharSequence format(String text, boolean live) {
        int[] marks = marks(text, live);
        SpannableStringBuilder out = new SpannableStringBuilder();
        int style = 0, runStart = 0;
        for (int i = 0; i < text.length(); i++) {
            int mark = marks[i];
            if (mark == 0) {
                out.append(text.charAt(i));
                continue;
            }
            // Quotes stay visible, inside their own color.
            boolean closingQuote = mark == QUOTE && (style & QUOTE) != 0;
            if (closingQuote) out.append(text.charAt(i));
            style(out, runStart, style);
            runStart = out.length();
            style ^= mark;
            if (mark == QUOTE && !closingQuote) out.append(text.charAt(i));
            if (mark == BOLD) i++;
        }
        style(out, runStart, style);
        compactParagraphGaps(out);
        return out;
    }

    /**
     * Which characters toggle a style (by index, 0: plain text). Markers pair up in order; one left
     * over is plain text, or when {@code live} opens a style that runs to the end.
     */
    private static int[] marks(String text, boolean live) {
        int[] marks = new int[text.length()];
        int[] last = new int[CODE + 1];
        int[] count = new int[CODE + 1];
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            int mark;
            if (ch == '`') {
                int end = text.indexOf('`', i + 1);
                if (end < 0 && !live) continue;
                marks[i] = CODE;
                if (end < 0) break;
                marks[end] = CODE;
                i = end;
                continue;
            } else if (ch == '*') {
                mark = i + 1 < text.length() && text.charAt(i + 1) == '*' ? BOLD : ITALIC;
            } else if ((ch == '"' || ch == '”') && measurementQuote(text, i, count[QUOTE] % 2 != 0)) {
                continue;
            } else if (ch == '"' || ch == '“' || ch == '”') {
                mark = QUOTE;
            } else {
                continue;
            }
            marks[i] = mark;
            last[mark] = i;
            count[mark]++;
            if (mark == BOLD) i++;
        }
        if (!live) {
            for (int mark : new int[] {ITALIC, BOLD, QUOTE}) if (count[mark] % 2 == 1) marks[last[mark]] = 0;
        }
        return marks;
    }

    /** A quote after a number is inches, except when it clearly closes already-open speech. */
    private static boolean measurementQuote(String text, int at, boolean speechOpen) {
        if (at == 0 || !Character.isDigit(text.charAt(at - 1))) return false;
        int feet = at - 1;
        while (feet >= 0 && Character.isDigit(text.charAt(feet))) feet--;
        if (feet >= 0 && (text.charAt(feet) == '\'' || text.charAt(feet) == '’' || text.charAt(feet) == '′')) {
            return true;
        }
        if (!speechOpen) return true;

        int next = at + 1;
        while (next < text.length() && Character.isWhitespace(text.charAt(next))) next++;
        if (next == text.length() || !Character.isLetterOrDigit(text.charAt(next))) return false;
        for (int i = next + 1; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch == '"' || ch == '”') return true;
        }
        return false;
    }

    private static void style(SpannableStringBuilder out, int from, int style) {
        int to = out.length();
        if (style == 0 || from >= to) return;
        boolean bold = (style & BOLD) != 0, italic = (style & ITALIC) != 0;
        if ((style & CODE) != 0) {
            span(out, new TypefaceSpan("monospace"), from, to);
        } else if (bold || italic) {
            span(out, new TypefaceSpan(St.font(bold, italic)), from, to);
        }
        boolean quote = (style & QUOTE) != 0;
        if (quote) {
            span(out, new ForegroundColorSpan(St.QUOTE), from, to);
        } else if (italic) {
            span(out, new ForegroundColorSpan(St.EM), from, to);
        }
    }

    /** Blank markdown lines separate paragraphs without taking a full body-text line. */
    private static void compactParagraphGaps(SpannableStringBuilder out) {
        for (int i = 1; i < out.length(); i++) {
            if (out.charAt(i - 1) == '\n' && out.charAt(i) == '\n') {
                span(out, new RelativeSizeSpan(PARAGRAPH_GAP_SIZE), i, i + 1);
            }
        }
    }

    private static void span(SpannableStringBuilder out, Object span, int from, int to) {
        out.setSpan(span, from, to, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }

    static CharSequence bold(String text) {
        SpannableString s = new SpannableString(text);
        s.setSpan(new TypefaceSpan(St.font(true, false)), 0, text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return s;
    }

    /** One Font Awesome glyph (people drawn as {@link Furry}), for mixing icons into a label. */
    static CharSequence icon(char glyph) {
        SpannableStringBuilder s = new SpannableStringBuilder(String.valueOf(glyph));
        Object furry = Furry.span(glyph);
        s.setSpan(furry != null ? furry : new TypefaceSpan(St.icons()), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return s;
    }
}
