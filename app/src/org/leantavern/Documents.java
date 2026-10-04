package org.leantavern;

import android.app.Activity;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.function.Consumer;

/** Android's document picker, bounded so an import cannot fill memory. */
@SuppressWarnings("deprecation")
final class Documents {
    record Picked(String name, byte[] data) {}

    private static final int OPEN = 4701;
    private static final int CREATE = 4702;
    private static final int MAX_BYTES = 16 << 20;

    private final MainActivity activity;
    private Consumer<Picked> opened;
    private byte[] saving;

    Documents(MainActivity activity) {
        this.activity = activity;
    }

    void open(String[] types, Consumer<Picked> done) {
        if (opened != null || saving != null) return;
        opened = done;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_MIME_TYPES, types);
        activity.startActivityForResult(intent, OPEN);
    }

    void save(String name, String type, byte[] data) {
        if (opened != null || saving != null) return;
        saving = data.clone();
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType(type);
        intent.putExtra(Intent.EXTRA_TITLE, safeName(name));
        activity.startActivityForResult(intent, CREATE);
    }

    void result(int request, int result, Intent intent) {
        if (request == OPEN) {
            Consumer<Picked> done = opened;
            opened = null;
            if (result != Activity.RESULT_OK || intent == null || intent.getData() == null) return;
            Uri uri = intent.getData();
            Async.run(() -> new Picked(displayName(uri), read(uri)), done, activity::documentError);
        } else if (request == CREATE) {
            byte[] data = saving;
            saving = null;
            if (result != Activity.RESULT_OK || intent == null || intent.getData() == null) return;
            Uri uri = intent.getData();
            Async.run(() -> {
                try (OutputStream out = activity.getContentResolver().openOutputStream(uri, "wt")) {
                    if (out == null) throw new IllegalArgumentException("The selected document can't be opened.");
                    out.write(data);
                }
                return true;
            }, ignored -> activity.documentSaved(), activity::documentError);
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
            if (cursor != null && cursor.moveToFirst()) return cursor.getString(0);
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
