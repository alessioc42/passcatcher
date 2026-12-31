package dev.alessioc42.passcatcher;

import java.net.URI;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Unified model for intercepted Apple .pkpass/.order, PassAndroid .espass, Google Wallet JWT,
 * and read-only Samsung/Huawei wallet records, with schema versioning and issuer identity.
 */
public final class PassModel {
    public static final int SCHEMA_VERSION = 4;
    // Keep multi-object imports, generated bundles, and archive reads compatible.
    public static final int MAX_BUNDLE_PASSES = 50;
    public static final int MAX_PERSISTED_FIELDS = 1024;
    public static final int MAX_PERSISTED_ARCHIVE_ENTRIES = 512;
    public static final int MAX_PERSISTED_BARCODE_CANDIDATES = 32;
    public static final int MAX_PERSISTED_REDIRECTS = 32;

    public enum LifecycleStatus {
        ACTIVE,
        EXPIRED,
        VOIDED,
        INACTIVE,
        UNKNOWN
    }

    public enum SourceType {
        AIRSHIP_PKPASS("Airship → .pkpass"),
        WAAS_PKPASS("Web → .pkpass"),
        GOOGLE_WALLET_JWT("Google Wallet JWT"),
        SAMSUNG_WALLET_ENCRYPTED("Samsung Wallet (Encrypted)"),
        HUAWEI_WALLET_ENCRYPTED("Huawei Wallet (Encrypted)"),
        LOCAL_PKPASS("Local .pkpass"),
        LOCAL_ESPASS("Local .espass"),
        APPLE_ORDER("Apple Order (.order)"),
        RAW_URL("Intercepted URL");

        public final String label;

        SourceType(String label) {
            this.label = label;
        }
    }

    /**
     * Lightweight summary for fast ListView rendering without loading full fields or raw JSON.
     */
    public static final class Summary {
        public final String id;
        public final long interceptedAtMillis;
        public final SourceType sourceType;
        public final String title;
        public final String subtitle;
        public final String organization;
        public final Integer backgroundColor;
        public final boolean hasBarcode;
        public final String barcodeDisplayName;
        public final String bundleId;
        public final int bundleIndex;
        public final int bundleSize;
        public final long revision;
        public final boolean rotating;
        /** The fields shown on the card, at most {@link #MAX_HIGHLIGHTS}. */
        public final List<PassField> highlights;
        private final LifecycleStatus issuerStatus;
        private final Long expiresAtMillis;

        public Summary(String id, long interceptedAtMillis, SourceType sourceType, String title,
                       String subtitle, String organization, Integer backgroundColor,
                       boolean hasBarcode, String barcodeDisplayName,
                       String bundleId, int bundleIndex, int bundleSize, long revision,
                       boolean rotating, List<PassField> highlights,
                       LifecycleStatus issuerStatus, Long expiresAtMillis) {
            this.id = id;
            this.interceptedAtMillis = interceptedAtMillis;
            this.sourceType = sourceType == null ? SourceType.RAW_URL : sourceType;
            this.title = title;
            this.subtitle = subtitle;
            this.organization = organization;
            this.backgroundColor = backgroundColor;
            this.hasBarcode = hasBarcode;
            this.barcodeDisplayName = barcodeDisplayName;
            this.bundleId = bundleId;
            this.bundleIndex = bundleIndex;
            this.bundleSize = bundleSize;
            this.revision = revision;
            this.rotating = rotating;
            this.highlights = highlights;
            this.issuerStatus = issuerStatus;
            this.expiresAtMillis = expiresAtMillis;
        }

        /** Same rules as {@link PassModel#computeLifecycleStatus}, also for a cached summary. */
        public LifecycleStatus lifecycleStatus(long nowMillis) {
            if (issuerStatus == LifecycleStatus.ACTIVE && expiresAtMillis != null && expiresAtMillis <= nowMillis) {
                return LifecycleStatus.EXPIRED;
            }
            return issuerStatus;
        }

        Summary withBundlePosition(int index, int size) {
            return new Summary(id, interceptedAtMillis, sourceType, title, subtitle, organization,
                    backgroundColor, hasBarcode, barcodeDisplayName, bundleId, index, size, revision,
                    rotating, highlights, issuerStatus, expiresAtMillis);
        }
    }

    /**
     * Stable issuer identity used to prevent updates/polls from overwriting an unrelated ticket.
     */
    public static final class PassIdentity {
        public final String kind; // "apple_pass", "apple_order", "google_object", "none"
        public final String typeId;
        public final String instanceId;

        public PassIdentity(String kind, String typeId, String instanceId) {
            this.kind = kind;
            this.typeId = typeId;
            this.instanceId = instanceId;
        }

        public boolean isKnown() {
            return !"none".equals(kind) && instanceId != null && !instanceId.isEmpty();
        }

        public boolean matches(PassIdentity other) {
            if (other == null || !isKnown() || !other.isKnown()) return false;
            return Objects.equals(kind, other.kind)
                    && Objects.equals(typeId, other.typeId)
                    && Objects.equals(instanceId, other.instanceId);
        }
    }

    public static final class PassField {
        public final String section;
        public final String label;
        public final String value;

        public PassField(String section, String label, String value) {
            this.section = section == null ? "Details" : section;
            this.label = label == null ? "" : label;
            this.value = value == null ? "" : value;
        }
    }

    public static final class ArchiveEntryInfo {
        public final String name;
        public final long size;

        public ArchiveEntryInfo(String name, long size) {
            this.name = name;
            this.size = size;
        }
    }

    public int schemaVersion = SCHEMA_VERSION;
    public String id;
    public long revision = 1L;
    public long interceptedAtMillis;
    public SourceType sourceType = SourceType.RAW_URL;
    public String sourceUrl;
    public int httpStatus;
    public String fetchContentType;
    public String fetchFilename;
    public List<String> redirectChain = new ArrayList<>();

    // Bundle grouping for multi-pass .pkpasses or multi-object Google Wallet JWTs
    public String bundleId;
    public int bundleIndex;
    public int bundleSize;
    public String bundleSourceRef;
    // Transient shared source text written once per bundle by PassStore.saveBatch()
    public final Payload payload = new Payload();

    public String passType;
    public String title;
    public String subtitle;
    /** The title if the issuer gave one, otherwise null. Never a number, code or field value. Not saved. */
    transient String safeTitle;
    public String organization;
    public Integer backgroundColor;
    public Integer foregroundColor;
    public Integer labelColor;

    // Primary barcode fields (backward-compatible) + full candidate list
    public String barcodeValue;
    public String barcodeFormat;
    public String barcodeAltText;
    public String showCodeText;
    public String barcodeEncoding;
    public List<BarcodeSymbology.Candidate> barcodeCandidates = new ArrayList<>();

    // Validated rotating barcode descriptor (or explicit error if rotating spec was unsupported)
    public RotatingBarcodeSpec rotatingSpec;
    public String rotatingError;

    // Optional Apple Wallet / Order Web Service polling metadata & Google object ID
    public String webServiceUrl;
    public String webServiceAuthToken;
    public String passTypeIdentifier;
    public String serialNumber;
    public String googleObjectId;
    public String lastModifiedHeader;
    public String lastModifiedUrl;
    public boolean isOrderPass;
    public boolean signatureVerified = false;
    public boolean voided = false;
    public String expirationDate;
    public String lifecycleState;

    public String heroImageUrl;
    public String jwtHeaderJson;

    public List<PassField> fields = new ArrayList<>();
    public List<ArchiveEntryInfo> archiveEntries = new ArrayList<>();

    // Transient extracted image bytes & original signed .pkpass archive during parse (persisted transactionally by PassStore)
    public static final class Payload {
        boolean hasStoredOriginal;
        public String sharedBundleSource;
        public String rawJson;
        public byte[] originalPkpassBytes;
        public final Map<String, byte[]> extractedImages = new LinkedHashMap<>();
    }

    private static final Pattern RGB_PATTERN = Pattern.compile(
            "rgb\\s*\\(\\s*(\\d{1,3})\\s*,\\s*(\\d{1,3})\\s*,\\s*(\\d{1,3})\\s*\\)",
            Pattern.CASE_INSENSITIVE);

    String ensureId() {
        if (id == null || id.isEmpty()) id = java.util.UUID.randomUUID().toString();
        return id;
    }

    public PassIdentity getIdentity() {
        if (isOrderPass && passTypeIdentifier != null && serialNumber != null) {
            return new PassIdentity("apple_order", passTypeIdentifier, serialNumber);
        }
        if (passTypeIdentifier != null && !passTypeIdentifier.isEmpty()
                && serialNumber != null && !serialNumber.isEmpty()) {
            return new PassIdentity("apple_pass", passTypeIdentifier, serialNumber);
        }
        if (googleObjectId != null && !googleObjectId.isEmpty()) {
            return new PassIdentity("google_object", "google", googleObjectId);
        }
        return new PassIdentity("none", null, null);
    }

    public List<BarcodeSymbology.Candidate> getEffectiveBarcodeCandidates() {
        if (barcodeCandidates != null && !barcodeCandidates.isEmpty()) {
            return barcodeCandidates;
        }
        return BarcodeSymbology.singleCandidateList(barcodeFormat, barcodeValue, barcodeEncoding, barcodeAltText);
    }

    public Summary toSummary() {
        boolean hasBc = (barcodeValue != null && !barcodeValue.isEmpty())
                || (barcodeCandidates != null && !barcodeCandidates.isEmpty())
                || rotatingSpec != null;
        String bcLabel = null;
        if (rotatingSpec != null) {
            bcLabel = "Rotating " + rotatingSpec.symbology.displayName;
        } else if (hasBc) {
            BarcodeSymbology sym = BarcodeSymbology.fromFormatString(barcodeFormat);
            if (sym == BarcodeSymbology.UNKNOWN && barcodeCandidates != null && !barcodeCandidates.isEmpty()) {
                sym = barcodeCandidates.get(0).symbology;
            }
            bcLabel = sym.displayName;
        }
        return new Summary(id, interceptedAtMillis, sourceType, title, subtitle, organization,
                backgroundColor, hasBc, bcLabel, bundleId, bundleIndex, bundleSize, revision,
                rotatingSpec != null, highlights(), computeLifecycleStatus(Long.MIN_VALUE),
                parseIsoTimestampMillis(expirationDate));
    }

    static final int MAX_HIGHLIGHTS = 3;

    /** The first header and primary fields. They are what a visitor reads on the ticket itself. */
    List<PassField> highlights() {
        List<PassField> found = new ArrayList<>();
        for (PassField f : fields) {
            if (found.size() == MAX_HIGHLIGHTS) break;
            if ("Primary".equals(f.section) || "Header".equals(f.section)) found.add(f);
        }
        return found;
    }

    /**
     * Computes pass lifecycle state from issuer-declared voided/state/expiration fields.
     */
    public LifecycleStatus computeLifecycleStatus(long nowMillis) {
        if (voided) return LifecycleStatus.VOIDED;
        if (lifecycleState != null && !lifecycleState.trim().isEmpty()) {
            String st = lifecycleState.trim().toUpperCase(Locale.ROOT);
            if (st.equals("EXPIRED")) return LifecycleStatus.EXPIRED;
            if (st.equals("INACTIVE") || st.equals("CANCELLED") || st.equals("CANCELED")
                    || st.equals("REVOKED") || st.equals("VOIDED")) {
                return LifecycleStatus.INACTIVE;
            }
            if (!isOrderPass && st.equals("COMPLETED")) return LifecycleStatus.EXPIRED;
        }
        Long expMs = parseIsoTimestampMillis(expirationDate);
        if (expMs != null) {
            return expMs <= nowMillis ? LifecycleStatus.EXPIRED : LifecycleStatus.ACTIVE;
        }
        if (lifecycleState != null && lifecycleState.trim().equalsIgnoreCase("ACTIVE")) {
            return LifecycleStatus.ACTIVE;
        }
        return LifecycleStatus.UNKNOWN;
    }

    static Long parseIsoTimestampMillis(String iso) {
        if (iso == null || iso.trim().isEmpty()) return null;
        String s = iso.trim().replaceFirst("([+-][0-9]{2})([0-9]{2})$", "$1:$2");
        try {
            return Instant.parse(s).toEpochMilli();
        } catch (RuntimeException ignored) {
            // Try offset date-time
        }
        try {
            return OffsetDateTime.parse(s).toInstant().toEpochMilli();
        } catch (RuntimeException ignored) {
            // Try date-only (end of UTC day)
        }
        try {
            return LocalDate.parse(s).plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli();
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    /**
     * Enforces aggregate collection bounds strictly below MiniJson's 2,048-element reader limit
     * so persisted metadata can never fail deserialization on reload.
     */
    static BarcodeSymbology.Candidate firstRenderable(List<BarcodeSymbology.Candidate> candidates) {
        for (BarcodeSymbology.Candidate c : candidates) {
            BarcodeSymbology.RenderOutcome result = BarcodeSymbology.resolveAndEncode(java.util.Collections.singletonList(c));
            if (result.state == BarcodeSymbology.RenderOutcome.State.RENDERED_QR
                    || result.state == BarcodeSymbology.RenderOutcome.State.RENDERED_CODE_128) return c;
        }
        return null;
    }

    private static <T> List<T> bounded(List<T> input, int limit) {
        return new ArrayList<>(input.subList(0, Math.min(input.size(), limit)));
    }

    private static List<BarcodeSymbology.Candidate> boundedCandidates(List<BarcodeSymbology.Candidate> input) {
        List<BarcodeSymbology.Candidate> kept = bounded(input, MAX_PERSISTED_BARCODE_CANDIDATES);
        if (input.size() > kept.size()) {
            BarcodeSymbology.Candidate first = firstRenderable(input);
            if (first != null && !kept.contains(first)) kept.set(kept.size() - 1, first);
        }
        return kept;
    }

    public void capPersistedCollections() {
        fields = bounded(fields, MAX_PERSISTED_FIELDS);
        archiveEntries = bounded(archiveEntries, MAX_PERSISTED_ARCHIVE_ENTRIES);
        barcodeCandidates = boundedCandidates(barcodeCandidates);
        redirectChain = bounded(redirectChain, MAX_PERSISTED_REDIRECTS);
    }

    /**
     * Redacts sensitive path/query/fragment segments of wallet URLs.
     * Defaults to scheme://host[:port] ONLY, retaining path prefixes exclusively for known
     * constant protocol paths so short tokens (e.g. PassKit IDs or Airship pass IDs) are never leaked.
     */
    public static String redactUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.trim().isEmpty()) return "";
        try {
            URI u = URI.create(rawUrl.trim().replace("… [redacted]", "redacted"));
            String scheme = u.getScheme();
            String host = u.getHost();
            if (scheme == null || host == null) return "(redacted)";
            String port = u.getPort() > 0 ? ":" + u.getPort() : "";
            String path = u.getRawPath();
            String knownPrefix = knownConstantPrefix(path);
            boolean hasPathOrTail = (path != null && !path.isEmpty() && !path.equals("/"))
                    || u.getRawQuery() != null || u.getRawFragment() != null;
            if (knownPrefix != null) {
                return scheme + "://" + host + port + knownPrefix + "… [redacted]";
            }
            return scheme + "://" + host + port + (hasPathOrTail ? "/… [redacted]" : "");
        } catch (IllegalArgumentException ignored) {
            return "(redacted URL)";
        }
    }

    private static String knownConstantPrefix(String rawPath) {
        if (rawPath == null) return null;
        String lower = rawPath.toLowerCase(Locale.ROOT);
        if (lower.startsWith("/gp/v/save/")) return "/gp/v/save/";
        if (lower.startsWith("/v1/pass/adaptive/")) return "/v1/pass/adaptive/";
        if (lower.startsWith("/v1/download/pass/")) return "/v1/download/pass/";
        if (lower.startsWith("/atw/v3/")) return "/atw/v3/";
        if (lower.startsWith("/walletkit/consumer/pass/save")) return "/walletkit/consumer/pass/save";
        return null;
    }

    /**
     * Parses "rgb(r, g, b)", "#RRGGBB", "#RGB", or "#AARRGGBB" into an ARGB int.
     */
    public static Integer parseColor(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.isEmpty()) return null;

        Matcher m = RGB_PATTERN.matcher(s);
        if (m.matches()) {
            int r = clamp255(Integer.parseInt(m.group(1)));
            int g = clamp255(Integer.parseInt(m.group(2)));
            int b = clamp255(Integer.parseInt(m.group(3)));
            return (0xFF << 24) | (r << 16) | (g << 8) | b;
        }

        if (s.startsWith("#")) {
            String hex = s.substring(1);
            if (!isAllHex(hex)) return null;
            if (hex.length() == 3) {
                int r = Integer.parseInt(hex.substring(0, 1), 16) * 17;
                int g = Integer.parseInt(hex.substring(1, 2), 16) * 17;
                int b = Integer.parseInt(hex.substring(2, 3), 16) * 17;
                return (0xFF << 24) | (r << 16) | (g << 8) | b;
            } else if (hex.length() == 6) {
                return (0xFF << 24) | Integer.parseInt(hex, 16);
            } else if (hex.length() == 8) {
                return (int) Long.parseLong(hex, 16);
            }
        }
        return null;
    }

    private static boolean isAllHex(String s) {
        if (s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= '0' && c <= '9')
                    || (c >= 'a' && c <= 'f')
                    || (c >= 'A' && c <= 'F');
            if (!ok) return false;
        }
        return true;
    }

    private static int clamp255(int v) {
        return Math.max(0, Math.min(255, v));
    }

    public static String colorToHex(Integer color) {
        if (color == null) return null;
        return String.format(Locale.ROOT, "#%08X", color);
    }

    /**
     * WCAG 2.1 relative luminance (0.0 = black, 1.0 = white).
     */
    public static double relativeLuminance(int argb) {
        double r = linearizeChannel(((argb >> 16) & 0xFF) / 255.0);
        double g = linearizeChannel(((argb >> 8) & 0xFF) / 255.0);
        double b = linearizeChannel((argb & 0xFF) / 255.0);
        return 0.2126 * r + 0.7152 * g + 0.0722 * b;
    }

    private static double linearizeChannel(double c) {
        return c <= 0.03928 ? c / 12.92 : Math.pow((c + 0.055) / 1.055, 2.4);
    }

    /**
     * WCAG 2.1 contrast ratio between two opaque colors (1.0 .. 21.0).
     */
    public static double contrastRatio(int c1, int c2) {
        double l1 = relativeLuminance(c1);
        double l2 = relativeLuminance(c2);
        double hi = Math.max(l1, l2);
        double lo = Math.min(l1, l2);
        return (hi + 0.05) / (lo + 0.05);
    }

    public static boolean isDarkColor(int argb) {
        return relativeLuminance(argb) < 0.22;
    }

    /**
     * Enforces WCAG 2.1 AA contrast ratio (>= 4.5:1) against any opaque background.
     * Falls back to pure white (#FFFFFF) or pure black (#000000), mathematically guaranteeing
     * contrast >= sqrt(21) ≈ 4.58:1 across the entire sRGB color space (including #777777).
     */
    public static int ensureReadableText(int desired, int background) {
        if (contrastRatio(desired, background) >= 4.5) {
            return desired;
        }
        double whiteRatio = contrastRatio(0xFFFFFFFF, background);
        double blackRatio = contrastRatio(0xFF000000, background);
        return whiteRatio >= blackRatio ? 0xFFFFFFFF : 0xFF000000;
    }

    public Map<String, Object> toMetadataMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("schemaVersion", SCHEMA_VERSION);
        m.put("id", id);
        m.put("revision", revision);
        m.put("interceptedAtMillis", interceptedAtMillis);
        m.put("sourceType", sourceType.name());
        m.put("sourceUrl", sourceUrl);
        m.put("httpStatus", httpStatus);
        m.put("fetchContentType", fetchContentType);
        m.put("fetchFilename", fetchFilename);
        m.put("redirectChain", bounded(redirectChain, MAX_PERSISTED_REDIRECTS));
        m.put("bundleId", bundleId);
        m.put("bundleIndex", bundleIndex);
        m.put("bundleSize", bundleSize);
        m.put("bundleSourceRef", bundleSourceRef);
        m.put("passType", passType);
        m.put("title", title);
        m.put("subtitle", subtitle);
        m.put("organization", organization);
        m.put("backgroundColor", colorToHex(backgroundColor));
        m.put("foregroundColor", colorToHex(foregroundColor));
        m.put("labelColor", colorToHex(labelColor));
        m.put("barcodeValue", barcodeValue);
        m.put("barcodeFormat", barcodeFormat);
        m.put("barcodeAltText", barcodeAltText);
        m.put("showCodeText", showCodeText);
        m.put("barcodeEncoding", barcodeEncoding);

        List<Object> candList = new ArrayList<>();
        for (BarcodeSymbology.Candidate c : boundedCandidates(getEffectiveBarcodeCandidates())) {
            candList.add(c.toMap());
        }
        m.put("barcodeCandidates", candList);

        if (rotatingSpec != null) {
            m.put("rotatingSpec", rotatingSpec.toMap());
        }
        m.put("rotatingError", rotatingError);
        m.put("webServiceUrl", webServiceUrl);
        m.put("webServiceAuthToken", webServiceAuthToken);
        m.put("passTypeIdentifier", passTypeIdentifier);
        m.put("serialNumber", serialNumber);
        m.put("googleObjectId", googleObjectId);
        m.put("lastModifiedHeader", lastModifiedHeader);
        m.put("lastModifiedUrl", lastModifiedUrl);
        m.put("isOrderPass", isOrderPass);
        m.put("signatureVerified", signatureVerified);
        m.put("voided", voided);
        m.put("expirationDate", expirationDate);
        m.put("lifecycleState", lifecycleState);
        m.put("heroImageUrl", heroImageUrl);
        m.put("jwtHeaderJson", jwtHeaderJson);

        List<Object> fieldList = new ArrayList<>();
        for (PassField f : bounded(fields, MAX_PERSISTED_FIELDS)) {
            Map<String, Object> fm = new LinkedHashMap<>();
            fm.put("section", f.section);
            fm.put("label", f.label);
            fm.put("value", f.value);
            fieldList.add(fm);
        }
        m.put("fields", fieldList);

        List<Object> entryList = new ArrayList<>();
        for (ArchiveEntryInfo e : bounded(archiveEntries, MAX_PERSISTED_ARCHIVE_ENTRIES)) {
            Map<String, Object> em = new LinkedHashMap<>();
            em.put("name", e.name);
            em.put("size", e.size);
            entryList.add(em);
        }
        m.put("archiveEntries", entryList);
        return m;
    }

    public static PassModel fromMetadataMap(Map<String, Object> m) {
        PassModel p = new PassModel();
        Long sv = MiniJson.asLong(m.get("schemaVersion"));
        p.schemaVersion = sv == null ? 1 : sv.intValue();
        p.id = MiniJson.getString(m, "id");
        Long rev = MiniJson.asLong(m.get("revision"));
        p.revision = rev == null ? 1L : rev;
        Long ts = MiniJson.asLong(m.get("interceptedAtMillis"));
        p.interceptedAtMillis = ts == null ? 0L : ts;
        String st = MiniJson.getString(m, "sourceType");
        if (st != null) {
            try {
                p.sourceType = SourceType.valueOf(st);
            } catch (IllegalArgumentException ignored) {
                p.sourceType = SourceType.RAW_URL;
            }
        }
        p.sourceUrl = MiniJson.getString(m, "sourceUrl");
        Long hs = MiniJson.asLong(m.get("httpStatus"));
        p.httpStatus = hs == null ? 0 : hs.intValue();
        p.fetchContentType = MiniJson.getString(m, "fetchContentType");
        p.fetchFilename = MiniJson.getString(m, "fetchFilename");

        List<Object> rc = MiniJson.getArray(m, "redirectChain");
        if (rc != null) {
            for (Object o : rc) {
                String s = MiniJson.asString(o);
                if (s != null) p.redirectChain.add(s);
            }
        }

        p.bundleId = MiniJson.getString(m, "bundleId");
        Long bi = MiniJson.asLong(m.get("bundleIndex"));
        p.bundleIndex = bi == null ? 0 : bi.intValue();
        Long bs = MiniJson.asLong(m.get("bundleSize"));
        p.bundleSize = bs == null ? 0 : bs.intValue();
        p.bundleSourceRef = MiniJson.getString(m, "bundleSourceRef");

        p.passType = MiniJson.getString(m, "passType");
        p.title = MiniJson.getString(m, "title");
        p.subtitle = MiniJson.getString(m, "subtitle");
        p.organization = MiniJson.getString(m, "organization");
        p.backgroundColor = parseColor(MiniJson.getString(m, "backgroundColor"));
        p.foregroundColor = parseColor(MiniJson.getString(m, "foregroundColor"));
        p.labelColor = parseColor(MiniJson.getString(m, "labelColor"));
        p.barcodeValue = MiniJson.getString(m, "barcodeValue");
        p.barcodeFormat = MiniJson.getString(m, "barcodeFormat");
        p.barcodeAltText = MiniJson.getString(m, "barcodeAltText");
        p.showCodeText = MiniJson.getString(m, "showCodeText");
        p.barcodeEncoding = MiniJson.getString(m, "barcodeEncoding");

        List<Object> cands = MiniJson.getArray(m, "barcodeCandidates");
        if (cands != null) {
            for (Object o : cands) {
                BarcodeSymbology.Candidate c = BarcodeSymbology.Candidate.fromMap(MiniJson.asObject(o));
                if (c != null) p.barcodeCandidates.add(c);
            }
        }

        Map<String, Object> rotMap = MiniJson.getObject(m, "rotatingSpec");
        if (rotMap != null) {
            p.rotatingSpec = RotatingBarcodeSpec.fromMap(rotMap);
            if (p.rotatingSpec == null) p.rotatingError = "Invalid stored rotating barcode parameters";
        } else {
            // Migrate v1 flat rotating fields seamlessly
            String legacyKey = MiniJson.getString(m, "rotatingTotpKeyHex");
            String legacyPat = MiniJson.getString(m, "rotatingValuePattern");
            if (legacyKey != null && legacyPat != null) {
                Long rp = MiniJson.asLong(m.get("rotatingPeriodMillis"));
                Long rvl = MiniJson.asLong(m.get("rotatingValueLength"));
                String alg = MiniJson.getString(m, "rotatingTotpAlgorithm");
                List<RotatingBarcodeSpec.TotpParam> params = Collections.singletonList(
                        new RotatingBarcodeSpec.TotpParam(legacyKey, rvl == null ? 6 : rvl.intValue()));
                RotatingBarcodeSpec migrated = new RotatingBarcodeSpec(
                        p.barcodeFormat, legacyPat, p.barcodeAltText, alg, rp == null ? 30_000L : rp, params);
                try {
                    migrated.validate();
                    p.rotatingSpec = migrated;
                } catch (IllegalArgumentException ignored) {
                    p.rotatingError = "Invalid migrated rotating barcode parameters";
                }
            }
        }
        if (p.rotatingError == null) p.rotatingError = MiniJson.getString(m, "rotatingError");

        p.webServiceUrl = MiniJson.getString(m, "webServiceUrl");
        p.webServiceAuthToken = MiniJson.getString(m, "webServiceAuthToken");
        p.passTypeIdentifier = MiniJson.getString(m, "passTypeIdentifier");
        p.serialNumber = MiniJson.getString(m, "serialNumber");
        p.googleObjectId = MiniJson.getString(m, "googleObjectId");
        p.lastModifiedHeader = MiniJson.getString(m, "lastModifiedHeader");
        p.lastModifiedUrl = MiniJson.getString(m, "lastModifiedUrl");
        p.isOrderPass = Boolean.TRUE.equals(m.get("isOrderPass"));
        p.signatureVerified = Boolean.TRUE.equals(m.get("signatureVerified"));
        p.voided = Boolean.TRUE.equals(m.get("voided"));
        p.expirationDate = MiniJson.getString(m, "expirationDate");
        p.lifecycleState = MiniJson.getString(m, "lifecycleState");
        p.heroImageUrl = MiniJson.getString(m, "heroImageUrl");
        p.jwtHeaderJson = MiniJson.getString(m, "jwtHeaderJson");

        List<Object> fl = MiniJson.getArray(m, "fields");
        if (fl != null) {
            for (Object o : fl) {
                Map<String, Object> fm = MiniJson.asObject(o);
                if (fm != null) {
                    p.fields.add(new PassField(
                            MiniJson.getString(fm, "section"),
                            MiniJson.getString(fm, "label"),
                            MiniJson.getString(fm, "value")));
                }
            }
        }

        List<Object> el = MiniJson.getArray(m, "archiveEntries");
        if (el != null) {
            for (Object o : el) {
                Map<String, Object> em = MiniJson.asObject(o);
                if (em != null) {
                    String name = MiniJson.getString(em, "name");
                    Long sz = MiniJson.asLong(em.get("size"));
                    if (name != null) {
                        p.archiveEntries.add(new ArchiveEntryInfo(name, sz == null ? 0L : sz));
                    }
                }
            }
        }
        return p;
    }

    public List<String> getRedirectChainView() {
        return Collections.unmodifiableList(redirectChain);
    }
}
