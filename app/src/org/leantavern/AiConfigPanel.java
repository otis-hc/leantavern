package org.leantavern;

import android.view.View;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * "AI Response Configuration" (sliders icon): presets, samplers and prompts for OpenAI-compatible
 * APIs. A preset is a snapshot of every "openai." setting, kept in "openai.presets".
 */
final class AiConfigPanel implements Shell.Panel {
    private static final String PRESET = "openai.preset";
    private static final String PRESETS = "openai.presets";
    private static final String DEFAULT = "Default";
    private static final String CONTEXT = "openai.max_context";
    private static final String REPLY = "openai.max_tokens";

    private final Shell shell;
    private final Settings settings;
    private final FrameLayout root;

    AiConfigPanel(Shell shell) {
        this.shell = shell;
        settings = shell.app.settings;
        root = new FrameLayout(shell.c);
        refresh();
    }

    @Override
    public View view() {
        return root;
    }

    /** Rebuilt after a preset changes the values under the controls. */
    private void refresh() {
        Form f = new Form(shell.c, settings);
        presets(f);
        build(f);
        root.removeAllViews();
        root.addView(f.scroll(), new FrameLayout.LayoutParams(-1, -1));
    }

    // --- Presets ---

    private String current() {
        return settings.string(PRESET, DEFAULT);
    }

    private List<String> names() {
        List<String> names = new ArrayList<>();
        names.add(DEFAULT);
        settings.object(PRESETS).keys().forEachRemaining(n -> {
            if (!n.equals(DEFAULT)) names.add(n);
        });
        return names;
    }

    /** The settings a preset holds: every "openai." one but the preset bookkeeping. */
    private List<String> presetKeys() {
        List<String> keys = new ArrayList<>();
        for (String k : settings.keys()) {
            if (k.startsWith("openai.") && !k.equals(PRESET) && !k.equals(PRESETS)) keys.add(k);
        }
        return keys;
    }

    private JSONObject snapshot() {
        JSONObject out = new JSONObject();
        try {
            for (String k : presetKeys()) out.put(k, settings.get(k));
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
        return out;
    }

    /** Replaces the "openai." settings with the preset's (none for the built-in Default). */
    private void apply(String name) {
        for (String k : presetKeys()) settings.remove(k);
        JSONObject values = settings.object(PRESETS).optJSONObject(name);
        if (values != null) values.keys().forEachRemaining(k -> settings.put(k, values.opt(k)));
        settings.put(PRESET, name);
        refresh();
    }

    private void store(String name, JSONObject values) {
        JSONObject all = settings.object(PRESETS);
        try {
            if (values == null) {
                all.remove(name);
            } else {
                all.put(name, values);
            }
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
        settings.put(PRESETS, all);
    }

    private void presets(Form f) {
        f.add(Ui.bold(Ui.body(f.c, "Chat Completion Presets")), Ui.margins(f.c, Ui.fill(), 2, 2, 2, 0));
        LinearLayout r = Ui.row(f.c);
        List<String> names = names();
        Select select = new Select(f.c, names, Math.max(0, names.indexOf(current())));
        select.setListener(i -> apply(names.get(i)));
        r.addView(select, Ui.weight(1));
        button(f, r, Icon.SAVE, () -> {
            store(current(), snapshot());
            shell.info("Preset \"" + current() + "\" updated.");
        });
        button(f, r, Icon.FILE_PLUS, () -> Popups.text(shell, "Save preset as", "", 1, n -> {
            String name = n.trim();
            if (name.isEmpty()) return;
            store(name, snapshot());
            settings.put(PRESET, name);
            refresh();
        }));
        TextView more = Ui.menuButton(f.c, Icon.ELLIPSIS, null, null);
        Ui.clickable(more, () -> Popups.menu(shell, more, List.of(
                new Popups.Item(Icon.PENCIL, "Rename", this::rename),
                new Popups.Item(Icon.FILE_IMPORT, "Import", this::importPreset),
                new Popups.Item(Icon.FILE_EXPORT, "Export", this::exportPreset),
                new Popups.Item(Icon.RECYCLE, "Restore saved values", () -> Popups.confirm(shell, "Restore \""
                        + current() + "\" as it was saved, losing unsaved changes?", "Restore", () -> apply(current()))),
                new Popups.Item(Icon.TRASH, "Delete", this::delete))));
        r.addView(more, Ui.margins(f.c, Ui.wrap(), 4, 0, 0, 0));
        f.add(r, Ui.margins(f.c, Ui.fill(), 0, 4, 0, 4));
    }

    private void rename() {
        String old = current();
        if (old.equals(DEFAULT)) {
            shell.error("The Default preset can't be renamed.");
            return;
        }
        Popups.text(shell, "Rename preset", old, 1, n -> {
            String name = n.trim();
            if (name.isEmpty() || name.equals(old)) return;
            if (names().contains(name)) {
                shell.error("A preset named \"" + name + "\" already exists.");
                return;
            }
            store(name, settings.object(PRESETS).optJSONObject(old));
            store(old, null);
            settings.put(PRESET, name);
            refresh();
        });
    }

    private void delete() {
        String name = current();
        if (name.equals(DEFAULT)) {
            shell.error("The Default preset can't be deleted.");
            return;
        }
        Popups.confirm(shell, "Delete the preset \"" + name + "\"?", "Delete", () -> {
            store(name, null);
            apply(DEFAULT);
        });
    }

    private void importPreset() {
        MainActivity activity = (MainActivity) shell.c;
        activity.documents.open(new String[] {"application/json"}, picked -> {
            String name = Documents.stem(picked.name());
            shell.app.flushSettings();
            shell.app.importJson("presets.import", name, picked.data(), ignored -> {
                // Reload the sanitized stored value into the UI-owned settings object.
                shell.app.run(() -> new JSONObject(shell.app.core.call("settings.get", "{\"key\":\"settings\"}")), all -> {
                    JSONObject imported = all.optJSONObject(PRESETS);
                    settings.put(PRESETS, imported == null ? new JSONObject() : imported);
                    shell.info("Preset imported.");
                    apply(name);
                });
            });
        });
    }

    private void exportPreset() {
        String name = current();
        store(name, snapshot());
        shell.app.flushSettings();
        shell.app.exportJson("presets.export", App.args("name", name), data ->
                ((MainActivity) shell.c).documents.save(name + ".json", "application/json", data));
    }

    /**
     * A context size that leaves no room for the chat once the prompts (in the open chat) and the
     * max response are in can't be set: the value just changed moves to the nearest one that fits.
     */
    private void fitTokens(boolean contextChanged) {
        shell.app.promptTokens(prompts -> {
            long size = (long) settings.number(CONTEXT, 0);
            long max = (long) settings.number(REPLY, 300);
            if (size <= 0 || max + prompts + 1 <= size) return;
            long room = size - prompts - 1;
            if (!contextChanged && room >= 0) {
                reply.setText(String.valueOf(room));
                shell.error("Max response lowered to " + room + ": the prompts take " + prompts
                        + " tokens of the " + size + "-token context size.");
            } else {
                long needed = max + prompts + 1;
                context.setText(String.valueOf(needed));
                shell.error("Context size raised to " + needed + ": the prompts take " + prompts
                        + " tokens and the max response " + max + ". 0 is unlimited.");
            }
        });
    }

    private static void button(Form f, LinearLayout r, char icon, Runnable action) {
        r.addView(Ui.menuButton(f.c, icon, null, action), Ui.margins(f.c, Ui.wrap(), 4, 0, 0, 0));
    }

    // --- Settings ---

    /** The Quick Prompts fields, kept in step with edits made in the prompt manager. */
    private final Map<String, EditText> quick = new HashMap<>();

    private EditText context;
    private EditText reply;
    private PromptManager prompts;

    @Override
    public void shown() {
        prompts.recount();
    }

    private void build(Form f) {
        f.standout("Response");
        context = f.numberField(CONTEXT, "0", false, () -> fitTokens(true));
        reply = f.numberField(REPLY, "300", false, () -> fitTokens(false));
        f.cells(new String[] {"Context size (tokens)", "Max response (tokens)"}, context, reply);
        f.note("0 is unlimited: the chat history isn't trimmed to a size, and no reply limit is sent "
                + "(the server decides). Otherwise the prompts, the max response and at least one more "
                + "token must fit in the context size.");

        f.standout("Sampling");
        f.rangeBlock(new Form.Spec("openai.temp", "Temperature", 0, 2, 0.01, 1));
        f.rangeBlock(new Form.Spec("openai.top_p", "Top P", 0, 1, 0.01, 1));
        f.cells(new String[] {"Seed"}, f.numberField("openai.seed", "-1"));
        f.note("The same seed gives the same reply each time, if the server supports it. -1 picks a new one. "
                + "Other samplers: API Connections → Additional Parameters.");

        f.standout("Reasoning");
        f.cells(new String[] {"Effort", "Verbosity"},
                f.choice("openai.reasoning_effort", List.of("Auto", "Minimum", "Low", "Medium", "High", "Maximum"),
                        "Auto"),
                f.choice("openai.verbosity", List.of("Auto", "Low", "Medium", "High"), "Auto"));

        quick.clear();
        f.drawer("Quick Prompts", true, false, d -> {
            d.h4("Main");
            quick.put("openai.main_prompt", d.textarea("openai.main_prompt", "", 3, PromptManager.DEFAULT_MAIN));
            d.h4("Auxiliary");
            quick.put("openai.nsfw_prompt", d.textarea("openai.nsfw_prompt", "", 3));
            d.h4("Post-History Instructions");
            quick.put("openai.jailbreak_prompt", d.textarea("openai.jailbreak_prompt", "", 3));
        });
        f.drawer("Utility Prompts", true, false, d -> {
            d.h4("World Info format template");
            d.note("Text around the triggered World Info entries in the prompt. {0} is where the entries go.");
            d.textarea("openai.wi_format", "", 2, "{0}");
            d.h4("Scenario format template");
            d.textarea("openai.scenario_format", "", 2, "{{scenario}}");
            d.h4("Personality format template");
            d.textarea("openai.personality_format", "", 2, "{{personality}}");
            d.h4("New Chat");
            d.textarea("openai.new_chat_prompt", "", 2, "[Start a new Chat]");
            d.h4("New Example Chat");
            d.textarea("openai.new_example_chat_prompt", "", 2, "[Example Chat]");
            d.h4("Continue nudge");
            d.textarea("openai.continue_nudge_prompt", "", 2, PromptManager.DEFAULT_CONTINUE_NUDGE);
        });
        f.drawer("Advanced", true, false, d -> {
            d.h4("Character Names Behavior");
            d.radio("openai.names_behavior", List.of("None", "Default", "Message Content"), List.of(
                    "Messages go without names.",
                    "Names only on messages from a persona you no longer use.",
                    "Every message starts with its sender's name."), "Default");
            d.h4("Continue Postfix");
            d.radio("openai.continue_postfix", List.of("None", "Space", "Newline", "Double Newline"), null, "Space");
            d.h4("Messages");
            d.checkNote("openai.continue_prefill", "Continue prefill", false,
                    "Continue sends the last message as it is, instead of with an instruction after it.");
            d.checkNote("openai.squash_system_messages", "Squash system messages", false,
                    "Join system messages that follow each other into one. Example dialogues stay as they are.");
        });
        prompts = PromptManager.add(shell, f, key -> {
            EditText field = quick.get(key);
            if (field != null) field.setText(settings.string(key, ""));
        });
    }
}
