package org.leantavern;

import java.io.File;
import java.util.Arrays;

/** The Rust core. Calls block: make them through {@link Async}, never on the UI thread. */
final class Core {
    private long handle;

    /** Zeroes {@code key} before returning. */
    Core(File dataDir, byte[] key) {
        System.loadLibrary("bridge");
        try {
            handle = nativeOpen(dataDir.getPath(), key);
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }

    /** One request: a method name and JSON arguments in, JSON out. */
    String call(String method, String json) {
        return nativeCall(handle, method, json);
    }

    String importData(String method, String json, byte[] data) {
        return nativeImport(handle, method, json, data);
    }

    byte[] exportData(String method, String json) {
        return nativeExport(handle, method, json);
    }

    /** Saves any partial generation, closes the database and destroys the native engine. */
    void close() {
        long open = handle;
        handle = 0;
        nativeClose(open);
    }

    private static native long nativeOpen(String dataDir, byte[] key);

    private static native String nativeCall(long handle, String method, String json);

    private static native String nativeImport(long handle, String method, String json, byte[] data);

    private static native byte[] nativeExport(long handle, String method, String json);

    private static native void nativeClose(long handle);
}
