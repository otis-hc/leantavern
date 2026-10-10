package org.leantavern;

import android.view.View;

import java.util.List;

/**
 * "User Settings" (user-gear icon): security, interface, characters and diagnostics. Only settings
 * the app acts on are shown; SillyTavern's others come back as they're built.
 */
final class UserSettingsPanel implements Shell.Panel {
    private final View view;

    UserSettingsPanel(Shell shell) {
        Form f = new Form(shell.c, shell.app.settings);
        f.h3("User Settings");

        security(shell, f);

        f.standout("Interface");
        f.checkNote("reduced_motion", "Reduced Motion", false,
                "Drawers, popups and lists appear at once instead of animating.").setListener(on -> {
                    shell.app.settings.put("reduced_motion", on);
                    Anim.reduced = on;
                });

        f.standout("Characters");
        f.checkNote("bogus_folders", "Tags as Folders", true,
                "Tags you mark as folders (Manage Tags) group characters in the list, with a filter for them.");

        f.standout("Diagnostics");
        f.checkNote("debug.log", "Debug Log", false,
                "Records requests and errors in memory only, to help find problems. Wiped when turned off.");
        f.buttons(Ui.menuButton(f.c, Icon.LIST_UL, "View Debug Log", () -> Popups.debugLog(shell)),
                Ui.menuButton(f.c, Icon.REPEAT, "Reload Chat", shell.app::reloadChat));
        view = f.scroll();
    }

    /** Where the keys live, and whether opening the data needs a fingerprint, face or the screen lock. */
    private static void security(Shell shell, Form f) {
        f.standout("Security");
        f.checkNote(MainActivity.SCREENSHOTS, "Allow screenshots", false,
                "Lets screenshots and screen recordings capture the app, and shows its preview in Recents. Never "
                        + "while it's locked.").setListener(on -> {
                            shell.app.settings.put(MainActivity.SCREENSHOTS, on);
                            if (shell.c instanceof MainActivity activity) activity.allowScreenshots(on);
                        });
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
