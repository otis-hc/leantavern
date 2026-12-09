package org.leantavern;

import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * "Extensions" (cubes icon): the built-in ones (summary, dice), their settings, and what
 * they keep for the open chat. All of it is LeanTavern's own code.
 */
final class ExtensionsPanel implements Shell.Panel {
    /**
     * A text the user may rewrite: its setting, the key of its built-in text in
     * {@code ext.defaults}, and what the editor says about it. Unset or blank, the core uses the
     * built-in text.
     */
    private record Text(String key, String title, String builtin, String about, int lines) {}

    private static final Text SUMMARY_PROMPT = new Text("ext.summary.prompt", "Summary Prompt", "summary_prompt",
            "Asks for the summary. {{char}}, {{user}} and {{words}} are filled in.", 10);
    private static final Text SUMMARY_TEMPLATE = new Text("ext.summary.template", "Insertion Template",
            "summary_template", "How the summary goes into the prompt. {{summary}} is replaced by the summary; "
                    + "{{summary}} in any other prompt works too.", 3);
    private static final List<String> BUILDERS = List.of("raw", "classic");
    private static final List<String> POSITIONS = List.of("none", "before", "after", "depth");
    private static final List<String> ROLES = List.of("system", "user", "assistant");
    private static final Text DICE_TEMPLATE = new Text("ext.dice.template", "Roll Template", "dice_template",
            "How the roll goes into the prompt, after the last message. {{roll}} is replaced by the roll, "
                    + "like 7/20.", 3);

    private final Shell shell;
    private final App app;
    private final View view;
    private final TextView notice;
    private final LinearLayout summaryBox;
    /** Redraws the text rows, once the built-in texts are known. */
    private final List<Runnable> textRows = new ArrayList<>();
    private JSONObject defaults = new JSONObject();

    ExtensionsPanel(Shell shell) {
        this.shell = shell;
        this.app = shell.app;
        var c = shell.c;
        Form f = new Form(c, app.settings);
        f.h3("Extensions");
        f.note("Built in: no third-party code. What they keep belongs to the open chat.");
        notice = f.add(Ui.text(c, "", Fluff.FONT * 0.9f, Fluff.RED_WARNING));
        notice.setVisibility(View.GONE);
        notice.setBackground(Ui.box(c, Fluff.BLACK50, 5));
        notice.setPadding(Ui.dp(c, 8), Ui.dp(c, 6), Ui.dp(c, 8), Ui.dp(c, 6));
        Ui.clickable(notice, () -> state("ext.notice.clear", null));

        summaryBox = Ui.column(c);
        f.drawer("Summary", true, false, this::summary);
        f.drawer("Dice", true, false, this::dice);
        background(f);
        view = f.scroll();
        app.run(() -> new JSONObject(app.core.call("ext.defaults", "")), d -> {
            defaults = d;
            for (Runnable r : textRows) r.run();
        });
        shown();
    }

    @Override
    public View view() {
        return view;
    }

    @Override
    public void shown() {
        state("ext.state", null);
    }

    // --- Summary ---

    private void summary(Form f) {
        gated(f, f.checkNote("ext.summary.enabled", "Keep a running summary", false,
                "Every few messages, the summary is rewritten to cover what came since, and the prompt carries it."),
                g -> {
                    g.standout("This Chat's Summary");
                    g.add(summaryBox);
                    g.checkNote("ext.summary.paused", "Pause", false,
                            "No automatic updates: the summary stays as it is. Summarize Now still works.");
                    summaryRequest(g);
                    g.h4("Update Frequency");
                    g.sliders(2, new Form.Spec("ext.summary.every", "Every N Messages", 0, 250, 1, 10),
                            new Form.Spec("ext.summary.every_words", "Every N Words", 0, 10000, 100, 0));
                    g.note("0 turns either off. With both set, whichever comes first updates the summary.");
                    summaryInsertion(g);
                });
    }

    private void summaryRequest(Form f) {
        f.h4("Summary Request");
        Select builder = pick(f, "ext.summary.builder", BUILDERS, "raw",
                List.of("Raw: the summary and the messages since", "Classic: the chat's whole prompt"), null);
        f.add(builder, Ui.poleMargins(f.c));
        f.note("Raw sends only what's new, as many messages as fit. Classic sends the prompt a reply would get, "
                + "with the summary prompt last, and keeps the result on the message before the newest.");
        f.checkNote("ext.summary.skip_lore", "No World Info", false, "Classic: leave World Info out of the request.");
        textRow(f, SUMMARY_PROMPT);
        f.sliders(2, new Form.Spec("ext.summary.words", "Target Words", 25, 1000, 25, 200),
                new Form.Spec("ext.summary.reply_tokens", "Response Tokens", 0, 4096, 16, 0));
        f.sliders(2, new Form.Spec("ext.summary.max_messages", "Max Messages (Raw)", 0, 250, 1, 0));
        f.note("Response tokens 0: the chat's max response. Max messages 0: as many as fit.");
    }

    private void summaryInsertion(Form f) {
        f.h4("Insertion");
        textRow(f, SUMMARY_TEMPLATE);
        Form depth = new Form(f.c, f.settings);
        depth.cells(new String[] {"Depth (messages from the end)"},
                depth.numberField("ext.summary.depth", "2", false, null));
        View[] depthRow = new View[1];
        Select position = pick(f, "ext.summary.position", POSITIONS, "after",
                List.of("Not inserted", "Before Main Prompt", "After Main Prompt", "In Chat at Depth"),
                v -> depthRow[0].setVisibility(v.equals("depth") ? View.VISIBLE : View.GONE));
        Select role = pick(f, "ext.summary.role", ROLES, "system", List.of("System", "User", "AI Assistant"), null);
        f.cells(new String[] {"Position", "Role"}, position, role);
        depthRow[0] = f.add(depth.view());
        depthRow[0].setVisibility(f.settings.string("ext.summary.position", "after").equals("depth")
                ? View.VISIBLE : View.GONE);
        f.checkNote("ext.summary.scan", "Include in World Info Scanning", false,
                "World Info entries can trigger on the summary's words.");
    }

    /**
     * A select showing {@code labels}, storing the matching one of {@code values} under {@code key}
     * and handing it to {@code changed} (if any).
     */
    private static Select pick(Form f, String key, List<String> values, String def, List<String> labels,
            Consumer<String> changed) {
        Select s = new Select(f.c, labels, Math.max(0, values.indexOf(f.settings.string(key, def))));
        s.setListener(i -> {
            f.settings.put(key, values.get(i));
            if (changed != null) changed.accept(values.get(i));
        });
        return s;
    }

    private void showSummary(JSONObject summary) {
        var c = shell.c;
        summaryBox.removeAllViews();
        if (app.chatId == 0) {
            summaryBox.addView(muted("Open a chat to see its summary."), Ui.fill());
            return;
        }
        EditText text = Ui.textPole(c, "No summary yet.", 4);
        text.setText(summary.optString("text"));
        summaryBox.addView(text, Ui.poleMargins(c));
        LinearLayout buttons = Ui.row(c);
        buttons.addView(Ui.menuButton(c, Icon.SAVE, "Save", () -> state("ext.summary.set",
                App.args("text", text.getText().toString()))), Ui.buttonMargins(c));
        buttons.addView(Ui.menuButton(c, Icon.SCROLL, "Summarize Now", this::summarizeNow), Ui.buttonMargins(c));
        buttons.addView(Ui.menuButton(c, Icon.LEFT_LONG, "Restore Previous",
                () -> state("ext.summary.restore", null)), Ui.buttonMargins(c));
        summaryBox.addView(buttons, Ui.fill());
    }

    private void summarizeNow() {
        long chat = app.chatId;
        if (chat == 0) return;
        app.flushSettings();
        shell.info("Summarizing...");
        String args = App.args("chat_id", chat).toString();
        Async.network(() -> new JSONObject(app.core.call("ext.summarize", args)), r -> {
            if (!r.optBoolean("result")) shell.info("Nothing new to summarize.");
            if (chat == app.chatId) show(r.optJSONObject("state"));
        }, e -> shell.error(e.getMessage()));
    }

    // --- Dice ---

    private void dice(Form f) {
        var c = f.c;
        Check button = f.checkNote(Dice.ENABLED, "Dice", false,
                "Puts Roll Dice in the menu by the message box (\u2630).");
        gated(f, button, g -> {
            List<String> faces = new ArrayList<>();
            int sides = Dice.sides(app.settings);
            int at = 0;
            for (int i = 0; i < Dice.FACES.length; i++) {
                faces.add("d" + Dice.FACES[i]);
                if (Dice.FACES[i] == sides) at = i;
            }
            Select die = new Select(c, faces, at);
            die.setListener(i -> app.settings.put(Dice.SIDES, Dice.FACES[i]));
            List<String> counts = new ArrayList<>();
            for (int i = 1; i <= Dice.MAX_DICE; i++) counts.add(i + (i == 1 ? " die" : " dice"));
            Select count = new Select(c, counts, Dice.count(app.settings) - 1);
            count.setListener(i -> app.settings.put(Dice.COUNT, i + 1));
            g.cells(new String[] {"Die", "Rolled at once"}, die, count);
            g.buttons(g.button(Icon.DICE_D20, "Roll Now", () -> Dice.show(shell)));
            gated(g, g.checkNote("ext.dice.auto", "Roll for the AI", false,
                    "Every request carries a fresh roll the AI can use when an outcome is down to chance."),
                    h -> textRow(h, DICE_TEMPLATE));
        });
    }

    // --- Background requests ---

    private void background(Form f) {
        List<String> names = new ArrayList<>(List.of("Same as the chat"));
        List<String> ids = new ArrayList<>(List.of(""));
        JSONArray profiles = app.profiles();
        for (int i = 0; i < profiles.length(); i++) {
            JSONObject p = profiles.optJSONObject(i);
            names.add(p.optString("name") + "  " + p.optString("model").trim());
            ids.add(p.optString("id"));
        }
        f.h4("Background Connection");
        Select side = new Select(f.c, names, Math.max(0, ids.indexOf(app.settings.string("ext.side_profile", ""))));
        side.setListener(i -> app.settings.put("ext.side_profile", ids.get(i)));
        f.add(side, Ui.poleMargins(f.c));
        f.note("Summaries use it. A small, cheap model does well here.");
    }

    // --- Texts ---

    /** A rewritable text as a row: title, whether it's the built-in one, and its start. Tap to edit. */
    private void textRow(Form f, Text t) {
        var c = f.c;
        LinearLayout row = Ui.column(c);
        row.setBackground(Ui.box(c, Fluff.BLACK30, 5));
        row.setPadding(Ui.dp(c, 8), Ui.dp(c, 6), Ui.dp(c, 4), Ui.dp(c, 6));
        LinearLayout top = Ui.row(c);
        top.addView(Ui.bold(Ui.small(c, t.title())), Ui.weight(1));
        TextView tag = Ui.text(c, "", Fluff.FONT * 0.75f, Fluff.EM);
        top.addView(tag, Ui.margins(c, Ui.wrap(), 6, 0, 6, 0));
        TextView pencil = Ui.icon(c, Icon.PENCIL, 13, Fluff.BODY);
        pencil.setAlpha(0.5f);
        top.addView(Ui.roomy(pencil));
        row.addView(top, Ui.fill());
        TextView preview = Ui.text(c, "", Fluff.FONT * 0.85f, Fluff.EM);
        preview.setMaxLines(2);
        preview.setEllipsize(android.text.TextUtils.TruncateAt.END);
        row.addView(preview, Ui.margins(c, Ui.fill(), 0, 3, 4, 0));
        Runnable refresh = () -> {
            boolean own = !own(t).isEmpty();
            tag.setText(own ? "Edited" : "Default");
            tag.setTextColor(own ? Fluff.QUOTE : Fluff.EM);
            preview.setText(current(t).replace('\n', ' '));
        };
        refresh.run();
        textRows.add(refresh);
        Ui.clickable(row, () -> editText(t, refresh));
        f.add(row, Ui.margins(c, Ui.fill(), 0, 4, 0, 4));
    }

    private void editText(Text t, Runnable refresh) {
        var c = shell.c;
        LinearLayout body = Ui.column(c);
        body.addView(Ui.text(c, t.about(), Fluff.FONT * 0.85f, Fluff.EM), Ui.margins(c, Ui.fill(), 0, 0, 0, 4));
        EditText field = Ui.textPole(c, builtin(t), t.lines());
        field.setText(current(t));
        body.addView(field, Ui.poleMargins(c));
        LinearLayout buttons = Ui.row(c);
        buttons.setGravity(Gravity.CENTER);
        buttons.addView(Ui.menuButton(c, Icon.CHECK, "Save", () -> {
            String text = field.getText().toString();
            // The built-in text isn't stored: an update to it then reaches this setting too.
            if (text.isBlank() || text.equals(builtin(t))) app.settings.remove(t.key());
            else app.settings.put(t.key(), text);
            refresh.run();
            shell.root.dismiss();
        }), Ui.buttonMargins(c));
        buttons.addView(Ui.menuButton(c, Icon.RECYCLE, "Default", () -> field.setText(builtin(t))),
                Ui.buttonMargins(c));
        buttons.addView(Ui.menuButton(c, (char) 0, "Cancel", shell.root::dismiss), Ui.buttonMargins(c));
        body.addView(buttons, Ui.fill());
        shell.root.show(Popups.frame(shell, t.title(), body), false);
    }

    private String own(Text t) {
        return app.settings.string(t.key(), "");
    }

    private String builtin(Text t) {
        return defaults.optString(t.builtin());
    }

    private String current(Text t) {
        String own = own(t);
        return own.isEmpty() ? builtin(t) : own;
    }

    // --- Plumbing ---

    /** Shows what {@code body} adds only while {@code box} is checked. */
    private static void gated(Form f, Check box, Consumer<Form> body) {
        Form inner = new Form(f.c, f.settings);
        body.accept(inner);
        View content = f.add(inner.view());
        content.setVisibility(box.isChecked() ? View.VISIBLE : View.GONE);
        Check.Listener saves = box.listener();
        box.setListener(on -> {
            saves.changed(on);
            Anim.slide(content, on);
        });
    }

    private TextView muted(String text) {
        return Ui.text(shell.c, text, Fluff.FONT * 0.85f, Fluff.EM);
    }

    /** Runs an {@code ext.*} request on the open chat and shows the state it answers with. */
    private void state(String method, JSONObject args) {
        long chat = app.chatId;
        if (chat == 0) {
            show(null);
            return;
        }
        JSONObject a = args == null ? new JSONObject() : args;
        put(a, "chat_id", chat);
        String json = a.toString();
        app.run(() -> new JSONObject(app.core.call(method, json)), r -> {
            if (chat == app.chatId) show(r.optJSONObject("state"));
        });
    }

    private void show(JSONObject state) {
        JSONObject s = state == null ? new JSONObject() : state;
        String n = s.optString("notice");
        notice.setText(n.isEmpty() ? "" : n + "\n(Tap to dismiss.)");
        notice.setVisibility(n.isEmpty() ? View.GONE : View.VISIBLE);
        JSONObject summary = s.optJSONObject("summary");
        showSummary(summary == null ? new JSONObject() : summary);
    }

    private static void put(JSONObject o, String key, Object value) {
        try {
            o.put(key, value);
        } catch (JSONException e) {
            throw new IllegalArgumentException(e);
        }
    }
}
