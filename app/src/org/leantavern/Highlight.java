package org.leantavern;

import android.graphics.Typeface;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Colors for code shown as it is, so its structure reads at a glance. Markdown only, for now. */
final class Highlight {
    private Highlight() {}

    interface Sink {
        void span(Object what, int from, int to);
    }

    private static final Pattern HEADING = Pattern.compile("^ {0,3}#{1,6}(?:[ \\t].*)?$");
    private static final Pattern MARKER = Pattern.compile("^\\s*(?:>[ >]*|(?:[-*+]|\\d{1,9}[.)])(?=[ \\t]))");
    private static final Pattern BOLD = Pattern.compile("\\*\\*[^*\\n]+\\*\\*|__[^_\\n]+__");
    private static final Pattern ITALIC = Pattern.compile("(?<![*\\w])\\*[^*\\s][^*\\n]*\\*(?!\\*)|(?<!\\w)_[^_\\s][^_\\n]*_(?!\\w)");
    private static final Pattern CODE = Pattern.compile("`[^`\\n]+`");
    private static final Pattern LINK = Pattern.compile("\\[[^\\]\\n]*\\]\\([^)\\n]*\\)");

    static boolean markdown(String language) {
        return language.equalsIgnoreCase("markdown") || language.equalsIgnoreCase("md");
    }

    /** Headings stand out, markers fade back, inline styles show as what they do. */
    static void markdown(String code, Sink sink) {
        for (int at = 0; at < code.length(); ) {
            int end = code.indexOf('\n', at);
            if (end < 0) end = code.length();
            line(code.substring(at, end), at, sink);
            at = end + 1;
        }
    }

    private static void line(String line, int offset, Sink sink) {
        if (Markup.rule(line)) {
            sink.span(new ForegroundColorSpan(Fluff.EM), offset, offset + line.length());
            return;
        }
        if (HEADING.matcher(line).matches()) {
            sink.span(new ForegroundColorSpan(Fluff.QUOTE), offset, offset + line.length());
            sink.span(new StyleSpan(Typeface.BOLD), offset, offset + line.length());
            return;
        }
        Matcher marker = MARKER.matcher(line);
        if (marker.lookingAt()) sink.span(new ForegroundColorSpan(Fluff.QUOTE), offset, offset + marker.end());
        each(BOLD, line, offset, sink, () -> new StyleSpan(Typeface.BOLD));
        each(ITALIC, line, offset, sink, () -> new StyleSpan(Typeface.ITALIC));
        each(CODE, line, offset, sink, () -> new ForegroundColorSpan(Fluff.GOLDEN));
        each(LINK, line, offset, sink, () -> new ForegroundColorSpan(Fluff.UNDERLINE));
    }

    private static void each(Pattern p, String line, int offset, Sink sink, java.util.function.Supplier<Object> span) {
        Matcher m = p.matcher(line);
        while (m.find()) sink.span(span.get(), offset + m.start(), offset + m.end());
    }
}
