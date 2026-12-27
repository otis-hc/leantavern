package org.leantavern;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Environment;
import android.provider.MediaStore;
import android.provider.OpenableColumns;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.function.Consumer;

/** Android's document picker, bounded so an import cannot fill memory. */
@SuppressWarnings("deprecation")
final class Documents {
    record Picked(String name, byte[] data) {}

    private static final int OPEN = 4701;
    private static final int CREATE = 4702;
    private static final int OPEN_FILE = 4703;
    private static final int CREATE_FILE = 4704;
    private static final int MAX_BYTES = 16 << 20;

    private final MainActivity activity;
    private int pending;
    private Consumer<Picked> opened;
    private byte[] saving;
    /** A whole file going to or coming from a document, streamed: it can be any size. */
    private File file;
    private Consumer<File> fileDone;

    Documents(MainActivity activity) {
        this.activity = activity;
    }

    private boolean busy() {
        if (pending == 0) return false;
        activity.documentError(new IllegalStateException("Finish choosing a document first."));
        return true;
    }

    private void launch(Intent intent, int request) {
        pending = request;
        try {
            activity.startActivityForResult(intent, request);
        } catch (ActivityNotFoundException | SecurityException e) {
            cancel();
            activity.documentError(new IllegalStateException("Can't open the system file picker."));
        }
    }

    void open(String[] types, Consumer<Picked> done) {
        if (busy()) return;
        opened = done;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_MIME_TYPES, types);
        launch(intent, OPEN);
    }

    void save(String name, String type, byte[] data) {
        if (busy()) return;
        saving = data.clone();
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType(type);
        intent.putExtra(Intent.EXTRA_TITLE, safeName(name));
        launch(intent, CREATE);
    }

    /** Copies the picked document, whatever its size, to {@code target}; nothing happens if none is picked. */
    void openFile(File target, Consumer<File> done) {
        if (busy()) return;
        file = target;
        fileDone = done;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        launch(intent, OPEN_FILE);
    }

    /** Saves {@code source} as a new document, then deletes it, picked or not. */
    void saveFile(String name, File source, Consumer<File> done) {
        if (busy()) {
            source.delete();
            return;
        }
        file = source;
        fileDone = done;
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("application/octet-stream");
        intent.putExtra(Intent.EXTRA_TITLE, safeName(name));
        launch(intent, CREATE_FILE);
    }

    /**
     * Saves a PNG to Pictures/LeanTavern, where the gallery app finds it. The name is random, so it
     * tells nothing of the image or when it was made; Android records when it was added.
     */
    void saveImage(byte[] png) {
        Async.run(() -> {
            ContentResolver resolver = activity.getContentResolver();
            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, "LeanTavern-" + App.newId().substring(0, 8) + ".png");
            values.put(MediaStore.MediaColumns.MIME_TYPE, "image/png");
            values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/LeanTavern");
            values.put(MediaStore.MediaColumns.IS_PENDING, 1);
            Uri uri = resolver.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values);
            if (uri == null) throw new IllegalStateException("The image couldn't be saved.");
            try {
                try (OutputStream out = resolver.openOutputStream(uri, "w")) {
                    if (out == null) throw new IllegalStateException("The image couldn't be saved.");
                    out.write(png);
                }
                values.clear();
                values.put(MediaStore.MediaColumns.IS_PENDING, 0);
                if (resolver.update(uri, values, null, null) != 1) {
                    throw new IllegalStateException("Couldn't publish the image to Pictures.");
                }
            } catch (Exception e) {
                resolver.delete(uri, null, null);
                throw e;
            }
            return true;
        }, ignored -> activity.imageSaved(), activity::documentError);
    }

    void cancel() {
        result(pending, Activity.RESULT_CANCELED, null);
    }

    void result(int request, int result, Intent intent) {
        if (pending == 0 || request != pending) return;
        pending = 0;
        Uri uri = result == Activity.RESULT_OK && intent != null ? intent.getData() : null;
        if (uri != null && !ContentResolver.SCHEME_CONTENT.equals(uri.getScheme())) {
            activity.documentError(new IllegalArgumentException("Choose a file through the system file picker."));
            result = Activity.RESULT_CANCELED;
        }
        if (request == OPEN_FILE || request == CREATE_FILE) {
            File local = file;
            Consumer<File> done = fileDone;
            file = null;
            fileDone = null;
            if (result != Activity.RESULT_OK || uri == null) {
                if (request == CREATE_FILE) local.delete();
                return;
            }
            Async.run(() -> {
                if (request == OPEN_FILE) {
                    copyIn(uri, local);
                } else {
                    copyOut(local, uri);
                }
                return local;
            }, done, e -> {
                local.delete();
                activity.documentError(e);
            });
        } else if (request == OPEN) {
            Consumer<Picked> done = opened;
            opened = null;
            if (result != Activity.RESULT_OK || uri == null) return;
            Async.run(() -> new Picked(displayName(uri), read(uri)), done, activity::documentError);
        } else if (request == CREATE) {
            byte[] data = saving;
            saving = null;
            if (result != Activity.RESULT_OK || uri == null) return;
            Async.run(() -> {
                try (OutputStream out = activity.getContentResolver().openOutputStream(uri, "wt")) {
                    if (out == null) throw new IllegalArgumentException("The selected document can't be opened.");
                    out.write(data);
                }
                return true;
            }, ignored -> activity.documentSaved(), activity::documentError);
        }
    }

    private void copyIn(Uri uri, File target) throws Exception {
        try (InputStream in = activity.getContentResolver().openInputStream(uri)) {
            if (in == null) throw new IllegalArgumentException("The selected document can't be opened.");
            Files.copy(in, target.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private void copyOut(File source, Uri uri) throws Exception {
        try (OutputStream out = activity.getContentResolver().openOutputStream(uri, "wt")) {
            if (out == null) throw new IllegalArgumentException("The selected document can't be opened.");
            Files.copy(source.toPath(), out);
        } finally {
            source.delete();
        }
    }

    private byte[] read(Uri uri) throws Exception {
        try (InputStream in = activity.getContentResolver().openInputStream(uri);
                ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            if (in == null) throw new IllegalArgumentException("The selected document can't be opened.");
            byte[] buffer = new byte[8192];
            int total = 0;
            for (int read; (read = in.read(buffer)) != -1;) {
                total = Math.addExact(total, read);
                if (total > MAX_BYTES) throw new IllegalArgumentException("Documents are limited to 16 MiB.");
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        }
    }

    private String displayName(Uri uri) {
        try (Cursor cursor = activity.getContentResolver().query(uri,
                new String[] {OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int column = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                String name = column < 0 ? null : cursor.getString(column);
                if (name != null && !name.trim().isEmpty()) return name;
            }
        }
        return "Import";
    }

    static String stem(String name) {
        int dot = name.lastIndexOf('.');
        return (dot > 0 ? name.substring(0, dot) : name).trim();
    }

    private static String safeName(String name) {
        return name.replaceAll("[\\p{Cntrl}/\\\\:*?\"<>|]", "_");
    }
}
