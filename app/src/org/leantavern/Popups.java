package org.leantavern;

import android.graphics.Typeface;
import android.view.Gravity;
import android.view.View;
import android.view.textclassifier.TextClassifier;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;
import java.util.function.Consumer;

/** Popups and floating panels, shown over the page with {@link Overlay}. */
final class Popups {
    private Popups() {}


    /** One choice of {@link #menu}. */
    record Item(char icon, String label, Runnable action) {}

    /** A small menu next to {@code anchor}; picking an item closes it first. */
    static void menu(Shell shell, View anchor, List<Item> items) {
        var c = shell.c;
        LinearLayout menu = Ui.column(c);
        menu.setBackground(Ui.box(c, Fluff.BLUR_TINT, 10));
        menu.setPadding(Ui.dp(c, 2), Ui.dp(c, 2), Ui.dp(c, 2), Ui.dp(c, 2));
        for (Item item : items) {
            menu.addView(Ui.menuItem(c, item.icon(), item.label(), () -> {
                shell.root.dismiss();
                item.action().run();
            }), Ui.fill());
        }
        shell.root.showBeside(menu, anchor);
    }

    /** The popup frame: title, close button, scrolling body. */
    static View frame(Shell shell, String title, View body) {
        var c = shell.c;
        LinearLayout col = Ui.column(c);
        col.setBackground(Ui.box(c, Fluff.BLUR_TINT, 10));
        col.setPadding(Ui.dp(c, 10), Ui.dp(c, 8), Ui.dp(c, 10), Ui.dp(c, 10));
        FrameLayout header = new FrameLayout(c);
        TextView h = Ui.h3(c, title);
        h.setGravity(Gravity.CENTER);
        // Clear of the close button on both sides, so it stays centered.
        h.setPadding(Ui.dp(c, 30), 0, Ui.dp(c, 30), 0);
        header.addView(h, Ui.frame(-1, -2, Gravity.CENTER));
        header.addView(Ui.roomy(Ui.iconButton(c, Icon.CIRCLE_XMARK, 20, "Close", shell.root::dismiss)),
                Ui.frame(-2, -2, Gravity.END));
        col.addView(header, Ui.margins(c, Ui.fill(), 0, 0, 0, 6));
        ScrollView scroll = new ScrollView(c);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.addView(body);
        col.addView(scroll, Ui.fill());
        return col;
    }

    /** The open character's chats, most recent first, and a search through them. */
    static void chatHistory(Shell shell) {
        var c = shell.c;
        Model.Character ch = shell.app.character;
        if (ch == null) {
            shell.error("Select a character first.");
            return;
        }
        LinearLayout body = Ui.column(c);
        LinearLayout tools = Ui.row(c);
        tools.addView(Ui.menuButton(c, Icon.PLUS, "New Chat", () -> {
            shell.root.dismiss();
            shell.app.newChat();
        }), Ui.buttonMargins(c));
        body.addView(tools);
        LinearLayout list = Ui.column(c);
        List<View> all = new java.util.ArrayList<>();
        Runnable showAll = () -> {
            for (View entry : all) list.addView(entry);
        };
        EditText search = ChatSearch.field(shell, ch.id(), list, showAll);
        body.addView(search, Ui.margins(c, Ui.fill(), 0, 4, 0, 4));
        body.addView(list, Ui.fill());
        Runnable[] load = new Runnable[1];
        // A deleted chat leaves the list where it is, search results too, instead of the popup reopening.
        Consumer<View> deleted = entry -> {
            list.removeView(entry);
            load[0].run();
        };
        load[0] = () -> shell.app.chats(chats -> {
            all.clear();
            for (Model.Chat chat : chats) all.add(chatEntry(shell, chat, ch.name(), deleted));
            if (!search.getText().toString().isBlank()) return;
            list.removeAllViews();
            showAll.run();
        });
        load[0].run();
        // Replies starting and ending show while it's open.
        shell.onChatsShown = () -> {
            if (list.isAttachedToWindow()) load[0].run();
        };
        shell.root.show(frame(shell, "Chat History: " + ch.name(), body), true);
    }

    private static View chatEntry(Shell shell, Model.Chat chat, String who, Consumer<View> deleted) {
        var c = shell.c;
        LinearLayout block = Ui.column(c);
        block.setBackground(Ui.box(c, chat.id() == shell.app.chatId ? Fluff.WHITE30 : Fluff.BLACK30, 10));
        block.setPadding(Ui.dp(c, 8), Ui.dp(c, 6), Ui.dp(c, 8), Ui.dp(c, 6));
        LinearLayout head = Ui.row(c);
        String name = chat.name().isEmpty() ? "Chat #" + chat.number() : chat.name();
        head.addView(Ui.oneLine(Ui.bold(Ui.body(c, name))), Ui.weight(1));
        if (shell.app.replyingIn(chat.id())) {
            head.addView(ChatView.replyingMark(c), Ui.margins(c, Ui.wrap(), 6, 2, 0, 0));
        }
        head.addView(Ui.small(c, chat.messages() + " 💬"), Ui.margins(c, Ui.wrap(), 6, 0, 6, 0));
        head.addView(Ui.iconButton(c, Icon.SKULL, 14, "Delete chat", () -> confirm(shell, "Delete this chat?", "Delete",
                () -> shell.app.deleteChat(chat.id(), () -> deleted.accept(block)))));
        block.addView(head, Ui.fill());
        TextView preview = Ui.text(c, ChatView.excerpt(shell.app, chat, who),
                Fluff.FONT * 0.85f, Fluff.EM);
        preview.setMaxLines(2);
        preview.setEllipsize(android.text.TextUtils.TruncateAt.END);
        block.addView(preview, Ui.fill());
        Ui.clickable(block, () -> {
            shell.root.dismiss();
            shell.app.openChat(chat.id());
        });
        block.setLayoutParams(Ui.margins(c, Ui.fill(), 0, 4, 0, 4));
        return block;
    }

    /** The card fields that don't fit the side panel, edited in {@code card}. */
    static void advancedDefinitions(Shell shell, Settings card) {
        Form f = new Form(shell.c, card);
        f.drawer("Prompt Overrides", false, false, d -> {
            d.note("Replace the global prompts. {{original}} keeps the global text.");
            d.h4("Main Prompt");
            d.textarea("system_prompt", "", 3);
            d.h4("Post-History Instructions");
            d.textarea("post_history_instructions", "", 3);
        });
        f.drawer("Creator's Metadata (the AI never sees this)", false, false, d -> {
            d.h4("Created by");
            d.input("creator", "");
            d.h4("Character Version");
            d.input("character_version", "");
            d.h4("Creator's Notes");
            d.textarea("creator_notes", "", 3);
        });
        f.h4("Personality summary");
        f.textarea("personality", "(Their personality in a few words)", 3);
        f.h4("Scenario");
        f.textarea("scenario", "(Where and how the chat takes place)", 3);
        f.h4("Examples of dialogue");
        f.textarea("mes_example", "(Sample exchanges. Put <START> on its own line before each one.)", 5);
        characterNote(f, card);
        LinearLayout done = Ui.row(f.c);
        done.setGravity(Gravity.CENTER);
        done.addView(Ui.menuButton(f.c, (char) 0, "Close", shell.root::dismiss), Ui.margins(f.c, Ui.wrap(), 0, 5, 0, 5));
        f.add(done);
        String name = card.string("name", "New character");
        shell.root.show(frame(shell, name + " - Advanced Definitions", f.view()), true);
    }

    /** "Character's Note": text put into the chat at a depth, as a system, user or assistant message. */
    private static void characterNote(Form f, Settings card) {
        var c = f.c;
        JSONObject note = card.object("depth_prompt");
        Runnable save = () -> card.put("depth_prompt", note);
        f.h4("Character's Note");
        EditText text = f.add(Ui.textPole(c, "(Text placed into the chat at the depth and role below)", 3),
                Ui.poleMargins(c));
        text.setText(note.optString("prompt"));
        text.addTextChangedListener(Ui.onText(t -> {
            put(note, "prompt", t);
            save.run();
        }));
        LinearLayout r = Ui.row(c);
        r.addView(Ui.small(c, "@ Depth"), Ui.margins(c, Ui.wrap(), 0, 0, 6, 0));
        EditText depth = Ui.textPole(c, "4", 1);
        depth.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        depth.setText(String.valueOf(note.optInt("depth", 4)));
        depth.addTextChangedListener(Ui.onText(t -> {
            try {
                put(note, "depth", Math.max(0, Integer.parseInt(t)));
                save.run();
            } catch (NumberFormatException ignored) {
                // Half-typed; the last valid depth stays.
            }
        }));
        r.addView(depth, Ui.weight(1));
        r.addView(Ui.small(c, "Role"), Ui.margins(c, Ui.wrap(), 10, 0, 6, 0));
        List<String> roles = List.of("system", "user", "assistant");
        Select role = new Select(c, List.of("System", "User", "Assistant"),
                Math.max(0, roles.indexOf(note.optString("role", "system"))));
        role.setListener(i -> {
            put(note, "role", roles.get(i));
            save.run();
        });
        r.addView(role, Ui.weight(1.5f));
        f.add(r, Ui.margins(c, Ui.fill(), 0, 2, 0, 4));
    }

    private static void put(JSONObject o, String key, Object value) {
        try {
            o.put(key, value);
        } catch (org.json.JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The card's alternate greetings: each becomes another swipe of a new chat's first message. */
    static void greetings(Shell shell, Settings card) {
        var c = shell.c;
        List<String> list = Model.strings(card.array("alternate_greetings"));
        LinearLayout body = Ui.column(c);
        Runnable save = () -> card.put("alternate_greetings", new JSONArray(list));
        Runnable[] fill = new Runnable[1];
        fill[0] = () -> {
            body.removeAllViews();
            for (int i = 0; i < list.size(); i++) {
                int index = i;
                LinearLayout head = Ui.row(c);
                head.addView(Ui.bold(Ui.body(c, "Alternate Greeting #" + (i + 1))), Ui.weight(1));
                head.addView(Ui.iconButton(c, Icon.TRASH, 15, "Delete greeting", () -> {
                    list.remove(index);
                    save.run();
                    fill[0].run();
                }));
                body.addView(head, Ui.margins(c, Ui.fill(), 0, 6, 0, 0));
                EditText text = Ui.textPole(c, "", 4);
                text.setText(list.get(i));
                text.addTextChangedListener(Ui.onText(t -> {
                    list.set(index, t);
                    save.run();
                }));
                body.addView(text, Ui.poleMargins(c));
            }
            if (list.isEmpty()) body.addView(Ui.text(c, "No alternate greetings yet.", Fluff.FONT, Fluff.EM));
            LinearLayout add = Ui.row(c);
            add.setGravity(Gravity.CENTER);
            add.addView(Ui.menuButton(c, Icon.PLUS, "Add", () -> {
                list.add("");
                save.run();
                fill[0].run();
            }), Ui.buttonMargins(c));
            body.addView(add, Ui.fill());
        };
        fill[0].run();
        shell.root.show(frame(shell, "Alternate Greetings", body), true);
    }

    /** "Link to World Info": the lorebook the character always brings into its chats. */
    static void linkLorebook(Shell shell, Settings card) {
        var c = shell.c;
        LinearLayout body = Ui.column(c);
        long current = (long) card.number("world", 0);
        body.addView(pick(shell, "None", current == 0, () -> card.put("world", 0)));
        for (Model.Lorebook book : shell.app.lorebooks) {
            body.addView(pick(shell, book.name(), book.id() == current, () -> card.put("world", book.id())));
        }
        if (shell.app.lorebooks.isEmpty()) {
            body.addView(Ui.text(c, "No lorebooks yet: create one in World Info.", Fluff.FONT, Fluff.EM),
                    Ui.margins(c, Ui.fill(), 0, 6, 0, 0));
        }
        shell.root.show(frame(shell, "Character Lore", body), true);
    }

    private static View pick(Shell shell, String label, boolean selected, Runnable action) {
        var c = shell.c;
        TextView item = Ui.body(c, label);
        item.setPadding(Ui.dp(c, 10), Ui.dp(c, 8), Ui.dp(c, 10), Ui.dp(c, 8));
        if (selected) item.setBackground(Ui.box(c, Fluff.WHITE30, 5));
        Ui.clickable(item, () -> {
            action.run();
            shell.root.dismiss();
        });
        return item;
    }

    /** A yes/no question; {@code action} runs on yes. */
    static void confirm(Shell shell, String question, String yes, Runnable action) {
        ask(shell, question, danger(shell, yes, action));
    }

    /** Also release pending data on Back, outside taps, or a screen closing. */
    static void confirm(Shell shell, String question, String yes, Runnable action, Runnable canceled) {
        TextView choice = Ui.menuButton(shell.c, (char) 0, yes, null);
        choice.setBackground(Ui.box(shell.c, Fluff.CRIMSON70, 5));
        View.OnAttachStateChangeListener cleanup = new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View v) {}
            @Override public void onViewDetachedFromWindow(View v) {
                canceled.run();
            }
        };
        choice.addOnAttachStateChangeListener(cleanup);
        choice.setOnClickListener(v -> {
            v.removeOnAttachStateChangeListener(cleanup);
            shell.root.dismiss();
            action.run();
        });
        ask(shell, question, choice);
    }

    /**
     * Deletes the shown swipe or, confirmed once more, the whole message with all its swipes. A message
     * with one swipe is just confirmed. {@code before} runs ahead of either deletion.
     */
    static void deleteMessage(Shell shell, Model.Message m, Runnable before) {
        App app = shell.app;
        int swipes = m.swipes().size();
        Runnable whole = () -> {
            before.run();
            app.deleteMessage(m.id());
        };
        if (swipes < 2) {
            confirm(shell, "Delete this message?", "Delete", whole);
            return;
        }
        ask(shell, "Delete only this swipe, or the message with all " + swipes + " swipes?",
                danger(shell, "Delete swipe", () -> {
                    before.run();
                    app.deleteSwipe(m.id(), m.swipeId());
                }),
                danger(shell, "Delete message", () -> confirm(shell,
                        "Delete this message and all " + swipes + " of its swipes?", "Delete", whole)));
    }

    private static TextView danger(Shell shell, String label, Runnable action) {
        TextView button = Ui.menuButton(shell.c, (char) 0, label, () -> {
            shell.root.dismiss();
            action.run();
        });
        button.setBackground(Ui.box(shell.c, Fluff.CRIMSON70, 5));
        return button;
    }

    /** {@code question} with its {@code choices}, then Cancel. */
    private static void ask(Shell shell, String question, TextView... choices) {
        var c = shell.c;
        LinearLayout body = Ui.column(c);
        TextView q = Ui.body(c, question);
        q.setGravity(Gravity.CENTER);
        body.addView(q, Ui.margins(c, Ui.fill(), 0, 4, 0, 10));
        Flow buttons = new Flow(c, true);
        for (TextView choice : choices) buttons.addView(choice);
        buttons.addView(Ui.menuButton(c, (char) 0, "Cancel", shell.root::dismiss));
        body.addView(buttons, Ui.fill());
        shell.root.show(frame(shell, "Are you sure?", body), true);
    }

    /** The core's debug log, newest last; Refresh and Clear update it in place. */
    static void debugLog(Shell shell) {
        var c = shell.c;
        LinearLayout body = Ui.column(c);
        TextView view = Ui.text(c, "Loading...", Fluff.FONT * 0.75f, Fluff.BODY);
        view.setTypeface(Typeface.MONOSPACE);
        view.setTextIsSelectable(true);
        view.setTextClassifier(TextClassifier.NO_OP);
        Runnable load = () -> shell.app.debugLog(log -> view.setText(logText(log)));
        LinearLayout buttons = Ui.row(c);
        buttons.setGravity(Gravity.CENTER);
        buttons.addView(Ui.menuButton(c, Icon.REPEAT, "Refresh", load), Ui.buttonMargins(c));
        buttons.addView(Ui.menuButton(c, Icon.TRASH, "Clear", () -> shell.app.clearDebugLog(load)),
                Ui.buttonMargins(c));
        body.addView(buttons, Ui.margins(c, Ui.fill(), 0, 0, 0, 6));
        body.addView(view, Ui.fill());
        shell.root.show(frame(shell, "Debug Log", body), true);
        load.run();
    }

    private static CharSequence logText(JSONObject log) {
        JSONArray entries = log.optJSONArray("entries");
        StringBuilder text = new StringBuilder();
        if (!log.optBoolean("on")) text.append("The debug log is off: turn it on in User Settings.\n");
        if (log.optLong("dropped") > 0) text.append(log.optLong("dropped")).append(" older entries dropped.\n");
        for (int i = 0; entries != null && i < entries.length(); i++) {
            JSONObject e = entries.optJSONObject(i);
            text.append("\n#").append(e.optLong("n")).append("  +").append(e.optLong("ms")).append(" ms  ")
                    .append(e.optString("kind")).append('\n').append(e.optString("text")).append('\n');
        }
        return text.length() == 0 ? "Nothing logged yet." : text;
    }

    /**
     * Labeled one-line fields (the first one required); {@code done} gets their texts on OK.
     */
    static void fields(Shell shell, String title, List<String> labels, List<String> values,
            Consumer<List<String>> done) {
        fields(shell, title, labels, values, android.text.InputType.TYPE_CLASS_TEXT, done);
    }

    /** {@link #fields}, typed as {@code inputType} (the number pad for numbers). */
    static void fields(Shell shell, String title, List<String> labels, List<String> values, int inputType,
            Consumer<List<String>> done) {
        var c = shell.c;
        LinearLayout body = Ui.column(c);
        List<EditText> inputs = new java.util.ArrayList<>();
        for (int i = 0; i < labels.size(); i++) {
            body.addView(Ui.small(c, labels.get(i)), Ui.margins(c, Ui.fill(), 0, i == 0 ? 0 : 6, 0, 0));
            EditText e = Ui.textPole(c, "", 1);
            e.setInputType(inputType);
            e.setText(values.get(i));
            inputs.add(e);
            body.addView(e, Ui.poleMargins(c));
        }
        LinearLayout buttons = Ui.row(c);
        buttons.setGravity(Gravity.CENTER);
        buttons.addView(Ui.menuButton(c, Icon.CHECK, "OK", () -> {
            List<String> out = new java.util.ArrayList<>();
            for (EditText e : inputs) out.add(e.getText().toString().trim());
            if (out.get(0).isEmpty()) {
                shell.error(labels.get(0).replace(":", "") + " can't be empty.");
                return;
            }
            shell.root.dismiss();
            done.accept(out);
        }), Ui.buttonMargins(c));
        buttons.addView(Ui.menuButton(c, (char) 0, "Cancel", shell.root::dismiss), Ui.buttonMargins(c));
        body.addView(buttons, Ui.fill());
        shell.root.show(frame(shell, title, body), false);
        inputs.get(0).requestFocus();
    }

    /** One text to write or change; {@code done} gets it on Save. */
    static void text(Shell shell, String title, String initial, int lines, Consumer<String> done) {
        var c = shell.c;
        LinearLayout body = Ui.column(c);
        EditText field = Ui.textPole(c, "", lines);
        field.setText(initial);
        body.addView(field, Ui.poleMargins(c));
        LinearLayout buttons = Ui.row(c);
        buttons.setGravity(Gravity.CENTER);
        buttons.addView(Ui.menuButton(c, Icon.CHECK, "Save", () -> {
            shell.root.dismiss();
            done.accept(field.getText().toString());
        }), Ui.buttonMargins(c));
        buttons.addView(Ui.menuButton(c, (char) 0, "Cancel", shell.root::dismiss), Ui.buttonMargins(c));
        body.addView(buttons, Ui.fill());
        shell.root.show(frame(shell, title, body), false);
    }
}
