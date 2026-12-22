package org.leantavern;

import android.content.Context;
import android.view.View;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** The screens tools/preview renders, with a sample chat. */
public final class PreviewScreens {
    private PreviewScreens() {}

    private static final String GREETING = "*The door of the Lantern Inn swings shut behind you, and the rain stays "
            + "outside.* \"You look soaked through, friend. Sit by the fire.\" *Marlo slides a bowl of stew across "
            + "the counter and nods at the empty stool.*";

    private static final String MARKDOWN = """
            ## The Lantern Inn
            *He wipes the counter.* "Rooms are upstairs."
            ---
            ### On the menu
            - Stew of the day, with **fresh** bread
            - Cider
              - warm or cold
            > Pay before you sleep, friend.

            Hello---Something, and Something ## Hello stay as they are.
            * He shrugs. *
            ```markdown
            ## Notes
            - **Bold** and *italic*, `code` and [a link](https://example.org)
            > quoted
            ---
            ```""";

    public static List<String> names() {
        return List.of("chat", "ai-config", "api", "formatting", "world-info", "user-settings", "images",
                "extensions", "persona", "persona-grid", "characters", "characters-grid", "character-edit", "options", "advanced-definitions", "about",
                "welcome", "world-info-entry", "welcome-empty", "chat-edit", "chat-greeting", "locked", "locked-error",
                "erase", "chat-markdown", "chat-themed", "color-picker",
                "switch-model");
    }

    public static View build(String screen, Context c) throws JSONException {
        Fluff.loadFonts(c);
        // A still frame: everything already where it ends up.
        Anim.reduced = true;
        switch (screen) {
            case "locked" -> {
                return page(c, LockScreen.locked(c, null, () -> {}, () -> {}));
            }
            case "locked-error" -> {
                return page(c, LockScreen.locked(c, "Couldn't open your data: file is not a database", () -> {}, () -> {}));
            }
            case "erase" -> {
                return page(c, LockScreen.erasePage(c, () -> {}, () -> {}));
            }
            default -> { }
        }
        App app = new App(null, new JSONObject().put("persona.current", 1), null);
        app.security = new App.Security() {
            @Override
            public Protection protection() {
                return Protection.ANY_UNLOCK;
            }

            @Override
            public String level() {
                return "StrongBox (secure chip)";
            }

            @Override
            public void protect(Protection to, Runnable done, java.util.function.Consumer<String> failed) {}
        };
        JSONObject card = new JSONObject().put("id", 1).put("name", "Marlo")
                .put("description", "Marlo keeps the Lantern Inn at the crossroads, where travelers trade stories for a hot meal.")
                .put("first_mes", GREETING).put("character_version", "1.0");
        Model.Character marlo = new Model.Character(1, "img/sample-avatar.png", card);
        app.characters = List.of(
                new Model.Summary(1, "Marlo", true, "1.0", card.getString("description"), "img/sample-avatar.png",
                        List.of("Fantasy", "Innkeeper"), 3, 5, 2400),
                new Model.Summary(2, "Assistant", false, "", "A helpful assistant.", Model.DEFAULT_AVATAR,
                        List.of(), 1, 2, 300),
                new Model.Summary(3, "Seraphina Nightingale of the Whispering Woods", true, "2.1",
                        "A forest guardian who speaks with the owls.", Model.DEFAULT_AVATAR, List.of("Fantasy"), 1, 1,
                        900));
        app.personas = List.of(Model.Persona.of(1, "User", "A traveler caught in the rain."),
                Model.Persona.of(2, "Wanderer", ""),
                Model.Persona.of(3, "Captain Aurelia Vantablack of the Northern Fleet",
                        "A retired sailor who runs a bookshop by the harbor and never stops telling stories.")
                        .with("title", "Harbor bookseller"));
        app.settings.put("persona.default", 3);
        app.chatPersona = 3;
        app.lorebooks = List.of(new Model.Lorebook(1, "Lantern Inn", 3));
        app.settings.put("world_info.active", new org.json.JSONArray().put(1));
        if (screen.equals("chat-themed")) {
            app.settings.put(Fluff.MESSAGES_KEY, "Bubbles");
            app.settings.put(Avatar.SHAPE_KEY, "Rounded");
            app.settings.put(Fluff.CHAT_FONT_KEY, "Large");
            app.settings.put(Fluff.QUOTES.key(), "#7FC8F8");
            app.settings.put(Fluff.BACKGROUND.key(), "#1B1F2A");
        }
        Shell shell = new Shell(c, app);
        // A still frame: everything already where it ends up.
        Anim.reduced = true;
        if (screen.equals("welcome-empty")) {
            shell.chat.showRecent(List.of());
        } else if (screen.equals("welcome")) {
            shell.chat.showRecent(List.of(
                    new Model.Chat(4, 1, "", 2, 12, 5300, "\"Eat first. The stairs creak, but the bed doesn't.\" *He "
                            + "wipes the counter and pulls up a stool.*"),
                    new Model.Chat(2, 2, "Recipes", 1, 4, 900, "Here are three ideas for dinner tonight."),
                    new Model.Chat(3, 1, "", 1, 40, 21000, "\"Every traveler leaves a story here.\""),
                    new Model.Chat(5, 1, "", 3, 2, 400, "*The door swings shut behind you.*")));
        } else {
            app.character = marlo;
            app.chatId = 1;
            List<Model.Message> chat = new ArrayList<>();
            if (screen.equals("chat-markdown")) {
                chat.add(new Model.Message(1, "Marlo", false, false, List.of(MARKDOWN), 0, List.of(), List.of()));
            } else if (screen.equals("chat-greeting")) {
                chat.add(new Model.Message(1, "Marlo", false, false, List.of(GREETING,
                        "*Marlo looks up from the ledger.* \"Late for travelers. Room or a meal?\""), 1, List.of(), List.of()));
            } else {
                chat.add(new Model.Message(1, "Marlo", false, false, List.of(GREETING), 0, List.of(), List.of()));
                chat.add(new Model.Message(2, "User", true, false,
                        List.of("\"Thanks. Is there a room for the night?\" *I shake the rain off my coat.*"), 0, List.of(), List.of()));
                chat.add(new Model.Message(3, "Marlo", false, false, List.of("...",
                        "\"Last one upstairs, with a window over the river.\" *He sets a brass key beside your bowl.* "
                                + "\"Eat first. The stairs creak, but the bed doesn't.\"", "..."), 1, List.of(), List.of()));
            }
            app.chat = chat;
            app.onChat.run();
            if (screen.equals("chat-edit")) shell.chat.edit(chat.get(1));
        }
        switch (screen) {
            case "ai-config" -> shell.show(Shell.Drawer.AI_CONFIG);
            case "api" -> {
                app.settings.put("proxy.enabled", true);
                app.settings.put("proxy.address", "socks5://127.0.0.1:9050");
                app.profile().put("model", "deepseek-chat").put(App.SAVED_MODELS, new org.json.JSONArray()
                        .put("deepseek-chat").put("deepseek-reasoner").put("accounts/fireworks/models/llama-v3p1-405b-instruct-long-context"));
                shell.show(Shell.Drawer.API);
            }
            case "formatting" -> shell.show(Shell.Drawer.FORMATTING);
            case "world-info", "world-info-entry" -> {
                shell.show(Shell.Drawer.WORLD_INFO);
                WorldInfoPanel wi = (WorldInfoPanel) shell.panels[Shell.Drawer.WORLD_INFO.ordinal()];
                wi.edit(1);
                wi.setEntries(List.of(
                        new JSONObject().put("id", 1).put("book_id", 1).put("comment", "Lantern Inn")
                                .put("keys", new org.json.JSONArray().put("Lantern").put("inn"))
                                .put("content", "The Lantern Inn stands where the river road meets the highway.")
                                .put("position", "at_depth").put("role", "user").put("sticky", 2)
                                .put("secondary_keys", new org.json.JSONArray().put("night")),
                        new JSONObject().put("id", 2).put("book_id", 1).put("comment", "The cellar")
                                .put("constant", true).put("content", "Cider barrels, and a door that stays locked."),
                        new JSONObject().put("id", 3).put("book_id", 1).put("enabled", false)
                                .put("keys", new org.json.JSONArray().put("river"))));
                if (screen.equals("world-info-entry")) wi.openAll(true);
            }
            case "user-settings" -> shell.show(Shell.Drawer.USER_SETTINGS);
            case "images" -> shell.show(Shell.Drawer.IMAGES);
            case "extensions" -> shell.show(Shell.Drawer.EXTENSIONS);
            case "persona" -> shell.show(Shell.Drawer.PERSONA);
            case "persona-grid" -> {
                app.settings.put("persona.grid", true);
                shell.show(Shell.Drawer.PERSONA);
            }
            case "characters", "characters-grid" -> {
                app.settings.put("characters.grid", screen.equals("characters-grid"));
                app.character = null;
                shell.show(Shell.Drawer.CHARACTERS);
                app.character = marlo;
            }
            case "character-edit" -> shell.show(Shell.Drawer.CHARACTERS);
            case "options" -> shell.options();
            case "switch-model" -> {
                app.profile().put("model", "deepseek-chat").put(App.SAVED_MODELS, new org.json.JSONArray()
                        .put("deepseek-chat").put("deepseek-reasoner"));
                app.addProfile("Local");
                app.profile().put("model", "qwen3-8b");
                shell.switchConnection();
            }
            case "advanced-definitions" -> Popups.advancedDefinitions(shell, new Settings(card, null));
            case "about" -> About.show(shell);
            case "color-picker" -> ColorPicker.show(shell, Fluff.QUOTES, () -> {});
            default -> { }
        }
        return page(c, shell.view());
    }

    /** As the activity shows it: on the theme's background, in a host that takes the first focus. */
    private static View page(Context c, View content) {
        android.widget.FrameLayout host = new android.widget.FrameLayout(c);
        host.setBackgroundColor(Fluff.BLUR_TINT);
        host.setFocusableInTouchMode(true);
        host.addView(content, new android.widget.FrameLayout.LayoutParams(-1, -1));
        return host;
    }
}
