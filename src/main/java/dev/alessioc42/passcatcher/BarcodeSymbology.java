package dev.alessioc42.passcatcher;

import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Canonical barcode symbology identifiers, candidate descriptor, and renderer registry.
 * Eliminates ad-hoc substring checks and makes adding Aztec/PDF417 pluggable.
 */
public enum BarcodeSymbology {
    QR("QR Code", true),
    CODE_128("Code 128", true),
    AZTEC("Aztec", false),
    PDF_417("PDF417", false),
    DATA_MATRIX("Data Matrix", false),
    EAN_13("EAN-13", false),
    EAN_8("EAN-8", false),
    UPC_A("UPC-A", false),
    UNKNOWN("Barcode", false);

    public final String displayName;
    public final boolean supportedForRendering;

    BarcodeSymbology(String displayName, boolean supportedForRendering) {
        this.displayName = displayName;
        this.supportedForRendering = supportedForRendering;
    }

    public static BarcodeSymbology fromFormatString(String rawFormat) {
        if (rawFormat == null || rawFormat.trim().isEmpty()) return UNKNOWN;
        String norm = rawFormat.trim().toUpperCase(Locale.ROOT)
                .replace("PKBARCODEFORMAT", "")
                .replace("-", "")
                .replace("_", "")
                .replace(" ", "");
        if (norm.equals("QR") || norm.equals("QRCODE")) return QR;
        if (norm.equals("CODE128")) return CODE_128;
        if (norm.equals("AZTEC")) return AZTEC;
        if (norm.equals("PDF417")) return PDF_417;
        if (norm.equals("DATAMATRIX")) return DATA_MATRIX;
        if (norm.equals("EAN13")) return EAN_13;
        if (norm.equals("EAN8")) return EAN_8;
        if (norm.equals("UPCA")) return UPC_A;
        return UNKNOWN;
    }

    /**
     * Maps Google Wallet renderEncoding enum values (e.g., UTF_8, RENDER_ENCODING_UNSPECIFIED)
     * or explicitly whitelisted ECI-interoperable charset names to a canonical Charset name.
     * Rejects any charset that does not have a supported ISO/IEC 18004 ECI assignment.
     */
    public static String normalizeRenderEncoding(String rawEncoding) {
        if (rawEncoding == null) return null;
        String trimmed = rawEncoding.trim();
        if (trimmed.isEmpty()) return null;
        String upper = trimmed.toUpperCase(Locale.ROOT);
        if (upper.equals("RENDER_ENCODING_UNSPECIFIED")) {
            return null;
        }
        String canonical = QrCodeEncoder.canonicalWhitelistedCharset(trimmed);
        if (canonical != null) {
            return canonical;
        }
        throw new IllegalArgumentException("Unsupported barcode renderEncoding: " + trimmed);
    }

    public static final class Candidate {
        public final BarcodeSymbology symbology;
        public final String rawFormat;
        public final String value;
        public final String encoding;
        public final String altText;

        public Candidate(BarcodeSymbology symbology, String rawFormat, String value,
                         String encoding, String altText) {
            this.symbology = symbology == null ? UNKNOWN : symbology;
            this.rawFormat = rawFormat;
            this.value = value;
            this.encoding = encoding;
            this.altText = altText;
        }

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("symbology", symbology.name());
            m.put("rawFormat", rawFormat);
            m.put("value", value);
            m.put("encoding", encoding);
            m.put("altText", altText);
            return m;
        }

        public static Candidate fromMap(Map<String, Object> m) {
            if (m == null) return null;
            String symStr = MiniJson.getString(m, "symbology");
            String rawFmt = MiniJson.getString(m, "rawFormat");
            BarcodeSymbology sym = UNKNOWN;
            if (symStr != null) {
                try {
                    sym = BarcodeSymbology.valueOf(symStr);
                } catch (IllegalArgumentException ignored) {
                    sym = fromFormatString(rawFmt);
                }
            } else {
                sym = fromFormatString(rawFmt);
            }
            return new Candidate(
                    sym,
                    rawFmt,
                    MiniJson.getString(m, "value"),
                    MiniJson.getString(m, "encoding"),
                    MiniJson.getString(m, "altText"));
        }
    }

    /**
     * Generic 2D matrix representation so future 2D symbologies (Aztec, Data Matrix)
     * can plug into rendering without UI branch proliferation.
     */
    public static final class MatrixData {
        public final int width;
        public final int height;
        public final int quietZone;
        public final boolean[][] modules;

        public MatrixData(int width, int height, int quietZone, boolean[][] modules) {
            this.width = width;
            this.height = height;
            this.quietZone = quietZone;
            this.modules = modules;
        }
    }

    /**
     * Generic 1D linear barcode representation so future 1D symbologies (EAN, UPC)
     * can plug into rendering without UI branch proliferation.
     */
    public static final class LinearData {
        public final int quietZone;
        public final boolean[] bars;

        public LinearData(int quietZone, boolean[] bars) {
            this.quietZone = quietZone;
            this.bars = bars;
        }
    }

    /**
     * Explicit typed result from attempting to encode a pass barcode for display.
     */
    public static final class RenderOutcome {
        public enum State {
            RENDERED_QR,
            RENDERED_CODE_128,
            UNSUPPORTED_FORMAT,
            ENCODING_ERROR,
            ROTATING_ERROR,
            MISSING
        }

        public final State state;
        public final BarcodeSymbology symbology;
        public final String rawFormat;
        public final String renderedValue;
        public final String altText;
        public final String encoding;
        public final QrCodeEncoder.QrMatrix qrMatrix;
        public final boolean[] code128Bars;
        public final MatrixData matrixData;
        public final LinearData linearData;
        public final String errorDetail;

        private RenderOutcome(State state, BarcodeSymbology symbology, String rawFormat,
                              String renderedValue, String altText, String encoding,
                              QrCodeEncoder.QrMatrix qrMatrix, boolean[] code128Bars, String errorDetail) {
            this.state = state;
            this.symbology = symbology;
            this.rawFormat = rawFormat;
            this.renderedValue = renderedValue;
            this.altText = altText;
            this.encoding = encoding;
            this.qrMatrix = qrMatrix;
            this.code128Bars = code128Bars;
            this.matrixData = qrMatrix != null ? new MatrixData(qrMatrix.size, qrMatrix.size, 4, qrMatrix.modules) : null;
            this.linearData = code128Bars != null ? new LinearData(10, code128Bars) : null;
            this.errorDetail = errorDetail;
        }

        public String selectDisplayLabel() {
            return (altText != null && !altText.isEmpty()) ? altText : renderedValue;
        }

        public static RenderOutcome missing() {
            return new RenderOutcome(State.MISSING, UNKNOWN, null, null, null, null, null, null, null);
        }

        public static RenderOutcome qr(Candidate c, QrCodeEncoder.QrMatrix m) {
            return new RenderOutcome(State.RENDERED_QR, QR, c.rawFormat, c.value, c.altText, c.encoding, m, null, null);
        }

        public static RenderOutcome code128(Candidate c, boolean[] bars) {
            return new RenderOutcome(State.RENDERED_CODE_128, CODE_128, c.rawFormat, c.value, c.altText, c.encoding, null, bars, null);
        }

        public static RenderOutcome unsupported(Candidate c, String detail) {
            return new RenderOutcome(State.UNSUPPORTED_FORMAT, c.symbology, c.rawFormat, c.value, c.altText, c.encoding, null, null, detail);
        }

        public static RenderOutcome encodingError(Candidate c, String detail) {
            return new RenderOutcome(State.ENCODING_ERROR, c.symbology, c.rawFormat, c.value, c.altText, c.encoding, null, null, detail);
        }

        public static RenderOutcome rotatingError(String rawFormat, String altText, String detail) {
            return new RenderOutcome(State.ROTATING_ERROR, fromFormatString(rawFormat), rawFormat, null, altText, null, null, null, detail);
        }
    }

    /**
     * Picks the first renderable candidate in issuer order
     * and returns an explicit RenderOutcome without swallowing errors.
     */
    public static RenderOutcome resolveAndEncode(List<Candidate> candidates) {
        if (candidates == null || candidates.isEmpty()) {
            return RenderOutcome.missing();
        }
        List<Candidate> ordered = new ArrayList<>();
        for (Candidate c : candidates) {
            if (c != null && c.value != null && !c.value.isEmpty()) ordered.add(c);
        }
        if (ordered.isEmpty()) {
            return RenderOutcome.missing();
        }

        RenderOutcome firstError = null;
        for (Candidate c : ordered) {
            if (c.symbology == QR) {
                try {
                    String charset = normalizeRenderEncoding(c.encoding);
                    return RenderOutcome.qr(c, QrCodeEncoder.encode(c.value, charset));
                } catch (IllegalArgumentException ex) {
                    if (firstError == null) firstError = RenderOutcome.encodingError(c, ex.getMessage());
                }
            } else if (c.symbology == CODE_128) {
                try {
                    String charset = normalizeRenderEncoding(c.encoding);
                    if (charset != null && !"UTF-8".equalsIgnoreCase(charset)
                            && !"US-ASCII".equalsIgnoreCase(charset)
                            && !"ISO-8859-1".equalsIgnoreCase(charset)) {
                        throw new IllegalArgumentException("Code 128 Set B does not support encoding: " + charset);
                    }
                    return RenderOutcome.code128(c, Code128Encoder.encode(c.value));
                } catch (IllegalArgumentException ex) {
                    if (firstError == null) firstError = RenderOutcome.encodingError(c, ex.getMessage());
                }
            }
        }
        if (firstError != null) return firstError;
        Candidate fallback = ordered.get(0);
        return RenderOutcome.unsupported(fallback,
                fallback.symbology.displayName + " rendering is not yet built in; showing raw payload");
    }

    public static List<Candidate> singleCandidateList(String rawFormat, String value, String encoding, String altText) {
        if (value == null || value.isEmpty()) return Collections.emptyList();
        return Collections.singletonList(new Candidate(fromFormatString(rawFormat), rawFormat, value, encoding, altText));
    }
}
