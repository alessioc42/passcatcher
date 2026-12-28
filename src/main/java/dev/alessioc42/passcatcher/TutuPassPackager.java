package dev.alessioc42.passcatcher;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Pure-Java packager that prepares passes for handoff into Tutu Wallet (is.tutu.app)
 * or any Apple PKPASS-compatible Android wallet:
 * - Preserves genuine Apple .pkpass archives byte-for-byte so Tutu verifies the real Apple PKCS#7 signature.
 * - Synthesizes strictly compliant unsigned .pkpass archives (pass.json + SHA-1 manifest.json + valid PNGs,
 *   no forged signature) for static Google Wallet JWTs and PassAndroid .espass passes, adhering to every
 *   constraint enforced by tutu-wallet/passes-android (text caps, strict UTF-8, ISO-8601 UTC expirationDate,
 *   allowed barcode formats & charsets, PNG header/pixel limits, archive byte limits).
 * - Bundles multi-ticket passes into a .pkpasses archive with root-level pass-NN.pkpass entries matching
 *   Tutu's BundleEntryAllowlist.PkpassOnly contract.
 * - Explicitly blocks rotating TOTP passes (Tutu ADR 0006), vendor-encrypted Samsung/Huawei links,
 *   Apple .order records, and thin object-ID-only Google Wallet JWTs.
 */
public final class TutuPassPackager {
    public static final String MIME_PKPASS = "application/vnd.apple.pkpass";
    public static final String MIME_PKPASSES = "application/vnd.apple.pkpasses";

    // Limits mirroring tutu-wallet/passes-android ParserConfig & BundleConfig defaults
    static final int MAX_ARCHIVE_BYTES = 10 * 1024 * 1024;
    static final int MAX_ENTRY_BYTES = 4 * 1024 * 1024;
    static final int MAX_INFLATED_BYTES = 32 * 1024 * 1024;
    static final int MAX_BUNDLE_ENTRIES = PassModel.MAX_BUNDLE_PASSES;
    static final int MAX_NAME_CHARS = 256;
    static final int MAX_VALUE_CHARS = 8192;
    static final int MAX_EXPORT_FIELDS = 256;
    static final long MAX_PNG_PIXELS = 4096L * 4096L;
    static final int MAX_PNG_SIDE = 65535;

    private static final List<String> ALLOWED_IMAGE_NAMES = Arrays.asList(
            "logo.png", "icon.png", "strip.png", "thumbnail.png", "background.png", "footer.png"
    );

    private static final char[] HEX = "0123456789abcdef".toCharArray();

    public enum Eligibility {
        ORIGINAL_PKPASS,
        SYNTHESIZED_PKPASS,
        UNSUPPORTED_ROTATING,
        UNSUPPORTED_ENCRYPTED,
        UNSUPPORTED_ORDER,
        UNSUPPORTED_THIN_JWT,
        UNSUPPORTED_BARCODE,
        UNSUPPORTED_LIFECYCLE,
        OVERSIZED_ORIGINAL,
        PACKAGING_FAILED,
        UNSUPPORTED_EMPTY;

        public boolean isExportable() {
            return this == ORIGINAL_PKPASS || this == SYNTHESIZED_PKPASS;
        }
    }

    public static final class PackageResult {
        public final byte[] bytes;
        public final String mimeType;
        public final String filename;
        public final boolean preservedOriginalSignature;
        public final int passCount;

        public PackageResult(byte[] bytes, String mimeType, String filename,
                             boolean preservedOriginalSignature, int passCount) {
            this.bytes = bytes;
            this.mimeType = mimeType;
            this.filename = filename;
            this.preservedOriginalSignature = preservedOriginalSignature;
            this.passCount = passCount;
        }
    }

    private TutuPassPackager() {}

    public static Eligibility checkEligibility(PassModel pass, boolean hasOriginalArchive) {
        if (pass == null) return Eligibility.UNSUPPORTED_EMPTY;
        if (pass.isOrderPass || pass.sourceType == PassModel.SourceType.APPLE_ORDER) {
            return Eligibility.UNSUPPORTED_ORDER;
        }
        if (pass.sourceType == PassModel.SourceType.SAMSUNG_WALLET_ENCRYPTED
                || pass.sourceType == PassModel.SourceType.HUAWEI_WALLET_ENCRYPTED) {
            return Eligibility.UNSUPPORTED_ENCRYPTED;
        }
        if (pass.rotatingSpec != null || (pass.rotatingError != null && !pass.rotatingError.isEmpty())) {
            return Eligibility.UNSUPPORTED_ROTATING;
        }
        if (pass.sourceType == PassModel.SourceType.RAW_URL) {
            return Eligibility.UNSUPPORTED_EMPTY;
        }
        if (hasOriginalArchive && isApplePassSource(pass)) {
            return Eligibility.ORIGINAL_PKPASS;
        }
        if (pass.sourceType == PassModel.SourceType.GOOGLE_WALLET_JWT && isThinGoogleJwt(pass)) {
            return Eligibility.UNSUPPORTED_THIN_JWT;
        }
        // An Apple archive can carry a real expiry date or a voided flag. Never
        // invent either when the issuer supplies only an inactive/expired state.
        if (!pass.voided && !isVoidedLifecycle(pass.lifecycleState)) {
            long now = System.currentTimeMillis();
            PassModel.LifecycleStatus status = pass.computeLifecycleStatus(now);
            Long end = PassModel.parseIsoTimestampMillis(pass.expirationDate);
            if (status == PassModel.LifecycleStatus.INACTIVE
                    || (status == PassModel.LifecycleStatus.EXPIRED && (end == null || end > now))) {
                return Eligibility.UNSUPPORTED_LIFECYCLE;
            }
        }
        List<BarcodeSymbology.Candidate> candidates = pass.getEffectiveBarcodeCandidates();
        for (BarcodeSymbology.Candidate c : candidates) {
            if (toAppleBarcodeFormat(c.symbology) == null || c.value == null || c.value.isEmpty()
                    || c.value.length() > MAX_VALUE_CHARS || resolveTutuBarcodeEncoding(c.encoding, c.value) == null) {
                return Eligibility.UNSUPPORTED_BARCODE;
            }
        }
        boolean hasContent = (pass.title != null && !pass.title.trim().isEmpty())
                || (pass.fields != null && !pass.fields.isEmpty());
        if (candidates.isEmpty() && !hasContent) {
            return Eligibility.UNSUPPORTED_EMPTY;
        }
        return Eligibility.SYNTHESIZED_PKPASS;
    }

    public static Eligibility checkBatchEligibility(List<PassModel> passes, Map<String, byte[]> originalArchives) {
        if (passes == null || passes.isEmpty()) return Eligibility.UNSUPPORTED_EMPTY;
        boolean allOriginal = true;
        for (PassModel p : passes) {
            boolean hasOrig = (p != null && p.payload.originalPkpassBytes != null && p.payload.originalPkpassBytes.length > 0)
                    || (p != null && p.id != null && originalArchives != null && originalArchives.get(p.id) != null);
            Eligibility e = checkEligibility(p, hasOrig);
            if (e == Eligibility.ORIGINAL_PKPASS) {
                byte[] original = originalArchives == null ? null : originalArchives.get(p.id);
                if (original == null) original = p.payload.originalPkpassBytes;
                if (original != null && original.length > MAX_ARCHIVE_BYTES) return Eligibility.OVERSIZED_ORIGINAL;
            }
            if (!e.isExportable()) {
                return e;
            }
            if (e != Eligibility.ORIGINAL_PKPASS) {
                allOriginal = false;
            }
        }
        return allOriginal ? Eligibility.ORIGINAL_PKPASS : Eligibility.SYNTHESIZED_PKPASS;
    }

    public static PackageResult packageSingle(PassModel pass, byte[] originalArchive,
                                              Map<String, byte[]> images) throws IOException {
        byte[] orig = originalArchive != null ? originalArchive
                : (pass != null ? pass.payload.originalPkpassBytes : null);
        Eligibility elig = checkEligibility(pass, orig != null && orig.length > 0);
        if (!elig.isExportable()) {
            throw new IOException("Pass is not eligible for Tutu handoff: " + elig.name());
        }
        String baseName = sanitizeFilenameBase(pass.title != null ? pass.title : pass.organization);
        if (elig == Eligibility.ORIGINAL_PKPASS) {
            if (!PkPassParser.looksLikeZip(orig) || orig.length > MAX_ARCHIVE_BYTES) {
                throw new IOException("Cannot forward the original Apple archive intact");
            }
            return new PackageResult(orig, MIME_PKPASS, baseName + ".pkpass", true, 1);
        }
        Map<String, byte[]> effectiveImages = images != null ? images : pass.payload.extractedImages;
        byte[] synthesized = synthesizePkpass(pass, effectiveImages);
        return new PackageResult(synthesized, MIME_PKPASS, baseName + ".pkpass", false, 1);
    }

    public static PackageResult packageBundle(List<PassModel> passes,
                                              Map<String, byte[]> originalArchives,
                                              Map<String, Map<String, byte[]>> imagesByPassId) throws IOException {
        if (passes == null || passes.isEmpty()) {
            throw new IOException("Empty pass bundle");
        }
        if (passes.size() == 1) {
            PassModel p = passes.get(0);
            byte[] orig = (originalArchives != null && p.id != null) ? originalArchives.get(p.id) : null;
            Map<String, byte[]> imgs = (imagesByPassId != null && p.id != null) ? imagesByPassId.get(p.id) : null;
            return packageSingle(p, orig, imgs);
        }
        if (passes.size() > MAX_BUNDLE_ENTRIES) {
            throw new IOException("Bundle exceeds maximum pass count (" + MAX_BUNDLE_ENTRIES + ")");
        }
        Eligibility batchElig = checkBatchEligibility(passes, originalArchives);
        if (!batchElig.isExportable()) {
            throw new IOException("Bundle is not eligible for Tutu handoff: " + batchElig.name());
        }

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        long stamp = fixedDosTimestampMillis();
        boolean allOriginal = true;
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            for (int i = 0; i < passes.size(); i++) {
                PassModel p = passes.get(i);
                byte[] orig = (originalArchives != null && p.id != null) ? originalArchives.get(p.id) : null;
                Map<String, byte[]> imgs = (imagesByPassId != null && p.id != null) ? imagesByPassId.get(p.id) : null;
                PackageResult item = packageSingle(p, orig, imgs);
                if (!item.preservedOriginalSignature) allOriginal = false;
                String entryName = String.format(Locale.ROOT, "pass-%02d.pkpass", i + 1);
                ZipEntry ze = new ZipEntry(entryName);
                ze.setTime(stamp);
                zos.putNextEntry(ze);
                zos.write(item.bytes);
                zos.closeEntry();
            }
        }
        String baseName = sanitizeFilenameBase(passes.get(0).title != null ? passes.get(0).title : "passes");
        return new PackageResult(baos.toByteArray(), MIME_PKPASSES, baseName + ".pkpasses", allOriginal, passes.size());
    }

    /**
     * Synthesizes a Tutu-compliant unsigned .pkpass archive (pass.json + SHA-1 manifest.json + valid PNGs).
     */
    static byte[] synthesizePkpass(PassModel pass, Map<String, byte[]> rawImages) throws IOException {
        Map<String, byte[]> members = new LinkedHashMap<>();
        byte[] passJsonBytes = buildPassJson(pass).getBytes(StandardCharsets.UTF_8);
        if (passJsonBytes.length > MAX_ENTRY_BYTES) {
            throw new IOException("Synthesized pass.json exceeds maximum entry size");
        }
        members.put("pass.json", passJsonBytes);

        // Include only valid PNG images matching Tutu's PngHeader & ImageRole allowlist
        if (rawImages != null && !rawImages.isEmpty()) {
            for (String allowed : ALLOWED_IMAGE_NAMES) {
                byte[] img = rawImages.get(allowed);
                if (img != null && isValidTutuPng(img)) {
                    members.put(allowed, img);
                }
            }
            if (!members.containsKey("strip.png")) {
                byte[] hero = rawImages.get("hero.png");
                if (hero != null && isValidTutuPng(hero)) {
                    members.put("strip.png", hero);
                }
            }
        }

        // Compute deterministic SHA-1 manifest covering every non-manifest entry
        Map<String, Object> manifest = new LinkedHashMap<>();
        long inflatedTotal = 0L;
        for (Map.Entry<String, byte[]> entry : members.entrySet()) {
            inflatedTotal += entry.getValue().length;
            manifest.put(entry.getKey(), sha1Hex(entry.getValue()));
        }
        byte[] manifestBytes = MiniJson.stringify(manifest).getBytes(StandardCharsets.UTF_8);
        inflatedTotal += manifestBytes.length;
        if (inflatedTotal > MAX_INFLATED_BYTES) {
            throw new IOException("Synthesized .pkpass exceeds maximum inflated size");
        }

        // Fixed entry order matching Tutu's PassArchiveWriter: pass.json, manifest.json, then PNGs
        Map<String, byte[]> ordered = new LinkedHashMap<>();
        ordered.put("pass.json", passJsonBytes);
        ordered.put("manifest.json", manifestBytes);
        for (Map.Entry<String, byte[]> entry : members.entrySet()) {
            if (!"pass.json".equals(entry.getKey())) {
                ordered.put(entry.getKey(), entry.getValue());
            }
        }

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        long stamp = fixedDosTimestampMillis();
        try (ZipOutputStream zos = new ZipOutputStream(out)) {
            for (Map.Entry<String, byte[]> entry : ordered.entrySet()) {
                ZipEntry ze = new ZipEntry(entry.getKey());
                ze.setTime(stamp);
                zos.putNextEntry(ze);
                zos.write(entry.getValue());
                zos.closeEntry();
            }
        }
        byte[] archive = out.toByteArray();
        if (archive.length > MAX_ARCHIVE_BYTES) {
            throw new IOException("Synthesized .pkpass exceeds 10 MB limit");
        }
        return archive;
    }

    private static String buildPassJson(PassModel pass) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("formatVersion", 1);

        String serial = firstNonEmpty(pass.serialNumber, pass.googleObjectId);
        if (serial == null) serial = pass.ensureId();
        String description = firstNonEmpty(pass.title, pass.passType, "Wallet Pass");
        String organization = firstNonEmpty(pass.organization, pass.subtitle, "PassCatcher");

        root.put("serialNumber", clampText(serial, MAX_NAME_CHARS));
        root.put("description", clampText(description, MAX_NAME_CHARS));
        root.put("organizationName", clampText(organization, MAX_NAME_CHARS));

        if (pass.title != null && !pass.title.trim().isEmpty()
                && !pass.title.trim().equals(organization.trim())) {
            root.put("logoText", clampText(pass.title.trim(), MAX_NAME_CHARS));
        }

        Long expMs = PassModel.parseIsoTimestampMillis(pass.expirationDate);
        if (expMs != null) {
            root.put("expirationDate", Instant.ofEpochMilli(expMs).toString());
        }

        boolean isVoided = pass.voided || isVoidedLifecycle(pass.lifecycleState);
        if (isVoided) {
            root.put("voided", Boolean.TRUE);
        }

        if (pass.backgroundColor != null) {
            root.put("backgroundColor", toRgbString(pass.backgroundColor));
        }
        if (pass.foregroundColor != null) {
            root.put("foregroundColor", toRgbString(pass.foregroundColor));
        }
        if (pass.labelColor != null) {
            root.put("labelColor", toRgbString(pass.labelColor));
        }

        // Barcodes: map ALL 4 Apple/Tutu formats (QR, Aztec, PDF417, Code 128)
        List<Map<String, Object>> barcodes = buildBarcodeEntries(pass);
        if (!barcodes.isEmpty()) {
            root.put("barcode", barcodes.get(0));
            root.put("barcodes", barcodes);
        }

        String styleKey = resolveStyleKey(pass.passType);
        Map<String, Object> styleObj = buildStyleObject(pass, styleKey);
        root.put(styleKey, styleObj);

        return MiniJson.stringify(root);
    }

    private static List<Map<String, Object>> buildBarcodeEntries(PassModel pass) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (BarcodeSymbology.Candidate c : pass.getEffectiveBarcodeCandidates()) {
            String appleFmt = toAppleBarcodeFormat(c.symbology);
            String enc = resolveTutuBarcodeEncoding(c.encoding, c.value);
            if (appleFmt == null || enc == null || c.value.length() > MAX_VALUE_CHARS) {
                throw new IllegalArgumentException("Unrepresentable barcode");
            }
            Map<String, Object> node = new LinkedHashMap<>();
            node.put("format", appleFmt);
            node.put("message", c.value);
            node.put("messageEncoding", enc);
            String alt = firstNonEmpty(c.altText, pass.showCodeText, pass.barcodeAltText);
            if (alt != null && !alt.isEmpty()) {
                node.put("altText", clampText(alt, MAX_NAME_CHARS));
            }
            out.add(node);
        }
        return out;
    }

    private static Map<String, Object> buildStyleObject(PassModel pass, String styleKey) {
        Map<String, Object> style = new LinkedHashMap<>();
        if ("boardingPass".equals(styleKey)) {
            style.put("transitType", resolveTransitType(pass.passType));
        }

        List<Map<String, Object>> header = new ArrayList<>();
        List<Map<String, Object>> primary = new ArrayList<>();
        List<Map<String, Object>> secondary = new ArrayList<>();
        List<Map<String, Object>> auxiliary = new ArrayList<>();
        List<Map<String, Object>> back = new ArrayList<>();

        int added = 0;
        if (pass.fields != null) {
            for (PassModel.PassField f : pass.fields) {
                if (added >= MAX_EXPORT_FIELDS) break;
                if (f == null || f.value == null || f.value.trim().isEmpty()) continue;
                // Skip raw internal JWT noise / unverified-signature filler from front face; keep details on back
                if ("Media".equals(f.section) && "Hero Image URL".equals(f.label)) continue;
                String safeVal = clampText(f.value.trim(), MAX_VALUE_CHARS);
                if (safeVal.isEmpty()) continue;
                String safeLabel = f.label != null && !f.label.trim().isEmpty()
                        ? clampText(f.label.trim(), MAX_NAME_CHARS) : null;

                Map<String, Object> field = new LinkedHashMap<>();
                field.put("key", "f" + added);
                if (safeLabel != null) field.put("label", safeLabel);
                field.put("value", safeVal);
                added++;

                if ("Header".equals(f.section) && header.size() < 4) {
                    header.add(field);
                } else if ("Primary".equals(f.section) && primary.size() < 2) {
                    primary.add(field);
                } else if ("Secondary".equals(f.section) && secondary.size() < 4) {
                    secondary.add(field);
                } else if ("Auxiliary".equals(f.section) && auxiliary.size() < 4) {
                    auxiliary.add(field);
                } else {
                    back.add(field);
                }
            }
        }

        // Ensure converted pass has a clear primary headline on the card face
        if (primary.isEmpty() && pass.title != null && !pass.title.trim().isEmpty()) {
            Map<String, Object> titleField = new LinkedHashMap<>();
            titleField.put("key", "title");
            String lbl = firstNonEmpty(pass.subtitle, pass.passType);
            if (lbl != null && !lbl.trim().equals(pass.title.trim())) {
                titleField.put("label", clampText(lbl.trim(), MAX_NAME_CHARS));
            }
            titleField.put("value", clampText(pass.title.trim(), MAX_VALUE_CHARS));
            primary.add(titleField);
        }

        if (!header.isEmpty()) style.put("headerFields", header);
        if (!primary.isEmpty()) style.put("primaryFields", primary);
        if (!secondary.isEmpty()) style.put("secondaryFields", secondary);
        if (!auxiliary.isEmpty()) style.put("auxiliaryFields", auxiliary);
        if (!back.isEmpty()) style.put("backFields", back);
        return style;
    }

    private static boolean isApplePassSource(PassModel pass) {
        return pass.sourceType == PassModel.SourceType.AIRSHIP_PKPASS
                || pass.sourceType == PassModel.SourceType.WAAS_PKPASS
                || pass.sourceType == PassModel.SourceType.LOCAL_PKPASS;
    }

    private static boolean isThinGoogleJwt(PassModel pass) {
        if (!pass.getEffectiveBarcodeCandidates().isEmpty()) return false;
        if (pass.fields != null) {
            for (PassModel.PassField f : pass.fields) {
                if (f == null) continue;
                if ("JWT".equals(f.section)) continue;
                if ("Details".equals(f.section)
                        && ("Object ID".equals(f.label) || "Class ID".equals(f.label) || "State".equals(f.label))) {
                    continue;
                }
                if (f.value != null && !f.value.trim().isEmpty()) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean isVoidedLifecycle(String state) {
        if (state == null) return false;
        String u = state.trim().toUpperCase(Locale.ROOT);
        return "VOIDED".equals(u) || "REVOKED".equals(u) || "CANCELLED".equals(u) || "CANCELED".equals(u);
    }

    private static String resolveStyleKey(String passType) {
        if (passType == null) return "generic";
        String l = passType.toLowerCase(Locale.ROOT);
        if (l.contains("boarding") || l.contains("flight") || l.contains("transit")) return "boardingPass";
        if (l.contains("event")) return "eventTicket";
        if (l.contains("coupon") || l.contains("offer")) return "coupon";
        if (l.contains("store") || l.contains("loyalty") || l.contains("gift")) return "storeCard";
        return "generic";
    }

    private static String resolveTransitType(String passType) {
        if (passType == null) return "PKTransitTypeGeneric";
        String l = passType.toLowerCase(Locale.ROOT);
        if (l.contains("flight") || l.contains("air")) return "PKTransitTypeAir";
        if (l.contains("train") || l.contains("rail")) return "PKTransitTypeTrain";
        if (l.contains("bus")) return "PKTransitTypeBus";
        if (l.contains("boat") || l.contains("ferry")) return "PKTransitTypeBoat";
        return "PKTransitTypeGeneric";
    }

    private static String toAppleBarcodeFormat(BarcodeSymbology sym) {
        if (sym == null) return null;
        switch (sym) {
            case QR: return "PKBarcodeFormatQR";
            case AZTEC: return "PKBarcodeFormatAztec";
            case PDF_417: return "PKBarcodeFormatPDF417";
            case CODE_128: return "PKBarcodeFormatCode128";
            default: return null;
        }
    }

    /**
     * Restricts declared messageEncoding strictly to Tutu's four allowed encodings
     * (UTF-8, ISO-8859-1, US-ASCII, UTF-16) and ensures the message actually encodes cleanly.
     */
    private static String resolveTutuBarcodeEncoding(String declared, String message) {
        try {
            Charset cs = declared == null || declared.trim().isEmpty()
                    ? StandardCharsets.UTF_8 : Charset.forName(declared.trim());
            if (!cs.equals(StandardCharsets.UTF_8) && !cs.equals(StandardCharsets.ISO_8859_1)
                    && !cs.equals(StandardCharsets.US_ASCII) && !cs.equals(StandardCharsets.UTF_16)) return null;
            return cs.newEncoder().canEncode(message) ? cs.name() : null;
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    /**
     * Validates PNG signature + IHDR chunk + Tutu pixel/side caps without invoking platform codecs.
     */
    static boolean isValidTutuPng(byte[] bytes) {
        if (bytes == null || bytes.length < 24 || bytes.length > MAX_ENTRY_BYTES) return false;
        // 8-byte PNG signature
        if ((bytes[0] & 0xFF) != 0x89 || bytes[1] != 'P' || bytes[2] != 'N' || bytes[3] != 'G'
                || bytes[4] != 0x0D || bytes[5] != 0x0A || bytes[6] != 0x1A || bytes[7] != 0x0A) {
            return false;
        }
        // IHDR length == 13 and chunk type == "IHDR"
        int ihdrLen = readIntBE(bytes, 8);
        if (ihdrLen != 13 || bytes[12] != 'I' || bytes[13] != 'H' || bytes[14] != 'D' || bytes[15] != 'R') {
            return false;
        }
        int width = readIntBE(bytes, 16);
        int height = readIntBE(bytes, 20);
        if (width <= 0 || height <= 0 || width > MAX_PNG_SIDE || height > MAX_PNG_SIDE) {
            return false;
        }
        return ((long) width * (long) height) <= MAX_PNG_PIXELS;
    }

    private static int readIntBE(byte[] b, int off) {
        return ((b[off] & 0xFF) << 24)
                | ((b[off + 1] & 0xFF) << 16)
                | ((b[off + 2] & 0xFF) << 8)
                | (b[off + 3] & 0xFF);
    }

    private static String toRgbString(int argb) {
        int r = (argb >> 16) & 0xFF;
        int g = (argb >> 8) & 0xFF;
        int b = argb & 0xFF;
        return "rgb(" + r + "," + g + "," + b + ")";
    }

    /**
     * Clamps text to maxChars UTF-16 code units while stripping unpaired surrogates so strict UTF-8
     * decoding in Tutu never fails.
     */
    static String clampText(String raw, int maxChars) {
        if (raw == null || raw.isEmpty() || maxChars <= 0) return "";
        StringBuilder sb = new StringBuilder(Math.min(raw.length(), maxChars));
        for (int i = 0; i < raw.length() && sb.length() < maxChars; i++) {
            char c = raw.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (i + 1 < raw.length() && Character.isLowSurrogate(raw.charAt(i + 1))
                        && sb.length() + 2 <= maxChars) {
                    sb.append(c).append(raw.charAt(i + 1));
                    i++;
                }
            } else if (!Character.isLowSurrogate(c)) {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String firstNonEmpty(String... values) {
        for (String v : values) {
            if (v != null && !v.trim().isEmpty()) return v.trim();
        }
        return null;
    }

    static String sanitizeFilenameBase(String raw) {
        if (raw == null) return "pass";
        String cleaned = raw.replaceAll("[^A-Za-z0-9._-]", "_").replaceAll("_+", "_");
        while (cleaned.startsWith(".") || cleaned.startsWith("_")) cleaned = cleaned.substring(1);
        while (cleaned.endsWith(".") || cleaned.endsWith("_")) cleaned = cleaned.substring(0, cleaned.length() - 1);
        if (cleaned.length() > 48) cleaned = cleaned.substring(0, 48);
        return cleaned.isEmpty() ? "pass" : cleaned;
    }

    private static String sha1Hex(byte[] data) throws IOException {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-1").digest(data);
            char[] out = new char[digest.length * 2];
            for (int i = 0; i < digest.length; i++) {
                int v = digest[i] & 0xFF;
                out[i * 2] = HEX[v >>> 4];
                out[i * 2 + 1] = HEX[v & 0x0F];
            }
            return new String(out);
        } catch (NoSuchAlgorithmException ex) {
            throw new IOException("SHA-1 unavailable", ex);
        }
    }

    private static long fixedDosTimestampMillis() {
        return LocalDateTime.of(1980, 1, 2, 12, 0)
                .atZone(ZoneId.systemDefault())
                .toInstant()
                .toEpochMilli();
    }
}
