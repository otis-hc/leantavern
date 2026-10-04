package org.leantavern;

import android.content.Context;
import android.view.View;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** The screens tools/preview renders, with the same sample chat as tools/st-capture's fixtures. */
public final class PreviewScreens {
    private PreviewScreens() {}

    private static final String GREETING = "*You wake with a start, recalling the events that led you deep into the "
            + "forest and the beasts that assailed you. The memories fade as your eyes adjust to the soft glow "
            + "emanating around the room.* \"Ah, you're awake at last. I was so worried, I found you bloodied and "
            + "unconscious.\" *She walks over and clasps your hands in hers, warmth and comfort radiating from her "
            + "touch.*";

    public static List<String> names() {
        return List.of("chat", "ai-config", "api", "formatting", "world-info", "user-settings", "backgrounds",
                "extensions", "persona", "characters", "character-edit", "options", "advanced-definitions",
                "welcome");
    }

    public static View build(String screen, Context c) throws JSONException {
        App app = new App(null, new JSONObject().put("persona.current", 1), null);
        JSONObject card = new JSONObject().put("id", 1).put("name", "Seraphina")
                .put("description", "Seraphina is a guardian of the Eldoria forest, a healer with magic in her hands.")
                .put("first_mes", GREETING).put("character_version", "1.0");
        Model.Character seraphina = new Model.Character(1, "img/seraphina.png", card);
        app.characters = List.of(
                new Model.Summary(1, "Seraphina", true, "1.0", card.getString("description"), "img/seraphina.png",
                        List.of("Fantasy", "Healer"), 3, 5, 2400),
                new Model.Summary(2, "Assistant", false, "", "A helpful assistant.", Model.DEFAULT_AVATAR,
                        List.of(), 1, 2, 300));
        app.personas = List.of(Model.Persona.of(1, "User", "A traveler who got lost in the woods."),
                Model.Persona.of(2, "Wanderer", ""));
        app.lorebooks = List.of(new Model.Lorebook(1, "Eldoria", 3));
        app.settings.put("world_info.active", new org.json.JSONArray().put(1));
        Shell shell = new Shell(c, app);
        // A still frame: everything already where it ends up.
        Anim.reduced = true;
        if (!screen.equals("welcome")) {
            app.character = seraphina;
            app.chatId = 1;
            List<Model.Message> chat = new ArrayList<>();
            chat.add(new Model.Message(1, "Seraphina", false, false, List.of(GREETING), 0));
            chat.add(new Model.Message(2, "User", true, false,
                    List.of("\"Where am I?\" *I try to sit up, wincing.*"), 0));
            chat.add(new Model.Message(3, "Seraphina", false, false, List.of("...",
                    "\"You're in my glade, safe within the Eldoria forest.\" *She gently presses you back onto the "
                            + "bed.* \"Rest now. Your wounds are healing, but slowly.\"", "..."), 1));
            app.chat = chat;
            app.onChat.run();
        }
        switch (screen) {
            case "ai-config" -> shell.show(Shell.Drawer.AI_CONFIG);
            case "api" -> shell.show(Shell.Drawer.API);
            case "formatting" -> shell.show(Shell.Drawer.FORMATTING);
            case "world-info" -> shell.show(Shell.Drawer.WORLD_INFO);
            case "user-settings" -> shell.show(Shell.Drawer.USER_SETTINGS);
            case "backgrounds" -> shell.show(Shell.Drawer.BACKGROUNDS);
            case "extensions" -> shell.show(Shell.Drawer.EXTENSIONS);
            case "persona" -> shell.show(Shell.Drawer.PERSONA);
            case "characters" -> {
                app.character = null;
                shell.show(Shell.Drawer.CHARACTERS);
                app.character = seraphina;
            }
            case "character-edit" -> shell.show(Shell.Drawer.CHARACTERS);
            case "options" -> shell.options();
            case "advanced-definitions" -> Popups.advancedDefinitions(shell, new Settings(card, null));
            default -> { }
        }
        return shell.view();
    }
}
