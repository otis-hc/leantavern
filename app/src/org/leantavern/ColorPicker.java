package org.leantavern;

import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.text.InputType;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.text.style.TypefaceSpan;
import android.view.Gravity;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.Locale;

/** A theme color: a button showing it, and the popup that changes it by hue, saturation and brightness, or by hex. */
final class ColorPicker {
    private ColorPicker() {}

    /** {@code color}'s button; {@code changed} runs once a new color is saved. */
    static TextView button(Shell shell, Fluff.Themed color, Runnable changed) {
        Context c = shell.c;
        TextView b = Ui.menuButton(c, (char) 0, color.label(), () -> show(shell, color, changed));
        b.setCompoundDrawablesRelative(swatch(c, color.of(shell.app.settings)), null, null, null);
        b.setCompoundDrawablePadding(Ui.dp(c, 8));
        // Beside its swatch: centered, the label would sit apart from it.
        b.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        b.setPadding(Ui.dp(c, 10), Ui.dp(c, 4), Ui.dp(c, 6), Ui.dp(c, 4));
        return b;
    }

    /** Ringed, so a color close to the background still shows. */
    private static GradientDrawable swatch(Context c, int color) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(color);
        d.setStroke(Math.max(1, Ui.dp(c, 1)), Fluff.EM);
        int size = Ui.dp(c, 16);
        d.setBounds(0, 0, size, size);
        return d;
    }

    static void show(Shell shell, Fluff.Themed color, Runnable changed) {
        Context c = shell.c;
        Settings settings = shell.app.settings;
        int[] picked = {color.of(settings)};
        LinearLayout body = Ui.column(c);

        TextView preview = Ui.text(c, "", Fluff.CHAT_FONT, Fluff.BODY);
        preview.setGravity(Gravity.CENTER);
        preview.setPadding(Ui.dp(c, 10), Ui.dp(c, 14), Ui.dp(c, 10), Ui.dp(c, 14));
        body.addView(preview, Ui.margins(c, Ui.fill(), 0, 0, 0, 8));

        float[] hsv = new float[3];
        Color.colorToHSV(picked[0], hsv);
        Slider hue = slider(c, body, "Hue", 360, hsv[0]);
        Slider saturation = slider(c, body, "Saturation", 100, hsv[1] * 100);
        Slider brightness = slider(c, body, "Brightness", 100, hsv[2] * 100);

        EditText hex = Ui.textPole(c, "#RRGGBB", 1);
        hex.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        hex.setGravity(Gravity.CENTER);
        body.addView(hex, Ui.poleMargins(c));

        // A color shown one way puts it in the others: the sliders don't round what was typed.
        boolean[] typing = {false};
        Runnable shown = () -> {
            paint(c, preview, color, picked[0]);
            if (!typing[0]) hex.setText(hex(picked[0]));
        };
        Slider.Listener moved = v -> {
            picked[0] = Color.HSVToColor(new float[] {(float) hue.value(), (float) saturation.value() / 100,
                    (float) brightness.value() / 100});
            shown.run();
        };
        hue.setListener(moved);
        saturation.setListener(moved);
        brightness.setListener(moved);
        hex.addTextChangedListener(Ui.onText(text -> {
            if (!hex.hasFocus()) return;
            Integer typed = Fluff.parseHex(text);
            if (typed == null) return;
            picked[0] = typed;
            Color.colorToHSV(typed, hsv);
            hue.setValue(hsv[0], false);
            saturation.setValue(hsv[1] * 100, false);
            brightness.setValue(hsv[2] * 100, false);
            typing[0] = true;
            shown.run();
            typing[0] = false;
        }));
        shown.run();

        LinearLayout buttons = Ui.row(c);
        buttons.setGravity(Gravity.CENTER);
        buttons.addView(Ui.menuButton(c, Icon.CHECK, "Save", () -> {
            shell.root.dismiss();
            save(settings, color, picked[0]);
            changed.run();
        }), Ui.buttonMargins(c));
        buttons.addView(Ui.menuButton(c, Icon.REPEAT, "Default", () -> {
            shell.root.dismiss();
            save(settings, color, color.def());
            changed.run();
        }), Ui.buttonMargins(c));
        buttons.addView(Ui.menuButton(c, (char) 0, "Cancel", shell.root::dismiss), Ui.buttonMargins(c));
        body.addView(buttons, Ui.fill());
        shell.root.show(Popups.frame(shell, color.label(), body), false);
    }

    private static Slider slider(Context c, LinearLayout body, String label, double max, double value) {
        body.addView(Ui.small(c, label), Ui.margins(c, Ui.fill(), 0, 4, 0, 0));
        Slider s = new Slider(c, 0, max, 1, value);
        body.addView(s, Ui.margins(c, Ui.fill(), 0, 2, 0, 4));
        return s;
    }

    /** A line of a message as the theme would show it: the picked color in its place, the rest as they are. */
    private static void paint(Context c, TextView preview, Fluff.Themed color, int picked) {
        int background = color == Fluff.BACKGROUND ? picked : Fluff.CHAT_TINT;
        preview.setBackground(Ui.box(c, background, 8));
        SpannableStringBuilder s = new SpannableStringBuilder();
        styled(s, "Marlo nods. ", color == Fluff.TEXT ? picked : Fluff.BODY, false);
        styled(s, "The fire crackles. ", color == Fluff.ITALICS ? picked : Fluff.ITALIC, true);
        styled(s, "\"Sit, friend.\"", color == Fluff.QUOTES ? picked : Fluff.QUOTE, false);
        preview.setText(s);
    }

    private static void styled(SpannableStringBuilder s, String text, int color, boolean italic) {
        int from = s.length();
        s.append(text);
        s.setSpan(new ForegroundColorSpan(color), from, s.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        if (italic) {
            s.setSpan(new TypefaceSpan(Fluff.font(false, true)), from, s.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
    }

    /** The default is stored as no setting, so a later change of default reaches it. */
    private static void save(Settings settings, Fluff.Themed color, int picked) {
        if (picked == color.def()) {
            settings.remove(color.key());
        } else {
            settings.put(color.key(), hex(picked));
        }
    }

    private static String hex(int color) {
        return String.format(Locale.ROOT, "#%06X", color & 0xFFFFFF);
    }
}
