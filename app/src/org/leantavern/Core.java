package org.leantavern;

import java.io.File;
import java.util.Arrays;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/** The Rust core. Calls block: make them through {@link Async}, never on the UI thread. */
final class Core {
    private long handle;
    /** Calls may run concurrently, but close waits until every native user has returned. */
    private final ReentrantReadWriteLock lifetime = new ReentrantReadWriteLock();

    static {
        System.loadLibrary("bridge");
    }

    /** {@code length} bytes from AWS-LC's FIPS DRBG: the app's one source of randomness. */
    static byte[] random(int length) {
        return nativeRandom(length);
    }

    /** Zeroes {@code key} before returning. */
    Core(File dataDir, byte[] key) {
        try {
            handle = nativeOpen(dataDir.getPath(), key);
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }

    /** One request: a method name and JSON arguments in, JSON out. */
    String call(String method, String json) {
        lifetime.readLock().lock();
        try {
            return nativeCall(handle, method, json);
        } finally {
            lifetime.readLock().unlock();
        }
    }

    String importData(String method, String json, byte[] data) {
        lifetime.readLock().lock();
        try {
            return nativeImport(handle, method, json, data);
        } finally {
            lifetime.readLock().unlock();
        }
    }

    byte[] exportData(String method, String json) {
        lifetime.readLock().lock();
        try {
            return nativeExport(handle, method, json);
        } finally {
            lifetime.readLock().unlock();
        }
    }

    /** Saves any partial generation, closes the database and destroys the native engine. */
    void close() {
        lifetime.readLock().lock();
        try {
            // Wake a slow model-list request before waiting for concurrent calls to leave the engine.
            if (handle != 0) nativeCancel(handle);
        } finally {
            lifetime.readLock().unlock();
        }
        lifetime.writeLock().lock();
        try {
            long open = handle;
            handle = 0;
            nativeClose(open);
        } finally {
            lifetime.writeLock().unlock();
        }
    }

    private static native byte[] nativeRandom(int length);

    private static native long nativeOpen(String dataDir, byte[] key);

    private static native String nativeCall(long handle, String method, String json);

    private static native String nativeImport(long handle, String method, String json, byte[] data);

    private static native byte[] nativeExport(long handle, String method, String json);

    private static native void nativeCancel(long handle);

    private static native void nativeClose(long handle);
}
