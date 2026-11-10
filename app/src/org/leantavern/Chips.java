package org.leantavern;

import android.content.Context;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * A select2 {@code <select multiple>}: the chosen values as chips with a remove button; tapping the
 * box lists the other options to add. With {@code free}, typed text becomes a chip on Enter or a
 * comma instead (World Info keywords).
 */
final class Chips extends Flow {
    private final List<String> values;
    private final List<String> labels;
    private final List<String> chosen;
    private final String placeholder;
    private final EditText input;
    private Consumer<List<String>> listener = v -> {};

    /** {@code labels} name the {@code values}; null for free entry. */
    Chips(Context c, List<String> values, List<String> labels, List<String> chosen, String placeholder) {
        super(c);
        this.values = values;
        this.labels = labels;
        this.chosen = new ArrayList<>(chosen);
        this.placeholder = placeholder;
        setBackground(Ui.box(c, Fluff.BLACK30, 5));
        setPadding(Ui.dp(c, 4), Ui.dp(c, 4), Ui.dp(c, 4), Ui.dp(c, 4));
        if (labels == null) {
            input = Ui.textPole(c, placeholder, 1);
            input.setBackground(null);
            input.setMinWidth(Ui.dp(c, 90));
            input.setSingleLine(true);
            input.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
            input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            input.addTextChangedListener(Ui.onText(text -> {
                if (text.contains(",")) commit();
            }));
            input.setOnEditorActionListener((v, action, e) -> {
                commit();
                return true;
            });
            input.setOnFocusChangeListener((v, focused) -> {
                if (!focused) commit();
            });
            setOnClickListener(v -> {
                input.requestFocus();
                Ui.showKeyboard(input);
            });
        } else {
            input = null;
            setOnClickListener(v -> open());
        }
        rebuild();
    }

    List<String> values() {
        return new ArrayList<>(chosen);
    }

    void setListener(Consumer<List<String>> l) {
        listener = l;
    }

    private void commit() {
        String text = input.getText().toString();
        if (text.isBlank()) return;
        boolean added = false;
        for (String part : text.split(",")) {
            String key = part.trim();
            if (!key.isEmpty() && !chosen.contains(key)) {
                chosen.add(key);
                added = true;
            }
        }
        input.setText("");
        if (added) changed();
    }

    private void changed() {
        rebuild();
        listener.accept(values());
    }

    private void rebuild() {
        Context c = getContext();
        removeAllViews();
        for (String value : chosen) addView(chip(value));
        if (input != null) {
            input.setHint(chosen.isEmpty() ? placeholder : "");
            addView(input);
        } else if (chosen.isEmpty()) {
            TextView hint = Ui.body(c, placeholder);
            hint.setTextColor(0x80DCDCD2);
            hint.setPadding(Ui.dp(c, 2), Ui.dp(c, 2), Ui.dp(c, 2), Ui.dp(c, 2));
            addView(hint);
        }
    }

    private String label(String value) {
        int i = values == null ? -1 : values.indexOf(value);
        return i < 0 || labels == null ? value : labels.get(i);
    }

    /** {@code .select2-selection__choice}. */
    private View chip(String value) {
        Context c = getContext();
        LinearLayout chip = Ui.row(c);
        chip.setBackground(Ui.box(c, Fluff.BLUR_TINT, 5));
        chip.setPadding(0, 0, Ui.dp(c, 6), 0);
        TextView remove = Ui.icon(c, Icon.XMARK, Fluff.FONT * 0.75f, Fluff.BODY);
        remove.setAlpha(0.7f);
        remove.setPadding(Ui.dp(c, 6), Ui.dp(c, 3), Ui.dp(c, 5), Ui.dp(c, 3));
        Ui.clickable(remove, () -> {
            chosen.remove(value);
            changed();
        });
        chip.addView(remove);
        chip.addView(Ui.text(c, label(value), Fluff.FONT * 0.9f, Fluff.BODY));
        return chip;
    }

    private void open() {
        Overlay overlay = Overlay.of(this);
        if (overlay == null) return;
        Context c = getContext();
        LinearLayout list = Ui.column(c);
        for (String value : values) {
            if (chosen.contains(value)) continue;
            TextView item = Ui.body(c, label(value));
            item.setPadding(Ui.dp(c, 8), Ui.dp(c, 8), Ui.dp(c, 8), Ui.dp(c, 8));
            Ui.clickable(item, () -> {
                overlay.dismiss();
                chosen.add(value);
                changed();
            });
            list.addView(item, Ui.fill());
        }
        if (list.getChildCount() == 0) {
            TextView none = Ui.text(c, values.isEmpty() ? "No options" : "Everything is chosen", Fluff.FONT, Fluff.EM);
            none.setGravity(Gravity.CENTER);
            none.setPadding(Ui.dp(c, 8), Ui.dp(c, 8), Ui.dp(c, 8), Ui.dp(c, 8));
            list.addView(none, Ui.fill());
        }
        ScrollView scroll = new ScrollView(c);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.addView(list);
        scroll.setBackground(Ui.box(c, Fluff.BLUR_TINT, 5));
        scroll.setClipToOutline(true);
        overlay.showUnder(scroll, this);
    }
}
