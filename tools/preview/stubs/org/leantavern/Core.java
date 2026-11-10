package org.leantavern;

import java.io.File;
import java.security.SecureRandom;

/** Stands in for the Rust core, which previews don't load: only ids are ever asked of it. */
final class Core {
    private static final SecureRandom RANDOM = new SecureRandom();

    static byte[] random(int length) {
        byte[] out = new byte[length];
        RANDOM.nextBytes(out);
        return out;
    }

    static final String USER_CAS = "security.user_cas";

    static void trust(boolean userAdded) {}

    Core(File dataDir, byte[] key) {
        throw new UnsupportedOperationException("no core in previews");
    }

    String call(String method, String json) {
        throw new UnsupportedOperationException("no core in previews");
    }

    String importData(String method, String json, byte[] data) {
        throw new UnsupportedOperationException("no core in previews");
    }

    byte[] exportData(String method, String json) {
        throw new UnsupportedOperationException("no core in previews");
    }

    void close() {}
}
