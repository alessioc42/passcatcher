package dev.alessioc42.passcatcher;

import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Pure-Java RFC 6238 TOTP generator for Google Wallet rotatingBarcode payloads.
 * Strictly validates digit lengths (4..8) and algorithm names without silent clamping.
 */
public final class TotpGenerator {
    private static final int[] POW10 = {1, 10, 100, 1_000, 10_000, 100_000, 1_000_000, 10_000_000, 100_000_000};
    private static final Pattern VALUE_PLACEHOLDER = Pattern.compile("\\{totp_value_(\\d+)\\}");

    private TotpGenerator() {}

    public static String generateCode(String hexKey, String algorithm, long periodMillis,
                                      int digits, long nowMillis) throws GeneralSecurityException {
        if (hexKey == null || hexKey.trim().isEmpty()) {
            throw new IllegalArgumentException("Empty TOTP key");
        }
        if (periodMillis <= 0) {
            throw new IllegalArgumentException("Invalid TOTP periodMillis: " + periodMillis);
        }
        int len = digits == 0 ? 6 : digits;
        if (len < 4 || len > 8) {
            throw new IllegalArgumentException("Unsupported TOTP digit length: " + len + " (supported: 4..8)");
        }
        byte[] key = hexToBytes(hexKey.trim());
        String jcaAlg = mapAlgorithm(algorithm);

        long counter = Math.floorDiv(nowMillis, periodMillis);
        byte[] msg = ByteBuffer.allocate(8).putLong(counter).array();

        Mac mac = Mac.getInstance(jcaAlg);
        mac.init(new SecretKeySpec(key, jcaAlg));
        byte[] hash = mac.doFinal(msg);

        int offset = hash[hash.length - 1] & 0x0F;
        int binary = ((hash[offset] & 0x7F) << 24)
                | ((hash[offset + 1] & 0xFF) << 16)
                | ((hash[offset + 2] & 0xFF) << 8)
                | (hash[offset + 3] & 0xFF);
        int otp = binary % POW10[len];
        return String.format(Locale.ROOT, "%0" + len + "d", otp);
    }

    public static String applyPattern(String pattern, String totpValue, long nowMillis) {
        if (totpValue == null) {
            throw new IllegalArgumentException("TOTP value must not be null");
        }
        return applyPatterns(pattern, new String[]{totpValue}, nowMillis);
    }

    /**
     * Resolves all indexed {totp_value_n} placeholders strictly: throws if any referenced index
     * lacks a generated OTP so unresolved placeholders are never rendered as a scannable barcode.
     */
    public static String applyPatterns(String pattern, String[] totpValues, long nowMillis) {
        if (pattern == null || pattern.isEmpty()) {
            if (totpValues == null || totpValues.length == 0 || totpValues[0] == null) {
                throw new IllegalArgumentException("Missing TOTP value");
            }
            return totpValues[0];
        }
        StringBuffer sb = new StringBuffer();
        Matcher m = VALUE_PLACEHOLDER.matcher(pattern);
        while (m.find()) {
            int idx;
            try {
                idx = Integer.parseInt(m.group(1));
            } catch (NumberFormatException ex) {
                throw new IllegalArgumentException("Invalid TOTP placeholder index: " + m.group(0));
            }
            if (totpValues == null || idx < 0 || idx >= totpValues.length || totpValues[idx] == null) {
                throw new IllegalArgumentException("Missing TOTP parameter for placeholder " + m.group(0));
            }
            m.appendReplacement(sb, Matcher.quoteReplacement(totpValues[idx]));
        }
        m.appendTail(sb);
        String out = sb.toString();
        out = out.replace("{totp_timestamp_millis}", String.valueOf(nowMillis));
        out = out.replace("{totp_timestamp_seconds}", String.valueOf(Math.floorDiv(nowMillis, 1000L)));
        return out;
    }

    public static long millisRemaining(long periodMillis, long nowMillis) {
        if (periodMillis <= 0) return 0L;
        long elapsed = Math.floorMod(nowMillis, periodMillis);
        return periodMillis - elapsed;
    }

    static String mapAlgorithm(String algorithm) {
        if (algorithm == null || algorithm.trim().isEmpty()) return "HmacSHA1";
        String norm = algorithm.trim().toUpperCase(Locale.ROOT).replace("-", "").replace("_", "");
        if (norm.equals("TOTPALGORITHMUNSPECIFIED")) throw new IllegalArgumentException("Issuer did not specify the TOTP algorithm");
        if (norm.equals("TOTPSHA1") || norm.equals("HMACSHA1") || norm.equals("SHA1")) return "HmacSHA1";
        if (norm.equals("TOTPSHA256") || norm.equals("HMACSHA256") || norm.equals("SHA256")) return "HmacSHA256";
        if (norm.equals("TOTPSHA512") || norm.equals("HMACSHA512") || norm.equals("SHA512")) return "HmacSHA512";
        throw new IllegalArgumentException("Unsupported TOTP algorithm: " + algorithm);
    }

    static byte[] hexToBytes(String hex) {
        String clean = hex.replaceAll("\\s+", "");
        if ((clean.length() & 1) != 0 || clean.isEmpty()) {
            throw new IllegalArgumentException("Invalid hex TOTP key length");
        }
        byte[] out = new byte[clean.length() / 2];
        for (int i = 0; i < out.length; i++) {
            int hi = Character.digit(clean.charAt(i * 2), 16);
            int lo = Character.digit(clean.charAt(i * 2 + 1), 16);
            if (hi < 0 || lo < 0) {
                throw new IllegalArgumentException("Invalid hex character in TOTP key");
            }
            out[i] = (byte) ((hi << 4) | lo);
        }
        return out;
    }
}
