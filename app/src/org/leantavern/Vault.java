package org.leantavern;

import android.app.Activity;
import android.hardware.biometrics.BiometricManager;
import android.hardware.biometrics.BiometricPrompt;
import android.os.Build;
import android.os.CancellationSignal;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyInfo;
import android.security.keystore.KeyPermanentlyInvalidatedException;
import android.security.keystore.KeyProperties;
import android.security.keystore.StrongBoxUnavailableException;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;

import java.io.File;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import org.leantavern.App.Security.Protection;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;

/**
 * The database key: 32 random bytes, sealed (AES-256-GCM) by a non-exportable Android Keystore key
 * that only works while the device is unlocked, inside StrongBox when the phone has one. With
 * protection on, the Keystore key also needs a fingerprint, face or the screen lock (or, with
 * "biometrics only", a strong fingerprint or face) for every use: without it, nothing can be read.
 * The Keystore key is the only record of which. The plain key only ever exists in memory.
 *
 * vault.bin: version, slot, IV, sealed key. Re-sealing writes the other slot's Keystore key first,
 * so a crash midway leaves the old, working pair in place.
 */
final class Vault {
    static final int KEY_BYTES = 32;

    private static final String KEYSTORE = "AndroidKeyStore";
    private static final String[] ALIASES = {"vault0", "vault1"};
    private static final byte VERSION = 1;
    private static final byte[] AAD = "leantavern-vault-v1".getBytes(StandardCharsets.UTF_8);
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final int BIOMETRIC = BiometricManager.Authenticators.BIOMETRIC_STRONG;
    private static final int ANY_UNLOCK = BIOMETRIC | BiometricManager.Authenticators.DEVICE_CREDENTIAL;

    private record Sealed(int slot, byte[] iv, byte[] body) {}

    private final Activity activity;
    private final File file;

    Vault(Activity activity) {
        this.activity = activity;
        file = new File(activity.getNoBackupFilesDir(), "vault.bin");
    }

    /** Hands over the database key (created on first use); the receiver zeroes it. */
    void unlock(Consumer<byte[]> done, Consumer<String> failed) {
        unseal("Unlock LeanTavern", (sealed, key) -> {
            if (sealed != null) {
                done.accept(key);
            } else {
                Async.run(this::create, done, e -> failed.accept(describe(e)));
            }
        }, failed);
    }

    /**
     * Re-seals the database key under a new Keystore key that needs {@code to}. {@code failed} gets
     * null when the user cancelled.
     */
    void protect(Protection to, Runnable done, Consumer<String> failed) {
        Consumer<Exception> fail = e -> failed.accept(describe(e));
        String missing = missing(to);
        if (missing != null) {
            failed.accept(missing);
            return;
        }
        unseal("Confirm it's you", (sealed, key) -> {
            if (sealed == null) {
                failed.accept("Nothing to protect yet.");
                return;
            }
            int slot = 1 - sealed.slot();
            Runnable wipe = () -> Arrays.fill(key, (byte) 0);
            Async.run(() -> {
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(Cipher.ENCRYPT_MODE, generate(ALIASES[slot], to));
                return cipher;
            }, cipher -> {
                Runnable seal = () -> Async.run(() -> {
                    try {
                        write(slot, cipher, key);
                        keystore().deleteEntry(ALIASES[sealed.slot()]);
                    } finally {
                        wipe.run();
                    }
                    return true;
                }, ok -> done.run(), fail);
                if (to != Protection.NONE) {
                    authenticate(cipher, to, "Protect your data", seal, m -> {
                        wipe.run();
                        failed.accept(m);
                    });
                } else {
                    seal.run();
                }
            }, e -> {
                wipe.run();
                fail.accept(e);
            });
        }, failed);
    }

    /** Why this phone can't protect the data with {@code p} yet; null when it can. */
    private String missing(Protection p) {
        if (p == Protection.NONE) return null;
        BiometricManager biometrics = activity.getSystemService(BiometricManager.class);
        if (p == Protection.BIOMETRIC_ONLY && biometrics.canAuthenticate(BIOMETRIC) != BiometricManager.BIOMETRIC_SUCCESS) {
            return "No strong fingerprint or face unlock set up.";
        }
        if (biometrics.canAuthenticate(ANY_UNLOCK) == BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED) {
            return "Set up a screen lock on this phone first.";
        }
        return null;
    }

    private record Opened(Sealed sealed, Cipher cipher, Protection protection) {}

    /** Opens vault.bin, asking the user first when its key needs it; both arguments are null on first run. */
    private void unseal(String title, BiConsumer<Sealed, byte[]> done, Consumer<String> failed) {
        Consumer<Exception> fail = e -> failed.accept(describe(e));
        Async.run(() -> {
            Sealed sealed = read();
            return sealed == null ? new Opened(null, null, Protection.NONE)
                    : new Opened(sealed, opener(sealed), protection(sealed.slot()));
        }, o -> {
            if (o.sealed() == null) {
                done.accept(null, null);
                return;
            }
            Runnable open = () -> Async.run(() -> open(o.cipher(), o.sealed()), key -> done.accept(o.sealed(), key), fail);
            if (o.protection() != Protection.NONE) {
                authenticate(o.cipher(), o.protection(), title, open, failed);
            } else {
                open.run();
            }
        }, fail);
    }

    private byte[] create() throws GeneralSecurityException, IOException {
        byte[] key = new byte[KEY_BYTES];
        new SecureRandom().nextBytes(key);
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, generate(ALIASES[0], Protection.NONE));
            write(0, cipher, key);
            return key;
        } catch (GeneralSecurityException | IOException e) {
            Arrays.fill(key, (byte) 0);
            throw e;
        }
    }

    Protection protection() {
        try {
            Sealed sealed = read();
            return sealed == null ? Protection.NONE : protection(sealed.slot());
        } catch (IOException | GeneralSecurityException e) {
            return Protection.NONE;
        }
    }

    /** Where the Keystore key lives: StrongBox (a separate secure chip), TEE or software. */
    String level() {
        try {
            Sealed sealed = read();
            if (sealed == null) return "Not created yet";
            KeyInfo info = info(sealed.slot());
            if (Build.VERSION.SDK_INT < 31) return insideSecureHardware(info) ? "Secure hardware" : "Software";
            return switch (info.getSecurityLevel()) {
                case KeyProperties.SECURITY_LEVEL_STRONGBOX -> "StrongBox (secure chip)";
                case KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT -> "TEE (trusted environment)";
                case KeyProperties.SECURITY_LEVEL_SOFTWARE -> "Software only";
                default -> "Unknown";
            };
        } catch (IOException | GeneralSecurityException e) {
            return "Unknown";
        }
    }

    /** Forgets the key, which makes {@code dataDir} unreadable, and deletes it. */
    void erase(File dataDir) throws IOException, GeneralSecurityException {
        KeyStore store = keystore();
        for (String alias : ALIASES) store.deleteEntry(alias);
        Files.deleteIfExists(file.toPath());
        File[] files = dataDir.listFiles();
        if (files != null) for (File f : files) Files.deleteIfExists(f.toPath());
    }

    // --- Keystore ---

    /** {@code failed} gets null when the user cancelled. */
    private void authenticate(Cipher cipher, Protection p, String title, Runnable ok, Consumer<String> failed) {
        BiometricPrompt.Builder b = new BiometricPrompt.Builder(activity).setTitle(title);
        if (p == Protection.BIOMETRIC_ONLY) {
            // Without the screen lock to fall back on, the prompt needs a way out of its own.
            b.setAllowedAuthenticators(BIOMETRIC)
                    .setNegativeButton("Cancel", activity.getMainExecutor(), (dialog, which) -> failed.accept(null));
        } else {
            b.setAllowedAuthenticators(ANY_UNLOCK);
        }
        b.build().authenticate(new BiometricPrompt.CryptoObject(cipher), new CancellationSignal(),
                activity.getMainExecutor(), new BiometricPrompt.AuthenticationCallback() {
                    @Override
                    public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult result) {
                        ok.run();
                    }

                    @Override
                    public void onAuthenticationError(int code, CharSequence message) {
                        boolean cancelled = code == BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED
                                || code == BiometricPrompt.BIOMETRIC_ERROR_CANCELED;
                        failed.accept(cancelled ? null : message.toString());
                    }
                });
    }

    private Cipher opener(Sealed sealed) throws GeneralSecurityException, IOException {
        SecretKey key = (SecretKey) keystore().getKey(ALIASES[sealed.slot()], null);
        if (key == null) throw new KeyPermanentlyInvalidatedException("key missing");
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, sealed.iv()));
        return cipher;
    }

    /** Unseals with {@code cipher} from {@link #opener}, after authentication when the key needs it. */
    private static byte[] open(Cipher cipher, Sealed sealed) throws GeneralSecurityException {
        cipher.updateAAD(AAD);
        return cipher.doFinal(sealed.body());
    }

    private Protection protection(int slot) throws GeneralSecurityException, IOException {
        KeyInfo info = info(slot);
        if (!info.isUserAuthenticationRequired()) return Protection.NONE;
        return (info.getUserAuthenticationType() & KeyProperties.AUTH_DEVICE_CREDENTIAL) == 0
                ? Protection.BIOMETRIC_ONLY : Protection.ANY_UNLOCK;
    }

    private KeyInfo info(int slot) throws GeneralSecurityException, IOException {
        SecretKey key = (SecretKey) keystore().getKey(ALIASES[slot], null);
        if (key == null) throw new KeyPermanentlyInvalidatedException("key missing");
        SecretKeyFactory factory = SecretKeyFactory.getInstance(key.getAlgorithm(), KEYSTORE);
        return (KeyInfo) factory.getKeySpec(key, KeyInfo.class);
    }

    @SuppressWarnings("deprecation")
    private static boolean insideSecureHardware(KeyInfo info) {
        return info.isInsideSecureHardware();
    }

    private static SecretKey generate(String alias, Protection p) throws GeneralSecurityException, IOException {
        keystore().deleteEntry(alias);
        KeyGenerator gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE);
        try {
            gen.init(spec(alias, p, true));
            return gen.generateKey();
        } catch (StrongBoxUnavailableException e) {
            gen.init(spec(alias, p, false));
            return gen.generateKey();
        }
    }

    private static KeyGenParameterSpec spec(String alias, Protection p, boolean strongBox) {
        KeyGenParameterSpec.Builder b = new KeyGenParameterSpec.Builder(alias,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setUnlockedDeviceRequired(true)
                .setIsStrongBoxBacked(strongBox);
        if (p != Protection.NONE) {
            boolean biometricOnly = p == Protection.BIOMETRIC_ONLY;
            // Every use needs a fresh authentication. With the screen lock allowed, new fingerprints
            // don't lock the data out: whoever can add one already knows the screen lock. With
            // biometrics only, knowing the screen lock mustn't be enough, so a fingerprint or face
            // added with it makes the key unusable.
            b.setUserAuthenticationRequired(true)
                    .setUserAuthenticationParameters(0, biometricOnly ? KeyProperties.AUTH_BIOMETRIC_STRONG
                            : KeyProperties.AUTH_BIOMETRIC_STRONG | KeyProperties.AUTH_DEVICE_CREDENTIAL)
                    .setInvalidatedByBiometricEnrollment(biometricOnly);
        }
        return b.build();
    }

    private static KeyStore keystore() throws GeneralSecurityException, IOException {
        KeyStore store = KeyStore.getInstance(KEYSTORE);
        store.load(null);
        return store;
    }

    // --- File ---

    private Sealed read() throws IOException {
        if (!file.exists()) return null;
        byte[] raw = Files.readAllBytes(file.toPath());
        if (raw.length < 2 + IV_BYTES + KEY_BYTES || raw[0] != VERSION || (raw[1] != 0 && raw[1] != 1)) {
            throw new IOException("vault.bin is damaged");
        }
        return new Sealed(raw[1], Arrays.copyOfRange(raw, 2, 2 + IV_BYTES),
                Arrays.copyOfRange(raw, 2 + IV_BYTES, raw.length));
    }

    /** Seals {@code key} with {@code cipher} (initialised for encryption) and replaces vault.bin atomically. */
    private void write(int slot, Cipher cipher, byte[] key) throws GeneralSecurityException, IOException {
        cipher.updateAAD(AAD);
        byte[] body = cipher.doFinal(key);
        byte[] iv = cipher.getIV();
        byte[] out = new byte[2 + IV_BYTES + body.length];
        out[0] = VERSION;
        out[1] = (byte) slot;
        System.arraycopy(iv, 0, out, 2, IV_BYTES);
        System.arraycopy(body, 0, out, 2 + IV_BYTES, body.length);
        File tmp = new File(file.getPath() + ".tmp");
        // On disk before the rename, and the rename before the caller deletes the old Keystore key:
        // a power cut must not leave vault.bin sealed by a key that's gone.
        try (FileOutputStream stream = new FileOutputStream(tmp)) {
            stream.write(out);
            stream.getFD().sync();
        }
        Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        try {
            FileDescriptor dir = Os.open(file.getParent(), OsConstants.O_RDONLY, 0);
            try {
                Os.fsync(dir);
            } finally {
                Os.close(dir);
            }
        } catch (ErrnoException e) {
            throw new IOException(e);
        }
    }

    private static String describe(Exception e) {
        if (e instanceof KeyPermanentlyInvalidatedException) {
            return "The key is gone (screen lock removed, biometrics changed, or phone reset). The data can't be read.";
        }
        return e.getMessage() == null ? e.toString() : e.getMessage();
    }
}
