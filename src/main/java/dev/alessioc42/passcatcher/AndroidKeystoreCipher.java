package dev.alessioc42.passcatcher;

import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyInfo;
import android.security.keystore.KeyProperties;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.util.function.BooleanSupplier;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;

/**
 * AndroidKeyStore AES-256-GCM cipher for encrypting persisted pass metadata, raw payloads,
 * shared bundle sources, and cached images.
 * - Supports a configurable key alias so instrumentation tests can run isolated from user keys.
 * - Reports actual runtime key security level (StrongBox / TEE / Software) without overclaiming.
 * - Supports strict encrypted-envelope enforcement once legacy plaintext migration completes.
 */
public final class AndroidKeystoreCipher implements StoreCipher {
    private static final String ANDROID_KEYSTORE = "AndroidKeyStore";
    public static final String DEFAULT_KEY_ALIAS = "passcatcher_store_v1";
    private static final byte[] MAGIC = {'P', 'C', 'E', '1'};
    private static final int IV_LEN = 12;
    private static final int TAG_BITS = 128;
    private static final int PART = 64 * 1024; // What Android hands to the secure hardware at once.

    private final String keyAlias;
    private volatile SecretKey cachedKey;

    public AndroidKeystoreCipher() {
        this(DEFAULT_KEY_ALIAS);
    }

    public AndroidKeystoreCipher(String keyAlias) {
        if (keyAlias == null || keyAlias.trim().isEmpty()) {
            throw new IllegalArgumentException("Key alias must not be empty");
        }
        this.keyAlias = keyAlias.trim();
    }

    @Override
    public boolean isEncryptedEnvelope(byte[] stored) {
        return stored != null && hasMagic(stored);
    }

    /**
     * Queries Android Keystore KeyInfo for actual runtime security backing.
     */
    public String queryKeySecurityLevel() {
        try {
            SecretKey key = getOrCreateKey();
            SecretKeyFactory factory = SecretKeyFactory.getInstance(key.getAlgorithm(), ANDROID_KEYSTORE);
            KeyInfo info = (KeyInfo) factory.getKeySpec(key, KeyInfo.class);
            int level = info.getSecurityLevel();
            if (level == KeyProperties.SECURITY_LEVEL_STRONGBOX) return "StrongBox";
            if (level == KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT) return "TEE";
            if (level == KeyProperties.SECURITY_LEVEL_SOFTWARE) return "Software";
            return "Unknown";
        } catch (Exception ignored) {
            return "Unknown";
        }
    }

    private synchronized SecretKey getExistingKey() throws IOException {
        if (cachedKey != null) return cachedKey;
        try {
            KeyStore ks = KeyStore.getInstance(ANDROID_KEYSTORE);
            ks.load(null);
            if (!ks.containsAlias(keyAlias)) {
                throw new IOException("Android Keystore key does not exist");
            }
            KeyStore.Entry entry = ks.getEntry(keyAlias, null);
            if (entry instanceof KeyStore.SecretKeyEntry) {
                cachedKey = ((KeyStore.SecretKeyEntry) entry).getSecretKey();
                return cachedKey;
            }
            throw new IOException("Android Keystore key entry unavailable");
        } catch (GeneralSecurityException | java.security.ProviderException ex) {
            cachedKey = null;
            throw new IOException("Android Keystore key unavailable: " + ex.getMessage(), ex);
        }
    }

    private synchronized SecretKey getOrCreateKey() throws IOException {
        if (cachedKey != null) return cachedKey;
        try {
            KeyStore ks = KeyStore.getInstance(ANDROID_KEYSTORE);
            ks.load(null);
            if (ks.containsAlias(keyAlias)) {
                KeyStore.Entry entry = ks.getEntry(keyAlias, null);
                if (entry instanceof KeyStore.SecretKeyEntry) {
                    cachedKey = ((KeyStore.SecretKeyEntry) entry).getSecretKey();
                    return cachedKey;
                }
                throw new IOException("Android Keystore key exists but could not be loaded");
            }
            KeyGenerator kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE);
            KeyGenParameterSpec.Builder spec = new KeyGenParameterSpec.Builder(
                    keyAlias,
                    KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .setRandomizedEncryptionRequired(true);
            try {
                kg.init(spec.setIsStrongBoxBacked(true).build());
                cachedKey = kg.generateKey();
                return cachedKey;
            } catch (android.security.keystore.StrongBoxUnavailableException unavailable) {
                spec.setIsStrongBoxBacked(false);
            }
            kg.init(spec.build());
            cachedKey = kg.generateKey();
            return cachedKey;
        } catch (GeneralSecurityException | java.security.ProviderException ex) {
            cachedKey = null;
            throw new IOException("Android Keystore key unavailable: " + ex.getMessage(), ex);
        }
    }

    @Override
    public byte[] encrypt(byte[] plaintext) throws IOException {
        if (plaintext == null) return new byte[0];
        try {
            SecretKey key = getOrCreateKey();
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key);
            byte[] iv = cipher.getIV();
            if (iv == null || iv.length != IV_LEN) {
                throw new IOException("Unexpected GCM IV length");
            }
            byte[] ct = cipher.doFinal(plaintext);
            ByteBuffer out = ByteBuffer.allocate(MAGIC.length + IV_LEN + ct.length);
            out.put(MAGIC);
            out.put(iv);
            out.put(ct);
            return out.array();
        } catch (GeneralSecurityException | java.security.ProviderException ex) {
            cachedKey = null;
            throw new IOException("Encryption failed: " + ex.getMessage(), ex);
        }
    }

    @Override
    public byte[] decrypt(byte[] stored) throws IOException {
        return decrypt(stored, () -> true);
    }

    /** The secure hardware of some phones needs seconds for a large image, so this asks between its parts. */
    @Override
    public byte[] decrypt(byte[] stored, BooleanSupplier wanted) throws IOException {
        if (stored == null) return new byte[0];
        if (!hasMagic(stored)) {
            throw new StoreCipher.DecryptionException("Unencrypted record rejected");
        }
        if (stored.length < MAGIC.length + IV_LEN + 16) {
            throw new StoreCipher.DecryptionException("Corrupted encrypted pass record");
        }
        try {
            SecretKey key = getExistingKey();
            byte[] iv = new byte[IV_LEN];
            System.arraycopy(stored, MAGIC.length, iv, 0, IV_LEN);
            int ctOffset = MAGIC.length + IV_LEN;
            int ctLen = stored.length - ctOffset;
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            java.io.ByteArrayOutputStream plain = new java.io.ByteArrayOutputStream(ctLen);
            int end = ctOffset + ctLen;
            for (int at = ctOffset; at < end; at += PART) {
                if (!wanted.getAsBoolean()) {
                    endEarly(cipher);
                    throw new java.io.InterruptedIOException("No longer wanted");
                }
                byte[] part = cipher.update(stored, at, Math.min(PART, end - at));
                if (part != null) plain.write(part);
            }
            plain.write(cipher.doFinal()); // Checks the tag. Android returns nothing before.
            return plain.toByteArray();
        } catch (GeneralSecurityException | java.security.ProviderException ex) {
            cachedKey = null;
            throw new StoreCipher.DecryptionException(
                    "Cannot decrypt stored pass (Keystore key changed or data corrupted)", ex);
        } catch (java.io.InterruptedIOException ex) {
            throw ex;
        } catch (IOException ex) {
            throw new StoreCipher.DecryptionException(
                    "Cannot access Keystore key to decrypt stored pass", ex);
        }
    }

    /** The hardware only has room for a few operations at a time. Without the rest, the tag is wrong, and that ends it. */
    private static void endEarly(Cipher cipher) {
        try {
            cipher.doFinal();
        } catch (GeneralSecurityException | java.security.ProviderException expected) {
            // Nothing has been returned.
        }
    }

    private static boolean hasMagic(byte[] data) {
        return data.length >= MAGIC.length
                && data[0] == MAGIC[0]
                && data[1] == MAGIC[1]
                && data[2] == MAGIC[2]
                && data[3] == MAGIC[3];
    }
}
