package dev.alessioc42.passcatcher;

import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Validated, immutable descriptor for Google Wallet rotatingBarcode (TOTP) payloads.
 * - Supports all indexed totpDetails.parameters[0..N-1] without silently shifting indices.
 * - Pre-compiles referenced parameter indices and decoded keys once, caching period-scoped
 *   OTP values so timestamp-bearing patterns avoid recomputing HMACs every second.
 * - Bounds parameter count and valuePattern length to prevent CPU/memory abuse.
 */
public final class RotatingBarcodeSpec {
    public static final int MAX_PARAMETERS = 8;
    public static final int MAX_PATTERN_LENGTH = 512;
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{totp_value_(\\d+)\\}");

    public static final class TotpParam {
        public final String keyHex;
        public final int valueLength;

        public TotpParam(String keyHex, int valueLength) {
            this.keyHex = keyHex;
            this.valueLength = valueLength;
        }
    }

    public final String rawFormat;
    public final BarcodeSymbology symbology;
    public final String valuePattern;
    public final String altText;
    public final String renderEncoding;
    public final String algorithm;
    public final long periodMillis;
    public final List<TotpParam> parameters;

    // Compiled & cached state (avoids repeated validation, hex decoding, and unused-param HMACs)
    private volatile boolean compiled;
    private boolean[] referencedParams;
    private long cachedBucket = Long.MIN_VALUE;
    private String[] cachedCodes;

    public RotatingBarcodeSpec(String rawFormat, String valuePattern, String altText,
                               String algorithm, long periodMillis, List<TotpParam> parameters) {
        this(rawFormat, valuePattern, altText, null, algorithm, periodMillis, parameters);
    }

    public RotatingBarcodeSpec(String rawFormat, String valuePattern, String altText, String renderEncoding,
                               String algorithm, long periodMillis, List<TotpParam> parameters) {
        this.rawFormat = rawFormat;
        this.symbology = BarcodeSymbology.fromFormatString(rawFormat);
        this.valuePattern = valuePattern;
        this.altText = altText;
        this.renderEncoding = renderEncoding;
        this.algorithm = (algorithm == null || algorithm.trim().isEmpty()) ? "TOTP_SHA1" : algorithm.trim();
        this.periodMillis = periodMillis;
        this.parameters = parameters == null
                ? Collections.emptyList()
                : Collections.unmodifiableList(new ArrayList<>(parameters));
    }

    public boolean usesTimestampPlaceholder() {
        return valuePattern != null
                && (valuePattern.contains("{totp_timestamp_millis}")
                || valuePattern.contains("{totp_timestamp_seconds}"));
    }

    public long periodBucket(long nowMillis) {
        return Math.floorDiv(nowMillis, periodMillis);
    }

    public long periodDeadlineMillis(long nowMillis) {
        return (periodBucket(nowMillis) + 1L) * periodMillis;
    }

    public String displayLabel(String evaluatedValue) {
        return (altText != null && !altText.isEmpty()) ? altText : evaluatedValue;
    }

    /**
     * Validates and compiles parameter indices, algorithm, digit lengths, and renderEncoding once.
     */
    public synchronized void validate() {
        if (compiled) return;
        if (valuePattern == null || valuePattern.isEmpty()) {
            throw new IllegalArgumentException("Rotating barcode missing valuePattern");
        }
        if (valuePattern.length() > MAX_PATTERN_LENGTH) {
            throw new IllegalArgumentException("Rotating barcode valuePattern exceeds max length (" + MAX_PATTERN_LENGTH + ")");
        }
        if (periodMillis < 1000L || periodMillis > 86400000L) {
            throw new IllegalArgumentException("Invalid rotating barcode periodMillis: " + periodMillis);
        }
        BarcodeSymbology.normalizeRenderEncoding(renderEncoding);
        TotpGenerator.mapAlgorithm(algorithm);
        if (parameters.isEmpty()) {
            throw new IllegalArgumentException("Rotating barcode missing totpDetails.parameters");
        }
        if (parameters.size() > MAX_PARAMETERS) {
            throw new IllegalArgumentException("Rotating barcode exceeds max TOTP parameters (" + MAX_PARAMETERS + ")");
        }
        for (int i = 0; i < parameters.size(); i++) {
            TotpParam p = parameters.get(i);
            if (p == null || p.keyHex == null || p.keyHex.trim().isEmpty()) {
                throw new IllegalArgumentException("Missing hex key for TOTP parameter " + i);
            }
            TotpGenerator.hexToBytes(p.keyHex.trim());
            int len = p.valueLength == 0 ? 6 : p.valueLength;
            if (len < 4 || len > 8) {
                throw new IllegalArgumentException("Unsupported TOTP digit length " + len + " at parameter " + i);
            }
        }
        boolean[] refs = new boolean[parameters.size()];
        Matcher m = PLACEHOLDER.matcher(valuePattern);
        while (m.find()) {
            int idx;
            try {
                idx = Integer.parseInt(m.group(1));
            } catch (NumberFormatException ex) {
                throw new IllegalArgumentException("Invalid placeholder index: " + m.group(0));
            }
            if (idx < 0 || idx >= parameters.size()) {
                throw new IllegalArgumentException("Unresolvable placeholder " + m.group(0)
                        + " (only " + parameters.size() + " parameter(s) provided)");
            }
            refs[idx] = true;
        }
        this.referencedParams = refs;
        this.compiled = true;
    }

    /**
     * Evaluates the rotating barcode at nowMillis, computing ONLY referenced parameter indices
     * and reusing cached OTP codes within the same TOTP period bucket.
     */
    public synchronized String evaluate(long nowMillis) throws GeneralSecurityException {
        if (!compiled) validate();
        long bucket = periodBucket(nowMillis);
        if (cachedCodes == null || cachedBucket != bucket) {
            String[] codes = new String[parameters.size()];
            for (int i = 0; i < parameters.size(); i++) {
                if (!referencedParams[i]) {
                    codes[i] = "";
                    continue;
                }
                TotpParam p = parameters.get(i);
                codes[i] = TotpGenerator.generateCode(p.keyHex, algorithm, periodMillis, p.valueLength, nowMillis);
            }
            cachedBucket = bucket;
            cachedCodes = codes;
        }
        return TotpGenerator.applyPatterns(valuePattern, cachedCodes, nowMillis);
    }

    public static RotatingBarcodeSpec parseFromGoogleJson(Map<String, Object> rotating) {
        if (rotating == null) return null;
        String rType = MiniJson.getString(rotating, "type");
        String rAlt = MiniJson.getString(rotating, "alternateText");
        String rPattern = MiniJson.getString(rotating, "valuePattern");
        String rawEncoding = MiniJson.getString(rotating, "renderEncoding");
        String normEncoding = BarcodeSymbology.normalizeRenderEncoding(rawEncoding);
        Map<String, Object> totp = MiniJson.getObject(rotating, "totpDetails");
        if (totp == null) {
            throw new IllegalArgumentException("Rotating barcode missing totpDetails");
        }
        String alg = MiniJson.getString(totp, "algorithm");
        long period = totp.containsKey("periodMillis") ? strictInteger(totp.get("periodMillis")) : 30_000L;
        List<Object> rawParams = MiniJson.getArray(totp, "parameters");
        List<TotpParam> params = new ArrayList<>();
        if (rawParams != null) {
            if (rawParams.size() > MAX_PARAMETERS) {
                throw new IllegalArgumentException("Rotating barcode exceeds max TOTP parameters (" + MAX_PARAMETERS + ")");
            }
            for (int i = 0; i < rawParams.size(); i++) {
                Map<String, Object> pmObj = MiniJson.asObject(rawParams.get(i));
                if (pmObj == null) {
                    // NEVER skip malformed entries — skipping would shift subsequent placeholder indices!
                    throw new IllegalArgumentException("Malformed TOTP parameter at index " + i);
                }
                String key = MiniJson.getString(pmObj, "key");
                int digits = parseStrictValueLength(pmObj.get("valueLength"), i);
                params.add(new TotpParam(key, digits));
            }
        }
        RotatingBarcodeSpec spec = new RotatingBarcodeSpec(rType, rPattern, rAlt, normEncoding, alg, period, params);
        spec.validate();
        return spec;
    }

    private static long strictInteger(Object value) {
        if (value instanceof Long || value instanceof Integer) return ((Number) value).longValue();
        if (value instanceof String && ((String) value).matches("[0-9]{1,19}")) return Long.parseLong((String) value);
        throw new IllegalArgumentException("Expected integer");
    }

    private static int parseStrictValueLength(Object raw, int index) {
        if (raw == null) return 6;
        long vl = strictInteger(raw);
        if (vl < 4L || vl > 8L) {
            throw new IllegalArgumentException("Unsupported TOTP digit length " + vl + " at parameter " + index);
        }
        return (int) vl;
    }

    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("rawFormat", rawFormat);
        m.put("valuePattern", valuePattern);
        m.put("altText", altText);
        m.put("renderEncoding", renderEncoding);
        m.put("algorithm", algorithm);
        m.put("periodMillis", periodMillis);
        List<Object> list = new ArrayList<>();
        for (TotpParam p : parameters) {
            Map<String, Object> pm = new LinkedHashMap<>();
            pm.put("keyHex", p.keyHex);
            pm.put("valueLength", p.valueLength);
            list.add(pm);
        }
        m.put("parameters", list);
        return m;
    }

    public static RotatingBarcodeSpec fromMap(Map<String, Object> m) {
        if (m == null) return null;
        String rawFmt = MiniJson.getString(m, "rawFormat");
        String pattern = MiniJson.getString(m, "valuePattern");
        String alt = MiniJson.getString(m, "altText");
        String enc = MiniJson.getString(m, "renderEncoding");
        String alg = MiniJson.getString(m, "algorithm");
        long pm;
        try { pm = strictInteger(m.get("periodMillis")); } catch (IllegalArgumentException ex) { return null; }
        List<Object> rawParams = MiniJson.getArray(m, "parameters");
        List<TotpParam> params = new ArrayList<>();
        if (rawParams != null) {
            if (rawParams.size() > MAX_PARAMETERS) return null;
            for (int i = 0; i < rawParams.size(); i++) {
                Map<String, Object> pmObj = MiniJson.asObject(rawParams.get(i));
                if (pmObj == null) return null;
                String k = MiniJson.getString(pmObj, "keyHex");
                try {
                    int digits = parseStrictValueLength(pmObj.get("valueLength"), i);
                    params.add(new TotpParam(k, digits));
                } catch (IllegalArgumentException ignored) {
                    return null;
                }
            }
        }
        RotatingBarcodeSpec spec = new RotatingBarcodeSpec(rawFmt, pattern, alt, enc, alg, pm, params);
        try {
            spec.validate();
            return spec;
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }
}
