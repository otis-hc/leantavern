package org.leantavern;

import java.io.File;
import java.util.Arrays;

/** The Rust core. Calls block: make them through {@link Async}, never on the UI thread. */
final class Core {
    private final long handle;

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

    private static native long nativeOpen(String dataDir, byte[] key);

    private static native String nativeCall(long handle, String method, String json);
}
