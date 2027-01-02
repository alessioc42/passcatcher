package dev.alessioc42.passcatcher;

import java.io.IOException;
import java.util.function.BooleanSupplier;

/**
 * Pluggable at-rest encryption interface for PassStore (AndroidKeystoreCipher on device,
 * NoOpCipher or test cipher in JVM unit tests).
 */
public interface StoreCipher {
    /**
     * Signals that stored ciphertext could not be decrypted (key unavailable, tampered, or corrupted).
     */
    final class DecryptionException extends IOException {
        private static final long serialVersionUID = 1L;

        public DecryptionException(String message) {
            super(message);
        }

        public DecryptionException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    byte[] encrypt(byte[] plaintext) throws IOException;
    byte[] decrypt(byte[] stored) throws IOException;

    /** May stop with an IOException as soon as the result is no longer {@code wanted}. */
    default byte[] decrypt(byte[] stored, BooleanSupplier wanted) throws IOException {
        return decrypt(stored);
    }

    /**
     * Returns true if the stored bytes are already wrapped in this cipher's authenticated envelope.
     */
    default boolean isEncryptedEnvelope(byte[] stored) {
        return true;
    }

    /**
     * Explicit test-only pass-through cipher. Production code must pass AndroidKeystoreCipher.
     */
    final class NoOp implements StoreCipher {
        @Override public byte[] encrypt(byte[] plaintext) { return plaintext; }
        @Override public byte[] decrypt(byte[] stored) { return stored; }
    }
}
