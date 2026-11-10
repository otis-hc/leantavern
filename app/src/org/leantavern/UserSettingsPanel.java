package org.leantavern;

import android.view.View;

import java.util.List;
import java.util.function.BiConsumer;

import org.leantavern.App.Security.Protection;

/**
 * "User Settings" (user-gear icon): security, interface, characters, diagnostics and about. Only settings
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
                "No animations.").setListener(on -> {
                    shell.app.settings.put("reduced_motion", on);
                    Anim.reduced = on;
                });

        f.standout("Characters");
        f.checkNote("bogus_folders", "Tags as Folders", true,
                "Folder tags (Manage Tags) group characters.");

        f.standout("Diagnostics");
        f.checkNote("debug.log", "Debug Log", false,
                "In memory only. Wiped when turned off.");
        f.buttons(Ui.menuButton(f.c, Icon.LIST_UL, "View Debug Log", () -> Popups.debugLog(shell)),
                Ui.menuButton(f.c, Icon.REPEAT, "Reload Chat", shell.app::reloadChat));
        f.standout("About");
        f.buttons(Ui.menuButton(f.c, Icon.CIRCLE_INFO, "About LeanTavern", () -> About.show(shell)));
        view = f.scroll();
    }

    /** Where the keys live, and whether opening the data needs a fingerprint, face or the screen lock (or only the first two). */
    private static void security(Shell shell, Form f) {
        f.standout("Security");
        f.checkNote(MainActivity.SCREENSHOTS, "Allow screenshots", false,
                "Also recordings and the Recents preview. Never while locked.").setListener(on -> {
                            shell.app.settings.put(MainActivity.SCREENSHOTS, on);
                            if (shell.c instanceof MainActivity activity) activity.allowScreenshots(on);
                        });
        f.checkNote(Core.USER_CAS, "Trust user-added certificates", false,
                "For your own servers with a CA you installed. Any app or profile able to add one "
                        + "(work profile, MDM) could then read your API traffic.").setListener(on -> {
                            shell.app.settings.put(Core.USER_CAS, on);
                            Async.run(() -> {
                                Core.trust(on);
                                return null;
                            }, null, e -> shell.error("Couldn't load the certificates: " + e.getMessage()));
                        });
        App.Security security = shell.app.security;
        if (security == null) {
            f.note("Key protection is only available on the phone.");
            return;
        }
        f.note("Keys are kept in: " + security.level());
        Protection now = security.protection();
        Check auth = f.checkNote(null, "Require fingerprint, face or screen lock", now != Protection.NONE,
                "Asked on every open. Removing the screen lock makes the data unreadable.");
        Check biometric = f.checkNote(null, "Biometrics only", now == Protection.BIOMETRIC_ONLY,
                "No screen lock fallback. Adding or removing a fingerprint or face makes the data unreadable: "
                        + "turn this off first.");
        View biometricRow = (View) biometric.getParent();
        // Under the setting it narrows.
        ((android.widget.LinearLayout.LayoutParams) biometricRow.getLayoutParams()).leftMargin = Ui.dp(f.c, 23);
        biometricRow.setVisibility(now != Protection.NONE ? View.VISIBLE : View.GONE);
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
        f.labeledSelect("Lock after leaving:", "security.lock_timeout",
                List.of("Immediately", "1 minute", "5 minutes", "15 minutes", "30 minutes", "1 hour",
                        "Until restart"),
                "5 minutes");
        f.note("Out of sight, a reply finishes unless the lock comes first.");
    }

    @Override
    public View view() {
        return view;
    }
}
