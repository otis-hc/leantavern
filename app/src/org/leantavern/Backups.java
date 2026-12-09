package org.leantavern;

import android.content.Context;

import java.io.File;
import java.time.LocalDate;

/**
 * Backs up everything but the API keys to one file, and restores one over the data. The file waits
 * in the cache on its way to or from the picked document.
 */
final class Backups {
    private Backups() {}

    static void create(Shell shell) {
        if (!(shell.c instanceof MainActivity activity) || busy(shell)) return;
        App app = shell.app;
        app.flushSettings();
        app.flushDraft();
        File file = file(activity, "out.tdb");
        shell.info("Backing up…");
        app.run(() -> {
            app.core.call("backup.create", App.args("path", file.getPath()).toString());
            return file;
        }, made -> activity.documents.saveFile("LeanTavern " + LocalDate.now() + ".tdb", made,
                saved -> shell.info("Backup saved.")), file::delete);
    }

    /** Asks before replacing data a restore would lose; a fresh install has none. */
    static void restore(Shell shell) {
        if (!(shell.c instanceof MainActivity activity) || busy(shell)) return;
        App app = shell.app;
        activity.documents.openFile(file(activity, "in.tdb"), picked -> {
            app.flushSettings();
            app.flushDraft();
            app.run(() -> Boolean.parseBoolean(
                    app.core.call("backup.check", App.args("path", picked.getPath()).toString())), fresh -> {
                        if (fresh) {
                            activity.restore(picked);
                            return;
                        }
                        Popups.confirm(shell, "Replace all your data with this backup? Your characters, chats, "
                                + "lorebooks, personas, images and settings here are lost for good. "
                                + "Your API keys stay.", "Replace", () -> activity.restore(picked));
                    }, picked::delete);
        });
    }

    /** Deletes backups a closed app left in the cache. */
    static void tidy(Context c) {
        File[] left = folder(c).listFiles();
        if (left != null) for (File f : left) f.delete();
    }

    private static boolean busy(Shell shell) {
        if (shell.app.generating == null) return false;
        shell.error("Wait for the reply to finish first.");
        return true;
    }

    /** A fresh file in the cache: none of an earlier one is left. */
    private static File file(Context c, String name) {
        File folder = folder(c);
        folder.mkdirs();
        File file = new File(folder, name);
        file.delete();
        return file;
    }

    private static File folder(Context c) {
        return new File(c.getCacheDir(), "backup");
    }
}
