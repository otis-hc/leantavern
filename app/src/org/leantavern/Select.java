package org.leantavern;

import android.content.Context;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.List;
import java.util.function.IntConsumer;

/** A {@code <select class="text_pole">}: shows the chosen option and opens a list over the screen. */
final class Select extends FrameLayout {
    private final TextView label;
    private List<String> options;
    /** What the closed field shows instead of the option, where space is short. */
    private List<String> brief;
    private int selected;
    private IntConsumer listener;

    Select(Context c, List<String> options, int selected) {
        super(c);
        this.options = options;
        label = Ui.oneLine(Ui.body(c, ""));
        label.setGravity(Gravity.CENTER_VERTICAL);
        label.setPadding(Ui.dp(c, 6), Ui.dp(c, 4), Ui.dp(c, 22), Ui.dp(c, 4));
        label.setMinHeight(Ui.dp(c, 28));
        addView(label, new LayoutParams(-1, -2));
        TextView caret = Ui.icon(c, Icon.CARET_DOWN, 11, Fluff.BODY);
        caret.setAlpha(0.7f);
        addView(caret, Ui.frame(Ui.dp(c, 22), -1, Gravity.END | Gravity.CENTER_VERTICAL));
        setBackground(Ui.box(c, Fluff.BLACK30, 5));
        Ui.clickable(this, this::open);
        select(selected, false);
    }

    int selected() {
        return selected;
    }

    String value() {
        return selected >= 0 && selected < options.size() ? options.get(selected) : "";
    }

    void setOptions(List<String> options, int selected) {
        this.options = options;
        select(selected, false);
    }

    /** {@code brief.get(i)} stands for option {@code i} in the closed field; the list shows it in full. */
    void setBrief(List<String> brief) {
        this.brief = brief;
        select(selected, false);
    }

    void select(int index, boolean notify) {
        selected = index;
        label.setText(brief != null && index >= 0 && index < brief.size() ? brief.get(index) : value());
        if (notify && listener != null) listener.accept(index);
    }

    void setListener(IntConsumer l) {
        listener = l;
    }

    private void open() {
        Overlay overlay = Overlay.of(this);
        if (overlay == null || options.isEmpty()) return;
        Context c = getContext();
        LinearLayout list = Ui.column(c);
        View chosen = null;
        for (int i = 0; i < options.size(); i++) {
            int index = i;
            TextView item = Ui.body(c, options.get(i));
            item.setPadding(Ui.dp(c, 8), Ui.dp(c, 8), Ui.dp(c, 8), Ui.dp(c, 8));
            if (i == selected) {
                item.setBackgroundColor(Fluff.WHITE30);
                chosen = item;
            }
            Ui.clickable(item, () -> {
                overlay.dismiss();
                select(index, true);
            });
            list.addView(item, Ui.fill());
        }
        ScrollView scroll = new ScrollView(c);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.addView(list);
        scroll.setBackground(Ui.box(c, Fluff.BLUR_TINT, 5));
        // Highlighted first and last rows keep the rounded corners.
        scroll.setClipToOutline(true);
        overlay.showUnder(scroll, this);
        // A long list opens on the chosen option, not its top.
        View at = chosen;
        if (at != null) scroll.post(() -> scroll.scrollTo(0, at.getTop() - (scroll.getHeight() - at.getHeight()) / 2));
    }
}
