package dev.alessioc42.passcatcher;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Safely parses Apple Wallet .pkpass, .pkpasses (multi-pass bundle), .order,
 * and PassAndroid .espass ZIP archives into PassModel(s).
 * Enforces strict Zip Slip protection and decompression size limits.
 */
public final class PkPassParser {
    private static final int MAX_ENTRIES = 128;
    private static final int MAX_BUNDLE_PASSES = PassModel.MAX_BUNDLE_PASSES;
    private static final int MAX_ENTRY_BYTES = 4 * 1024 * 1024;   // 4 MB per file
    private static final int MAX_TOTAL_BYTES = 20 * 1024 * 1024;  // 20 MB total

    private static final String[] PASS_STYLE_KEYS = {
            "eventTicket",
            "boardingPass",
            "coupon",
            "storeCard",
            "generic"
    };

    private static final String[] PASS_STYLE_LABELS = {
            "Event Ticket (.pkpass)",
            "Boarding Pass (.pkpass)",
            "Coupon (.pkpass)",
            "Store Card (.pkpass)",
            "Generic Pass (.pkpass)"
    };

    private static final String[] IMAGE_SLOTS = {"logo", "icon", "strip", "thumbnail", "background", "footer"};

    private PkPassParser() {}

    public static boolean looksLikeZip(byte[] data) {
        return data != null
                && data.length >= 4
                && data[0] == 'P'
                && data[1] == 'K'
                && (data[2] == 0x03 || data[2] == 0x05 || data[2] == 0x07)
                && (data[3] == 0x04 || data[3] == 0x06 || data[3] == 0x08);
    }

    public static PassModel parse(byte[] pkpassBytes, PassModel.SourceType sourceType,
                                  String sourceUrl, long nowMillis) throws IOException {
        if (!looksLikeZip(pkpassBytes)) {
            throw new PassExceptions.PassArchiveException("Data is not a valid .pkpass ZIP archive");
        }
        PassModel pass = parse(new ByteArrayInputStream(pkpassBytes), sourceType, sourceUrl, nowMillis);
        attachOriginalPkpassIfApple(pass, pkpassBytes);
        return pass;
    }

    /**
     * Parses a .pkpass, .espass, .order, or .pkpasses multi-pass bundle in a SINGLE ZIP pass
     * (no redundant double-decompression for ordinary single passes).
     */
    public static List<PassModel> parseAnyBundle(byte[] archiveBytes, PassModel.SourceType defaultSourceType,
                                                 String sourceUrl, long nowMillis) throws IOException {
        try {
            return parseBundle(archiveBytes, defaultSourceType, sourceUrl, nowMillis);
        } catch (PassExceptions.PassArchiveException e) {
            throw e;
        } catch (IOException | RuntimeException e) {
            throw new PassExceptions.PassArchiveException("Invalid archive", e);
        }
    }

    private static List<PassModel> parseBundle(byte[] archiveBytes, PassModel.SourceType defaultSourceType,
                                                String sourceUrl, long nowMillis) throws IOException {
        if (!looksLikeZip(archiveBytes)) {
            throw new PassExceptions.PassArchiveException("Data is not a valid pass ZIP archive");
        }
        Map<String, byte[]> files = new LinkedHashMap<>();
        List<PassModel.ArchiveEntryInfo> entries = new ArrayList<>();
        List<byte[]> nestedPkpasses = new ArrayList<>();
        Set<String> seenLower = new HashSet<>();
        long[] remaining = {MAX_TOTAL_BYTES};

        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(archiveBytes))) {
            ZipEntry entry;
            int count = 0;
            while ((entry = zis.getNextEntry()) != null) {
                count++;
                if (count > MAX_ENTRIES) {
                    throw new PassExceptions.PassArchiveException("Archive contains too many entries (max " + MAX_ENTRIES + ")");
                }
                String safeName = sanitizeEntryName(entry.getName());
                if (safeName == null) {
                    throw new PassExceptions.PassArchiveException("Unsafe ZIP entry name rejected");
                }
                if (entry.isDirectory()) {
                    remaining[0] -= drainBounded(zis, remaining[0]);
                    zis.closeEntry();
                    continue;
                }
                String lower = safeName.toLowerCase(Locale.ROOT);
                if (!seenLower.add(lower)) {
                    throw new PassExceptions.PassArchiveException("Duplicate or case-colliding ZIP entry rejected");
                }
                if (lower.endsWith(".pkpass")) {
                    if (nestedPkpasses.size() >= MAX_BUNDLE_PASSES) {
                        throw new PassExceptions.PassArchiveException("Bundle contains too many passes (max " + MAX_BUNDLE_PASSES + ")");
                    }
                    byte[] inner = readBounded(zis, MAX_ENTRY_BYTES, remaining[0]);
                    remaining[0] -= inner.length;
                    nestedPkpasses.add(inner);
                } else if (lower.equals("pass.json") || lower.equals("main.json")
                        || lower.equals("order.json") || lower.endsWith(".lproj/pass.strings") || isUsefulImage(lower)) {
                    byte[] data = readBounded(zis, MAX_ENTRY_BYTES, remaining[0]);
                    remaining[0] -= data.length;
                    entries.add(new PassModel.ArchiveEntryInfo(safeName, data.length));
                    files.put(safeName, data);
                } else {
                    long sz = drainBounded(zis, remaining[0]);
                    remaining[0] -= sz;
                    entries.add(new PassModel.ArchiveEntryInfo(safeName, sz));
                }
                zis.closeEntry();
            }
        }

        if (!nestedPkpasses.isEmpty()) {
            List<PassModel> results = new ArrayList<>(nestedPkpasses.size());
            long[] innerBudget = {MAX_TOTAL_BYTES};
            String bundleId = nestedPkpasses.size() > 1 ? java.util.UUID.randomUUID().toString() : null;
            for (int i = 0; i < nestedPkpasses.size(); i++) {
                byte[] inner = nestedPkpasses.get(i);
                nestedPkpasses.set(i, null); // release nested buffer promptly
                PassModel p = parseWithBudget(new ByteArrayInputStream(inner), defaultSourceType,
                        sourceUrl, nowMillis, innerBudget);
                attachOriginalPkpassIfApple(p, inner);
                if (bundleId != null) {
                    p.bundleId = bundleId;
                    p.bundleIndex = i;
                    p.bundleSize = nestedPkpasses.size();
                }
                results.add(p);
            }
            return results;
        }

        PassModel single = buildPassFromExtractedFiles(files, entries, defaultSourceType, sourceUrl, nowMillis);
        attachOriginalPkpassIfApple(single, archiveBytes);
        return java.util.Collections.singletonList(single);
    }

    private static void attachOriginalPkpassIfApple(PassModel pass, byte[] rawZip) {
        if (pass == null || rawZip == null || rawZip.length == 0) return;
        if (!pass.isOrderPass
                && pass.sourceType != PassModel.SourceType.LOCAL_ESPASS
                && pass.sourceType != PassModel.SourceType.APPLE_ORDER) {
            pass.payload.originalPkpassBytes = rawZip;
        }
    }

    public static PassModel parse(InputStream inputStream, PassModel.SourceType sourceType,
                                  String sourceUrl, long nowMillis) throws IOException {
        return parseWithBudget(inputStream, sourceType, sourceUrl, nowMillis, new long[]{MAX_TOTAL_BYTES});
    }

    private static PassModel parseWithBudget(InputStream inputStream, PassModel.SourceType sourceType,
                                             String sourceUrl, long nowMillis,
                                             long[] remainingBudget) throws IOException {
        Map<String, byte[]> files = new LinkedHashMap<>();
        List<PassModel.ArchiveEntryInfo> entries = new ArrayList<>();
        Set<String> seenLowerNames = new HashSet<>();
        int entryCount = 0;

        try (ZipInputStream zis = new ZipInputStream(inputStream)) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                entryCount++;
                if (entryCount > MAX_ENTRIES) {
                    throw new IOException("Archive contains too many entries (max " + MAX_ENTRIES + ")");
                }
                String safeName = sanitizeEntryName(entry.getName());
                if (safeName == null) {
                    throw new IOException("Unsafe ZIP entry name rejected");
                }
                if (entry.isDirectory()) {
                    remainingBudget[0] -= drainBounded(zis, remainingBudget[0]);
                    zis.closeEntry();
                    continue;
                }
                String lower = safeName.toLowerCase(Locale.ROOT);
                if (!seenLowerNames.add(lower)) {
                    throw new IOException("Duplicate or case-colliding ZIP entry rejected");
                }

                if (lower.equals("pass.json") || lower.equals("main.json")
                        || lower.equals("order.json") || lower.endsWith(".lproj/pass.strings") || isUsefulImage(lower)) {
                    byte[] data = readBounded(zis, MAX_ENTRY_BYTES, remainingBudget[0]);
                    remainingBudget[0] -= data.length;
                    entries.add(new PassModel.ArchiveEntryInfo(safeName, data.length));
                    files.put(safeName, data);
                } else {
                    long sz = drainBounded(zis, remainingBudget[0]);
                    remainingBudget[0] -= sz;
                    entries.add(new PassModel.ArchiveEntryInfo(safeName, sz));
                }
                zis.closeEntry();
            }
        }
        return buildPassFromExtractedFiles(files, entries, sourceType, sourceUrl, nowMillis);
    }

    private static PassModel buildPassFromExtractedFiles(Map<String, byte[]> files,
                                                         List<PassModel.ArchiveEntryInfo> entries,
                                                         PassModel.SourceType sourceType,
                                                         String sourceUrl, long nowMillis) throws IOException {
        PassModel pass = new PassModel();
        pass.interceptedAtMillis = nowMillis;
        pass.sourceType = sourceType;
        pass.sourceUrl = sourceUrl;
        pass.archiveEntries.addAll(entries);
        pass.signatureVerified = false;

        for (String slot : IMAGE_SLOTS) {
            byte[] img = pickBestImage(files, slot);
            if (img != null) {
                pass.payload.extractedImages.put(slot + ".png", img);
            }
        }

        byte[] passJsonBytes = findIgnoreCase(files, "pass.json");
        byte[] espassBytes = findIgnoreCase(files, "main.json");
        byte[] orderBytes = findIgnoreCase(files, "order.json");
        int manifestCount = (passJsonBytes != null ? 1 : 0)
                + (espassBytes != null ? 1 : 0)
                + (orderBytes != null ? 1 : 0);
        if (manifestCount > 1) {
            throw new IOException("Ambiguous archive containing multiple pass manifests");
        }
        if (passJsonBytes != null) {
            parseApplePassJson(pass, passJsonBytes);
            localizeAppleFields(pass, files);
            return pass;
        }
        if (espassBytes != null) {
            parseEspassJson(pass, espassBytes);
            return pass;
        }
        if (orderBytes != null) {
            parseAppleOrderJson(pass, orderBytes);
            return pass;
        }
        throw new PassExceptions.PassArchiveException("Archive does not contain pass.json, main.json, or order.json");
    }

    private static void localizeAppleFields(PassModel pass, Map<String, byte[]> files) {
        Locale locale = Locale.getDefault();
        byte[] bytes = null;
        for (String lang : new String[]{locale.toLanguageTag(), locale.getLanguage(), "Base", "en"}) {
            bytes = findIgnoreCase(files, lang + ".lproj/pass.strings");
            if (bytes != null) break;
        }
        if (bytes == null || bytes.length > 524288) return;
        String strings = new String(bytes, bytes.length >= 2 && ((bytes[0] == -1 && bytes[1] == -2)
                || (bytes[0] == -2 && bytes[1] == -1)) ? StandardCharsets.UTF_16 : StandardCharsets.UTF_8);
        Map<String, String> labels = new LinkedHashMap<>();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(
                "(?m)^\\s*(\"(?:[^\"\\\\]++|\\\\.)*+\")\\s*=\\s*(\"(?:[^\"\\\\]++|\\\\.)*+\")\\s*;")
                .matcher(strings.replace("\uFEFF", ""));
        while (m.find()) {
            try {
                String value = (String) MiniJson.parse(m.group(2));
                if (value.length() <= 65536) labels.put((String) MiniJson.parse(m.group(1)), value);
            } catch (IllegalArgumentException ignored) { /* Keep original field. */ }
        }
        pass.title = labels.getOrDefault(pass.title, pass.title);
        pass.safeTitle = labels.getOrDefault(pass.safeTitle, pass.safeTitle);
        pass.subtitle = labels.getOrDefault(pass.subtitle, pass.subtitle);
        pass.organization = labels.getOrDefault(pass.organization, pass.organization);
        int remaining = 1024 * 1024;
        for (int i = 0; i < pass.fields.size(); i++) {
            PassModel.PassField f = pass.fields.get(i);
            if ("Header".equals(f.section) || "Primary".equals(f.section) || "Secondary".equals(f.section)
                    || "Auxiliary".equals(f.section) || "Back Fields".equals(f.section)) {
                String label = labels.getOrDefault(f.label, f.label);
                String value = labels.getOrDefault(f.value, f.value);
                remaining -= (label == null ? 0 : label.length()) + (value == null ? 0 : value.length());
                if (remaining < 0) break; // Leave subsequent issuer fields untranslated.
                pass.fields.set(i, new PassModel.PassField(f.section, label, value));
            }
        }
    }

    private static void parseApplePassJson(PassModel pass, byte[] passJsonBytes) {
        String rawPassJson = new String(passJsonBytes, StandardCharsets.UTF_8);
        Map<String, Object> root = MiniJson.parseObject(rawPassJson);
        pass.payload.rawJson = rawPassJson;

        // Core metadata & lifecycle flags
        pass.organization = MiniJson.getString(root, "organizationName");
        String description = MiniJson.getString(root, "description");
        String logoText = MiniJson.getString(root, "logoText");

        pass.webServiceUrl = MiniJson.getString(root, "webServiceURL");
        pass.webServiceAuthToken = MiniJson.getString(root, "authenticationToken");
        pass.passTypeIdentifier = MiniJson.getString(root, "passTypeIdentifier");
        pass.serialNumber = MiniJson.getString(root, "serialNumber");
        pass.voided = Boolean.TRUE.equals(root.get("voided"));
        pass.expirationDate = MiniJson.getString(root, "expirationDate");

        Integer bg = PassModel.parseColor(MiniJson.getString(root, "backgroundColor"));
        Integer fg = PassModel.parseColor(MiniJson.getString(root, "foregroundColor"));
        Integer lbl = PassModel.parseColor(MiniJson.getString(root, "labelColor"));
        if (bg == null) bg = 0xFF1A1E2A;
        boolean dark = PassModel.isDarkColor(bg);
        pass.backgroundColor = bg;
        pass.foregroundColor = fg != null ? fg : (dark ? 0xFFF5F7FA : 0xFF111827);
        pass.labelColor = lbl != null ? lbl : (dark ? 0xFFA5B4FC : 0xFF4B5563);

        // Preserve ALL barcode candidates (iOS 9+ "barcodes" array + legacy "barcode")
        List<Object> barcodes = MiniJson.getArray(root, "barcodes");
        if (barcodes != null) {
            for (Object item : barcodes) {
                addBarcodeCandidate(pass, MiniJson.asObject(item));
            }
        }
        Map<String, Object> legacyBarcode = MiniJson.getObject(root, "barcode");
        if (legacyBarcode != null && pass.barcodeCandidates.isEmpty()) {
            addBarcodeCandidate(pass, legacyBarcode);
        }
        // Populate primary convenience fields with first supported candidate
        BarcodeSymbology.Candidate preferred = pickPreferredCandidate(pass.barcodeCandidates);
        if (preferred != null) {
            pass.barcodeValue = preferred.value;
            pass.barcodeFormat = preferred.rawFormat;
            pass.barcodeAltText = preferred.altText;
            pass.barcodeEncoding = preferred.encoding;
        }

        // Pass style dictionary
        Map<String, Object> styleDict = null;
        String styleLabel = "Apple Wallet Pass (.pkpass)";
        for (int i = 0; i < PASS_STYLE_KEYS.length; i++) {
            Map<String, Object> candidate = MiniJson.getObject(root, PASS_STYLE_KEYS[i]);
            if (candidate != null) {
                styleDict = candidate;
                styleLabel = PASS_STYLE_LABELS[i];
                break;
            }
        }
        pass.passType = styleLabel;

        if (styleDict != null) {
            addPassFields(pass, "Header", MiniJson.getArray(styleDict, "headerFields"));
            addPassFields(pass, "Primary", MiniJson.getArray(styleDict, "primaryFields"));
            addPassFields(pass, "Secondary", MiniJson.getArray(styleDict, "secondaryFields"));
            addPassFields(pass, "Auxiliary", MiniJson.getArray(styleDict, "auxiliaryFields"));
            addPassFields(pass, "Back Fields", MiniJson.getArray(styleDict, "backFields"));
        }

        // Apple Semantic Tags (iOS 12–26 structured metadata)
        Map<String, Object> semantics = MiniJson.getObject(root, "semantics");
        if (semantics != null) {
            addIfPresent(pass, "Semantics", "Event", MiniJson.getString(semantics, "eventName"));
            addIfPresent(pass, "Semantics", "Venue", MiniJson.getString(semantics, "venueName"));
            addIfPresent(pass, "Semantics", "Start", MiniJson.getString(semantics, "eventStartDate"));
            addIfPresent(pass, "Semantics", "Flight", MiniJson.getString(semantics, "flightNumber"));
            addIfPresent(pass, "Semantics", "Gate", MiniJson.getString(semantics, "departureGate"));
            addIfPresent(pass, "Semantics", "Boarding", MiniJson.getString(semantics, "boardingTime"));
            addIfPresent(pass, "Semantics", "Departure", MiniJson.getString(semantics, "departureAirportCode"));
            addIfPresent(pass, "Semantics", "Arrival", MiniJson.getString(semantics, "destinationAirportCode"));
        }

        // NFC metadata (Apple VAS — readable, cannot emulate tap without Apple entitlement)
        Map<String, Object> nfc = MiniJson.getObject(root, "nfc");
        if (nfc != null) {
            addIfPresent(pass, "NFC (Apple VAS)", "Message", MiniJson.getString(nfc, "message"));
            addIfPresent(pass, "NFC (Apple VAS)", "Note", "Apple VAS NFC requires Apple entitlement & MFi readers");
        }

        // Useful top-level metadata
        addIfPresent(pass, "Metadata", "Serial Number", pass.serialNumber);
        addIfPresent(pass, "Metadata", "Relevant Date", MiniJson.getString(root, "relevantDate"));
        addIfPresent(pass, "Metadata", "Expiration Date", MiniJson.getString(root, "expirationDate"));
        addIfPresent(pass, "Metadata", "Barcode Encoding", pass.barcodeEncoding);
        addIfPresent(pass, "Metadata", "Web Service URL", pass.webServiceUrl == null ? null : PassModel.redactUrl(pass.webServiceUrl));
        addIfPresent(pass, "Metadata", "Pass Type ID", pass.passTypeIdentifier);

        // Derive title / subtitle
        String firstPrimary = findFirstFieldValue(pass, "Primary");
        if (description != null && !description.isEmpty()) {
            pass.title = description;
        } else if (firstPrimary != null && !firstPrimary.isEmpty()) {
            pass.title = firstPrimary;
        } else if (logoText != null && !logoText.isEmpty()) {
            pass.title = logoText;
        } else {
            pass.title = styleLabel;
        }

        pass.safeTitle = description != null && !description.isEmpty() ? description : logoText;
        if (logoText != null && !logoText.isEmpty() && !logoText.equals(pass.title)) {
            pass.subtitle = logoText;
        } else if (firstPrimary != null && !firstPrimary.equals(pass.title)) {
            pass.subtitle = firstPrimary;
        }

        // Locations
        List<Object> locations = MiniJson.getArray(root, "locations");
        if (locations != null) {
            for (Object item : locations) {
                if (pass.fields.size() >= PassModel.MAX_PERSISTED_FIELDS) break;
                Map<String, Object> loc = MiniJson.asObject(item);
                if (loc != null) {
                    String lat = MiniJson.asString(loc.get("latitude"));
                    String lon = MiniJson.asString(loc.get("longitude"));
                    String relevant = MiniJson.getString(loc, "relevantText");
                    if (lat != null && lon != null) {
                        String val = lat + ", " + lon + (relevant != null ? " (" + relevant + ")" : "");
                        pass.fields.add(new PassModel.PassField("Location", "Coordinates", val));
                    }
                }
            }
        }
        pass.capPersistedCollections();
    }

    private static void parseEspassJson(PassModel pass, byte[] espassBytes) {
        String raw = new String(espassBytes, StandardCharsets.UTF_8);
        Map<String, Object> root = MiniJson.parseObject(raw);
        pass.payload.rawJson = raw;
        pass.sourceType = PassModel.SourceType.LOCAL_ESPASS;
        pass.passType = "PassAndroid (.espass)";

        pass.organization = MiniJson.getString(root, "creator");
        pass.title = MiniJson.getString(root, "description");
        pass.safeTitle = pass.title;
        if (pass.title == null || pass.title.isEmpty()) pass.title = "PassAndroid Pass";

        Integer bg = PassModel.parseColor(MiniJson.getString(root, "accentColor"));
        if (bg == null) bg = 0xFF1F2937;
        pass.backgroundColor = bg;
        boolean dark = PassModel.isDarkColor(bg);
        pass.foregroundColor = dark ? 0xFFF5F7FA : 0xFF111827;
        pass.labelColor = dark ? 0xFFA5B4FC : 0xFF4B5563;

        Map<String, Object> barcode = MiniJson.getObject(root, "barCode");
        if (barcode != null) {
            String msg = MiniJson.getString(barcode, "message");
            String fmt = MiniJson.getString(barcode, "format");
            String alt = MiniJson.getString(barcode, "alternativeText");
            if (msg != null && !msg.isEmpty()) {
                pass.barcodeValue = msg;
                pass.barcodeFormat = fmt;
                pass.barcodeAltText = alt;
                pass.barcodeCandidates.add(new BarcodeSymbology.Candidate(
                        BarcodeSymbology.fromFormatString(fmt), fmt, msg, null, alt));
            }
        }
        List<Object> fields = MiniJson.getArray(root, "fields");
        if (fields != null) {
            for (Object item : fields) {
                Map<String, Object> f = MiniJson.asObject(item);
                if (f != null) {
                    addIfPresent(pass, "Details", MiniJson.getString(f, "label"), MiniJson.getString(f, "value"));
                }
            }
        }
    }

    private static void parseAppleOrderJson(PassModel pass, byte[] orderBytes) {
        String raw = new String(orderBytes, StandardCharsets.UTF_8);
        Map<String, Object> root = MiniJson.parseObject(raw);
        pass.payload.rawJson = raw;
        pass.sourceType = PassModel.SourceType.APPLE_ORDER;
        pass.isOrderPass = true;
        pass.passType = "Apple Order (.order)";

        pass.webServiceUrl = MiniJson.getString(root, "webServiceURL");
        pass.webServiceAuthToken = MiniJson.getString(root, "authenticationToken");
        pass.passTypeIdentifier = MiniJson.getString(root, "orderTypeIdentifier");
        pass.serialNumber = MiniJson.getString(root, "orderIdentifier");

        Map<String, Object> merchant = MiniJson.getObject(root, "merchant");
        if (merchant != null) {
            pass.organization = MiniJson.getString(merchant, "displayName");
        }
        String orderNum = MiniJson.getString(root, "orderNumber");
        pass.title = orderNum != null ? "Order " + orderNum : "Apple Order";
        pass.subtitle = MiniJson.getString(root, "statusDescription");
        pass.backgroundColor = 0xFF1F2937;
        pass.foregroundColor = 0xFFF5F7FA;
        pass.labelColor = 0xFFA5B4FC;

        addIfPresent(pass, "Order", "Order Number", orderNum);
        String orderStatus = MiniJson.getString(root, "status");
        pass.lifecycleState = orderStatus;
        addIfPresent(pass, "Order", "Status", orderStatus);
        addIfPresent(pass, "Order", "Status Detail", pass.subtitle);
        addIfPresent(pass, "Order", "Order ID", pass.serialNumber);
        addIfPresent(pass, "Order", "Created At", MiniJson.getString(root, "createdAt"));
        addIfPresent(pass, "Order", "Updated At", MiniJson.getString(root, "updatedAt"));
        addIfPresent(pass, "Metadata", "Web Service URL", pass.webServiceUrl == null ? null : PassModel.redactUrl(pass.webServiceUrl));
        addIfPresent(pass, "Metadata", "Order Type ID", pass.passTypeIdentifier);
    }

    /**
     * Rejects path traversal, absolute paths, backslashes, control chars, or bidi override chars.
     */
    static String sanitizeEntryName(String name) {
        if (name == null || name.isEmpty()) return null;
        if (name.indexOf('\\') >= 0 || name.startsWith("/")) return null;
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c < 0x20 || c == 0x7F || c == '\u202A' || c == '\u202B' || c == '\u202C'
                    || c == '\u202D' || c == '\u202E' || c == '\u2066' || c == '\u2067'
                    || c == '\u2068' || c == '\u2069') {
                return null;
            }
        }
        String[] parts = name.split("/", -1);
        for (String part : parts) {
            if (part.equals("..") || part.equals(".")) {
                return null;
            }
        }
        return name;
    }

    private static long drainBounded(InputStream in, long maxRemaining) throws IOException {
        if (maxRemaining < 0) {
            throw new IOException("Archive exceeds maximum uncompressed size (" + MAX_TOTAL_BYTES + " bytes)");
        }
        byte[] buf = new byte[8192];
        int n;
        long read = 0;
        while ((n = in.read(buf)) != -1) {
            read += n;
            if (read > maxRemaining) {
                throw new IOException("Archive exceeds maximum uncompressed size (" + MAX_TOTAL_BYTES + " bytes)");
            }
        }
        return read;
    }

    private static byte[] readBounded(InputStream in, int maxEntryBytes, long maxRemainingTotal) throws IOException {
        long limit = Math.min(maxEntryBytes, maxRemainingTotal);
        if (limit < 0) {
            throw new IOException("Archive exceeds maximum uncompressed size (" + MAX_TOTAL_BYTES + " bytes)");
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        long read = 0;
        while ((n = in.read(buf)) != -1) {
            read += n;
            if (read > limit) {
                throw new IOException("Archive entry exceeds safe size limit");
            }
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private static boolean isUsefulImage(String lowerName) {
        String filePart = lowerName;
        int slash = lowerName.lastIndexOf('/');
        if (slash >= 0) {
            String dir = lowerName.substring(0, slash);
            // Allow root images or single-level *.lproj localized assets
            if (dir.contains("/") || !dir.endsWith(".lproj")) {
                return false;
            }
            filePart = lowerName.substring(slash + 1);
        }
        for (String slot : IMAGE_SLOTS) {
            if (filePart.equals(slot + ".png")
                    || filePart.equals(slot + "@2x.png")
                    || filePart.equals(slot + "@3x.png")) {
                return true;
            }
        }
        return false;
    }

    private static byte[] pickBestImage(Map<String, byte[]> files, String slot) {
        String[] candidates = {slot + "@3x.png", slot + "@2x.png", slot + ".png"};
        // First prefer root-level assets
        for (String c : candidates) {
            byte[] found = findIgnoreCase(files, c);
            if (found != null) return found;
        }
        // Fallback to localized *.lproj/<candidate>
        for (String c : candidates) {
            String suffix = "/" + c;
            for (Map.Entry<String, byte[]> e : files.entrySet()) {
                String lower = e.getKey().toLowerCase(Locale.ROOT);
                if (lower.endsWith(suffix)) {
                    return e.getValue();
                }
            }
        }
        return null;
    }

    private static byte[] findIgnoreCase(Map<String, byte[]> files, String target) {
        for (Map.Entry<String, byte[]> e : files.entrySet()) {
            if (e.getKey().equalsIgnoreCase(target)) {
                return e.getValue();
            }
        }
        return null;
    }

    private static void addPassFields(PassModel pass, String section, List<Object> arr) {
        if (arr == null) return;
        for (Object item : arr) {
            Map<String, Object> f = MiniJson.asObject(item);
            if (f == null) continue;
            String label = MiniJson.getString(f, "label");
            if (label == null || label.isEmpty()) {
                label = MiniJson.getString(f, "key");
            }
            String value = MiniJson.asString(f.get("value"));
            if (value == null || value.isEmpty()) {
                String attr = MiniJson.asString(f.get("attributedValue"));
                if (attr != null && !attr.isEmpty()) {
                    // Strip simple HTML anchor tags seen in real-world .pkpass backFields
                    value = stripSimpleTags(attr).trim();
                }
            }
            if (value != null && !value.isEmpty()) {
                String dateStyle = MiniJson.getString(f, "dateStyle");
                String timeStyle = MiniJson.getString(f, "timeStyle");
                if (dateStyle != null && !"PKDateStyleNone".equals(dateStyle)
                        && (timeStyle == null || "PKDateStyleNone".equals(timeStyle))) {
                    try {
                        value = java.time.OffsetDateTime.parse(value).toLocalDate().toString();
                    } catch (java.time.DateTimeException ignored) { /* Already date-only or issuer text. */ }
                }
                pass.fields.add(new PassModel.PassField(section, label == null ? "" : label, value));
            }
        }
    }

    private static String stripSimpleTags(String s) {
        StringBuilder out = new StringBuilder(s.length());
        boolean inTag = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '<') {
                inTag = true;
            } else if (c == '>') {
                inTag = false;
            } else if (!inTag) {
                out.append(c);
            }
        }
        return out.toString();
    }

    private static void addIfPresent(PassModel pass, String section, String label, String value) {
        if (value != null && !value.isEmpty()) {
            pass.fields.add(new PassModel.PassField(section, label, value));
        }
    }

    private static void addBarcodeCandidate(PassModel pass, Map<String, Object> obj) {
        if (obj == null) return;
        String msg = MiniJson.getString(obj, "message");
        if (msg == null || msg.isEmpty()) return;
        String fmt = MiniJson.getString(obj, "format");
        String alt = MiniJson.getString(obj, "altText");
        String enc = MiniJson.getString(obj, "messageEncoding");
        pass.barcodeCandidates.add(new BarcodeSymbology.Candidate(
                BarcodeSymbology.fromFormatString(fmt), fmt, msg, enc, alt));
    }

    private static BarcodeSymbology.Candidate pickPreferredCandidate(List<BarcodeSymbology.Candidate> list) {
        if (list == null || list.isEmpty()) return null;
        BarcodeSymbology.Candidate first = PassModel.firstRenderable(list);
        if (first != null) return first;
        return list.get(0);
    }

    private static String findFirstFieldValue(PassModel pass, String section) {
        for (PassModel.PassField f : pass.fields) {
            if (section.equals(f.section) && !f.value.isEmpty()) {
                return f.value;
            }
        }
        return null;
    }
}
