package org.leantavern;

import android.view.View;
import android.widget.LinearLayout;

import java.util.List;

/** "User Settings" (user-gear icon): theme, chat display and message handling. */
final class UserSettingsPanel implements Shell.Panel {
    private final View view;

    UserSettingsPanel(Shell shell) {
        Form f = new Form(shell.c, shell.app.settings);
        LinearLayout title = Ui.row(f.c);
        title.addView(Ui.h3(f.c, "User Settings"), Ui.margins(f.c, Ui.wrap(), 0, 0, 12, 0));
        title.addView(Ui.body(f.c, "Language:"), Ui.margins(f.c, Ui.wrap(), 0, 0, 6, 0));
        title.addView(new Select(f.c, List.of("Default", "English"), 0), Ui.weight(1));
        f.add(title);
        f.add(Ui.textPole(f.c, "Search", 1), Ui.poleMargins(f.c));

        security(shell, f);

        f.standout("UI Theme", Ui.menuButton(f.c, Icon.FILE_IMPORT, null, null),
                Ui.menuButton(f.c, Icon.FILE_EXPORT, null, null), Ui.menuButton(f.c, Icon.TRASH, null, null));
        f.presetRow("theme", List.of("Dark Lite", "Dark V 1.0", "Azure", "Cappuccino", "Celestial Macaron"),
                Icon.SAVE, Icon.FILE_PLUS);
        f.labeledSelect("Avatars:", "avatar_style", List.of("Circle", "Square", "Rounded", "Rectangle"), "Circle");
        f.labeledSelect("Chat Style:", "chat_display", List.of("Flat", "Bubbles", "Document"), "Flat");
        f.labeledSelect("Media Style:", "media_display", List.of("List", "Gallery"), "List");
        f.labeledSelect("Notifications:", "toastr_position", List.of("Top Left", "Top Center", "Top Right",
                "Bottom Left", "Bottom Center", "Bottom Right"), "Top Left");
        f.drawer("Theme Colors", true, false, d -> {
            for (String color : List.of("Main Text", "Italics Text", "Underlined Text", "Quote Text", "Text Shadow",
                    "Chat Background", "UI Background", "UI Border", "User Message", "AI Message")) {
                d.note(color);
            }
        });
        f.check("reduced_motion", "Reduced Motion", false).setListener(on -> {
            shell.app.settings.put("reduced_motion", on);
            Anim.reduced = on;
        });
        f.check("fast_ui_mode", "No Blur Effect", true);
        f.check("noShadows", "No Text Shadows", true);
        f.check("waifuMode", "Visual Novel Mode", false);
        f.check("expand_message_actions", "Expand Message Actions", false);
        f.check("enableZenSliders", "Zen Sliders", false);
        f.check("enableLabMode", "Mad Lab Mode", false);
        f.check("mesIDDisplay_enabled", "Message IDs", false);
        f.check("hideChatAvatars_enabled", "Hide Chat Avatars", false);
        f.check("message_token_count_enabled", "Message Token Count", false);
        f.check("compact_input_area", "Compact Input Area", true);
        f.check("show_swipe_num_all_messages", "Swipe # for All Messages", false);
        f.check("hotswap_enabled", "Characters Hotswap", true);
        f.check("bogus_folders", "Tags as Folders", true);
        f.check("click_to_edit", "Click to Edit", false);

        f.standout("Character Handling");
        f.labeledSelect("Char List Subheader", "aux_field", List.of("Character Version", "Created by"),
                "Character Version");
        f.labeledSelect("Import Card Tags", "tag_import_setting", List.of("Ask", "None", "All", "Existing"), "Ask");
        f.check("fuzzy_search", "Advanced Character Search", false);
        f.check("prefer_character_prompt", "Prefer Char. Prompt", true);
        f.check("prefer_character_jailbreak", "Prefer Char. Instructions", true);
        f.check("spoiler_free_mode", "Spoiler Free Mode", false);

        f.standout("Miscellaneous");
        f.buttons(Ui.menuButton(f.c, (char) 0, "Reload Chat", shell.app::reloadChat),
                Ui.menuButton(f.c, (char) 0, "Debug Menu", () -> Popups.debugLog(shell)));
        f.check("debug.log", "Debug Log", false);
        f.check("smooth_streaming", "Smooth Streaming", false);
        f.check("stream_fade_in", "Stream Fade-In", false);
        f.check("world_import_dialog", "Lorebook Import Dialog", true);
        f.check("enable_auto_select_input", "Auto-select Input Text", false);
        f.check("restore_user_input", "Restore User Input", true);

        f.standout("Chat/Message Handling");
        f.sliders(2,
                new Form.Spec("chat_truncation", "# Msg. to Load", 0, 1000, 5, 100),
                new Form.Spec("streaming_fps", "Streaming FPS", 5, 100, 5, 30));
        f.note("Example Messages Behavior:");
        f.select("example_messages_behavior", List.of("Gradual push-out", "Always include examples",
                "Never include examples"), "Gradual push-out");
        f.labeledSelect("Enter to Send:", "send_on_enter", List.of("Disabled", "Automatic (PC)", "Enabled"),
                "Disabled");
        f.check("continue_on_send", "\"Send\" to Continue", false);
        f.check("quick_continue", "Quick \"Continue\" button", false);
        f.check("swipes", "Swipes", true);
        f.check("gestures", "Gestures", true);
        f.check("auto_load_chat", "Auto-load Last Chat", true);
        f.check("auto_scroll_chat_to_bottom", "Auto-scroll Chat", true);
        f.check("auto_save_msg_edits", "Auto-save Message Edits", false);
        f.check("confirm_message_delete", "Confirm message deletion", true);
        f.check("auto_fix_generated_markdown", "Auto-fix Markdown", true);
        f.check("allow_name2_display", "Show {{char}}: in responses", false);
        f.check("allow_name1_display", "Show {{user}}: in responses", false);
        f.check("encode_tags", "Show <tags> in responses", false);
        f.drawer("Auto-swipe", false, false, d -> {
            d.check("auto_swipe", "Enabled", false);
            d.note("Minimum generated message length");
            d.input("auto_swipe_minimum_length", "0");
            d.note("Blacklisted words");
            d.textarea("auto_swipe_blacklist", "words you dont want to see", 2);
            d.note("Blacklisted word count to swipe");
            d.input("auto_swipe_blacklist_threshold", "2");
        });
        f.drawer("Auto-Continue", false, false, d -> {
            d.check("auto_continue.enabled", "Enabled", false);
            d.check("auto_continue.allow_chat_completions", "Allow for Chat Completion APIs", false);
            d.note("Target length (tokens)");
            d.input("auto_continue.target_length", "400");
        });
        view = f.scroll();
    }

    /** Where the keys live, and whether opening the data needs a fingerprint, face or the screen lock. */
    private static void security(Shell shell, Form f) {
        f.standout("Security");
        App.Security security = shell.app.security;
        if (security == null) {
            f.note("Key protection is only available on the phone.");
            return;
        }
        f.note("Keys are kept in: " + security.level());
        Check auth = f.checkNote(null, "Require fingerprint, face or screen lock", security.requiresAuth(),
                "The key to your data is bound to it: without it, nothing can be read. Asked every time "
                        + "the app opens. Removing the phone's screen lock makes the data unreadable.");
        auth.setListener(on -> security.setRequireAuth(on, () -> shell.info(on
                ? "Your data now needs you to unlock it." : "Your data no longer asks you to unlock it."), m -> {
                    auth.setChecked(!on, false);
                    shell.error(m);
                }));
        f.labeledSelect("Lock after leaving:", "security.lock_timeout",
                List.of("Immediately", "1 minute", "5 minutes", "15 minutes", "30 minutes", "1 hour",
                        "Until restart"),
                "5 minutes");
        f.note("A response may keep streaming during this time. Locking saves what arrived, closes the "
                + "database and removes its key from the app.");
    }

    @Override
    public View view() {
        return view;
    }
}
