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

    /** While the data opens. */
    static View opening(Context c) {
        FrameLayout page = new FrameLayout(c);
        Logo logo = new Logo(c, 72);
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
        LinearLayout col = centered(c);
        boolean failed = problem != null;
        col.addView(Ui.icon(c, failed ? Icon.TRIANGLE_EXCLAMATION : Icon.LOCK, 44, failed ? Fluff.QUOTE : Fluff.BODY),
                Ui.margins(c, Ui.wrap(), 0, 0, 0, 18));
        col.addView(centeredText(Ui.h3(c, failed ? "Couldn't open your data" : "LeanTavern is locked")),
                Ui.margins(c, Ui.fill(), 0, 0, 0, failed ? 8 : 28));
        if (failed) {
            col.addView(centeredText(Ui.text(c, problem, Fluff.FONT * 0.9f, Fluff.EM)), Ui.margins(c, Ui.fill(), 0, 0, 0, 28));
        }
        TextView button = Ui.menuButton(c, failed ? Icon.REPEAT : Icon.UNLOCK,
                failed ? "Try again" : "Unlock", unlock);
        button.setTextSize(Fluff.FONT * 1.1f);
        button.setMinWidth(Ui.dp(c, 200));
        button.setMinHeight(Ui.dp(c, 48));
        col.addView(button, Ui.wrap());
        page.addView(col, Ui.frame(-1, -2, Gravity.CENTER));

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
        col.addView(Ui.text(c, "Type " + ERASE_WORD + " to confirm:", Fluff.FONT * 0.85f, Fluff.EM),
                Ui.margins(c, Ui.fill(), 0, 0, 0, 4));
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

    private static TextView centeredText(TextView t) {
        t.setGravity(Gravity.CENTER);
        return t;
    }

    private static void show(FrameLayout screen, View page) {
        screen.removeAllViews();
        screen.addView(page, new FrameLayout.LayoutParams(-1, -1));
    }
}
