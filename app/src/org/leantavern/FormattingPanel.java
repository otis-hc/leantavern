package org.leantavern;

import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.List;

/** "AI Response Formatting" (font icon): system prompt, stop strings and reasoning. */
final class FormattingPanel implements Shell.Panel {
    private static final char[] TEMPLATE_BUTTONS = {Icon.SAVE, Icon.PENCIL, Icon.FILE_PLUS, Icon.RECYCLE, Icon.TRASH};

    private final View view;

    FormattingPanel(Shell shell) {
        Form f = new Form(shell.c, shell.app.settings);
        LinearLayout title = Ui.row(f.c);
        title.addView(Ui.h3(f.c, "Advanced Formatting"), Ui.weight(1));
        title.addView(Ui.menuButton(f.c, Icon.FILE_IMPORT, "Master Import", null), Ui.margins(f.c, Ui.wrap(), 4, 0, 0, 0));
        title.addView(Ui.menuButton(f.c, Icon.FILE_EXPORT, "Master Export", null), Ui.margins(f.c, Ui.wrap(), 4, 0, 0, 0));
        f.add(title, Ui.margins(f.c, Ui.fill(), 0, 0, 0, 6));

        f.standout("System Prompt", toggle(f, "sysprompt.enabled", Icon.POWER));
        f.presetRow("sysprompt.preset", List.of("Neutral - Chat", "Actor", "Assistant - Expert", "Assistant - Simple",
                "Chain of Thought", "Roleplay - Detailed", "Roleplay - Immersive", "Roleplay - Simple", "Text Adventure",
                "Writer - Creative", "Writer - Realistic", "Blank"), TEMPLATE_BUTTONS);
        f.note("Prompt Content");
        f.textarea("sysprompt.content", "", 4);
        f.note("Post-History Instructions");
        f.textarea("sysprompt.post_history", "", 2);

        f.standout("Custom Stopping Strings");
        f.note("JSON serialized array of strings");
        f.textarea("context.custom_stopping_strings", "", 2);
        f.check("context.custom_stopping_strings_macro", "Replace Macro in Stop Strings", true);

        f.standout("Reasoning");
        f.check("reasoning.auto_parse", "Auto-Parse", false);
        f.check("reasoning.auto_expand", "Auto-Expand", false);
        f.check("reasoning.show_hidden", "Show Hidden", false);
        f.check("reasoning.add_to_prompts", "Add to Prompts", false);
        f.note("Reasoning Formatting");
        f.presetRow("reasoning.preset", List.of("DeepSeek", "Blank", "Claude"), TEMPLATE_BUTTONS);
        twoColumns(f, "Prefix", "reasoning.prefix", "Suffix", "reasoning.suffix");
        f.note("Separator");
        f.textarea("reasoning.separator", "", 1);

        f.standout("Miscellaneous");
        f.check("bind_model_templates", "Bind Model to Templates", false);
        f.note("Non-markdown strings");
        f.input("markdown_escape_strings", "e.g. *, _");
        f.note("Start Reply With");
        f.textarea("start_reply_with", "", 2);
        f.check("show_reply_prefix", "Show reply prefix in chat", false);
        view = f.scroll();
    }

    @Override
    public View view() {
        return view;
    }

    /** One of the small icon toggles in a section header (derive, bind, enable). */
    private static TextView toggle(Form f, String key, char icon) {
        TextView t = Ui.menuButton(f.c, icon, null, null);
        t.setAlpha(f.settings.flag(key, false) ? 1f : 0.5f);
        Ui.clickable(t, () -> {
            boolean on = !f.settings.flag(key, false);
            f.settings.put(key, on);
            t.setAlpha(on ? 1f : 0.5f);
        });
        return t;
    }

    static void twoColumns(Form f, String leftLabel, String leftKey, String rightLabel, String rightKey) {
        LinearLayout r = Ui.row(f.c);
        r.addView(column(f, leftLabel, leftKey), Ui.margins(f.c, Ui.weight(1), 0, 0, 4, 0));
        r.addView(column(f, rightLabel, rightKey), Ui.margins(f.c, Ui.weight(1), 4, 0, 0, 0));
        f.add(r);
    }

    private static View column(Form f, String label, String key) {
        LinearLayout col = Ui.column(f.c);
        col.addView(Ui.text(f.c, label, St.FONT * 0.85f, St.EM));
        col.addView(f.bind(Ui.textPole(f.c, "", 2), key), Ui.poleMargins(f.c));
        return col;
    }
}
