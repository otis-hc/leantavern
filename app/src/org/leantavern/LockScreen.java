package org.leantavern;

import android.content.Context;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * What shows while the data is closed. Unlocking is the one thing on screen; erasing is a page of
 * its own, reached by a small link at the bottom, and needs a word typed out.
 */
final class LockScreen {
    private LockScreen() {}

    /** Typed to confirm erasing. */
    static final String ERASE_WORD = "ERASE";
    /** A quick open (no authentication) shows nothing; a slower one, the logo. */
    private static final long LOGO_DELAY_MS = 400;
    private static final int LOGO_DP = 72;

    /** While the data opens. */
    static View opening(Context c) {
        FrameLayout page = new FrameLayout(c);
        Logo logo = new Logo(c, LOGO_DP);
        logo.setAlpha(0);
        page.addView(logo, Ui.frame(-2, -2, Gravity.CENTER));
        logo.postDelayed(() -> Anim.fadeIn(logo, Anim.DRAWER), LOGO_DELAY_MS);
        return page;
    }

    /**
     * Locked, behind a fingerprint, face or the screen lock: {@code problem} null. Otherwise
     * opening failed, and {@code problem} says why.
     */
    static View locked(Context c, String problem, Runnable unlock, Runnable erase) {
        FrameLayout screen = new FrameLayout(c);
        FrameLayout page = new FrameLayout(c);
        boolean failed = problem != null;
        // Equal spacers keep the logo dead center, where opening showed it: only what's under it is new.
        LinearLayout col = Ui.column(c);
        col.setGravity(Gravity.CENTER_HORIZONTAL);
        col.addView(new View(c), new LinearLayout.LayoutParams(-1, 0, 1));
        col.addView(new Logo(c, LOGO_DP), Ui.wrap());
        LinearLayout below = centered(c);
        below.addView(centeredText(Ui.h3(c, "LeanTavern is locked")), Ui.margins(c, Ui.fill(), 0, 24, 0, 0));
        if (failed) {
            android.text.SpannableStringBuilder why = new android.text.SpannableStringBuilder(
                    Markup.icon(Icon.TRIANGLE_EXCLAMATION));
            why.setSpan(new android.text.style.ForegroundColorSpan(Fluff.QUOTE), 0, 1, 0);
            why.append("  ").append(problem);
            below.addView(centeredText(Ui.text(c, why, Fluff.FONT * 0.9f, Fluff.EM)), Ui.margins(c, Ui.fill(), 0, 8, 0, 0));
        }
        TextView button = Ui.menuButton(c, failed ? Icon.REPEAT : Icon.UNLOCK, failed ? "Try again" : "Unlock", unlock);
        button.setBackground(Ui.box(c, Fluff.GREY30, 10));
        button.setTextSize(Fluff.FONT * 1.1f);
        button.setMinWidth(Ui.dp(c, 220));
        button.setMinHeight(Ui.dp(c, 48));
        below.addView(button, Ui.margins(c, Ui.wrap(), 0, 28, 0, 0));
        col.addView(below, new LinearLayout.LayoutParams(-1, 0, 1));
        page.addView(col, new FrameLayout.LayoutParams(-1, -1));
        Anim.fadeIn(below, Anim.DRAWER);

        TextView cant = Ui.text(c, "Can't unlock?", Fluff.FONT * 0.85f, Fluff.EM);
        cant.setPadding(Ui.dp(c, 16), Ui.dp(c, 12), Ui.dp(c, 16), Ui.dp(c, 12));
        Ui.clickable(cant, () -> show(screen, erasePage(c, () -> show(screen, page), erase)));
        page.addView(cant, Ui.margins(c, Ui.frame(-2, -2, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL), 0, 0, 0, 16));
        show(screen, page);
        return screen;
    }

    /** "Erase all data": what it means, then the word to type before the button does anything. */
    static View erasePage(Context c, Runnable back, Runnable erase) {
        FrameLayout page = new FrameLayout(c);
        TextView backButton = Ui.menuButton(c, Icon.ARROW_LEFT, "Back", back);
        page.addView(backButton, Ui.margins(c, Ui.frame(-2, -2, Gravity.TOP | Gravity.START), 12, 12, 0, 0));

        LinearLayout col = centered(c);
        col.addView(Ui.icon(c, Icon.TRIANGLE_EXCLAMATION, 40, Fluff.RED_WARNING),
                Ui.margins(c, Ui.wrap(), 0, 0, 0, 16));
        col.addView(centeredText(Ui.h3(c, "Erase all data?")), Ui.margins(c, Ui.fill(), 0, 0, 0, 10));
        col.addView(centeredText(Ui.text(c, "Deletes every character, chat, setting and API key. No undo.", Fluff.FONT * 0.9f, Fluff.BODY)), Ui.margins(c, Ui.fill(), 0, 0, 0, 20));
        col.addView(centeredText(Ui.text(c, "Type " + ERASE_WORD + " to confirm:", Fluff.FONT * 0.85f, Fluff.EM)),
                Ui.margins(c, Ui.fill(), 0, 0, 0, 6));
        EditText word = Ui.textPole(c, ERASE_WORD, 1);
        word.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        word.setGravity(Gravity.CENTER);
        col.addView(word, Ui.margins(c, Ui.fill(), 0, 0, 0, 16));
        TextView confirm = Ui.menuButton(c, Icon.TRASH_CAN, "Erase everything", null);
        confirm.setBackground(Ui.box(c, Fluff.CRIMSON70, 5));
        confirm.setMinHeight(Ui.dp(c, 44));
        armed(confirm, false);
        word.addTextChangedListener(Ui.onText(t -> armed(confirm, t.trim().equalsIgnoreCase(ERASE_WORD))));
        Ui.clickable(confirm, () -> {
            if (word.getText().toString().trim().equalsIgnoreCase(ERASE_WORD)) erase.run();
        });
        col.addView(confirm, Ui.fill());
        page.addView(col, Ui.frame(-1, -2, Gravity.CENTER));
        return page;
    }

    private static void armed(TextView button, boolean on) {
        button.setAlpha(on ? 1 : 0.35f);
        button.setEnabled(on);
    }

    private static LinearLayout centered(Context c) {
        LinearLayout col = Ui.column(c);
        col.setGravity(Gravity.CENTER_HORIZONTAL);
        col.setPadding(Ui.dp(c, 32), 0, Ui.dp(c, 32), 0);
        return col;
    }

    /** Centered, in even lines: no word left alone on the last one. */
    private static TextView centeredText(TextView t) {
        t.setGravity(Gravity.CENTER);
        t.setBreakStrategy(android.text.Layout.BREAK_STRATEGY_BALANCED);
        return t;
    }

    private static void show(FrameLayout screen, View page) {
        screen.removeAllViews();
        screen.addView(page, new FrameLayout.LayoutParams(-1, -1));
    }
}
