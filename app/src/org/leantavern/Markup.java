package org.leantavern;

import android.text.PrecomputedText;
import android.text.SpannableString;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.text.style.TypefaceSpan;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The message markdown that roleplay text uses: {@code *actions*} in the italics
 * color, {@code "speech"} in the quote color, {@code **bold**}, {@code `code`} and fenced code blocks.
 * Markers pair within a line. Never HTML: text from a model or a card is only
 * ever drawn as text.
 */
final class Markup {
    private Markup() {}

    private static final int ITALIC = 1, BOLD = 2, QUOTE = 4, CODE = 8, HIDDEN = 16;
    static final float PARAGRAPH_GAP_SIZE = 0.35f;
    private static final float[] HEADING_SIZES = {1.5f, 1.3f, 1.15f, 1.05f, 1f, 1f};
    private static final int MAX_DEPTH = 3;

    static CharSequence format(String text) {
        return format(text, false);
    }

    /**
     * {@code live}: the text is still arriving, so a marker in the last line still waiting for its
     * pair styles the rest instead of showing as a symbol and jumping away when the pair comes.
     */
    static CharSequence format(String text, boolean live) {
        Out out = new Out();
        int prose = 0;
        for (int at = 0; at < text.length(); at = lineEnd(text, at)) {
            String fence = fence(text, at);
            if (fence == null) continue;
            inline(out, text.substring(prose, at), false);
            int body = lineEnd(text, at), close = body;
            while (close < text.length() && !closes(text, close, fence)) close = lineEnd(text, close);
            prose = lineEnd(text, close);
            codeBlock(out, info(text, at + fence.length(), body), text.substring(body, close), prose < text.length());
            at = close;
        }
        inline(out, text.substring(prose), live);
        return out.build();
    }

    /** A piece of text from {@link #cut}: {@code [from, to)}, after {@code breaks} line ends. */
    record Cut(int from, int to, int breaks) {}

    /**
     * Cuts text at line ends outside code blocks into pieces of at least {@code size}, the line ends
     * between them left out. A cut depends only on the text before it, so text that grows keeps its
     * cuts. Lines format on their own, so the pieces format as the whole text does.
     */
    static List<Cut> cut(String text, int size) {
        List<Cut> cuts = new ArrayList<>();
        int start = 0, breaks = 0;
        for (int at = 0; at < text.length(); ) {
            String fence = fence(text, at);
            int end = lineEnd(text, at);
            if (fence != null) {
                while (end < text.length() && !closes(text, end, fence)) end = lineEnd(text, end);
                end = lineEnd(text, end);
            }
            at = end;
            int next = end;
            while (next < text.length() && text.charAt(next) == '\n') next++;
            if (end - start < size || next == text.length()) continue;
            int stop = end;
            while (stop > start && text.charAt(stop - 1) == '\n') stop--;
            cuts.add(new Cut(start, stop, breaks));
            breaks = next - stop;
            start = at = next;
        }
        cuts.add(new Cut(start, text.length(), breaks));
        return cuts;
    }

    private static void inline(Out out, String text, boolean live) {
        int from = out.length();
        for (int at = 0; at < text.length(); ) {
            int end = paragraphEnd(text, at), start = out.length();
            paragraph(out, text.substring(at, end), live && end == text.length());
            // A paragraph's gaps don't reach back into the one before.
            compactParagraphGaps(out, start == from ? from : start + 1);
            at = end;
        }
    }

    /** Past the blank line(s) closing the paragraph at {@code at}, or the end. */
    private static int paragraphEnd(String text, int at) {
        int gap = text.indexOf("\n\n", at);
        if (gap < 0) return text.length();
        int end = gap + 2;
        while (end < text.length() && text.charAt(end) == '\n') end++;
        return end;
    }

    private static void paragraph(Out out, String text, boolean live) {
        for (int at = 0; at < text.length(); ) {
            int end = lineEnd(text, at);
            block(out, text.substring(at, end), live && end == text.length() && text.charAt(end - 1) != '\n');
            at = end;
        }
    }

    /**
     * A line that's a block of its own: a heading, a rule, a list item or a quote, by markdown's
     * markers at the line's start only (and a rule is the whole line); else plain text.
     */
    private static void block(Out out, String line, boolean live) {
        int cut = line.endsWith("\n") ? line.length() - 1 : line.length();
        String body = line.substring(0, cut), end = line.substring(cut);
        int start = out.length(), under = out.spans();
        if (rule(body)) {
            out.append(' ');
            out.append(end);
            out.span(new BlockSpans.Rule(), start, out.length());
            return;
        }
        int level = headingLevel(body);
        if (level > 0) {
            line(out, headingText(body, level) + end, live);
            // Under the line's own styles, so *italics* in a heading still show.
            out.spanUnder(under, new TypefaceSpan(Fluff.font(true, false)), start, out.length());
            out.spanUnder(under, new RelativeSizeSpan(HEADING_SIZES[level - 1]), start, out.length());
            return;
        }
        int bullet = bullet(body, live);
        if (bullet >= 0) {
            block(out, body.substring(bullet + 2) + end, live);
            out.span(new BlockSpans.Bullet(Math.min(bullet / 2, MAX_DEPTH)), start, out.length());
            return;
        }
        int quote = skipIndent(body, 0);
        if (quote < body.length() && body.charAt(quote) == '>') {
            int from = quote + 1 < body.length() && body.charAt(quote + 1) == ' ' ? quote + 2 : quote + 1;
            block(out, body.substring(from) + end, live);
            out.span(BlockSpans.quote(), start, out.length());
            return;
        }
        line(out, line, live);
    }

    /** {@code #} to {@code ######} then a space (or nothing): the heading's level, else 0. */
    private static int headingLevel(String line) {
        int at = skipIndent(line, 0), end = at;
        while (end < line.length() && line.charAt(end) == '#') end++;
        if (end == at || end - at > 6) return 0;
        return end == line.length() || line.charAt(end) == ' ' || line.charAt(end) == '\t' ? end - at : 0;
    }

    /** Without the opening marker, nor a closing run of {@code #} after a space. */
    private static String headingText(String line, int level) {
        String s = line.substring(skipIndent(line, 0) + level).strip();
        int hashes = s.length();
        while (hashes > 0 && s.charAt(hashes - 1) == '#') hashes--;
        if (hashes == 0 || s.charAt(hashes - 1) == ' ') s = s.substring(0, hashes).strip();
        return s;
    }

    /**
     * A whole line of three or more {@code -}, {@code *} or {@code _} (spaces between allowed):
     * a thematic break. A line of text right above doesn't make it a heading's underline.
     */
    static boolean rule(String line) {
        String s = line.strip();
        if (s.length() < 3 || line.length() - line.stripLeading().length() > 3) return false;
        char mark = s.charAt(0);
        if (mark != '-' && mark != '*' && mark != '_') return false;
        int count = 0;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == mark) count++;
            else if (ch != ' ' && ch != '\t') return false;
        }
        return count >= 3;
    }

    /**
     * Where a {@code - }, {@code + } or {@code * } list marker starts, else -1. A {@code * } needs
     * the stars after it to pair up: else it opens {@code * an action *}. Not on a line still being
     * written, where each star would flip the whole line between the two.
     */
    private static int bullet(String line, boolean live) {
        int at = 0;
        while (at < line.length() && line.charAt(at) == ' ') at++;
        if (at + 1 >= line.length() || line.charAt(at + 1) != ' ') return -1;
        char mark = line.charAt(at);
        if (mark == '*') return live || line.chars().skip(at + 1).filter(ch -> ch == '*').count() % 2 == 0 ? at : -1;
        return mark == '-' || mark == '+' ? at : -1;
    }

    private static void line(Out out, String text, boolean live) {
        int[] marks = marks(text, live);
        int style = 0, runStart = out.length();
        for (int i = 0; i < text.length(); i++) {
            int mark = marks[i];
            if (mark == 0) {
                if ((style & CODE) != 0) {
                    code(out, text.charAt(i));
                } else {
                    out.append(text.charAt(i));
                }
                continue;
            }
            if (mark == HIDDEN) continue;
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
    }

    /** A label line, then the code as it is; the box starts on a line of its own. */
    private static void codeBlock(Out out, String label, String code, boolean more) {
        if (out.length() > 0 && out.charAt(out.length() - 1) != '\n') out.append('\n');
        int start = out.length();
        out.append(label.isEmpty() ? " " : label);
        out.span(new RelativeSizeSpan(0.8f), start, out.length());
        out.span(new ForegroundColorSpan(Fluff.EM), start, out.length());
        out.append('\n');
        if (code.endsWith("\n")) code = code.substring(0, code.length() - 1);
        int body = out.length(), under = out.spans();
        if (code.isEmpty()) out.append(' ');
        for (int i = 0; i < code.length(); i++) code(out, code.charAt(i));
        out.span(new TypefaceSpan("monospace"), body, out.length());
        // Under the warnings for hidden characters, which must stay red.
        if (Highlight.markdown(label)) {
            Highlight.markdown(out.from(body), (what, from, to) -> out.spanUnder(under, what, body + from, body + to));
        }
        if (more) out.append('\n');
        out.span(new CodeBlock(code), start, out.length());
    }

    /**
     * A character of code, with the ones that are invisible or reorder the text around them shown
     * as their code point: copied code can't differ from what's on screen (Trojan Source).
     */
    private static void code(Out out, char ch) {
        if (!hidden(ch)) {
            out.append(ch);
            return;
        }
        int start = out.length();
        out.append(String.format(java.util.Locale.ROOT, "<U+%04X>", (int) ch));
        out.span(new ForegroundColorSpan(Fluff.RED_WARNING), start, out.length());
    }

    private static boolean hidden(char ch) {
        return ch == '\u061C' || ch == '\u200B' || ch == '\u200E' || ch == '\u200F' || ch == '\u2060' || ch == '\uFEFF'
                || (ch >= '\u202A' && ch <= '\u202E') || (ch >= '\u2066' && ch <= '\u2069');
    }

    private static int lineEnd(String text, int at) {
        int end = text.indexOf('\n', at);
        return end < 0 ? text.length() : end + 1;
    }

    /** The opening fence starting this line ({@code ```} or {@code ~~~}, longer allowed), or null. */
    private static String fence(String text, int at) {
        at = skipIndent(text, at);
        if (at >= text.length() || (text.charAt(at) != '`' && text.charAt(at) != '~')) return null;
        int end = run(text, at);
        if (end - at < 3) return null;
        String fence = text.substring(at, end);
        // A backtick fence's label can't hold backticks: that's inline code.
        if (fence.charAt(0) == '`' && text.substring(end, lineEnd(text, end)).indexOf('`') >= 0) return null;
        return fence;
    }

    /** Whether this line closes {@code fence}: the same marker, at least as long, and nothing after it. */
    private static boolean closes(String text, int at, String fence) {
        at = skipIndent(text, at);
        if (!text.startsWith(fence, at)) return false;
        return text.substring(run(text, at), lineEnd(text, at)).isBlank();
    }

    private static String info(String text, int from, int to) {
        String info = text.substring(from, to).strip();
        int space = info.indexOf(' ');
        return space < 0 ? info : info.substring(0, space);
    }

    /** Fences may be indented up to three spaces. */
    private static int skipIndent(String text, int at) {
        for (int i = 0; i < 3 && at < text.length() && text.charAt(at) == ' '; i++) at++;
        return at;
    }

    /** The end of the run of the character at {@code at}. */
    private static int run(String text, int at) {
        int end = at;
        while (end < text.length() && text.charAt(end) == text.charAt(at)) end++;
        return end;
    }

    /**
     * Which characters toggle a style (by index, 0: plain text). Markers pair up in order; one left
     * over is plain text, or when {@code live} opens a style that runs to the end.
     */
    private static int[] marks(String text, boolean live) {
        int[] marks = new int[text.length()];
        int[] last = new int[CODE + 1];
        int[] count = new int[CODE + 1];
        Map<Integer, Integer> closing = closingTicks(text);
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            int mark;
            if (ch == '`') {
                int length = run(text, i) - i;
                int end = closing.getOrDefault(i, -1);
                if (end < 0 && !live) {
                    i += length - 1;
                    continue;
                }
                ticks(marks, i, length);
                if (end < 0) break;
                ticks(marks, end, length);
                i = end + length - 1;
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

    /**
     * Inline code closes with the next run of exactly as many backticks as it opened with: for each
     * run's start, that run's start. Found in one pass from the end, as searching from each run
     * would be quadratic in a line of runs of all different lengths.
     */
    private static Map<Integer, Integer> closingTicks(String text) {
        List<Integer> runs = new ArrayList<>();
        for (int at = text.indexOf('`'); at >= 0; at = text.indexOf('`', run(text, at))) runs.add(at);
        Map<Integer, Integer> closing = new HashMap<>(), nextOfLength = new HashMap<>();
        for (int r = runs.size() - 1; r >= 0; r--) {
            int at = runs.get(r), length = run(text, at) - at;
            Integer next = nextOfLength.put(length, at);
            if (next != null) closing.put(at, next);
        }
        return closing;
    }

    /** The first backtick toggles code, the rest of the run is hidden. */
    private static void ticks(int[] marks, int at, int length) {
        marks[at] = CODE;
        java.util.Arrays.fill(marks, at + 1, at + length, HIDDEN);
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

    private static void style(Out out, int from, int style) {
        int to = out.length();
        if (style == 0 || from >= to) return;
        boolean bold = (style & BOLD) != 0, italic = (style & ITALIC) != 0;
        if ((style & CODE) != 0) {
            out.span(new TypefaceSpan("monospace"), from, to);
        } else if (bold || italic) {
            out.span(new TypefaceSpan(Fluff.font(bold, italic)), from, to);
        }
        boolean quote = (style & QUOTE) != 0;
        if (quote) {
            out.span(new ForegroundColorSpan(Fluff.QUOTE), from, to);
        } else if (italic) {
            out.span(new ForegroundColorSpan(Fluff.ITALIC), from, to);
        }
    }

    /** Blank markdown lines separate paragraphs without taking a full body-text line. */
    private static void compactParagraphGaps(Out out, int from) {
        for (int i = Math.max(1, from); i < out.length(); i++) {
            if (out.charAt(i - 1) == '\n' && out.charAt(i) == '\n') {
                out.span(new RelativeSizeSpan(PARAGRAPH_GAP_SIZE), i, i + 1);
            }
        }
    }

    /**
     * Text with spans, set only once it's all there: each append to a SpannableStringBuilder walks
     * all its spans, which makes building a long reply quadratic.
     */
    private static final class Out {
        private final StringBuilder text = new StringBuilder();
        private final List<Span> spans = new ArrayList<>();

        private record Span(Object what, int from, int to) {}

        void append(char ch) {
            text.append(ch);
        }

        void append(String s) {
            text.append(s);
        }

        int length() {
            return text.length();
        }

        char charAt(int i) {
            return text.charAt(i);
        }

        String from(int at) {
            return text.substring(at);
        }

        void span(Object span, int from, int to) {
            spans.add(new Span(span, from, to));
        }

        int spans() {
            return spans.size();
        }

        /** Set before the spans from {@code index} on, so those draw over it. */
        void spanUnder(int index, Object span, int from, int to) {
            spans.add(index, new Span(span, from, to));
        }

        CharSequence build() {
            SpannableString out = new SpannableString(text);
            for (Span s : spans) out.setSpan(s.what, s.from, s.to, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            return out;
        }
    }

    /** Puts rendered text on screen; measured for a view set up differently, it's measured again there. */
    static void show(TextView view, CharSequence text) {
        if (text instanceof PrecomputedText p && !p.getParams().equals(view.getTextMetricsParams())) {
            text = new SpannableString(text);
        }
        view.setText(text);
    }

    static CharSequence bold(String text) {
        SpannableString s = new SpannableString(text);
        s.setSpan(new TypefaceSpan(Fluff.font(true, false)), 0, text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return s;
    }

    /** One Font Awesome glyph (people as {@link Furry} when that's on), for mixing icons into a label. */
    static CharSequence icon(char glyph) {
        SpannableStringBuilder s = new SpannableStringBuilder(String.valueOf(glyph));
        Object furry = Furry.span(glyph);
        s.setSpan(furry != null ? furry : new TypefaceSpan(Fluff.icons()), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return s;
    }
}
