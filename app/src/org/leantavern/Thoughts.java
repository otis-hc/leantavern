package org.leantavern;

import android.content.Context;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.List;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The model's reasoning, under a header that opens and closes it and says how long it thought
 * ("Thinking..." while it's being written).
 */
final class Thoughts extends LinearLayout {
    /** A summary's section title (OpenAI's, Anthropic's summarized thinking): a bold line alone. */
    private static final Pattern HEADING = Pattern.compile("(?m)^\\*\\*([^*\\n]{1,100})\\*\\*[ \\t]*$");
    /** A title glued to the end of the section before it, as some providers stream them. */
    private static final Pattern GLUED = Pattern.compile("(?<=[.!?:)])(\\*\\*[^*\\n]{1,100}\\*\\*)(?=\\n|$)");
    private static final Pattern GAPS = Pattern.compile("\\n{3,}");

    final Pieces text;
    private final TextView title;
    private final View body;
    private boolean open;
    private boolean thinking;
    private long ms;
    private String heading = "";
    /**
     * Reasoning still being written: tidied, as rendered off the UI thread (null when it wasn't),
     * and the tidied text on screen. It's put there only while open.
     */
    private String liveTidy, shownTidy;
    private List<Pieces.Piece> live;

    /** {@code copy}: takes a code block's code when its copy icon is tapped. */
    Thoughts(Context c, boolean open, Consumer<Boolean> toggled, Consumer<String> copy) {
        super(c);
        setOrientation(VERTICAL);
        this.open = open;
        title = Ui.oneLine(Ui.text(c, "", Fluff.FONT * 0.9f, Fluff.BODY));
        title.setBackground(Ui.box(c, Fluff.GREY30, 5));
        title.setPadding(Ui.dp(c, 14), Ui.dp(c, 7), Ui.dp(c, 14), Ui.dp(c, 7));
        addView(title, Ui.wrap());

        LinearLayout row = Ui.row(c);
        row.setGravity(Gravity.TOP);
        View bar = new View(c);
        bar.setBackgroundColor(Fluff.EM);
        row.addView(bar, new LinearLayout.LayoutParams(Ui.dp(c, 2), -1));
        text = new Pieces(c, () -> {
            TextView t = textView(c);
            CodeBlock.onCopy(t, copy);
            return t;
        });
        row.addView(text, Ui.margins(c, Ui.weight(1), 12, 5, 0, 5));
        row.setVisibility(open ? VISIBLE : GONE);
        body = row;
        addView(body, Ui.margins(c, Ui.fill(), 0, 5, 0, 0));
        updateTitle();

        Ui.clickable(title, () -> {
            this.open = !this.open;
            updateTitle();
            // Before the slide measures it.
            if (this.open) showLive();
            toggled.accept(this.open);
            Anim.slide(body, this.open, Anim.DRAWER);
        });
    }

    /** The reasoning's text view, as its rendered text is measured for. */
    static TextView textView(Context c) {
        TextView t = Ui.text(c, "", Fluff.CHAT_FONT * 0.9f, Fluff.EM);
        t.setLineSpacing(0, 1.13f);
        return t;
    }

    boolean isOpen() {
        return open;
    }

    /** The reasoning so far of a reply being written; {@code rendered} may be null. */
    void setLive(String tidy, List<Pieces.Piece> rendered) {
        liveTidy = tidy;
        live = rendered;
        if (open) showLive();
    }

    private void showLive() {
        if (liveTidy == null || liveTidy.equals(shownTidy)) return;
        shownTidy = liveTidy;
        if (live != null) {
            text.show(live);
        } else {
            text.show(liveTidy, true);
        }
    }

    /**
     * Reasoning as shown: without the blank lines that trail each streamed piece. A summary (it
     * opens with a section title) also gets its glued titles and runs of blank lines separated.
     */
    static String tidy(String reasoning) {
        String text = reasoning.strip();
        if (!summary(text)) return text;
        return GAPS.matcher(GLUED.matcher(text).replaceAll("\n\n$1")).replaceAll("\n\n");
    }

    private static boolean summary(String tidy) {
        return HEADING.matcher(tidy).lookingAt();
    }

    /**
     * {@code ms}: reasoning time so far, 0 when unknown. {@code heading}: the section being written,
     * from {@link #heading}.
     */
    void setState(boolean thinking, long ms, String heading) {
        String now = thinking ? heading : "";
        if (thinking == this.thinking && ms / 1000 == this.ms / 1000 && now.equals(this.heading)) return;
        this.thinking = thinking;
        this.ms = ms;
        this.heading = now;
        updateTitle();
    }

    /** While a summary streams: the title of the section being written ({@code tidy}: from {@link #tidy}). */
    static String heading(String tidy) {
        if (!summary(tidy)) return "";
        Matcher m = HEADING.matcher(tidy);
        String last = "";
        while (m.find()) last = m.group(1).strip();
        return last;
    }

    private void updateTitle() {
        long seconds = ms / 1000;
        String label = thinking ? (seconds > 0 ? "Thinking... " + seconds + "s" : "Thinking...")
                : ms > 0 ? "Thought for " + duration(Math.max(1, Math.round(ms / 1000.0))) : "Thought for some time";
        if (!heading.isEmpty()) label += " \u00b7 " + heading;
        title.setText(TextUtils.concat(label, "  ", Markup.icon(open ? Icon.CHEVRON_UP : Icon.CHEVRON_DOWN)));
    }

    private static String duration(long seconds) {
        long minutes = seconds / 60, rest = seconds % 60;
        String s = rest + (rest == 1 ? " second" : " seconds");
        if (minutes == 0) return s;
        String m = minutes + (minutes == 1 ? " minute" : " minutes");
        return rest == 0 ? m : m + " " + s;
    }
}
