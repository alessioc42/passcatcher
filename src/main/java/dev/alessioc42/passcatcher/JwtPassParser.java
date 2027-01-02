package dev.alessioc42.passcatcher;

import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Parses Google Wallet "save to wallet" JWT payloads (including multi-object payloads
 * and multi-parameter rotatingBarcode TOTP) and extracts read-only outer metadata
 * from Samsung Wallet / Huawei Wallet encrypted links.
 */
public final class JwtPassParser {
    public static final int MAX_GOOGLE_OBJECTS = PassModel.MAX_BUNDLE_PASSES;

    private static final String[] OBJECT_KEYS = {
            "eventTicketObjects",
            "flightObjects",
            "loyaltyObjects",
            "offerObjects",
            "transitObjects",
            "giftCardObjects",
            "genericObjects"
    };

    private static final String[] OBJECT_LABELS = {
            "Google Event Ticket",
            "Google Boarding Pass",
            "Google Loyalty Card",
            "Google Offer",
            "Google Transit Pass",
            "Google Gift Card",
            "Google Generic Pass"
    };

    private JwtPassParser() {}

    public static PassModel parseJwt(String jwt, String sourceUrl, long nowMillis) {
        return parseJwtAll(jwt, sourceUrl, nowMillis).get(0);
    }

    /**
     * Parses ALL supported pass objects embedded in a Google Wallet JWT payload.
     */
    public static List<PassModel> parseJwtAll(String jwt, String sourceUrl, long nowMillis) {
        WalletUrlParser.DecodedJwt decoded = WalletUrlParser.decodeJwt(jwt);
        Map<String, Object> headerObj = safeParseObject(decoded.headerJson);
        Map<String, Object> root = MiniJson.parseObject(decoded.payloadJson);
        String prettyHeader = headerObj != null ? MiniJson.prettyPrint(headerObj) : decoded.headerJson;

        Map<String, Object> payload = MiniJson.getObject(root, "payload");
        if (payload == null) {
            throw new IllegalArgumentException("Missing wallet payload");
        }

        // First count & collect raw objects with a strict cap (consistent with .pkpasses limit)
        List<Map<String, Object>> rawObjects = new ArrayList<>();
        List<String> rawLabels = new ArrayList<>();
        List<String> rawKeys = new ArrayList<>();
        for (int i = 0; i < OBJECT_KEYS.length; i++) {
            List<Object> arr = MiniJson.getArray(payload, OBJECT_KEYS[i]);
            if (arr == null) continue;
            for (Object item : arr) {
                Map<String, Object> obj = MiniJson.asObject(item);
                if (obj == null) continue;
                if (rawObjects.size() >= MAX_GOOGLE_OBJECTS) {
                    throw new PassExceptions.PassValidationException(
                            PassImportService.PassError.JWT_TOO_MANY_OBJECTS,
                            String.valueOf(MAX_GOOGLE_OBJECTS),
                            "Google Wallet JWT exceeds maximum object limit (" + MAX_GOOGLE_OBJECTS + ")");
                }
                rawObjects.add(obj);
                rawLabels.add(OBJECT_LABELS[i]);
                rawKeys.add(OBJECT_KEYS[i]);
            }
        }

        if (rawObjects.isEmpty()) {
            throw new IllegalArgumentException("No supported wallet objects");
        }

        boolean isMulti = rawObjects.size() > 1;
        String bundleId = isMulti ? UUID.randomUUID().toString() : null;
        String perPassSourceUrl = isMulti ? PassModel.redactUrl(sourceUrl) : sourceUrl;

        List<PassModel> results = new ArrayList<>(rawObjects.size());
        for (int idx = 0; idx < rawObjects.size(); idx++) {
            Map<String, Object> obj = rawObjects.get(idx);
            String perPassRawJson;
            if (isMulti) {
                // Avoid quadratic O(N^2) storage: persist each ticket's own JSON object + lightweight JWT envelope
                Map<String, Object> envelope = new LinkedHashMap<>();
                if (root.containsKey("iss")) envelope.put("iss", root.get("iss"));
                if (root.containsKey("aud")) envelope.put("aud", root.get("aud"));
                if (root.containsKey("typ")) envelope.put("typ", root.get("typ"));
                if (root.containsKey("iat")) envelope.put("iat", root.get("iat"));
                envelope.put("bundleId", bundleId);
                envelope.put("bundleIndex", idx);
                envelope.put("bundleSize", rawObjects.size());
                envelope.put("objectType", rawKeys.get(idx));
                envelope.put("object", obj);
                perPassRawJson = MiniJson.prettyPrint(envelope);
            } else {
                perPassRawJson = decoded.payloadJson;
            }
            PassModel p = buildBaseJwtPass(root, headerObj, decoded, prettyHeader,
                    perPassRawJson, perPassSourceUrl, nowMillis);
            Map<String, Object> merged = new LinkedHashMap<>();
            String classId = MiniJson.getString(obj, "classId");
            List<Object> classes = MiniJson.getArray(payload, rawKeys.get(idx).replace("Objects", "Classes"));
            if (classId != null && classes != null) {
                for (Object entry : classes) {
                    Map<String, Object> cls = MiniJson.asObject(entry);
                    if (cls != null && classId.equals(MiniJson.getString(cls, "id"))) {
                        merged.putAll(cls);
                        merged.remove("id");
                        break;
                    }
                }
            }
            merged.putAll(obj);
            populateGooglePassObject(p, merged, rawLabels.get(idx), nowMillis);
            if (isMulti) {
                p.bundleId = bundleId;
                p.bundleIndex = idx;
                p.bundleSize = rawObjects.size();
                p.bundleSourceRef = bundleId;
                if (idx == 0) {
                    // Store original full source URL / JWT once per bundle in PassStore.saveBatch()
                    p.payload.sharedBundleSource = sourceUrl;
                }
            }
            results.add(p);
        }
        return results;
    }

    private static PassModel buildBaseJwtPass(Map<String, Object> root, Map<String, Object> headerObj,
                                              WalletUrlParser.DecodedJwt decoded,
                                              String prettyHeader, String prettyRoot,
                                              String sourceUrl, long nowMillis) {
        PassModel pass = new PassModel();
        pass.interceptedAtMillis = nowMillis;
        pass.sourceType = PassModel.SourceType.GOOGLE_WALLET_JWT;
        pass.sourceUrl = sourceUrl;
        pass.jwtHeaderJson = prettyHeader;
        pass.payload.rawJson = prettyRoot;
        pass.signatureVerified = false;

        String issuer = MiniJson.getString(root, "iss");
        if (issuer != null && !issuer.isEmpty()) {
            pass.organization = issuer;
        }
        Long iat = MiniJson.asLong(root.get("iat"));
        if (iat != null) {
            pass.fields.add(new PassModel.PassField("JWT", "Issued At (epoch)", String.valueOf(iat)));
        }
        String typ = MiniJson.getString(root, "typ");
        if (typ != null) {
            pass.fields.add(new PassModel.PassField("JWT", "Type", typ));
        }
        if (headerObj != null) {
            String alg = MiniJson.getString(headerObj, "alg");
            if (alg != null) {
                pass.fields.add(new PassModel.PassField("JWT", "Algorithm", alg));
            }
        }
        pass.fields.add(new PassModel.PassField("JWT", "Signature Present",
                decoded.hasSignature ? "Yes (not cryptographically verified)" : "No"));
        return pass;
    }

    private static void populateGooglePassObject(PassModel pass, Map<String, Object> passObj,
                                                 String detectedLabel, long nowMillis) {
        pass.passType = detectedLabel;

        Integer bg = PassModel.parseColor(MiniJson.getString(passObj, "hexBackgroundColor"));
        if (bg == null) bg = 0xFF1A1E2A;
        pass.backgroundColor = bg;
        boolean dark = PassModel.isDarkColor(bg);
        pass.foregroundColor = dark ? 0xFFF5F7FA : 0xFF111827;
        pass.labelColor = dark ? 0xFFA5B4FC : 0xFF4B5563;

        // Static barcode (preserving explicit renderEncoding per Google Wallet contract)
        Map<String, Object> barcode = MiniJson.getObject(passObj, "barcode");
        if (barcode != null) {
            pass.showCodeText = extractLocalized(MiniJson.getObject(barcode, "showCodeText"));
            String val = MiniJson.getString(barcode, "value");
            String fmt = MiniJson.getString(barcode, "type");
            String alt = MiniJson.getString(barcode, "alternateText");
            String rawEnc = MiniJson.getString(barcode, "renderEncoding");
            String enc = null;
            if (rawEnc != null && !rawEnc.trim().isEmpty()) {
                try {
                    enc = BarcodeSymbology.normalizeRenderEncoding(rawEnc);
                } catch (IllegalArgumentException ignored) {
                    // Preserve raw unsupported encoding so BarcodeSymbology.resolveAndEncode rejects explicitly
                    enc = rawEnc.trim();
                }
            }
            if (val != null && !val.isEmpty()) {
                pass.barcodeValue = val;
                pass.barcodeFormat = fmt;
                pass.barcodeAltText = alt;
                pass.barcodeEncoding = enc;
                pass.barcodeCandidates.add(new BarcodeSymbology.Candidate(
                        BarcodeSymbology.fromFormatString(fmt), fmt, val, enc, alt));
            }
        }

        // Rotating TOTP barcode (validated spec supporting all indexed parameters[0..N-1] + renderEncoding)
        Map<String, Object> rotating = MiniJson.getObject(passObj, "rotatingBarcode");
        if (rotating != null) {
            String prompt = extractLocalized(MiniJson.getObject(rotating, "showCodeText"));
            if (prompt != null) pass.showCodeText = prompt;
            if (MiniJson.getObject(rotating, "totpDetails") == null
                    && MiniJson.getObject(rotating, "initialRotatingBarcodeValues") != null) {
                pass.rotatingError = "Unsupported rotatingBarcode variant: initialRotatingBarcodeValues (pre-generated transit values)";
                pass.fields.add(new PassModel.PassField("Barcode", "Rotating Error", pass.rotatingError));
            } else {
                try {
                    RotatingBarcodeSpec spec = RotatingBarcodeSpec.parseFromGoogleJson(rotating);
                    String evaluated = spec.evaluate(nowMillis);
                    pass.rotatingSpec = spec;
                    pass.barcodeValue = evaluated;
                    if (spec.rawFormat != null && !spec.rawFormat.isEmpty()) pass.barcodeFormat = spec.rawFormat;
                    if (spec.altText != null && !spec.altText.isEmpty()) pass.barcodeAltText = spec.altText;
                    if (spec.renderEncoding != null) pass.barcodeEncoding = spec.renderEncoding;
                    pass.fields.add(new PassModel.PassField("Barcode", "Type",
                            "Rotating TOTP (" + spec.algorithm + ", " + spec.parameters.size() + " key(s))"));
                } catch (Exception ex) {
                    pass.rotatingError = ex.getMessage();
                    pass.fields.add(new PassModel.PassField("Barcode", "Rotating Error",
                            ex.getMessage() == null ? "Unsupported rotatingBarcode configuration" : ex.getMessage()));
                }
            }
        }

        String eventName = extractLocalized(MiniJson.getObject(passObj, "eventName"));
        String cardTitle = extractLocalized(MiniJson.getObject(passObj, "cardTitle"));
        String header = extractLocalized(MiniJson.getObject(passObj, "header"));
        String issuerName = MiniJson.getString(passObj, "issuerName");
        String programName = MiniJson.getString(passObj, "programName");

        if (issuerName != null && !issuerName.isEmpty()) {
            pass.organization = issuerName;
        }
        if (eventName != null) pass.title = eventName;
        else if (cardTitle != null) pass.title = cardTitle;
        else if (header != null) pass.title = header;
        else if (programName != null) pass.title = programName;
        pass.safeTitle = pass.title;

        for (String key : new String[]{"passengerName", "boardingAndSeatingInfo", "flightHeader", "origin", "destination",
                "localScheduledDepartureDateTime", "ticketNumber", "ticketHolderName", "accountId", "accountName",
                "loyaltyPoints", "cardNumber", "pin", "venue", "balance", "merchantName", "provider", "title", "tripType", "ticketLeg",
                "ticketLegs", "passengerNames", "redemptionChannel", "subheader"}) {
            Object value = passObj.get(key);
            if (value == null) continue;
            String display = formatGoogleFieldValue(key, value);
            if (display == null || display.isEmpty()) continue;
            if (display.length() > 4096) display = display.substring(0, 4096) + "…";
            pass.fields.add(new PassModel.PassField("Details", humanizeCamelKey(key), display));
        }

        // Seat Info
        Map<String, Object> seatInfo = MiniJson.getObject(passObj, "seatInfo");
        if (seatInfo != null) {
            String section = extractLocalized(MiniJson.getObject(seatInfo, "section"));
            String seat = extractLocalized(MiniJson.getObject(seatInfo, "seat"));
            String row = extractLocalized(MiniJson.getObject(seatInfo, "row"));
            String gate = extractLocalized(MiniJson.getObject(seatInfo, "gate"));
            if (section != null) {
                pass.fields.add(new PassModel.PassField("Primary", "Section", section));
                if (pass.title == null) pass.title = section;
            }
            if (seat != null) {
                pass.fields.add(new PassModel.PassField("Primary", "Seat", seat));
                if (pass.subtitle == null) pass.subtitle = "Seat " + seat;
            }
            if (row != null) pass.fields.add(new PassModel.PassField("Secondary", "Row", row));
            if (gate != null) pass.fields.add(new PassModel.PassField("Secondary", "Gate", gate));
        }

        // Reservation Info
        Map<String, Object> resInfo = MiniJson.getObject(passObj, "reservationInfo");
        if (resInfo != null) {
            String conf = MiniJson.getString(resInfo, "confirmationCode");
            if (conf != null) {
                pass.fields.add(new PassModel.PassField("Secondary", "Confirmation Code", conf));
                if (pass.title == null) pass.title = "Ticket " + conf;
            }
        }

        // Valid Time Interval
        Map<String, Object> valid = MiniJson.getObject(passObj, "validTimeInterval");
        if (valid != null) {
            String start = extractDate(MiniJson.getObject(valid, "start"));
            String end = extractDate(MiniJson.getObject(valid, "end"));
            if (start != null) pass.fields.add(new PassModel.PassField("Secondary", "Valid From", start));
            if (end != null) {
                pass.expirationDate = end;
                pass.fields.add(new PassModel.PassField("Secondary", "Valid Until", end));
            }
        }

        String state = MiniJson.getString(passObj, "state");
        if (state != null) {
            pass.lifecycleState = state;
            pass.fields.add(new PassModel.PassField("Details", "State", state));
        }
        String objId = MiniJson.getString(passObj, "id");
        if (objId != null && !objId.isEmpty()) {
            pass.googleObjectId = objId;
            pass.fields.add(new PassModel.PassField("Details", "Object ID", objId));
        }
        String classId = MiniJson.getString(passObj, "classId");
        if (classId != null) pass.fields.add(new PassModel.PassField("Details", "Class ID", classId));

        List<Object> locations = MiniJson.getArray(passObj, "merchantLocations");
        if (locations != null) {
            for (Object item : locations) {
                Map<String, Object> loc = MiniJson.asObject(item);
                if (loc != null) {
                    String lat = MiniJson.asString(loc.get("latitude"));
                    String lon = MiniJson.asString(loc.get("longitude"));
                    if (lat != null && lon != null) {
                        pass.fields.add(new PassModel.PassField("Location", "Coordinates", lat + ", " + lon));
                    }
                }
            }
        }

        List<Object> textModules = MiniJson.getArray(passObj, "textModulesData");
        if (textModules != null) {
            for (Object item : textModules) {
                Map<String, Object> mod = MiniJson.asObject(item);
                if (mod != null) {
                    String h = MiniJson.getString(mod, "header");
                    String b = MiniJson.getString(mod, "body");
                    if (b != null && !b.isEmpty()) {
                        pass.fields.add(new PassModel.PassField("Details", h == null ? "Info" : h, b));
                    }
                }
            }
        }

        Map<String, Object> hero = MiniJson.getObject(passObj, "heroImage");
        if (hero != null) {
            Map<String, Object> sourceUri = MiniJson.getObject(hero, "sourceUri");
            if (sourceUri != null) {
                String uri = MiniJson.getString(sourceUri, "uri");
                if (uri != null && !uri.isEmpty()) {
                    pass.heroImageUrl = uri;
                    pass.fields.add(new PassModel.PassField("Media", "Hero Image URL", PassModel.redactUrl(uri)));
                }
            }
        }

        if (pass.title == null || pass.title.isEmpty()) {
            pass.title = (pass.barcodeAltText != null && !pass.barcodeAltText.isEmpty())
                    ? pass.barcodeAltText : detectedLabel;
        }
        pass.capPersistedCollections();
    }

    private static String humanizeCamelKey(String key) {
        if (key == null || key.isEmpty()) return "";
        String spaced = key.replaceAll("([A-Z])", " $1").trim();
        return Character.toUpperCase(spaced.charAt(0)) + spaced.substring(1);
    }

    private static String formatGoogleFieldValue(String key, Object value) {
        Map<String, Object> obj = MiniJson.asObject(value);
        if (obj == null) {
            return value instanceof String ? (String) value : MiniJson.stringify(value);
        }
        String localized = extractLocalized(obj);
        if (localized != null) return localized;

        if ("origin".equals(key) || "destination".equals(key)) {
            String iata = MiniJson.getString(obj, "airportIataCode");
            if (iata != null && !iata.isEmpty()) return iata;
            String station = extractLocalized(MiniJson.getObject(obj, "stationName"));
            if (station != null) return station;
            String name = extractLocalized(MiniJson.getObject(obj, "name"));
            if (name != null) return name;
        } else if ("venue".equals(key)) {
            String name = extractLocalized(MiniJson.getObject(obj, "name"));
            if (name != null) return name;
        } else if ("loyaltyPoints".equals(key)) {
            Map<String, Object> bal = MiniJson.getObject(obj, "balance");
            if (bal != null) {
                String v = firstNonNull(MiniJson.getString(bal, "string"),
                        MiniJson.asString(bal.get("int")),
                        MiniJson.asString(bal.get("double")));
                if (v != null) {
                    String lbl = MiniJson.getString(obj, "label");
                    return (lbl != null && !lbl.isEmpty()) ? (v + " " + lbl) : v;
                }
            }
        } else if ("balance".equals(key)) {
            String code = MiniJson.getString(obj, "currencyCode");
            Long micros = MiniJson.asLong(obj.get("micros"));
            if (code != null && micros != null) {
                java.math.BigDecimal amount = java.math.BigDecimal.valueOf(micros, 6).stripTrailingZeros();
                return amount.toPlainString() + " " + code;
            }
        } else if ("flightHeader".equals(key)) {
            Map<String, Object> carrier = MiniJson.getObject(obj, "carrier");
            String cCode = carrier != null ? MiniJson.getString(carrier, "carrierIataCode") : null;
            String num = MiniJson.getString(obj, "flightNumber");
            if (num != null && !num.isEmpty()) {
                return (cCode != null && !cCode.isEmpty()) ? (cCode + " " + num) : num;
            }
        }
        return MiniJson.stringify(value);
    }

    private static String firstNonNull(String... values) {
        for (String v : values) {
            if (v != null && !v.isEmpty()) return v;
        }
        return null;
    }

    private static String extractLocalized(Map<String, Object> obj) {
        if (obj == null) return null;
        Map<String, Object> def = MiniJson.getObject(obj, "defaultValue");
        if (def != null) {
            String val = MiniJson.getString(def, "value");
            if (val != null && !val.isEmpty()) return val;
        }
        List<Object> translated = MiniJson.getArray(obj, "translatedValues");
        if (translated != null) {
            for (Object item : translated) {
                Map<String, Object> t = MiniJson.asObject(item);
                String val = MiniJson.getString(t, "value");
                if (val != null && !val.isEmpty()) return val;
            }
        }
        return MiniJson.getString(obj, "value");
    }

    private static String extractDate(Map<String, Object> obj) {
        return obj == null ? null : MiniJson.getString(obj, "date");
    }

    private static Map<String, Object> safeParseObject(String json) {
        try {
            return MiniJson.parseObject(json);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    /**
     * Extracts readable unverified outer metadata from a Samsung Wallet a.swallet.link URL.
     */
    public static PassModel parseSamsungWalletLink(String url, long nowMillis) {
        PassModel pass = new PassModel();
        pass.interceptedAtMillis = nowMillis;
        pass.sourceType = PassModel.SourceType.SAMSUNG_WALLET_ENCRYPTED;
        pass.sourceUrl = url;
        pass.passType = "Samsung Wallet (Encrypted)";
        pass.organization = "Samsung Wallet";
        pass.title = "Encrypted Samsung Pass";
        pass.backgroundColor = 0xFF1428A0;
        pass.foregroundColor = 0xFFFFFFFF;
        pass.labelColor = 0xFFBFDBFE;
        pass.redirectChain.add(url);

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("url", url);
        try {
            URI uri = URI.create(url.trim());
            String path = uri.getPath();
            String cardId = null;
            String certId = null;
            if (path != null) {
                String[] segs = path.split("/");
                if (segs.length >= 4) {
                    if (segs.length >= 5 && !segs[4].isEmpty()) {
                        certId = segs[3].isEmpty() ? null : segs[3];
                        cardId = segs[4];
                    } else if (!segs[3].isEmpty()) {
                        cardId = segs[3];
                    }
                }
            }
            if (certId != null && !certId.isEmpty()) {
                pass.fields.add(new PassModel.PassField("Samsung ATW", "Certificate ID", certId));
                summary.put("certificateId", certId);
            }
            if (cardId != null && !cardId.isEmpty()) {
                pass.fields.add(new PassModel.PassField("Samsung ATW", "Card ID", cardId));
                pass.subtitle = "Card ID: " + cardId;
                summary.put("cardId", cardId);
            }
            String cdata = WalletUrlParser.getSamsungRawParam(uri, "cdata");
            String pdata = WalletUrlParser.getSamsungRawParam(uri, "pdata");
            if (pdata != null && !pdata.isEmpty()) {
                String decodedPdata = WalletUrlParser.percentDecodeOnly(pdata);
                pass.fields.add(new PassModel.PassField("Samsung ATW", "Flow", "Data Fetch Link (server-to-server refId)"));
                pass.fields.add(new PassModel.PassField("Samsung ATW", "pdata (refId)", decodedPdata));
                summary.put("flow", "data_fetch");
                summary.put("pdata", decodedPdata);
            } else if (cdata != null && !cdata.isEmpty()) {
                String decodedCdata = WalletUrlParser.percentDecodeOnly(cdata);
                String[] parts = decodedCdata.split("\\.", -1);
                boolean isCompactJwe = parts.length == 5;
                boolean isCompactJws = parts.length == 3;
                String flowLabel = isCompactJwe
                        ? "Data Transmit Link (5-part compact JWE)"
                        : (isCompactJws ? "Data Transmit Link (3-part JWS wrapper)" : "Malformed cdata (" + parts.length + " segments)");
                pass.fields.add(new PassModel.PassField("Samsung ATW", "Flow", flowLabel));
                summary.put("flow", isCompactJwe ? "data_transmit_jwe" : (isCompactJws ? "data_transmit_jws_jwe" : "malformed"));
                summary.put("segments", parts.length);

                Map<String, Object> hdrObj = null;
                if (parts.length >= 2) {
                    try {
                        String hdr = WalletUrlParser.decodeBase64UrlToUtf8(parts[0]);
                        hdrObj = safeParseObject(hdr);
                        pass.jwtHeaderJson = hdrObj != null ? MiniJson.prettyPrint(hdrObj) : hdr;
                        summary.put("outerHeader", hdrObj != null ? hdrObj : hdr);
                    } catch (RuntimeException ignored) {
                        // Malformed protected header
                    }
                }
                String alg = hdrObj != null ? MiniJson.getString(hdrObj, "alg") : null;
                String enc = hdrObj != null ? MiniJson.getString(hdrObj, "enc") : null;
                String headerDesc = (alg != null ? "alg=" + alg : "alg=unknown")
                        + (enc != null ? ", enc=" + enc : "");
                pass.fields.add(new PassModel.PassField("Encryption", "Unverified Header", headerDesc));
                pass.fields.add(new PassModel.PassField("Encryption", "Status",
                        "Encrypted for Samsung Wallet's private key; cannot be decrypted locally."));

                if (isCompactJws) {
                    try {
                        String pay = WalletUrlParser.decodeBase64UrlToUtf8(parts[1]);
                        Map<String, Object> payObj = safeParseObject(pay);
                        if (payObj != null) {
                            summary.put("outerClaims", payObj);
                            String partnerId = MiniJson.getString(payObj, "partnerId");
                            if (partnerId != null) {
                                pass.fields.add(new PassModel.PassField("Samsung ATW", "Partner ID", partnerId));
                            }
                        }
                    } catch (RuntimeException ignored) {
                        // Outer JWS payload not readable JSON
                    }
                }
            } else {
                pass.fields.add(new PassModel.PassField("Samsung ATW", "Status", "No cdata or pdata parameter found"));
            }
        } catch (IllegalArgumentException ignored) {
            // Keep minimal record
        }
        pass.payload.rawJson = MiniJson.prettyPrint(summary);
        return pass;
    }

    /**
     * Extracts readable unverified outer metadata from a Huawei Wallet Kit URL.
     */
    public static PassModel parseHuaweiWalletLink(String url, long nowMillis) {
        PassModel pass = new PassModel();
        pass.interceptedAtMillis = nowMillis;
        pass.sourceType = PassModel.SourceType.HUAWEI_WALLET_ENCRYPTED;
        pass.sourceUrl = url;
        pass.passType = "Huawei Wallet (Encrypted)";
        pass.organization = "Huawei Wallet";
        pass.title = "Encrypted Huawei Pass";
        pass.subtitle = "Encrypted for Huawei Wallet";
        pass.backgroundColor = 0xFFCF0A2C;
        pass.foregroundColor = 0xFFFFFFFF;
        pass.labelColor = 0xFFFECACA;
        pass.redirectChain.add(url);

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("url", url);
        try {
            URI uri = URI.create(url.trim());
            String content = WalletUrlParser.getRawQueryParam(uri, "content");
            if (content == null || content.isEmpty()) {
                pass.subtitle = "No content parameter present";
                pass.fields.add(new PassModel.PassField("Encryption", "Status",
                        "Huawei link is missing the 'content' parameter."));
            } else {
                String decoded = WalletUrlParser.percentDecodeOnly(content);
                String[] parts = decoded.split("\\.", -1);
                summary.put("jweSegments", parts.length);
                Map<String, Object> hdrObj = null;
                try {
                    String hdr = WalletUrlParser.decodeBase64UrlToUtf8(parts[0]);
                    hdrObj = safeParseObject(hdr);
                    pass.jwtHeaderJson = hdrObj != null ? MiniJson.prettyPrint(hdrObj) : hdr;
                    summary.put("jweProtectedHeader", hdrObj != null ? hdrObj : hdr);
                } catch (RuntimeException ignored) {
                    // Malformed protected header
                }
                String alg = hdrObj != null ? MiniJson.getString(hdrObj, "alg") : null;
                String enc = hdrObj != null ? MiniJson.getString(hdrObj, "enc") : null;
                String kid = hdrObj != null ? MiniJson.getString(hdrObj, "kid") : null;
                if (alg != null) pass.fields.add(new PassModel.PassField("JWE Header (Unverified)", "Algorithm", alg));
                if (enc != null) pass.fields.add(new PassModel.PassField("JWE Header (Unverified)", "Encryption", enc));
                if (kid != null) pass.fields.add(new PassModel.PassField("JWE Header (Unverified)", "Key ID", kid));
                pass.fields.add(new PassModel.PassField("Encryption", "Status",
                        parts.length == 5
                                ? "5-part compact JWE token encrypted for Huawei Wallet's private key; cannot be decrypted locally."
                                : "Unexpected token structure (" + parts.length + " segments); cannot be decrypted locally."));
            }
        } catch (IllegalArgumentException ignored) {
            // Keep minimal record
        }
        pass.payload.rawJson = MiniJson.prettyPrint(summary);
        return pass;
    }
}
