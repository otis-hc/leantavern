package org.leantavern;

import android.animation.StateListAnimator;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.textclassifier.TextClassifier;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

/** The UI's building blocks (menu buttons, text fields, headers) on platform views. */
final class Ui {
    private Ui() {}

    static int dp(Context c, float dp) {
        return Math.round(dp * c.getResources().getDisplayMetrics().density);
    }

    // --- Text ---

    static TextView text(Context c, CharSequence s, float sp, int color) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        t.setTypeface(Fluff.font(false, false));
        t.setIncludeFontPadding(false);
        t.setLineSpacing(0, 1.15f);
        return t;
    }

    static TextView body(Context c, CharSequence s) {
        return text(c, s, Fluff.FONT, Fluff.BODY);
    }

    static TextView small(Context c, CharSequence s) {
        return text(c, s, Fluff.FONT * 0.85f, Fluff.BODY);
    }

    static TextView bold(TextView t) {
        t.setTypeface(Fluff.font(true, false));
        return t;
    }

    static TextView h3(Context c, CharSequence s) {
        return bold(text(c, s, 19, Fluff.BODY));
    }

    static TextView h4(Context c, CharSequence s) {
        TextView t = bold(text(c, s, Fluff.FONT, Fluff.BODY));
        t.setPadding(0, dp(c, 5), 0, dp(c, 3));
        return t;
    }

    static TextView oneLine(TextView t) {
        t.setSingleLine(true);
        t.setEllipsize(TextUtils.TruncateAt.END);
        return t;
    }

    static TextView icon(Context c, char glyph, float sp, int color) {
        TextView t = new TextView(c);
        t.setText(Markup.icon(glyph));
        t.setTypeface(Fluff.icons());
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        t.setGravity(Gravity.CENTER);
        t.setIncludeFontPadding(false);
        return t;
    }

    /**
     * Widens an icon's text box past its glyph: TextView clips to that box, and round glyphs touch
     * their advance, so their antialiased edge would be cut flat.
     */
    static TextView roomy(TextView icon) {
        icon.setMinWidth(Math.round(icon.getTextSize() * 1.2f));
        return icon;
    }

    /** A bare, half-transparent icon button. */
    static TextView iconButton(Context c, char glyph, float sp, CharSequence name, Runnable onClick) {
        TextView t = named(icon(c, glyph, sp, Fluff.BODY), name);
        dim(t, 0.5f);
        t.setPadding(dp(c, 3), dp(c, 3), dp(c, 3), dp(c, 3));
        clickable(t, onClick);
        return t;
    }

    /**
     * Rests at {@code alpha}, and lights up fully while pressed, hovered, focused or activated, in
     * place of a ripple: on a bare icon that's a box around it, and too faint to see at its alpha.
     */
    static <V extends View> V dim(V v, float alpha) {
        v.setAlpha(alpha);
        if (v.getForeground() instanceof RippleDrawable) v.setForeground(null);
        StateListAnimator states = new StateListAnimator();
        for (int lit : new int[] {android.R.attr.state_pressed, android.R.attr.state_hovered,
                android.R.attr.state_focused, android.R.attr.state_activated}) {
            states.addState(new int[] {lit}, new Fade(v, 1));
        }
        states.addState(new int[0], new Fade(v, alpha));
        v.setStateListAnimator(states);
        return v;
    }

    /** Reads Reduced Motion as it starts: the setting can change while the view lives on. */
    private static final class Fade extends ValueAnimator {
        private final View view;
        private final float to;

        Fade(View view, float to) {
            this.view = view;
            this.to = to;
            addUpdateListener(a -> view.setAlpha((float) a.getAnimatedValue()));
        }

        @Override
        public void start() {
            setFloatValues(view.getAlpha(), to);
            setDuration(Anim.reduced ? 0 : Anim.FAST);
            super.start();
        }
    }

    /** Names an icon-only control: TalkBack reads it, a long press shows it. */
    static <V extends View> V named(V v, CharSequence name) {
        v.setContentDescription(name);
        v.setTooltipText(name);
        return v;
    }

    // --- Layout ---

    static LinearLayout column(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    static LinearLayout row(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }

    static LinearLayout.LayoutParams wrap() {
        return new LinearLayout.LayoutParams(-2, -2);
    }

    static LinearLayout.LayoutParams fill() {
        return new LinearLayout.LayoutParams(-1, -2);
    }

    static LinearLayout.LayoutParams weight(float w) {
        return new LinearLayout.LayoutParams(0, -2, w);
    }

    static <T extends ViewGroup.MarginLayoutParams> T margins(Context c, T lp, int l, int t, int r, int b) {
        lp.setMargins(dp(c, l), dp(c, t), dp(c, r), dp(c, b));
        return lp;
    }

    /** A grid tile (or the blank filling a last row): gutters between tiles, none at the edges. */
    static LinearLayout.LayoutParams gridCell(Context c, int column, int perRow) {
        return margins(c, weight(1), column == 0 ? 0 : 2, 2, column == perRow - 1 ? 0 : 2, 2);
    }

    static FrameLayout.LayoutParams frame(int w, int h, int gravity) {
        return new FrameLayout.LayoutParams(w, h, gravity);
    }

    static View divider(Context c) {
        View v = new View(c);
        v.setBackgroundColor(Fluff.BORDER);
        v.setLayoutParams(new LinearLayout.LayoutParams(-1, Math.max(1, dp(c, 1))));
        return v;
    }

    // --- Backgrounds ---

    static GradientDrawable box(Context c, int fill, float radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(dp(c, radiusDp));
        d.setStroke(Math.max(1, dp(c, 1)), Fluff.BORDER);
        return d;
    }

    /** A menu button's box outlined in gold: the chosen one of a few. */
    static GradientDrawable chosenBox(Context c) {
        GradientDrawable d = box(c, Fluff.BLUR_TINT, 5);
        d.setStroke(Math.max(1, dp(c, 1)), Fluff.GOLDEN);
        return d;
    }

    /** The dark gradient bar with a hint of the quote color at its edge. */
    static GradientDrawable standout(Context c) {
        GradientDrawable d = new GradientDrawable(GradientDrawable.Orientation.TR_BL,
                new int[] {Fluff.QUOTE & 0x55FFFFFF, Fluff.BLACK70, Fluff.BLACK70, Fluff.GREY30A, Fluff.WHITE30});
        d.setCornerRadius(dp(c, 10));
        d.setStroke(Math.max(1, dp(c, 1)), Fluff.BORDER);
        return d;
    }

    /** Marked sensitive, so Android 13+ keeps it out of the clipboard preview. */
    static void copy(Context c, String text) {
        android.content.ClipData clip = android.content.ClipData.newPlainText("text", text);
        android.os.PersistableBundle extras = new android.os.PersistableBundle();
        extras.putBoolean("android.content.extra.IS_SENSITIVE", true);
        clip.getDescription().setExtras(extras);
        c.getSystemService(android.content.ClipboardManager.class).setPrimaryClip(clip);
    }

    static void showKeyboard(View field) {
        field.getContext().getSystemService(android.view.inputmethod.InputMethodManager.class).showSoftInput(field, 0);
    }

    static void hideKeyboard(View field) {
        field.getContext().getSystemService(android.view.inputmethod.InputMethodManager.class)
                .hideSoftInputFromWindow(field.getWindowToken(), 0);
    }

    static <V extends View> V clickable(V v, Runnable onClick) {
        if (onClick != null) v.setOnClickListener(x -> onClick.run());
        v.setClickable(true);
        // A dimmed control lights up instead (see dim).
        if (v.getForeground() == null && v.getStateListAnimator() == null) v.setForeground(pressed(v));
        return v;
    }

    /**
     * A light ripple on touch or hover, inside the view's rounded box; without one, rounded to nest
     * inside a menu's corners (10dp, less its 2dp padding).
     */
    private static RippleDrawable pressed(View v) {
        GradientDrawable mask = new GradientDrawable();
        mask.setColor(0xFFFFFFFF);
        mask.setCornerRadius(v.getBackground() instanceof GradientDrawable bg ? bg.getCornerRadius() : dp(v.getContext(), 8));
        return new RippleDrawable(
                android.content.res.ColorStateList.valueOf(0x26FFFFFF), null, mask);
    }

    // --- Controls ---

    /** A row of a popup menu: icon and label, half-transparent. */
    static LinearLayout menuItem(Context c, char glyph, CharSequence label, Runnable onClick) {
        LinearLayout item = row(c);
        item.setPadding(dp(c, 8), dp(c, 8), dp(c, 14), dp(c, 8));
        item.addView(icon(c, glyph, Fluff.FONT * 1.1f, Fluff.BODY), new LinearLayout.LayoutParams(dp(c, 20), -2));
        TextView text = oneLine(text(c, label, Fluff.FONT * 1.05f, Fluff.BODY));
        // A long user-given label (a connection's or dice's name) doesn't widen the whole menu.
        text.setMaxWidth(dp(c, 220));
        item.addView(text, margins(c, wrap(), 10, 0, 0, 0));
        return clickable(item, onClick);
    }

    /** A menu button with a label, an icon, or both. */
    static TextView menuButton(Context c, char glyph, CharSequence label, Runnable onClick) {
        TextView t = text(c, label == null ? "" : label, Fluff.FONT, Fluff.BODY);
        if (glyph != 0) {
            CharSequence icon = Markup.icon(glyph);
            t.setText(label == null ? icon : TextUtils.concat(icon, "  ", label));
        }
        t.setBackground(box(c, Fluff.BLUR_TINT, 5));
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(c, 6), dp(c, 4), dp(c, 6), dp(c, 4));
        t.setMinWidth(dp(c, label == null ? 30 : 0));
        t.setMinHeight(dp(c, 28));
        return clickable(t, onClick);
    }

    /** A menu button with only an icon, named for what it does. */
    static TextView toolButton(Context c, char glyph, CharSequence name, Runnable onClick) {
        return named(menuButton(c, glyph, null, onClick), name);
    }

    static LinearLayout.LayoutParams buttonMargins(Context c) {
        return margins(c, wrap(), 0, 5, 5, 5);
    }

    /** A text field. */
    static EditText textPole(Context c, CharSequence hint, int minLines) {
        EditText e = new EditText(c);
        e.setTextSize(TypedValue.COMPLEX_UNIT_SP, Fluff.FONT);
        e.setTypeface(Fluff.font(false, false));
        e.setTextColor(Fluff.BODY);
        e.setHintTextColor(0x80DCDCD2);
        e.setHint(hint);
        e.setBackground(box(c, Fluff.BLACK30, 5));
        e.setPadding(dp(c, 5), dp(c, 3), dp(c, 5), dp(c, 3));
        e.setIncludeFontPadding(false);
        e.setMinHeight(0);
        e.setMinimumHeight(0);
        e.setGravity(Gravity.TOP | Gravity.START);
        // Keep typed text out of the keyboard's learned words, the autofill service and the system's
        // text classifier (selection actions, which can run in another app).
        e.setImeOptions(e.getImeOptions() | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        e.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        e.setTextClassifier(TextClassifier.NO_OP);
        if (minLines > 1) {
            e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                    | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
            e.setMinLines(minLines);
            e.setSingleLine(false);
        } else {
            e.setInputType(InputType.TYPE_CLASS_TEXT);
            e.setMaxLines(1);
            // As tall as a Select, so inputs and selects side by side line up.
            e.setMinHeight(dp(c, 28));
            e.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        }
        return e;
    }

    static TextWatcher onText(java.util.function.Consumer<String> changed) {
        return new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {}

            @Override
            public void afterTextChanged(Editable s) {
                changed.accept(s.toString());
            }
        };
    }

    static LinearLayout.LayoutParams poleMargins(Context c) {
        return margins(c, fill(), 0, 5, 0, 5);
    }
}
