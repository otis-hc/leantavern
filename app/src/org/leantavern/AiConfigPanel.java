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
 * APIs, and their presets (see {@link Presets}).
 */
final class AiConfigPanel implements Shell.Panel {
    private static final String PRESETS = "openai.presets";
    private static final String CONTEXT = "openai.max_context";
    private static final String REPLY = "openai.max_tokens";

    private final Shell shell;
    private final Settings settings;
    private final Presets presets;
    private final FrameLayout root;

    AiConfigPanel(Shell shell) {
        this.shell = shell;
        settings = shell.app.settings;
        presets = shell.app.presets;
        root = new FrameLayout(shell.c);
        refresh();
    }

    @Override
    public View view() {
        return root;
    }

    /** Rebuilt after a preset changes the values under the controls. */
    void refresh() {
        Form f = new Form(shell.c, settings);
        presets(f);
        build(f);
        // A preset switch or pin keeps the panel where it was scrolled to.
        int y = root.getChildCount() > 0 ? root.getChildAt(0).getScrollY() : 0;
        View scroll = f.scroll();
        root.removeAllViews();
        root.addView(scroll, new FrameLayout.LayoutParams(-1, -1));
        scroll.post(() -> scroll.scrollTo(0, y));
    }

    // --- Presets ---

    private String current() {
        return presets.current();
    }

    private void apply(String name) {
        presets.apply(name);
        refresh();
    }

    private void presets(Form f) {
        f.add(Ui.bold(Ui.body(f.c, "Chat Completion Presets")), Ui.margins(f.c, Ui.fill(), 0, 2, 0, 0));
        LinearLayout r = Ui.row(f.c);
        List<String> names = presets.names();
        Select select = new Select(f.c, names, Math.max(0, names.indexOf(current())));
        select.setListener(i -> apply(names.get(i)));
        r.addView(select, Ui.weight(1));
        button(f, r, Icon.SAVE, "Update preset", () -> {
            presets.store(current(), presets.snapshot());
            shell.info("Preset \"" + current() + "\" updated.");
        });
        button(f, r, Icon.FILE_PLUS, "Save preset as", () -> Popups.text(shell, "Save preset as", "", 1, n -> {
            String name = n.trim();
            if (name.isEmpty()) return;
            presets.store(name, presets.snapshot());
            apply(name);
        }));
        TextView more = Ui.toolButton(f.c, Icon.ELLIPSIS, "Preset actions", null);
        Model.Character character = shell.app.character;
        boolean pinned = character != null && current().equals(presets.pinned(character.id()));
        List<Popups.Item> items = new ArrayList<>();
        if (character != null) {
            items.add(pinned
                    ? new Popups.Item(Icon.UNLINK, "Unpin from " + character.name(), () -> pin(character, null))
                    : new Popups.Item(Icon.THUMBTACK, "Pin to " + character.name(), () -> pin(character, current())));
        }
        items.addAll(List.of(
                new Popups.Item(Icon.PENCIL, "Rename", this::rename),
                new Popups.Item(Icon.FILE_IMPORT, "Import", this::importPreset),
                new Popups.Item(Icon.FILE_EXPORT, "Export", this::exportPreset),
                new Popups.Item(Icon.RECYCLE, "Restore saved values", () -> Popups.confirm(shell, "Restore \""
                        + current() + "\" as it was saved, losing unsaved changes?", "Restore", () -> apply(current()))),
                new Popups.Item(Icon.TRASH, "Delete", this::delete)));
        Ui.clickable(more, () -> Popups.menu(shell, more, items));
        r.addView(more, Ui.margins(f.c, Ui.wrap(), 4, 0, 0, 0));
        f.add(r, Ui.margins(f.c, Ui.fill(), 0, 4, 0, 4));
        if (pinned) {
            f.note("Pinned to " + character.name() + ": its chats use this preset.");
        }
    }

    private void pin(Model.Character character, String name) {
        presets.pin(character.id(), name);
        refresh();
    }

    private void rename() {
        String old = current();
        if (old.equals(Presets.DEFAULT)) {
            shell.error("The Default preset can't be renamed.");
            return;
        }
        Popups.text(shell, "Rename preset", old, 1, n -> {
            String name = n.trim();
            if (name.isEmpty() || name.equals(old)) return;
            if (presets.exists(name)) {
                shell.error("A preset named \"" + name + "\" already exists.");
                return;
            }
            presets.rename(old, name);
            refresh();
        });
    }

    private void delete() {
        String name = current();
        if (name.equals(Presets.DEFAULT)) {
            shell.error("The Default preset can't be deleted.");
            return;
        }
        Popups.confirm(shell, "Delete the preset \"" + name + "\"?", "Delete", () -> {
            presets.delete(name);
            refresh();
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
        presets.store(name, presets.snapshot());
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
                shell.error("Max response lowered to " + room + " to fit the context.");
            } else {
                long needed = max + prompts + 1;
                context.setText(String.valueOf(needed));
                shell.error("Context size raised to " + needed + " to fit the prompts.");
            }
        });
    }

    private static void button(Form f, LinearLayout r, char icon, String name, Runnable action) {
        r.addView(Ui.toolButton(f.c, icon, name, action), Ui.margins(f.c, Ui.wrap(), 4, 0, 0, 0));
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
        f.note("0: unlimited. Otherwise the prompts and max response must fit the context.");
        f.checkNote("openai.stream", "Streaming", true,
                "Show the reply as it's written. Off, it arrives whole once done, so the network never sees its pieces' sizes and timing.");
        f.checkNote("openai.trim_sentences", "Trim incomplete sentences", false,
                "Drops the unfinished end that max response leaves. A reply whose connection broke keeps it, "
                        + "for Continue.");

        f.standout("Sampling");
        f.rangeBlock(new Form.Spec("openai.temp", "Temperature", 0, 2, 0.01, 1));
        f.rangeBlock(new Form.Spec("openai.top_p", "Top P", 0, 1, 0.01, 1));
        f.cells(new String[] {"Seed"}, f.numberField("openai.seed", "-1"));
        f.note("-1: random. More samplers: API Connections → Additional Parameters.");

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
            d.note("{0}: the triggered entries.");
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
                    "Continue without an instruction after the last message.");
            d.checkNote("openai.squash_system_messages", "Squash system messages", false,
                    "Merge consecutive system messages.");
        });
        prompts = PromptManager.add(shell, f, key -> {
            EditText field = quick.get(key);
            if (field != null) field.setText(settings.string(key, ""));
        });
    }
}
