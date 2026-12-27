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
        File file = file(activity);
        shell.info("Backing up…");
        app.run(() -> {
            app.core.call("backup.create", App.args("path", file.getPath()).toString());
            return file;
        }, made -> {
            if (!shell.root.isAttachedToWindow()) {
                made.delete();
                return;
            }
            activity.documents.saveFile("LeanTavern " + LocalDate.now() + ".tdb", made,
                    saved -> shell.info("Backup saved."));
        }, file::delete);
    }

    /** Asks before replacing data a restore would lose; a fresh install has none. */
    static void restore(Shell shell) {
        if (!(shell.c instanceof MainActivity activity) || busy(shell)) return;
        App app = shell.app;
        activity.documents.openFile(file(activity), picked -> {
            if (!shell.root.isAttachedToWindow() || busy(shell)) {
                picked.delete();
                return;
            }
            app.flushSettings();
            app.flushDraft();
            app.run(() -> Boolean.parseBoolean(
                    app.core.call("backup.check", App.args("path", picked.getPath()).toString())), fresh -> {
                        if (!shell.root.isAttachedToWindow() || busy(shell)) {
                            picked.delete();
                            return;
                        }
                        if (fresh) {
                            activity.restore(picked);
                            return;
                        }
                        Popups.confirm(shell, "Replace all your data with this backup? Your characters, chats, "
                                + "lorebooks, personas, images and settings here are lost for good. "
                                + "Only keys with the same ID and server URL stay. Other keys will be deleted.",
                                "Replace", () -> activity.restore(picked), picked::delete);
                    }, picked::delete);
        });
    }

    /** Deletes backups a closed app left in the cache. */
    static void tidy(Context c) {
        File[] left = folder(c).listFiles();
        if (left != null) for (File f : left) f.delete();
    }

    private static boolean busy(Shell shell) {
        if (shell.app.replying()) shell.error("Wait for the reply to finish first.");
        else if (shell.app.images.running) shell.error("Wait for the image to finish first.");
        else return false;
        return true;
    }

    private static File file(Context c) {
        File folder = folder(c);
        folder.mkdirs();
        return new File(folder, App.newId() + ".tdb");
    }

    private static File folder(Context c) {
        return new File(c.getCacheDir(), "backup");
    }
}
