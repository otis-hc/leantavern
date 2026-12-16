package org.leantavern;

import android.view.View;
import android.widget.LinearLayout;

import java.util.List;
import java.util.function.BiConsumer;

import org.json.JSONObject;
import org.leantavern.App.Security.Protection;

/**
 * "User Settings" (user-gear icon): security, interface, characters, backup, diagnostics and about. Only settings
 * the app acts on are shown; others come as they're built.
 */
final class UserSettingsPanel implements Shell.Panel {
    private final View view;

    UserSettingsPanel(Shell shell) {
        Form f = new Form(shell.c, shell.app.settings);
        f.h3("User Settings");

        security(shell, f);

        f.standout("Interface");
        f.checkNote("reduced_motion", "Reduced motion", false, "No animations.").setListener(on -> {
            shell.app.settings.put("reduced_motion", on);
            Anim.reduced = on;
        });
        f.checkNote(Furry.SETTING, "Fluff up icons", false, "People icons and blank avatars get ears.")
                .setListener(on -> {
                    shell.app.settings.put(Furry.SETTING, on);
                    // Every icon and avatar is drawn again; Settings stays open, scrolled where it was.
                    if (!(shell.c instanceof MainActivity activity)) return;
                    int y = view().getScrollY();
                    Shell next = activity.redraw();
                    next.show(Shell.Drawer.USER_SETTINGS);
                    View again = next.panels[Shell.Drawer.USER_SETTINGS.ordinal()].view();
                    again.post(() -> again.scrollTo(0, y));
                });

        f.standout("Characters");
        f.checkNote("bogus_folders", "Tags as folders", true, "Folder tags group characters (Manage Tags).");

        f.standout("Backup");
        f.spread(f.button(Icon.DOWNLOAD, "Back up", () -> Backups.create(shell)),
                f.button(Icon.UPLOAD, "Restore", () -> Backups.restore(shell)));
        f.note("Everything but API keys. Not encrypted: keep it safe.");

        f.standout("Diagnostics");
        f.checkNote("debug.log", "Debug log", false, "In memory only. Wiped when turned off.");
        f.spread(f.button(Icon.LIST_UL, "View log", () -> Popups.debugLog(shell)),
                f.button(Icon.REPEAT, "Reload chat", shell.app::reloadChat),
                f.button(Icon.SHIELD_HALVED, "Self scan", () -> selfScan(shell)));
        f.note("Self scan clears broken leftovers and shrinks the data.");

        LinearLayout about = f.spread(f.button(Icon.CIRCLE_INFO, "About LeanTavern", () -> About.show(shell)));
        ((LinearLayout.LayoutParams) about.getLayoutParams()).topMargin = Ui.dp(f.c, 12);
        view = f.scroll();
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

    /** Where the keys live, and whether opening the data needs a fingerprint, face or the screen lock (or only the first two). */
    private static void security(Shell shell, Form f) {
        f.standout("Security");
        f.checkNote(MainActivity.SCREENSHOTS, "Allow screenshots", false,
                "Also recordings and the Recents preview. Never while locked.").setListener(on -> {
                            shell.app.settings.put(MainActivity.SCREENSHOTS, on);
                            if (shell.c instanceof MainActivity activity) activity.allowScreenshots(on);
                        });
        f.checkNote(Core.USER_CAS, "Trust user-added certificates", false,
                "For your own CA. Any other added CA could read API traffic.").setListener(on -> {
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
        Protection now = security.protection();
        Check auth = f.checkNote(null, "Require fingerprint, face or screen lock", now != Protection.NONE,
                "Asked on every open. Removing the screen lock loses the data.");
        Check biometric = f.checkNote(null, "Biometrics only", now == Protection.BIOMETRIC_ONLY,
                "No screen lock fallback.\nChanging a fingerprint or face loses the data.");
        View biometricRow = (View) biometric.getParent();
        // Under the setting it narrows.
        ((LinearLayout.LayoutParams) biometricRow.getLayoutParams()).leftMargin = Ui.dp(f.c, 23);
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
        f.labeledSelect("Lock after leaving", "security.lock_timeout",
                List.of("Immediately", "1 minute", "5 minutes", "15 minutes", "30 minutes", "1 hour",
                        "Until restart"),
                "5 minutes");
        f.note("A reply in progress keeps going until the lock.");
        f.note("Keys are kept in " + security.level() + ".");
    }

    @Override
    public View view() {
        return view;
    }
}
