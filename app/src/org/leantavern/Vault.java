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

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;

/**
 * The database key: 32 random bytes, sealed (AES-256-GCM) by a non-exportable Android Keystore key
 * that only works while the device is unlocked, inside StrongBox when the phone has one. With
 * "require authentication" on, the Keystore key also needs a fingerprint, face or the screen lock
 * for every use: without it, nothing can be read. The plain key only ever exists in memory.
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
    private static final int AUTHENTICATORS =
            BiometricManager.Authenticators.BIOMETRIC_STRONG | BiometricManager.Authenticators.DEVICE_CREDENTIAL;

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

    /** Re-seals the database key under a new Keystore key that does (or doesn't) need authentication. */
    void setRequireAuth(boolean on, Runnable done, Consumer<String> failed) {
        Consumer<Exception> fail = e -> failed.accept(describe(e));
        unseal("Confirm it's you", (sealed, key) -> {
            if (sealed == null) {
                failed.accept("Nothing to protect yet.");
                return;
            }
            int slot = 1 - sealed.slot();
            Runnable wipe = () -> Arrays.fill(key, (byte) 0);
            Async.run(() -> {
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(Cipher.ENCRYPT_MODE, generate(ALIASES[slot], on));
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
                if (on) {
                    authenticate(cipher, "Protect your data", seal, m -> {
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

    private record Opened(Sealed sealed, Cipher cipher, boolean auth) {}

    /** Opens vault.bin, asking the user first when its key needs it; both arguments are null on first run. */
    private void unseal(String title, BiConsumer<Sealed, byte[]> done, Consumer<String> failed) {
        Consumer<Exception> fail = e -> failed.accept(describe(e));
        Async.run(() -> {
            Sealed sealed = read();
            return sealed == null ? new Opened(null, null, false)
                    : new Opened(sealed, opener(sealed), requiresAuth(sealed.slot()));
        }, o -> {
            if (o.sealed() == null) {
                done.accept(null, null);
                return;
            }
            Runnable open = () -> Async.run(() -> open(o.cipher(), o.sealed()), key -> done.accept(o.sealed(), key), fail);
            if (o.auth()) {
                authenticate(o.cipher(), title, open, failed);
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
            cipher.init(Cipher.ENCRYPT_MODE, generate(ALIASES[0], false));
            write(0, cipher, key);
            return key;
        } catch (GeneralSecurityException | IOException e) {
            Arrays.fill(key, (byte) 0);
            throw e;
        }
    }

    boolean requiresAuth() {
        try {
            Sealed sealed = read();
            return sealed != null && requiresAuth(sealed.slot());
        } catch (IOException | GeneralSecurityException e) {
            return false;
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

    private void authenticate(Cipher cipher, String title, Runnable ok, Consumer<String> failed) {
        BiometricPrompt prompt = new BiometricPrompt.Builder(activity)
                .setTitle(title)
                .setAllowedAuthenticators(AUTHENTICATORS)
                .build();
        prompt.authenticate(new BiometricPrompt.CryptoObject(cipher), new CancellationSignal(),
                activity.getMainExecutor(), new BiometricPrompt.AuthenticationCallback() {
                    @Override
                    public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult result) {
                        ok.run();
                    }

                    @Override
                    public void onAuthenticationError(int code, CharSequence message) {
                        failed.accept(message.toString());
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

    private boolean requiresAuth(int slot) throws GeneralSecurityException, IOException {
        return info(slot).isUserAuthenticationRequired();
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

    private static SecretKey generate(String alias, boolean auth) throws GeneralSecurityException, IOException {
        keystore().deleteEntry(alias);
        KeyGenerator gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE);
        try {
            gen.init(spec(alias, auth, true));
            return gen.generateKey();
        } catch (StrongBoxUnavailableException e) {
            gen.init(spec(alias, auth, false));
            return gen.generateKey();
        }
    }

    private static KeyGenParameterSpec spec(String alias, boolean auth, boolean strongBox) {
        KeyGenParameterSpec.Builder b = new KeyGenParameterSpec.Builder(alias,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setUnlockedDeviceRequired(true)
                .setIsStrongBoxBacked(strongBox);
        if (auth) {
            // Every use needs a fresh authentication. New fingerprints don't lock the data out:
            // whoever can add one already knows the screen lock.
            b.setUserAuthenticationRequired(true)
                    .setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG
                            | KeyProperties.AUTH_DEVICE_CREDENTIAL)
                    .setInvalidatedByBiometricEnrollment(false);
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
            return "The key that protects your data is gone (the screen lock was removed, or the phone was reset). "
                    + "The data can't be read anymore.";
        }
        return e.getMessage() == null ? e.toString() : e.getMessage();
    }
}
