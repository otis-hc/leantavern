package org.leantavern;

import android.view.View;
import android.widget.LinearLayout;

import java.util.List;
import java.util.function.BiConsumer;

import org.json.JSONObject;
import org.leantavern.App.Security.Protection;

/**
 * "User Settings" (user-gear icon): lock, theme, interface, chat, backup, connection, diagnostics and
 * about. Only settings the app acts on are shown; others come as they're built.
 */
final class UserSettingsPanel implements Shell.Panel {
    private final View view;

    UserSettingsPanel(Shell shell) {
        Form f = new Form(shell.c, shell.app.settings);
        f.h3("User Settings");

        lock(shell, f);
        theme(shell, f);

        f.standout("Interface");
        f.checkNote("reduced_motion", "Reduced motion", false, "No animations.").setListener(on -> {
            shell.app.settings.put("reduced_motion", on);
            Anim.reduced = on;
        });
        f.checkNote(Furry.SETTING, "Fluff up icons", false, "People icons and blank avatars get ears.")
                .setListener(on -> {
                    shell.app.settings.put(Furry.SETTING, on);
                    redraw(shell);
                });
        f.checkNote("bogus_folders", "Tags as folders", true, "Folder tags group characters (Manage Tags).");

        chat(shell, f);

        f.standout("Backup");
        f.spread(f.button(Icon.DOWNLOAD, "Back up", () -> Backups.create(shell)),
                f.button(Icon.UPLOAD, "Restore", () -> Backups.restore(shell)));
        f.note("Backups exclude saved API keys. Anyone with the file can read your chats and settings.");

        // Folded unless something in them is on, so a weakened default is never out of sight.
        Settings s = shell.app.settings;
        boolean loosened = s.flag(Core.USER_CAS, false) || s.flag("tls.classic_kx", false)
                || s.flag("tls.more_ciphers", false);
        f.drawer("Connection", true, loosened, d -> connection(shell, d));
        f.drawer("Diagnostics", true, s.flag("debug.log", false), d -> {
            d.checkNote("debug.log", "Debug log", false, "In memory only. Wiped when turned off.");
            d.spread(d.button(Icon.LIST_UL, "View log", () -> Popups.debugLog(shell)),
                    d.button(Icon.REPEAT, "Reload chat", shell.app::reloadChat),
                    d.button(Icon.SHIELD_HALVED, "Self scan", () -> selfScan(shell)));
            d.note("Self scan clears broken leftovers and shrinks the data.");
        });

        LinearLayout about = f.spread(f.button(Icon.CIRCLE_INFO, "About LeanTavern", () -> About.show(shell)));
        ((LinearLayout.LayoutParams) about.getLayoutParams()).topMargin = Ui.dp(f.c, 12);
        view = f.scroll();
    }

    /** Every icon, color and avatar is drawn again; Settings stays open, scrolled where it was. */
    private void redraw(Shell shell) {
        if (!(shell.c instanceof MainActivity activity)) return;
        int y = view().getScrollY();
        Shell next = activity.redraw();
        next.show(Shell.Drawer.USER_SETTINGS);
        View again = next.panels[Shell.Drawer.USER_SETTINGS.ordinal()].view();
        again.post(() -> again.scrollTo(0, y));
    }

    /** Colors, sizes and shapes: each change draws the screen again in it. */
    private void theme(Shell shell, Form f) {
        Settings s = shell.app.settings;
        f.standout("Theme", Ui.toolButton(f.c, Icon.REPEAT, "Reset the theme",
                () -> Popups.confirm(shell, "Back to the default colors, sizes and shapes?", "Reset", () -> {
                    Fluff.reset(s);
                    redraw(shell);
                })));
        Runnable changed = () -> redraw(shell);
        f.spread(ColorPicker.button(shell, Fluff.TEXT, changed), ColorPicker.button(shell, Fluff.ITALICS, changed));
        f.spread(ColorPicker.button(shell, Fluff.QUOTES, changed),
                ColorPicker.button(shell, Fluff.BACKGROUND, changed));
        f.cells(new String[] {"Chat text", "Messages", "Avatars"},
                themeChoice(shell, f, Fluff.CHAT_FONT_KEY, Fluff.CHAT_FONT_SIZES, "Normal"),
                themeChoice(shell, f, Fluff.MESSAGES_KEY, Fluff.MESSAGE_STYLES, "Flat"),
                themeChoice(shell, f, Avatar.SHAPE_KEY, Avatar.SHAPES, "Round"));
    }

    private Select themeChoice(Shell shell, Form f, String key, List<String> options, String def) {
        Select s = f.choice(key, options, def);
        s.setListener(i -> {
            shell.app.settings.put(key, options.get(i));
            redraw(shell);
        });
        return s;
    }

    /** How the chat shows messages and replies, and how one is sent. */
    private static void chat(Shell shell, Form f) {
        Settings s = shell.app.settings;
        f.standout("Chat");
        f.checkNote(ChatView.AVATARS, "Avatars beside messages", true, "Off, the text gets the whole width.")
                .setListener(on -> {
                    s.put(ChatView.AVATARS, on);
                    shell.chat.refresh();
                });
        f.checkNote(ChatView.FOLLOW, "Follow replies", true,
                "Keeps the end of a reply in view as it's written. Off, it stays where it starts, "
                        + "to read from the top.");
        f.checkNote(ChatView.SWIPE, "Swipe between replies", true,
                "Drag the last reply sideways. Past the newest, a new one is written. The arrows work either way.");
        f.checkNote(ChatView.OPEN_REASONING, "Reasoning open", false, "The model's reasoning shows unfolded.")
                .setListener(on -> {
                    s.put(ChatView.OPEN_REASONING, on);
                    shell.chat.refresh();
                });
        f.checkNote(Shell.ENTER_SENDS, "Enter sends", false,
                "The keyboard gets a send key. On a hardware keyboard, Shift+Enter makes a new line.")
                .setListener(on -> {
                    s.put(Shell.ENTER_SENDS, on);
                    shell.enterSends(on);
                });
    }

    /** What can't be read is gone for good: it can't be brought back, and isn't kept to try. */
    private static void selfScan(Shell shell) {
        App app = shell.app;
        Popups.confirm(shell, "Scan your data? Records that can't be read, and leftovers of deleted ones, "
                + "are deleted for good. Everything that reads is kept.", "Scan", () -> {
                    shell.info("Scanning…");
                    // The scan drops keys no saved connection uses: one just added must be saved first.
                    app.flushSettings();
                    app.run(() -> new JSONObject(app.core.call("store.scan", "")), r -> {
                        long changed = r.optLong("removed") + r.optLong("repaired");
                        String size = ImagesPanel.size(r.optLong("bytes_before")) + " → "
                                + ImagesPanel.size(r.optLong("bytes_after"));
                        shell.info(changed == 0 ? "Nothing broken found. " + size
                                : "Removed " + r.optLong("removed") + ", repaired " + r.optLong("repaired")
                                        + ". " + size);
                        if (changed == 0) return;
                        app.loadCharacters();
                        app.loadPersonas();
                        app.loadLorebooks();
                        app.reloadChat();
                    });
                });
    }

    /** What opening the data needs, when it locks again, where the keys live, and screenshots. */
    private static void lock(Shell shell, Form f) {
        App.Security security = shell.app.security;
        f.standout("Lock", security == null ? new View[0]
                : new View[] {Ui.text(f.c, "Keys: " + security.level(), Fluff.FONT * 0.8f, Fluff.EM)});
        if (security == null) {
            f.note("Key protection is only available on the phone.");
        } else {
            protection(shell, f, security);
        }
        f.labeledSelect("Lock after leaving", "security.lock_timeout",
                List.of("Immediately", "1 minute", "5 minutes", "15 minutes", "30 minutes", "1 hour",
                        "Until restart"),
                "5 minutes");
        f.note("A reply in progress keeps going until the lock.");
        f.checkNote(MainActivity.SCREENSHOTS, "Allow screenshots", false,
                "Also recordings and the Recents preview. Never while locked.").setListener(on -> {
                            shell.app.settings.put(MainActivity.SCREENSHOTS, on);
                            if (shell.c instanceof MainActivity activity) activity.allowScreenshots(on);
                        });
        f.checkNote(MainActivity.KEEP_AWAKE, "Always awake", false,
                "The screen stays on and the phone unlocked while the app is open. The power button still locks.")
                .setListener(on -> {
                    shell.app.settings.put(MainActivity.KEEP_AWAKE, on);
                    if (shell.c instanceof MainActivity activity) activity.keepAwake(on);
                });
    }

    private static void protection(Shell shell, Form f, App.Security security) {
        Protection now = security.protection();
        Check auth = f.checkNote(null, "Require fingerprint, face or screen lock", now != Protection.NONE,
                "Asked on every open. Removing the screen lock loses the data.");
        Check biometric = f.checkNote(null, "Biometrics only", now == Protection.BIOMETRIC_ONLY,
                "No screen lock fallback.\nChanging a fingerprint or face loses the data.");
        View biometricRow = nested(f, biometric, now != Protection.NONE);
        // Shows what the key needs now, whether the change went through or not.
        Runnable sync = () -> {
            Protection p = security.protection();
            auth.setChecked(p != Protection.NONE, false);
            biometric.setChecked(p == Protection.BIOMETRIC_ONLY, false);
            if ((p != Protection.NONE) != (biometricRow.getVisibility() == View.VISIBLE)) {
                Anim.slide(biometricRow, p != Protection.NONE);
            }
        };
        BiConsumer<Protection, String> protect = (to, done) -> security.protect(to, () -> {
            sync.run();
            shell.info(done);
        }, m -> {
            sync.run();
            if (m != null) shell.error(m);
        });
        auth.setListener(on -> protect.accept(on ? Protection.ANY_UNLOCK : Protection.NONE,
                on ? "Your data now needs you to unlock it." : "Your data no longer asks you to unlock it."));
        biometric.setListener(on -> protect.accept(on ? Protection.BIOMETRIC_ONLY : Protection.ANY_UNLOCK,
                on ? "Only a fingerprint or face opens your data now." : "The screen lock opens your data again."));
    }

    /**
     * What TLS trusts and may fall back to: by default only post-quantum hybrid key exchange and AES-256. The labels
     * are named in the core's error for a server that accepts none of what's offered.
     */
    private static void connection(Shell shell, Form f) {
        f.checkNote(Core.USER_CAS, "Trust user-added certificates", false,
                "For your own CA. Any other added CA could read API traffic.").setListener(on -> {
                            shell.app.settings.put(Core.USER_CAS, on);
                            Async.run(() -> {
                                Core.trust(on);
                                return null;
                            }, null, e -> shell.error("Couldn't load the certificates: " + e.getMessage()));
                        });
        Check classic = f.checkNote("tls.classic_kx", "Allow classic key exchange", false,
                "P-521 and P-384, for servers that aren't quantum-safe yet.");
        View lastResortRow = nested(f, f.checkNote("tls.last_resort_kx", "Also allow X25519 and P-256", false,
                "Last resort, for servers that offer nothing else."), classic.isChecked());
        classic.setListener(on -> {
            shell.app.settings.put("tls.classic_kx", on);
            Anim.slide(lastResortRow, on);
        });
        f.checkNote("tls.more_ciphers", "Allow more ciphers", false,
                "ChaCha20 and AES-128 as well as AES-256, for compatibility.");
    }

    /** Indents {@code box}'s row under the setting it narrows, shown only while that one is on. */
    private static View nested(Form f, Check box, boolean shown) {
        View row = (View) box.getParent();
        ((LinearLayout.LayoutParams) row.getLayoutParams()).leftMargin = Ui.dp(f.c, 23);
        row.setVisibility(shown ? View.VISIBLE : View.GONE);
        return row;
    }

    @Override
    public View view() {
        return view;
    }
}
