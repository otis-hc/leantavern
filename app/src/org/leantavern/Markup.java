package org.leantavern;

import android.graphics.Typeface;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.text.style.TypefaceSpan;

/**
 * The subset of SillyTavern's message markdown that roleplay text uses: {@code *actions*} in the italics
 * color, {@code "speech"} in the quote color, {@code **bold**} and {@code `code`}. Never HTML: text from a
 * model or a card is only ever drawn as text.
 */
final class Markup {
    private Markup() {}

    static CharSequence format(String text) {
        SpannableStringBuilder out = new SpannableStringBuilder();
        int italicFrom = -1, boldFrom = -1, quoteFrom = -1;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch == '`') {
                int end = text.indexOf('`', i + 1);
                if (end > i) {
                    int from = out.length();
                    out.append(text, i + 1, end);
                    out.setSpan(new TypefaceSpan("monospace"), from, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    i = end;
                    continue;
                }
            }
            if (ch == '*' && i + 1 < text.length() && text.charAt(i + 1) == '*') {
                if (boldFrom < 0) {
                    if (text.indexOf("**", i + 2) < 0) {
                        out.append("**");
                        i++;
                        continue;
                    }
                    boldFrom = out.length();
                } else {
                    style(out, boldFrom, Typeface.BOLD, italicFrom >= 0);
                    boldFrom = -1;
                }
                i++;
                continue;
            }
            if (ch == '*') {
                if (italicFrom < 0) {
                    if (text.indexOf('*', i + 1) < 0) {
                        out.append(ch);
                        continue;
                    }
                    italicFrom = out.length();
                } else {
                    style(out, italicFrom, Typeface.ITALIC, boldFrom >= 0);
                    out.setSpan(new ForegroundColorSpan(St.EM), italicFrom, out.length(),
                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    italicFrom = -1;
                }
                continue;
            }
            if (ch == '"' || ch == '“' || ch == '”') {
                if (quoteFrom < 0) {
                    quoteFrom = out.length();
                    out.append(ch);
                } else {
                    out.append(ch);
                    out.setSpan(new ForegroundColorSpan(St.QUOTE), quoteFrom, out.length(),
                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    quoteFrom = -1;
                }
                continue;
            }
            out.append(ch);
        }
        if (boldFrom >= 0 && (italicFrom < 0 || boldFrom >= italicFrom)) out.insert(boldFrom, "**");
        if (italicFrom >= 0) out.insert(italicFrom, "*");
        if (boldFrom >= 0 && italicFrom >= 0 && boldFrom < italicFrom) out.insert(boldFrom, "**");
        return out;
    }

    private static void style(SpannableStringBuilder out, int from, int style, boolean alsoOther) {
        boolean bold = style == Typeface.BOLD || alsoOther;
        boolean italic = style == Typeface.ITALIC || alsoOther;
        out.setSpan(new TypefaceSpan(St.font(bold, italic)), from, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }

    static CharSequence bold(String text) {
        android.text.SpannableString s = new android.text.SpannableString(text);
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
