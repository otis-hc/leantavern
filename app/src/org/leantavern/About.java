package org.leantavern;

import android.content.Context;
import android.view.Gravity;
import android.view.textclassifier.TextClassifier;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/** The app, its version and author; the notices of everything built in one tap away. */
final class About {
    private About() {}

    static void show(Shell shell) {
        Context c = shell.c;
        LinearLayout col = Ui.column(c);
        col.setGravity(Gravity.CENTER_HORIZONTAL);
        col.addView(new Logo(c, 72), Ui.margins(c, Ui.wrap(), 0, 8, 0, 12));
        TextView name = centered(Ui.bold(Ui.body(c, "LeanTavern")));
        name.setTextSize(Fluff.FONT * 1.3f);
        col.addView(name, Ui.wrap());
        col.addView(centered(Ui.text(c, version(c), Fluff.FONT * 0.85f, Fluff.EM)), Ui.wrap());
        col.addView(centered(Ui.body(c, "© 2026 Hacer-Bark")), Ui.margins(c, Ui.wrap(), 0, 10, 0, 0));
        col.addView(centered(Ui.text(c, "Free software under the 0BSD license.",
                Fluff.FONT * 0.85f, Fluff.EM)), Ui.margins(c, Ui.wrap(), 0, 10, 0, 12));
        col.addView(Ui.menuButton(c, Icon.SCALE_BALANCED, "License & Credits", () -> credits(shell)), Ui.margins(c, Ui.wrap(), 0, 5, 0, 5));
        shell.root.show(Popups.frame(shell, "About", col), true);
    }

    /** Written by scripts/credits.py at build time. */
    private static void credits(Shell shell) {
        Context c = shell.c;
        String text;
        try (InputStream in = c.getAssets().open("credits.txt")) {
            text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            text = "The credits are missing from this build.";
        }
        TextView t = Ui.text(c, text, Fluff.FONT * 0.75f, Fluff.BODY);
        t.setTextIsSelectable(true);
        t.setTextClassifier(TextClassifier.NO_OP);
        shell.root.show(Popups.frame(shell, "License & Credits", t), false);
    }

    private static TextView centered(TextView t) {
        t.setGravity(Gravity.CENTER);
        return t;
    }

    private static String version(Context c) {
        try {
            return "Version " + c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "";
        }
    }
}
