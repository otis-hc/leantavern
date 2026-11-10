package org.leantavern;

import android.text.InputType;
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
 * "Extensions" (cubes icon): the built-in ones (summary, dice, memory), their settings, and what
 * they keep for the open chat. All of it is LeanTavern's own code.
 */
final class ExtensionsPanel implements Shell.Panel {
    private static final String MEMORY_CURATOR = "After replies";
    private static final String MEMORY_INLINE = "Tools in replies";

    /**
     * A text the user may rewrite: its setting, the key of its built-in text in
     * {@code ext.defaults}, and what the editor says about it. Unset or blank, the core uses the
     * built-in text.
     */
    private record Text(String key, String title, String builtin, String about, int lines) {}

    private static final Text SUMMARY_PROMPT = new Text("ext.summary.prompt", "Summary Prompt", "summary_prompt",
            "Asks for the new summary. {{char}}, {{user}} and {{words}} are filled in.", 10);
    private static final Text SUMMARY_TEMPLATE = new Text("ext.summary.template", "Insertion Template",
            "summary_template", "How the summary goes into the prompt, before the oldest message sent. "
                    + "{{summary}} is replaced by the summary.", 3);
    private static final Text DICE_TEMPLATE = new Text("ext.dice.template", "Roll Template", "dice_template",
            "How the roll goes into the prompt, after the last message. {{roll}} is replaced by the roll, "
                    + "like 7/20.", 3);
    private static final Text MEMORY_HEADER = new Text("ext.memory.header", "Notes Header", "memory_header",
            "The line above the notes in the prompt.", 2);
    private static final Text MEMORY_PROMPT = new Text("ext.memory.prompt", "Curator Prompt", "memory_prompt",
            "Tells the curator how to keep the notes. {{char}} and {{user}} are filled in.", 10);

    private final Shell shell;
    private final App app;
    private final View view;
    private final TextView notice;
    private final LinearLayout summaryBox;
    private final LinearLayout notesBox;
    /** The notes are the story's secrets: hidden until asked for. */
    private boolean notesShown;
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
        notesBox = Ui.column(c);
        f.drawer("Summary", true, false, this::summary);
        f.drawer("Dice", true, false, this::dice);
        f.drawer("Memory", true, false, this::memory);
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
                "Every few messages, the older ones are folded into a summary the prompt carries."), g -> {
                    g.cells(new String[] {"Every (messages)", "Keep newest", "Words"},
                            g.numberField("ext.summary.every", "10", false, null),
                            g.numberField("ext.summary.keep", "6", false, null),
                            g.numberField("ext.summary.words", "250", false, null));
                    g.checkNote("ext.summary.trim", "Leave summarized messages out", true,
                            "The summary stands in for them: the prompt stays short as the chat grows.");
                    textRow(g, SUMMARY_PROMPT);
                    textRow(g, SUMMARY_TEMPLATE);
                    g.standout("This Chat's Summary");
                    g.add(summaryBox);
                });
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
        buttons.addView(Ui.menuButton(c, Icon.RECYCLE, "Start Over", () -> Popups.confirm(shell,
                "Forget this chat's summary? The next one starts from the beginning.", "Forget",
                () -> state("ext.summary.reset", null))), Ui.buttonMargins(c));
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

    // --- Memory ---

    private void memory(Form f) {
        gated(f, f.checkNote("ext.memory.enabled", "Let the AI keep private notes", false,
                "Short notes for the AI alone, like secrets and plans you haven't learned yet, shown in every "
                        + "prompt until removed or their turns run out. A note stays with the message that made it: "
                        + "delete or swipe that message, or branch above it, and the note goes with it."), g -> {
                    g.radio("ext.memory.mode", List.of(MEMORY_CURATOR, MEMORY_INLINE), List.of(
                            "A small separate request reads the newest messages and edits the notes. It costs the "
                                    + "same however long the chat is.",
                            "The chat's model gets the memory tool itself. A reply that only calls it is asked "
                                    + "again, which sends the whole prompt twice."), MEMORY_CURATOR);
                    g.cells(new String[] {"Curator every (replies)", "Most notes"},
                            g.numberField("ext.memory.every", "2", false, null),
                            g.numberField("ext.memory.max", "24", false, null));
                    textRow(g, MEMORY_HEADER);
                    textRow(g, MEMORY_PROMPT);
                    g.standout("This Chat's Notes");
                    g.add(notesBox);
                });
    }

    private void showNotes(JSONObject state) {
        var c = shell.c;
        notesBox.removeAllViews();
        if (app.chatId == 0) {
            notesBox.addView(muted("Open a chat to see its notes."), Ui.fill());
            return;
        }
        long turn = state.optLong("turn");
        JSONObject memory = state.optJSONObject("memory");
        JSONArray notes = memory == null ? null : memory.optJSONArray("notes");
        if (notes == null || notes.length() == 0) notesBox.addView(muted("No notes yet."), Ui.fill());
        boolean hidden = notes != null && notes.length() > 0 && !notesShown;
        if (notes != null && notes.length() > 0) {
            String label = notesShown ? "Hide the notes"
                    : "Show " + notes.length() + (notes.length() == 1 ? " note" : " notes") + " (spoilers)";
            notesBox.addView(Ui.menuButton(c, notesShown ? Icon.EYE_SLASH : Icon.EYE, label, () -> {
                notesShown = !notesShown;
                showNotes(state);
            }), Ui.buttonMargins(c));
        }
        for (int i = 0; !hidden && i < notes.length(); i++) {
            JSONObject n = notes.optJSONObject(i);
            int id = n.optInt("id");
            LinearLayout texts = Ui.column(c);
            texts.addView(Ui.text(c, n.optString("text"), Fluff.FONT * 0.9f, Fluff.BODY), Ui.fill());
            String life = n.isNull("until") ? "#" + id + " · kept until removed"
                    : "#" + id + " · " + turnsLeft(Math.max(0, n.optLong("until") - turn));
            texts.addView(Ui.text(c, life, Fluff.FONT * 0.75f, Fluff.EM), Ui.margins(c, Ui.fill(), 0, 2, 0, 0));
            LinearLayout row = Ui.row(c);
            row.addView(texts, Ui.weight(1));
            row.addView(Ui.iconButton(c, Icon.TRASH, 16, () -> state("ext.memory",
                    App.args("action", "remove", "id", id))));
            if (i > 0) notesBox.addView(Ui.divider(c));
            notesBox.addView(row, Ui.margins(c, Ui.fill(), 4, 5, 0, 5));
        }
        EditText text = Ui.textPole(c, "A new note", 1);
        EditText turns = Ui.textPole(c, "Turns", 1);
        turns.setInputType(InputType.TYPE_CLASS_NUMBER);
        turns.setGravity(Gravity.CENTER);
        LinearLayout add = Ui.row(c);
        add.addView(text, Ui.weight(1));
        add.addView(turns, Ui.margins(c, new LinearLayout.LayoutParams(Ui.dp(c, 64), -2), 4, 0, 4, 0));
        add.addView(Ui.menuButton(c, Icon.PLUS, null, () -> {
            String t = text.getText().toString().trim();
            if (t.isEmpty()) return;
            JSONObject args = App.args("action", "add", "text", t);
            String n = turns.getText().toString().trim();
            if (!n.isEmpty()) {
                try {
                    put(args, "turns", Long.parseLong(n));
                } catch (NumberFormatException tooLong) {
                    put(args, "turns", 10_000);
                }
            }
            state("ext.memory", args);
        }));
        notesBox.addView(add, Ui.margins(c, Ui.fill(), 0, 6, 0, 0));
        notesBox.addView(Ui.text(c, "Leave Turns empty to keep a note until it's removed.",
                Fluff.FONT * 0.8f, Fluff.EM), Ui.margins(c, Ui.fill(), 0, 3, 0, 0));
    }

    private static String turnsLeft(long n) {
        return n == 1 ? "1 more turn" : n + " more turns";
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
        f.note("Summaries and the memory curator use it. A small, cheap model does well here.");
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
        Consumer<JSONObject> done = r -> {
            if (chat == app.chatId) show(r.optJSONObject("state"));
            Object result = r.opt("result");
            if (result instanceof String s && s.startsWith("Error")) shell.error(s.substring(7).trim());
        };
        app.run(() -> new JSONObject(app.core.call(method, json)), done);
    }

    private void show(JSONObject state) {
        JSONObject s = state == null ? new JSONObject() : state;
        String n = s.optString("notice");
        notice.setText(n.isEmpty() ? "" : n + "\n(Tap to dismiss.)");
        notice.setVisibility(n.isEmpty() ? View.GONE : View.VISIBLE);
        JSONObject summary = s.optJSONObject("summary");
        showSummary(summary == null ? new JSONObject() : summary);
        showNotes(s);
    }

    private static void put(JSONObject o, String key, Object value) {
        try {
            o.put(key, value);
        } catch (JSONException e) {
            throw new IllegalArgumentException(e);
        }
    }
}
