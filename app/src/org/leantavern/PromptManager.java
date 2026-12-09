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
 * Chat Completion's prompt manager: the prompts that make up the request, in order. Drag a row by
 * its grip to move it, switch it off with its power button, edit its text with the pencil. The core
 * builds the prompt from "openai.prompt_order" and the prompts' texts.
 */
final class PromptManager {
    static final String ORDER = "openai.prompt_order";
    static final String CUSTOM = "openai.custom_prompts";
    /** Names given to built-in prompts, by identifier, in place of the defaults. */
    static final String NAMES = "openai.prompt_names";
    static final String DEFAULT_MAIN =
            "You are {{char}} in a fictional roleplay with {{user}}. Write {{char}}'s next message.";
    static final String DEFAULT_ENHANCE = "Use what you know about {{char}} to flesh out their lore and personality, "
            + "but never contradict the character sheet.";
    static final String DEFAULT_CONTINUE_NUDGE =
            "[Pick up your last message where it stopped. Don't repeat what's already there.]";

    /** A built-in prompt: its identifier (as the core knows it), name, setting with its text, default. */
    private record Builtin(String id, String name, String key, String def, boolean on) {}

    /** The default order. Prompts without a key are markers, filled in from the chat. */
    private static final List<Builtin> BUILTIN = List.of(
            new Builtin("main", "Main Prompt", "openai.main_prompt", DEFAULT_MAIN, true),
            new Builtin("worldInfoBefore", "World Info (before)", null, null, true),
            new Builtin("personaDescription", "Persona Description", null, null, true),
            new Builtin("charDescription", "Char Description", null, null, true),
            new Builtin("charPersonality", "Char Personality", null, null, true),
            new Builtin("scenario", "Scenario", null, null, true),
            new Builtin("enhanceDefinitions", "Enhance Definitions", "openai.enhance_definitions_prompt",
                    DEFAULT_ENHANCE, false),
            new Builtin("nsfw", "Auxiliary Prompt", "openai.nsfw_prompt", "", true),
            new Builtin("worldInfoAfter", "World Info (after)", null, null, true),
            new Builtin("dialogueExamples", "Chat Examples", null, null, true),
            new Builtin("chatHistory", "Chat History", null, null, true),
            new Builtin("jailbreak", "Post-History Instructions", "openai.jailbreak_prompt", "", true));

    private final Shell shell;
    private final Settings settings;
    private final LinearLayout rows;
    private final TextView total;
    private final TextView totalNote;
    /** Each listed prompt's token counter, by identifier. */
    private final java.util.Map<String, TextView> counters = new java.util.HashMap<>();
    /** Counts each recount, so a late answer to an older one is dropped. */
    private int counting;
    private final Select picker;
    /** Gets a built-in prompt's setting after its text is edited here. */
    private final Consumer<String> edited;
    private List<String> pickable = new ArrayList<>();

    private PromptManager(Shell shell, Form f, Consumer<String> edited) {
        this.shell = shell;
        this.edited = edited;
        settings = f.settings;
        f.standout("Prompts");
        LinearLayout tools = Ui.row(f.c);
        picker = new Select(f.c, List.of(), 0);
        tools.addView(picker, Ui.weight(1));
        tools.addView(tool(Icon.LINK, "Add the picked prompt back", this::insert),
                Ui.margins(f.c, Ui.wrap(), 3, 0, 0, 0));
        tools.addView(tool(Icon.TRASH, "Delete the picked prompt", this::delete),
                Ui.margins(f.c, Ui.wrap(), 3, 0, 0, 0));
        tools.addView(tool(Icon.RECYCLE, "Reset prompt order",
                () -> Popups.confirm(shell, "Reset the prompt order to the default?", "Reset", () -> {
                    settings.remove(ORDER);
                    refresh();
                })), Ui.margins(f.c, Ui.wrap(), 3, 0, 0, 0));
        tools.addView(tool(Icon.PLUS, "New prompt", () -> edit(null)), Ui.margins(f.c, Ui.wrap(), 3, 0, 0, 0));
        f.add(tools, Ui.margins(f.c, Ui.fill(), 0, 4, 0, 4));

        LinearLayout header = Ui.row(f.c);
        header.addView(Ui.bold(Ui.small(f.c, "Name")), Ui.weight(1));
        header.addView(Ui.bold(Ui.small(f.c, "Tokens")));
        f.add(header, Ui.margins(f.c, Ui.fill(), 6, 6, 6, 2));
        f.add(Ui.divider(f.c));
        rows = f.add(Ui.column(f.c));
        f.add(Ui.divider(f.c));
        LinearLayout footer = Ui.row(f.c);
        totalNote = Ui.small(f.c, "");
        totalNote.setAlpha(0.6f);
        footer.addView(totalNote, Ui.weight(1));
        total = Ui.bold(Ui.small(f.c, ""));
        footer.addView(total);
        f.add(footer, Ui.margins(f.c, Ui.fill(), 6, 4, 6, 2));
        refresh();
    }

    static PromptManager add(Shell shell, Form f, Consumer<String> edited) {
        return new PromptManager(shell, f, edited);
    }

    private TextView tool(char icon, String name, Runnable action) {
        return Ui.toolButton(shell.c, icon, name, action);
    }

    // --- Data ---

    /** The order as {identifier, enabled} pairs; the default until the user changes it. */
    private List<JSONObject> order() {
        List<JSONObject> out = new ArrayList<>();
        JSONArray saved = settings.array(ORDER);
        try {
            // An emptied list stays empty, as the core reads it; only a missing one is the default.
            if (settings.get(ORDER) == null) {
                for (Builtin b : BUILTIN) out.add(new JSONObject().put("identifier", b.id()).put("enabled", b.on()));
            }
            for (int i = 0; i < saved.length(); i++) out.add(saved.getJSONObject(i));
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
        return out;
    }

    private void saveOrder(List<JSONObject> order) {
        settings.put(ORDER, new JSONArray(order));
    }

    private List<JSONObject> custom() {
        List<JSONObject> out = new ArrayList<>();
        JSONArray a = settings.array(CUSTOM);
        for (int i = 0; i < a.length(); i++) out.add(a.optJSONObject(i));
        return out;
    }

    private JSONObject custom(String id) {
        for (JSONObject p : custom()) if (p.optString("identifier").equals(id)) return p;
        return null;
    }

    private static Builtin builtin(String id) {
        for (Builtin b : BUILTIN) if (b.id().equals(id)) return b;
        return null;
    }

    private String name(String id) {
        Builtin b = builtin(id);
        if (b != null) {
            String own = settings.object(NAMES).optString(id).trim();
            return own.isEmpty() ? b.name() : own;
        }
        JSONObject p = custom(id);
        return p == null ? id : p.optString("name", id);
    }

    /** The prompt's own text, or null for a marker. */
    private String text(String id) {
        Builtin b = builtin(id);
        if (b != null) return b.key() == null ? null : settings.string(b.key(), b.def());
        JSONObject p = custom(id);
        return p == null ? null : p.optString("content");
    }

    // --- Rows ---

    private void refresh() {
        rows.removeAllViews();
        counters.clear();
        List<JSONObject> order = order();
        List<String> present = new ArrayList<>();
        for (JSONObject p : order) {
            String id = p.optString("identifier");
            present.add(id);
            TextView tokens = Ui.small(shell.c, "-");
            counters.put(id, tokens);
            rows.addView(row(id, p.optBoolean("enabled", true), tokens), Ui.fill());
        }
        recount();
        pickable = new ArrayList<>();
        List<String> names = new ArrayList<>();
        for (Builtin b : BUILTIN) {
            pickable.add(b.id());
            names.add(name(b.id()) + (present.contains(b.id()) ? "" : " (not in the list)"));
        }
        for (JSONObject p : custom()) {
            String id = p.optString("identifier");
            pickable.add(id);
            names.add(p.optString("name", id) + (present.contains(id) ? "" : " (not in the list)"));
        }
        picker.setOptions(names, Math.min(picker.selected(), names.size() - 1));
    }

    private View row(String id, boolean on, TextView tokens) {
        var c = shell.c;
        LinearLayout r = Ui.row(c);
        r.setTag(id);
        r.setPadding(Ui.dp(c, 2), Ui.dp(c, 4), Ui.dp(c, 4), Ui.dp(c, 4));
        TextView grip = Ui.icon(c, Icon.GRIP, 16, Fluff.BODY);
        grip.setAlpha(0.6f);
        grip.setPadding(Ui.dp(c, 8), Ui.dp(c, 4), Ui.dp(c, 10), Ui.dp(c, 4));
        Drag.reorder(grip, r, rows, this::dropped);
        r.addView(grip);
        TextView name = Ui.oneLine(Ui.body(c, name(id)));
        if (text(id) == null) name.setTypeface(Fluff.font(false, true));
        name.setAlpha(on ? 1 : 0.5f);
        r.addView(name, Ui.weight(1));
        if (custom(id) != null) r.addView(rowButton(Icon.UNLINK, "Detach from preset", () -> detach(id)));
        r.addView(rowButton(Icon.PENCIL, "Edit", () -> edit(id)));
        TextView power = rowButton(Icon.POWER, "Turn on or off", null);
        power.setAlpha(on ? 0.9f : 0.3f);
        Ui.clickable(power, () -> {
            List<JSONObject> order = order();
            for (JSONObject p : order) {
                if (p.optString("identifier").equals(id)) {
                    try {
                        p.put("enabled", !p.optBoolean("enabled", true));
                    } catch (JSONException e) {
                        throw new IllegalStateException(e);
                    }
                }
            }
            saveOrder(order);
            refresh();
        });
        r.addView(power);
        tokens.setAlpha(0.6f);
        tokens.setGravity(Gravity.END);
        r.addView(tokens, new LinearLayout.LayoutParams(Ui.dp(c, 36), -2));
        return r;
    }

    /**
     * Tokens of every listed prompt as it would go out in the open chat's next request (markers
     * filled from the card, persona, lore and chat), and the request's total.
     */
    void recount() {
        int n = ++counting;
        shell.app.promptBreakdown(new ArrayList<>(counters.keySet()), b -> {
            if (n != counting) return;
            JSONObject counts = b.optJSONObject("prompts");
            for (var e : counters.entrySet()) {
                long tokens = counts == null ? 0 : counts.optLong(e.getKey());
                e.getValue().setText(tokens > 0 ? String.valueOf(tokens) : "-");
            }
            String error = b.optString("error");
            if (!error.isEmpty()) {
                total.setText("");
                totalNote.setText(error);
                totalNote.setTextColor(Fluff.RED_WARNING);
                return;
            }
            totalNote.setText(shell.app.character == null ? "No chat open: the prompts alone"
                    : "Input for the next message in this chat");
            totalNote.setTextColor(Fluff.BODY);
            total.setText("Total Tokens: " + b.optLong("total"));
        });
    }

    /** A row's icon button, with room around it for a finger. */
    private TextView rowButton(char icon, String name, Runnable action) {
        TextView b = Ui.iconButton(shell.c, icon, 15, name, action);
        int pad = Ui.dp(shell.c, 9);
        b.setPadding(pad, pad, pad, pad);
        return b;
    }

    /** Saves the order the rows were dragged into. */
    private void dropped() {
        List<JSONObject> before = order();
        List<JSONObject> after = new ArrayList<>();
        for (int i = 0; i < rows.getChildCount(); i++) {
            Object id = rows.getChildAt(i).getTag();
            for (JSONObject p : before) if (p.optString("identifier").equals(id)) after.add(p);
        }
        saveOrder(after);
    }

    // --- Tools ---

    private String picked() {
        int i = picker.selected();
        return i >= 0 && i < pickable.size() ? pickable.get(i) : null;
    }

    /** Puts the picked prompt back in the list, at the end. */
    private void insert() {
        String id = picked();
        if (id == null) return;
        List<JSONObject> order = order();
        for (JSONObject p : order) {
            if (p.optString("identifier").equals(id)) {
                shell.info(name(id) + " is already in the list.");
                return;
            }
        }
        try {
            order.add(new JSONObject().put("identifier", id).put("enabled", true));
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
        saveOrder(order);
        refresh();
    }

    /** Takes a prompt out of the list; it stays pickable, to link back in. */
    private void detach(String id) {
        List<JSONObject> order = order();
        order.removeIf(p -> p.optString("identifier").equals(id));
        saveOrder(order);
        refresh();
    }

    /** The trash button: deletes the picked custom prompt; a built-in one only leaves the list. */
    private void delete() {
        String id = picked();
        if (id == null) return;
        if (custom(id) == null) {
            detach(id);
            return;
        }
        Popups.confirm(shell, "Delete the prompt \"" + name(id) + "\"?", "Delete", () -> {
            List<JSONObject> list = custom();
            list.removeIf(p -> p.optString("identifier").equals(id));
            settings.put(CUSTOM, new JSONArray(list));
            detach(id);
        });
    }

    /** Edits a prompt's text ({@code id} null: a new custom prompt); markers only explain themselves. */
    private void edit(String id) {
        var c = shell.c;
        Builtin b = id == null ? null : builtin(id);
        LinearLayout body = Ui.column(c);
        if (b != null && b.key() == null) {
            body.addView(Ui.body(c, "This is a marker: its content comes from the character, the persona, the "
                    + "lorebooks or the chat. Move it, or switch it off."), Ui.fill());
            shell.root.show(Popups.frame(shell, b.name(), body), true);
            return;
        }
        JSONObject own = id == null ? new JSONObject() : custom(id);
        body.addView(Ui.h4(c, "Name"));
        EditText name = Ui.textPole(c, b != null ? b.name() : "Name this prompt", 1);
        name.setText(b != null ? name(id) : own.optString("name"));
        body.addView(name, Ui.poleMargins(c));
        Select role = null;
        if (b == null) {
            body.addView(Ui.h4(c, "Role"));
            List<String> roles = List.of("system", "user", "assistant");
            role = new Select(c, roles, Math.max(0, roles.indexOf(own.optString("role", "system"))));
            body.addView(role, Ui.poleMargins(c));
        }
        body.addView(Ui.h4(c, "Prompt"));
        EditText content = Ui.textPole(c, "", 8);
        content.setText(b != null ? text(id) : own.optString("content"));
        body.addView(content, Ui.poleMargins(c));
        EditText nameField = name;
        Select roleField = role;
        LinearLayout buttons = Ui.row(c);
        buttons.setGravity(Gravity.CENTER);
        buttons.addView(Ui.menuButton(c, Icon.CHECK, "Save", () -> {
            if (b != null) {
                settings.put(b.key(), content.getText().toString());
                rename(b, nameField.getText().toString().trim());
                edited.accept(b.key());
            } else {
                saveCustom(id, nameField.getText().toString().trim(), roleField.value(),
                        content.getText().toString());
            }
            shell.root.dismiss();
            refresh();
        }), Ui.buttonMargins(c));
        buttons.addView(Ui.menuButton(c, (char) 0, "Cancel", shell.root::dismiss), Ui.buttonMargins(c));
        body.addView(buttons, Ui.fill());
        shell.root.show(Popups.frame(shell, id == null ? "New Prompt" : name(id), body), false);
    }

    /** A built-in prompt's own name; blank, or the default name, goes back to the default. */
    private void rename(Builtin b, String name) {
        try {
            JSONObject names = new JSONObject(settings.object(NAMES).toString());
            if (name.isEmpty() || name.equals(b.name())) {
                names.remove(b.id());
            } else {
                names.put(b.id(), name);
            }
            settings.put(NAMES, names);
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    private void saveCustom(String id, String name, String role, String content) {
        List<JSONObject> list = custom();
        String identifier = id != null ? id : "custom-" + App.newId();
        try {
            JSONObject p = new JSONObject().put("identifier", identifier)
                    .put("name", name.isEmpty() ? "Unnamed prompt" : name).put("role", role).put("content", content);
            list.removeIf(x -> x.optString("identifier").equals(identifier));
            list.add(p);
            settings.put(CUSTOM, new JSONArray(list));
            if (id == null) {
                List<JSONObject> order = order();
                order.add(new JSONObject().put("identifier", identifier).put("enabled", true));
                saveOrder(order);
            }
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }
}
