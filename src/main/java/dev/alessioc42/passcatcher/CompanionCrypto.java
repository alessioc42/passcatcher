package dev.alessioc42.passcatcher;

import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.InvalidKeyException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECFieldFp;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.util.Arrays;
import java.util.Locale;

import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Primitives and key schedule of the PCC1 companion protocol (docs/companion-protocol.md), built
 * only on platform JCA classes.
 */
final class CompanionCrypto {
    static final int POINT_BYTES = 65;
    static final int NONCE_BYTES = 32;
    static final int MAC_BYTES = 32;
    static final int SID_BYTES = 16;
    static final int CODE_CHARS = 16;
    static final int HELLO_BYTES = POINT_BYTES + NONCE_BYTES + MAC_BYTES;

    private static final String CODE_ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ";
    private static final SecureRandom RANDOM = new SecureRandom();

    private CompanionCrypto() {}

    /** Everything both sides derive from one hello exchange. */
    static final class SessionKeys {
        final byte[] transcript;
        final byte[] confirm;
        final byte[] browserToPhone;
        final byte[] phoneToBrowser;
        final byte[] pairingKey;

        private SessionKeys(byte[] transcript, byte[] confirm, byte[] browserToPhone,
                            byte[] phoneToBrowser, byte[] pairingKey) {
            this.transcript = transcript;
            this.confirm = confirm;
            this.browserToPhone = browserToPhone;
            this.phoneToBrowser = phoneToBrowser;
            this.pairingKey = pairingKey;
        }
    }

    static byte[] random(int length) {
        byte[] out = new byte[length];
        RANDOM.nextBytes(out);
        return out;
    }

    static byte[] ascii(String label) {
        return label.getBytes(StandardCharsets.US_ASCII);
    }

    static byte[] hmac(byte[] key, byte[]... parts) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        for (byte[] part : parts) mac.update(part);
        return mac.doFinal();
    }

    static byte[] hkdf(byte[] ikm, byte[] salt, byte[] info, int length) throws GeneralSecurityException {
        if (length < 1 || length > 255 * MAC_BYTES) throw new IllegalArgumentException("Bad HKDF length");
        byte[] prk = hmac(salt.length == 0 ? new byte[MAC_BYTES] : salt, ikm);
        byte[] out = new byte[length];
        byte[] block = new byte[0];
        for (int offset = 0, i = 1; offset < length; i++) {
            block = hmac(prk, block, info, new byte[]{(byte) i});
            int n = Math.min(block.length, length - offset);
            System.arraycopy(block, 0, out, offset, n);
            offset += n;
        }
        return out;
    }

    static KeyPair newKeyPair() throws GeneralSecurityException {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"), RANDOM);
        return generator.generateKeyPair();
    }

    static byte[] encodePoint(ECPublicKey key) {
        byte[] out = new byte[POINT_BYTES];
        out[0] = 0x04;
        copyCoordinate(key.getW().getAffineX(), out, 1);
        copyCoordinate(key.getW().getAffineY(), out, 33);
        return out;
    }

    private static void copyCoordinate(BigInteger value, byte[] out, int offset) {
        byte[] raw = value.toByteArray(); // May be shorter than 32 bytes or carry a sign byte.
        int n = Math.min(raw.length, 32);
        System.arraycopy(raw, raw.length - n, out, offset + 32 - n, n);
    }

    /** Validates the point explicitly instead of relying on provider-specific checks. */
    static byte[] ecdh(KeyPair own, byte[] peerPoint) throws GeneralSecurityException {
        if (peerPoint.length != POINT_BYTES || peerPoint[0] != 0x04) {
            throw new InvalidKeyException("Not an uncompressed P-256 point");
        }
        ECParameterSpec curve = ((ECPublicKey) own.getPublic()).getParams();
        BigInteger p = ((ECFieldFp) curve.getCurve().getField()).getP();
        BigInteger x = new BigInteger(1, Arrays.copyOfRange(peerPoint, 1, 33));
        BigInteger y = new BigInteger(1, Arrays.copyOfRange(peerPoint, 33, 65));
        if (x.compareTo(p) >= 0 || y.compareTo(p) >= 0) throw new InvalidKeyException("Coordinate out of range");
        BigInteger right = x.multiply(x).add(curve.getCurve().getA()).multiply(x).add(curve.getCurve().getB()).mod(p);
        if (!y.multiply(y).mod(p).equals(right)) throw new InvalidKeyException("Point is not on P-256");

        KeyAgreement agreement = KeyAgreement.getInstance("ECDH");
        agreement.init(own.getPrivate());
        agreement.doPhase(KeyFactory.getInstance("EC")
                .generatePublic(new ECPublicKeySpec(new ECPoint(x, y), curve)), true);
        return agreement.generateSecret();
    }

    static byte[] helloTag(byte[] key, byte[] browserPoint, byte[] browserNonce) throws GeneralSecurityException {
        return hmac(key, ascii("PCC1 hello"), browserPoint, browserNonce);
    }

    static SessionKeys deriveSession(byte[] key, byte[] sharedSecret, byte[] hello,
                                     byte[] sid, byte[] phonePoint, byte[] phoneNonce) throws GeneralSecurityException {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] label = ascii("PCC1 session");
        digest.update(u32(label.length));
        digest.update(label);
        digest.update(u32(hello.length));
        digest.update(hello);
        digest.update(u32(sid.length + phonePoint.length + phoneNonce.length));
        digest.update(sid);
        digest.update(phonePoint);
        byte[] th = digest.digest(phoneNonce);
        byte[] salt = hmac(key, ascii("PCC1 mix"), th);
        return new SessionKeys(th,
                hmac(hkdf(sharedSecret, salt, ascii("PCC1 confirm"), 32), th),
                hkdf(sharedSecret, salt, ascii("PCC1 b2p"), 32),
                hkdf(sharedSecret, salt, ascii("PCC1 p2b"), 32),
                hkdf(sharedSecret, salt, ascii("PCC1 psk"), 32));
    }

    static byte[] u32(int value) {
        return ByteBuffer.allocate(4).putInt(value).array();
    }

    /** The zero nonce is safe only because every key encrypts exactly one message. */
    static byte[] seal(byte[] key, byte[] aad, byte[] plaintext) throws GeneralSecurityException {
        return gcm(Cipher.ENCRYPT_MODE, key, aad, plaintext, 0, plaintext.length);
    }

    static byte[] open(byte[] key, byte[] aad, byte[] data, int offset, int length) throws GeneralSecurityException {
        return gcm(Cipher.DECRYPT_MODE, key, aad, data, offset, length);
    }

    private static byte[] gcm(int mode, byte[] key, byte[] aad, byte[] data, int offset, int length)
            throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, new byte[12]));
        cipher.updateAAD(aad);
        return cipher.doFinal(data, offset, length);
    }

    /** 80 random bits as 16 characters without look-alikes. */
    static String newPairingCode() {
        StringBuilder out = new StringBuilder(CODE_CHARS);
        for (int i = 0; i < CODE_CHARS; i++) out.append(CODE_ALPHABET.charAt(RANDOM.nextInt(32)));
        return out.toString();
    }

    static String formatCode(String code) {
        return code.replaceAll("(.{4})(?=.)", "$1-");
    }

    /** Returns the canonical 16 characters, or null if the input cannot be a code. */
    static String normalizeCode(String input) {
        if (input == null || input.length() > 64) return null;
        String code = input.toUpperCase(Locale.ROOT).replaceAll("[\\s-]", "")
                .replace('O', '0').replace('I', '1').replace('L', '1');
        if (code.length() != CODE_CHARS) return null;
        for (int i = 0; i < code.length(); i++) if (CODE_ALPHABET.indexOf(code.charAt(i)) < 0) return null;
        return code;
    }

    static byte[] bootKey(String canonicalCode) throws GeneralSecurityException {
        return hkdf(ascii(canonicalCode), new byte[32], ascii("PCC1 pairing code"), 32);
    }
}
