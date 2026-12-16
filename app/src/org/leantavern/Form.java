package org.leantavern;

import android.content.Context;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.math.BigDecimal;
import java.util.List;
import java.util.function.Consumer;

/**
 * Builds a settings panel top to bottom. Controls given a key read their
 * value from {@link Settings} and write it back on change.
 */
final class Form {
    /** A numeric setting: its range, step and default. */
    record Spec(String key, String label, double min, double max, double step, double def) {}

    final Context c;
    final Settings settings;
    private final LinearLayout root;

    Form(Context c, Settings settings) {
        this(c, settings, Ui.column(c));
    }

    private Form(Context c, Settings settings, LinearLayout root) {
        this.c = c;
        this.settings = settings;
        this.root = root;
    }

    LinearLayout view() {
        return root;
    }

    ScrollView scroll() {
        ScrollView s = new ScrollView(c);
        s.setVerticalScrollBarEnabled(false);
        s.addView(root);
        return s;
    }

    <V extends View> V add(V v) {
        root.addView(v, Ui.fill());
        return v;
    }

    <V extends View> V add(V v, LinearLayout.LayoutParams lp) {
        root.addView(v, lp);
        return v;
    }

    // --- Text ---

    TextView h3(String text) {
        return add(Ui.h3(c, text));
    }

    TextView h4(String text) {
        return add(Ui.h4(c, text));
    }

    /** Muted helper text ({@code <small>} / {@code .toggle-description}). */
    TextView note(String text) {
        TextView t = balanced(Ui.text(c, text, Fluff.FONT * 0.85f, Fluff.EM));
        return add(t, Ui.margins(c, Ui.fill(), 0, 2, 0, 4));
    }

    /** Wraps into even lines, so a narrow screen doesn't leave one word on a line of its own. */
    private static TextView balanced(TextView t) {
        t.setBreakStrategy(android.text.Layout.BREAK_STRATEGY_BALANCED);
        return t;
    }

    /** A section title bar; {@code end} views sit on its right. */
    LinearLayout standout(String title, View... end) {
        LinearLayout bar = Ui.row(c);
        bar.setBackground(Ui.standout(c));
        bar.setPadding(Ui.dp(c, 5), Ui.dp(c, 3), Ui.dp(c, 5), Ui.dp(c, 3));
        bar.addView(Ui.bold(Ui.body(c, title)), Ui.weight(1));
        for (View v : end) bar.addView(v, Ui.margins(c, Ui.wrap(), 3, 0, 0, 0));
        return add(bar, Ui.margins(c, Ui.fill(), 0, 5, 0, 5));
    }

    // --- Controls ---

    /** {@code label.checkbox_label}. */
    Check check(String key, String label, boolean def) {
        return checkNote(key, label, def, null);
    }

    Check checkNote(String key, String label, boolean def, String note) {
        Check box = new Check(c, key == null ? def : settings.flag(key, def));
        if (key != null) box.setListener(v -> settings.put(key, v));
        row(box, label, note);
        return box;
    }

    /** A check or radio with its label (and note) beside it; tapping the row toggles it. */
    private void row(Check box, String label, String note) {
        LinearLayout r = Ui.row(c);
        r.setGravity(Gravity.TOP);
        r.addView(box, Ui.margins(c, new LinearLayout.LayoutParams(-2, -2), 0, 3, 8, 0));
        LinearLayout texts = Ui.column(c);
        texts.addView(balanced(Ui.text(c, label, Fluff.FONT * 0.9f, Fluff.BODY)));
        if (note != null) {
            TextView small = balanced(Ui.text(c, note, Fluff.FONT * 0.8f, Fluff.EM));
            texts.addView(small, Ui.margins(c, Ui.fill(), 0, 2, 0, 0));
        }
        r.addView(texts, Ui.weight(1));
        // No ripple: unbounded by a box, it washes over the whole note. The tick is the feedback.
        r.setOnClickListener(v -> box.setChecked(!box.isChecked(), true));
        add(r, Ui.margins(c, Ui.fill(), 0, 3, 0, 3));
    }

    /** Radio buttons: one of {@code options} (stored by name), each with an optional note. */
    void radio(String key, List<String> options, List<String> notes, String def) {
        List<Check> boxes = new java.util.ArrayList<>();
        String chosen = settings.string(key, def);
        for (int i = 0; i < options.size(); i++) {
            String option = options.get(i);
            Check box = new Check(c, option.equals(chosen), true);
            boxes.add(box);
            box.setListener(on -> {
                if (!on) {
                    box.setChecked(true, false);
                    return;
                }
                for (Check other : boxes) if (other != box) other.setChecked(false, false);
                settings.put(key, option);
            });
            row(box, option, notes == null ? null : notes.get(i));
        }
    }

    Select select(String key, List<String> options, String def) {
        return add(choice(key, options, def), Ui.poleMargins(c));
    }

    /** A bound select, not yet placed. */
    Select choice(String key, List<String> options, String def) {
        Select s = new Select(c, options, Math.max(0, options.indexOf(settings.string(key, def))));
        s.setListener(i -> settings.put(key, options.get(i)));
        return s;
    }

    /** "Label: [select]" on one line, as in User Settings. */
    Select labeledSelect(String label, String key, List<String> options, String def) {
        Select s = choice(key, options, def);
        LinearLayout r = Ui.row(c);
        r.addView(Ui.body(c, label), Ui.margins(c, Ui.wrap(), 0, 0, 8, 0));
        r.addView(s, Ui.weight(1));
        add(r, Ui.margins(c, Ui.fill(), 0, 3, 0, 3));
        return s;
    }

    EditText input(String key, String hint) {
        return bind(add(Ui.textPole(c, hint, 1), Ui.poleMargins(c)), key);
    }

    EditText textarea(String key, String hint, int lines) {
        return textarea(key, hint, lines, "");
    }

    /** {@code def}: the text shown until the user changes it (the setting's default). */
    EditText textarea(String key, String hint, int lines, String def) {
        return bind(add(Ui.textPole(c, hint, lines), Ui.poleMargins(c)), key, def);
    }

    /** A whole number, typed on the number pad. */
    EditText number(String key, String def) {
        return add(numberField(key, def), Ui.poleMargins(c));
    }

    /** {@link #number}, not yet placed. */
    EditText numberField(String key, String def) {
        return numberField(key, def, true, null);
    }

    /**
     * {@code committed} runs once the number is done with (the field left, or the keyboard's action
     * key), after a blank one has gone back to its default.
     */
    EditText numberField(String key, String def, boolean signed, Runnable committed) {
        EditText e = bind(Ui.textPole(c, def, 1), key, def);
        e.setInputType(InputType.TYPE_CLASS_NUMBER | (signed ? InputType.TYPE_NUMBER_FLAG_SIGNED : 0));
        // Left empty (or just "-"), the field goes back to its default instead of sitting blank.
        Runnable restore = () -> {
            try {
                Long.parseLong(e.getText().toString().trim());
            } catch (NumberFormatException invalid) {
                e.setText(def);
            }
            if (committed != null) committed.run();
        };
        e.setOnFocusChangeListener((v, focused) -> {
            if (!focused) restore.run();
        });
        e.setOnEditorActionListener((v, action, event) -> {
            restore.run();
            return false;
        });
        return e;
    }

    EditText bind(EditText e, String key) {
        return bind(e, key, "");
    }

    EditText bind(EditText e, String key, String def) {
        if (key == null) return e;
        Object saved = settings.get(key);
        e.setText(saved == null ? def : String.valueOf(saved));
        e.addTextChangedListener(Ui.onText(text -> settings.put(key, text)));
        return e;
    }

    /** Small-labeled controls side by side, sharing the width. */
    void cells(String[] labels, View... controls) {
        LinearLayout r = Ui.row(c);
        r.setGravity(Gravity.TOP);
        for (int i = 0; i < controls.length; i++) {
            LinearLayout cell = Ui.column(c);
            cell.addView(Ui.text(c, labels[i], Fluff.FONT * 0.85f, Fluff.BODY), Ui.fill());
            cell.addView(controls[i], Ui.margins(c, Ui.fill(), 0, 3, 0, 0));
            r.addView(cell, Ui.margins(c, Ui.weight(1), i == 0 ? 0 : 4, 0, i == controls.length - 1 ? 0 : 4, 0));
        }
        add(r, Ui.margins(c, Ui.fill(), 0, 4, 0, 4));
    }

    /** Labeled sliders in a grid of {@code columns}, each with its number box underneath. */
    void sliders(int columns, Spec... specs) {
        LinearLayout line = null;
        for (int i = 0; i < specs.length; i++) {
            if (i % columns == 0) {
                line = Ui.row(c);
                line.setGravity(Gravity.TOP);
                add(line, Ui.margins(c, Ui.fill(), 0, 4, 0, 4));
            }
            line.addView(neoSlider(specs[i]), Ui.margins(c, Ui.weight(1), 4, 0, 4, 0));
        }
        if (specs.length % columns != 0) {
            for (int i = specs.length % columns; i < columns; i++) line.addView(new View(c), Ui.margins(c, new LinearLayout.LayoutParams(0, 0, 1), 4, 0, 4, 0));
        }
    }

    private View neoSlider(Spec spec) {
        LinearLayout col = Ui.column(c);
        TextView title = Ui.text(c, spec.label(), Fluff.FONT * 0.85f, Fluff.BODY);
        title.setGravity(Gravity.CENTER);
        col.addView(title, Ui.fill());
        Slider slider = new Slider(c, spec.min(), spec.max(), spec.step(), settings.number(spec.key(), spec.def()));
        col.addView(slider, Ui.margins(c, Ui.fill(), 0, 4, 0, 0));
        EditText counter = counter(spec, slider);
        counter.setBackground(Ui.box(c, Fluff.BLACK30, 3));
        col.addView(counter, Ui.fill());
        return col;
    }

    /** {@code .range-block}: title above, slider and number side by side (Chat Completion's layout). */
    void rangeBlock(Spec spec) {
        TextView title = Ui.text(c, spec.label(), Fluff.FONT, Fluff.BODY);
        title.setGravity(Gravity.CENTER);
        add(title, Ui.margins(c, Ui.fill(), 0, 6, 0, 2));
        LinearLayout r = Ui.row(c);
        Slider slider = new Slider(c, spec.min(), spec.max(), spec.step(), settings.number(spec.key(), spec.def()));
        r.addView(slider, Ui.weight(5));
        r.addView(counter(spec, slider), Ui.margins(c, Ui.weight(1.4f), 8, 0, 0, 0));
        add(r);
    }

    private EditText counter(Spec spec, Slider slider) {
        EditText counter = Ui.textPole(c, "", 1);
        counter.setGravity(Gravity.CENTER);
        counter.setPadding(Ui.dp(c, 4), Ui.dp(c, 3), Ui.dp(c, 4), Ui.dp(c, 3));
        counter.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL
                | (spec.min() < 0 ? InputType.TYPE_NUMBER_FLAG_SIGNED : 0));
        counter.setText(format(slider.value(), spec.step()));
        slider.setListener(v -> {
            counter.setText(format(v, spec.step()));
            settings.put(spec.key(), v);
        });
        // Typed values count at once, so closing the drawer mid-edit keeps them.
        counter.addTextChangedListener(Ui.onText(text -> {
            if (!counter.hasFocus()) return;
            try {
                double v = Double.parseDouble(text.trim());
                if (v < spec.min() || v > spec.max()) return;
                slider.setValue(v, false);
                settings.put(spec.key(), slider.value());
            } catch (NumberFormatException e) {
                // Half-typed ("", "-", "."): wait for more.
            }
        }));
        Runnable settle = () -> {
            try {
                slider.setValue(Double.parseDouble(counter.getText().toString().trim()), true);
            } catch (NumberFormatException e) {
                // Unparseable: back to the slider's value below.
            }
            counter.setText(format(slider.value(), spec.step()));
        };
        counter.setOnFocusChangeListener((v, focused) -> {
            if (!focused) settle.run();
        });
        counter.setOnEditorActionListener((v, action, event) -> {
            settle.run();
            return false;
        });
        return counter;
    }

    static String format(double v, double step) {
        int scale = Math.max(0, BigDecimal.valueOf(step).stripTrailingZeros().scale());
        return BigDecimal.valueOf(v).setScale(scale, java.math.RoundingMode.HALF_UP).toPlainString();
    }

    // --- Structure ---

    /** {@code .inline-drawer}: a header that folds its content; collapsed unless {@code open}. */
    Form drawer(String title, boolean standout, boolean open, Consumer<Form> body) {
        Form inner = new Form(c, settings);
        body.accept(inner);
        LinearLayout header = Ui.row(c);
        // Only a standout bar needs side padding; a plain title lines up with the labels under it.
        int side = standout ? Ui.dp(c, 5) : 0;
        header.setPadding(side, Ui.dp(c, 5), side, Ui.dp(c, 5));
        if (standout) header.setBackground(Ui.standout(c));
        header.addView(Ui.bold(Ui.body(c, title)), Ui.weight(1));
        TextView chevron = Ui.icon(c, open ? Icon.CIRCLE_CHEVRON_UP : Icon.CIRCLE_CHEVRON_DOWN, 22, Fluff.BODY);
        chevron.setAlpha(0.75f);
        Ui.roomy(chevron);
        LinearLayout.LayoutParams at = Ui.wrap();
        // roomy() leaves a tenth of the glyph free on each side; a plain title's chevron still ends at the edge.
        if (!standout) at.rightMargin = -Math.round(chevron.getTextSize() * 0.1f);
        header.addView(chevron, at);
        LinearLayout content = inner.view();
        content.setVisibility(open ? View.VISIBLE : View.GONE);
        boolean[] shown = {open};
        Ui.clickable(header, () -> {
            boolean show = shown[0] = !shown[0];
            Anim.slide(content, show);
            chevron.setText(String.valueOf(show ? Icon.CIRCLE_CHEVRON_UP : Icon.CIRCLE_CHEVRON_DOWN));
        });
        add(header, Ui.margins(c, Ui.fill(), 0, 4, 0, 0));
        add(content, Ui.margins(c, Ui.fill(), 0, 0, 0, 4));
        return inner;
    }

    /** A titled select with icon buttons (preset and template pickers). */
    Select presetRow(String key, List<String> options, char... icons) {
        LinearLayout r = Ui.row(c);
        Select s = new Select(c, options, Math.max(0, options.indexOf(settings.string(key, ""))));
        s.setListener(i -> settings.put(key, options.get(i)));
        r.addView(s, Ui.weight(1));
        for (char icon : icons) r.addView(Ui.menuButton(c, icon, null, null), Ui.margins(c, Ui.wrap(), 4, 0, 0, 0));
        add(r, Ui.margins(c, Ui.fill(), 0, 4, 0, 4));
        return s;
    }

    /** A plain row of menu buttons. */
    LinearLayout buttons(View... buttons) {
        LinearLayout r = Ui.row(c);
        for (View b : buttons) r.addView(b, Ui.buttonMargins(c));
        return add(r);
    }

    /** Menu buttons sharing the row's width equally, so they line up instead of wrapping. */
    LinearLayout spread(View... buttons) {
        LinearLayout r = Ui.row(c);
        for (int i = 0; i < buttons.length; i++) {
            r.addView(buttons[i], Ui.margins(c, Ui.weight(1), i == 0 ? 0 : 3, 5, i == buttons.length - 1 ? 0 : 3, 5));
        }
        return add(r, Ui.fill());
    }

    TextView button(char icon, String label, Runnable onClick) {
        return Ui.menuButton(c, icon, label, onClick);
    }
}
