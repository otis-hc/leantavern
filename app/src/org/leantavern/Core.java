package org.leantavern;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/** The Rust core. Calls block: make them through {@link Async}, never on the UI thread. */
final class Core {
    /** The setting that has TLS trust the CAs the user added, not only the system's. */
    static final String USER_CAS = "security.user_cas";

    private long handle;
    /** Calls may run concurrently, but close waits until every native user has returned. */
    private final ReentrantReadWriteLock lifetime = new ReentrantReadWriteLock();

    static {
        System.loadLibrary("bridge");
    }

    /** {@code length} bytes from glomar's generator: the app's one source of randomness. */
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

    /**
     * Replaces the data in {@code dataDir} by the backup at {@code backup}; no core may have it open.
     * Leaves {@code key} as it is. If it fails, the data is as it was.
     */
    static void restore(File dataDir, byte[] key, File backup) {
        nativeRestore(dataDir.getPath(), key, backup.getPath());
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

    /**
     * Sets what TLS checks servers against: the system's certificate authorities, less those the
     * user turned off, and with {@code userAdded} those the user installed too. Reads the device's
     * store, so not on the UI thread.
     */
    static void trust(boolean userAdded) {
        nativeTrust(deviceCertificates(userAdded));
    }

    /** Each certificate as its DER encoding after its length. */
    private static byte[] deviceCertificates(boolean userAdded) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            KeyStore store = KeyStore.getInstance("AndroidCAStore");
            store.load(null);
            for (String alias : Collections.list(store.aliases())) {
                if (!alias.startsWith("system:") && !(userAdded && alias.startsWith("user:"))) continue;
                Certificate cert = store.getCertificate(alias);
                if (cert == null) continue;
                byte[] der = cert.getEncoded();
                out.writeInt(der.length);
                out.write(der);
            }
        } catch (GeneralSecurityException | IOException e) {
            // None trusted: https fails with a clear error instead of the app not opening.
            return new byte[0];
        }
        return bytes.toByteArray();
    }

    private static native int nativeTrust(byte[] certificates);

    private static native byte[] nativeRandom(int length);

    private static native long nativeOpen(String dataDir, byte[] key);

    private static native void nativeRestore(String dataDir, byte[] key, String backup);

    private static native String nativeCall(long handle, String method, String json);

    private static native String nativeImport(long handle, String method, String json, byte[] data);

    private static native byte[] nativeExport(long handle, String method, String json);

    private static native void nativeCancel(long handle);

    private static native void nativeClose(long handle);
}
