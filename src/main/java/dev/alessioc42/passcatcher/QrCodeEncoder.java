package dev.alessioc42.passcatcher;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetEncoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

/**
 * Dependency-free ISO/IEC 18004 QR Code encoder (Byte mode, Versions 1–20, with ECI support).
 * Uses ECC Level M by default, automatically falling back to Level L for longer payloads
 * (up to 858 bytes). Emits an ISO/IEC 18004 ECI mode header when encoding non-ASCII payloads
 * in a recognized character set (e.g. UTF-8 = ECI 26, ISO-8859-1 = ECI 3) so scanners decode
 * non-ASCII bytes unambiguously. Uses a strict reporting CharsetEncoder so unmappable characters
 * fail explicitly instead of silently turning into '?'.
 */
public final class QrCodeEncoder {
    public enum EccLevel {
        M(0b00),
        L(0b01);

        final int formatBits;

        EccLevel(int formatBits) {
            this.formatBits = formatBits;
        }
    }

    public static final class QrMatrix {
        public final int version;
        public final int size;
        public final EccLevel eccLevel;
        public final int mask;
        public final int eciAssignment; // -1 if no ECI header emitted
        public final boolean[][] modules;

        QrMatrix(int version, int size, EccLevel eccLevel, int mask, int eciAssignment, boolean[][] modules) {
            this.version = version;
            this.size = size;
            this.eccLevel = eccLevel;
            this.mask = mask;
            this.eciAssignment = eciAssignment;
            this.modules = modules;
        }
    }

    // GF(256) with primitive polynomial 0x11D
    private static final int[] EXP = new int[512];
    private static final int[] LOG = new int[256];

    static {
        int x = 1;
        for (int i = 0; i < 255; i++) {
            EXP[i] = x;
            LOG[x] = i;
            x <<= 1;
            if ((x & 0x100) != 0) x ^= 0x11D;
        }
        for (int i = 255; i < 512; i++) {
            EXP[i] = EXP[i - 255];
        }
    }

    // Version 1..20: {ecPerBlock, group1Blocks, group1Data, group2Blocks, group2Data}
    private static final int[][] RS_M = {
            null,
            {10, 1, 16, 0, 0},   // V1
            {16, 1, 28, 0, 0},   // V2
            {26, 1, 44, 0, 0},   // V3
            {18, 2, 32, 0, 0},   // V4
            {24, 2, 43, 0, 0},   // V5
            {16, 4, 27, 0, 0},   // V6
            {18, 4, 31, 0, 0},   // V7
            {22, 2, 38, 2, 39},  // V8
            {22, 3, 36, 2, 37},  // V9
            {26, 4, 43, 1, 44},   // V10
            {30, 1, 50, 4, 51},
            {22, 6, 36, 2, 37},
            {22, 8, 37, 1, 38},
            {24, 4, 40, 5, 41},
            {24, 5, 41, 5, 42},
            {28, 7, 45, 3, 46},
            {28, 10, 46, 1, 47},
            {26, 9, 43, 4, 44},
            {26, 3, 44, 11, 45},
            {26, 3, 41, 13, 42}
    };

    private static final int[][] RS_L = {
            null,
            {7, 1, 19, 0, 0},    // V1
            {10, 1, 34, 0, 0},   // V2
            {15, 1, 55, 0, 0},   // V3
            {20, 1, 80, 0, 0},   // V4
            {26, 1, 108, 0, 0},  // V5
            {18, 2, 68, 0, 0},   // V6
            {20, 2, 78, 0, 0},   // V7
            {24, 2, 97, 0, 0},   // V8
            {30, 2, 116, 0, 0},  // V9
            {18, 2, 68, 2, 69},   // V10
            {20, 4, 81, 0, 0},
            {24, 2, 92, 2, 93},
            {26, 4, 107, 0, 0},
            {30, 3, 115, 1, 116},
            {22, 5, 87, 1, 88},
            {24, 5, 98, 1, 99},
            {28, 1, 107, 5, 108},
            {30, 5, 120, 1, 121},
            {28, 3, 113, 4, 114},
            {28, 3, 107, 5, 108}
    };

    private static final int[][] ALIGN_POS = {
            null,
            {},
            {6, 18},
            {6, 22},
            {6, 26},
            {6, 30},
            {6, 34},
            {6, 22, 38},
            {6, 24, 42},
            {6, 26, 46},
            {6, 28, 50},
            {6, 30, 54},
            {6, 32, 58},
            {6, 34, 62},
            {6, 26, 46, 66},
            {6, 26, 48, 70},
            {6, 26, 50, 74},
            {6, 30, 54, 78},
            {6, 30, 56, 82},
            {6, 30, 58, 86},
            {6, 34, 62, 90}
    };

    private QrCodeEncoder() {}

    public static QrMatrix encode(String text) {
        return encode(text, EccLevel.M, true);
    }

    public static QrMatrix encode(String text, String charsetName) {
        if (text == null || text.isEmpty()) {
            throw new IllegalArgumentException("QR content must not be empty");
        }
        Charset cs;
        boolean explicitNonAsciiSuperset = false;
        if (charsetName == null || charsetName.trim().isEmpty()) {
            cs = StandardCharsets.UTF_8;
        } else {
            String canonical = canonicalWhitelistedCharset(charsetName.trim());
            if (canonical == null) {
                throw new IllegalArgumentException("Unsupported QR barcode charset (no ECI mapping): " + charsetName);
            }
            cs = Charset.forName(canonical);
            explicitNonAsciiSuperset = !"UTF-8".equalsIgnoreCase(canonical)
                    && !"US-ASCII".equalsIgnoreCase(canonical);
        }
        byte[] bytes = encodeStrictBytes(text, cs);
        int eci = (hasNonAscii(bytes) || explicitNonAsciiSuperset) ? eciForCharset(cs) : -1;
        return encodeBytes(bytes, EccLevel.M, true, eci);
    }

    /**
     * Explicit whitelist of interoperable charsets that have verified ISO/IEC 18004 ECI assignments.
     */
    static String canonicalWhitelistedCharset(String raw) {
        if (raw == null) return null;
        String norm = raw.trim().toUpperCase(java.util.Locale.ROOT).replace('_', '-');
        switch (norm) {
            case "UTF-8":
            case "UTF8":
                return "UTF-8";
            case "ISO-8859-1":
            case "LATIN1":
                return "ISO-8859-1";
            case "ISO-8859-2":
                return "ISO-8859-2";
            case "ISO-8859-15":
                return "ISO-8859-15";
            case "SHIFT-JIS":
            case "SJIS":
                return "Shift_JIS";
            case "WINDOWS-1252":
            case "CP1252":
                return "windows-1252";
            case "US-ASCII":
            case "ASCII":
                return "US-ASCII";
            default:
                return null;
        }
    }

    public static QrMatrix encode(String text, EccLevel preferredEcc, boolean allowFallbackToL) {
        if (text == null || text.isEmpty()) {
            throw new IllegalArgumentException("QR content must not be empty");
        }
        byte[] bytes = encodeStrictBytes(text, StandardCharsets.UTF_8);
        int eci = hasNonAscii(bytes) ? eciForCharset(StandardCharsets.UTF_8) : -1;
        return encodeBytes(bytes, preferredEcc, allowFallbackToL, eci);
    }

    private static boolean hasNonAscii(byte[] data) {
        for (byte b : data) {
            if ((b & 0x80) != 0) return true;
        }
        return false;
    }

    /**
     * Maps standard Java Charset names to ISO/IEC 18004 ECI assignment numbers.
     */
    static int eciForCharset(Charset cs) {
        if (cs == null) return -1;
        String name = cs.name();
        if ("UTF-8".equalsIgnoreCase(name)) return 26;
        if ("ISO-8859-1".equalsIgnoreCase(name)) return 3;
        if ("ISO-8859-2".equalsIgnoreCase(name)) return 4;
        if ("ISO-8859-3".equalsIgnoreCase(name)) return 5;
        if ("ISO-8859-4".equalsIgnoreCase(name)) return 6;
        if ("ISO-8859-5".equalsIgnoreCase(name)) return 7;
        if ("ISO-8859-6".equalsIgnoreCase(name)) return 8;
        if ("ISO-8859-7".equalsIgnoreCase(name)) return 9;
        if ("ISO-8859-8".equalsIgnoreCase(name)) return 10;
        if ("ISO-8859-9".equalsIgnoreCase(name)) return 11;
        if ("ISO-8859-13".equalsIgnoreCase(name)) return 15;
        if ("ISO-8859-15".equalsIgnoreCase(name)) return 17;
        if ("Shift_JIS".equalsIgnoreCase(name)) return 20;
        if ("windows-1250".equalsIgnoreCase(name)) return 21;
        if ("windows-1251".equalsIgnoreCase(name)) return 22;
        if ("windows-1252".equalsIgnoreCase(name)) return 23;
        if ("windows-1256".equalsIgnoreCase(name)) return 24;
        if ("UTF-16BE".equalsIgnoreCase(name)) return 25;
        if ("US-ASCII".equalsIgnoreCase(name)) return 27;
        return -1;
    }

    private static byte[] encodeStrictBytes(String text, Charset cs) {
        CharsetEncoder enc = cs.newEncoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            ByteBuffer bb = enc.encode(CharBuffer.wrap(text));
            byte[] out = new byte[bb.remaining()];
            bb.get(out);
            return out;
        } catch (CharacterCodingException ex) {
            throw new IllegalArgumentException("Barcode text cannot be losslessly encoded in " + cs.name(), ex);
        }
    }

    public static QrMatrix encodeBytes(byte[] data, EccLevel preferredEcc, boolean allowFallbackToL) {
        return encodeBytes(data, preferredEcc, allowFallbackToL, -1);
    }

    public static QrMatrix encodeBytes(byte[] data, EccLevel preferredEcc, boolean allowFallbackToL, int eciAssignment) {
        if (data == null || data.length == 0) {
            throw new IllegalArgumentException("QR content must not be empty");
        }
        if (preferredEcc == null) {
            throw new IllegalArgumentException("ECC level must not be null");
        }
        int eciBits = eciHeaderBitLength(eciAssignment);

        EccLevel chosenEcc = preferredEcc;
        int version = findMinVersion(data.length, chosenEcc, eciBits);
        if (version < 0 && allowFallbackToL && preferredEcc != EccLevel.L) {
            chosenEcc = EccLevel.L;
            version = findMinVersion(data.length, chosenEcc, eciBits);
        }
        if (version < 0) {
            int[] last = (chosenEcc == EccLevel.M ? RS_M : RS_L)[20];
            int maxBytes = (8 * (last[1] * last[2] + last[3] * last[4]) - 20 - eciBits) / 8;
            throw new IllegalArgumentException("QR payload too long (" + data.length
                    + " bytes; max " + maxBytes + " for ECC " + chosenEcc + ")");
        }
        return encodeWithVersion(data, version, chosenEcc, eciAssignment);
    }

    private static int eciHeaderBitLength(int eciAssignment) {
        if (eciAssignment < 0) return 0;
        if (eciAssignment <= 127) return 12; // 4-bit ECI mode (0111) + 8-bit 0xxxxxxx
        throw new IllegalArgumentException("Unsupported ECI assignment: " + eciAssignment);
    }

    static QrMatrix encodeWithVersion(byte[] data, int version, EccLevel ecc, int eciAssignment) {
        int[] rs = (ecc == EccLevel.M ? RS_M : RS_L)[version];
        int dataCodewords = rs[1] * rs[2] + rs[3] * rs[4];
        byte[] rawCodewords = buildDataCodewords(data, version, dataCodewords, eciAssignment);
        byte[] fullStream = interleaveWithEc(rawCodewords, rs);

        int size = 17 + 4 * version;
        boolean[][] isFunction = new boolean[size][size];
        boolean[][] base = new boolean[size][size];

        drawFunctionPatterns(base, isFunction, version, size);
        drawCodewords(base, isFunction, fullStream, size);

        // Evaluate all 8 mask patterns and pick the lowest penalty
        int bestMask = 0;
        int bestPenalty = Integer.MAX_VALUE;
        boolean[][] bestModules = null;

        for (int mask = 0; mask < 8; mask++) {
            boolean[][] candidate = copyMatrix(base, size);
            applyMask(candidate, isFunction, mask, size);
            drawFormatBits(candidate, ecc, mask, size);
            int penalty = computePenalty(candidate, size);
            if (penalty < bestPenalty) {
                bestPenalty = penalty;
                bestMask = mask;
                bestModules = candidate;
            }
        }
        return new QrMatrix(version, size, ecc, bestMask, eciAssignment, bestModules);
    }

    private static int findMinVersion(int byteLen, EccLevel ecc, int eciBits) {
        int[][] table = ecc == EccLevel.M ? RS_M : RS_L;
        for (int v = 1; v < table.length; v++) {
            long dataCodewords = (long) table[v][1] * table[v][2] + (long) table[v][3] * table[v][4];
            int countBits = v <= 9 ? 8 : 16;
            long totalBits = (long) eciBits + 4L + countBits + (long) byteLen * 8L;
            if (totalBits <= dataCodewords * 8L) {
                return v;
            }
        }
        return -1;
    }

    private static byte[] buildDataCodewords(byte[] data, int version, int dataCodewords, int eciAssignment) {
        BitBuffer bits = new BitBuffer(dataCodewords * 8);
        if (eciAssignment >= 0) {
            // ISO/IEC 18004 ECI mode indicator (0111) + 8-bit ECI assignment number
            bits.append(0b0111, 4);
            bits.append(eciAssignment & 0x7F, 8);
        }
        // Byte mode indicator: 0100
        bits.append(0b0100, 4);
        int countBits = version <= 9 ? 8 : 16;
        bits.append(data.length, countBits);
        for (byte b : data) {
            bits.append(b & 0xFF, 8);
        }
        // Terminator (up to 4 zero bits)
        int terminator = Math.min(4, dataCodewords * 8 - bits.bitLength);
        bits.append(0, terminator);
        // Pad to byte boundary
        int rem = bits.bitLength % 8;
        if (rem != 0) {
            bits.append(0, 8 - rem);
        }
        // Pad bytes 0xEC, 0x11 alternating
        int pad = 0xEC;
        while (bits.bitLength < dataCodewords * 8) {
            bits.append(pad, 8);
            pad = (pad == 0xEC) ? 0x11 : 0xEC;
        }
        return bits.toBytes(dataCodewords);
    }

    private static byte[] interleaveWithEc(byte[] data, int[] rs) {
        int ecLen = rs[0];
        int g1Blocks = rs[1];
        int g1Len = rs[2];
        int g2Blocks = rs[3];
        int g2Len = rs[4];
        int totalBlocks = g1Blocks + g2Blocks;

        byte[][] dataBlocks = new byte[totalBlocks][];
        byte[][] ecBlocks = new byte[totalBlocks][];
        byte[] gen = rsGeneratorPoly(ecLen);

        int offset = 0;
        for (int i = 0; i < totalBlocks; i++) {
            int len = i < g1Blocks ? g1Len : g2Len;
            byte[] block = new byte[len];
            System.arraycopy(data, offset, block, 0, len);
            offset += len;
            dataBlocks[i] = block;
            ecBlocks[i] = rsComputeRemainder(block, gen);
        }

        int maxDataLen = Math.max(g1Len, g2Len);
        int totalCodewords = data.length + totalBlocks * ecLen;
        byte[] result = new byte[totalCodewords];
        int pos = 0;

        for (int i = 0; i < maxDataLen; i++) {
            for (int b = 0; b < totalBlocks; b++) {
                if (i < dataBlocks[b].length) {
                    result[pos++] = dataBlocks[b][i];
                }
            }
        }
        for (int i = 0; i < ecLen; i++) {
            for (int b = 0; b < totalBlocks; b++) {
                result[pos++] = ecBlocks[b][i];
            }
        }
        return result;
    }

    private static byte[] rsGeneratorPoly(int degree) {
        byte[] poly = new byte[degree];
        poly[degree - 1] = 1;
        int root = 1;
        for (int i = 0; i < degree; i++) {
            for (int j = 0; j < degree; j++) {
                poly[j] = (byte) gfMul(poly[j] & 0xFF, root);
                if (j + 1 < degree) {
                    poly[j] ^= poly[j + 1];
                }
            }
            root = gfMul(root, 2);
        }
        return poly;
    }

    private static byte[] rsComputeRemainder(byte[] data, byte[] gen) {
        byte[] rem = new byte[gen.length];
        for (byte b : data) {
            int factor = (b ^ rem[0]) & 0xFF;
            System.arraycopy(rem, 1, rem, 0, rem.length - 1);
            rem[rem.length - 1] = 0;
            for (int i = 0; i < gen.length; i++) {
                rem[i] ^= (byte) gfMul(gen[i] & 0xFF, factor);
            }
        }
        return rem;
    }

    private static int gfMul(int a, int b) {
        if (a == 0 || b == 0) return 0;
        return EXP[LOG[a] + LOG[b]];
    }

    private static void drawFunctionPatterns(boolean[][] m, boolean[][] fn, int version, int size) {
        // Timing patterns
        for (int i = 0; i < size; i++) {
            setFn(m, fn, 6, i, i % 2 == 0);
            setFn(m, fn, i, 6, i % 2 == 0);
        }
        // Finder patterns + separators
        drawFinder(m, fn, 3, 3, size);
        drawFinder(m, fn, size - 4, 3, size);
        drawFinder(m, fn, 3, size - 4, size);

        // Alignment patterns
        int[] pos = ALIGN_POS[version];
        for (int cy : pos) {
            for (int cx : pos) {
                // Skip finder pattern corners
                if ((cx == 6 && cy == 6)
                        || (cx == 6 && cy == pos[pos.length - 1])
                        || (cx == pos[pos.length - 1] && cy == 6)) {
                    continue;
                }
                drawAlignment(m, fn, cx, cy);
            }
        }

        // Reserve format info bits (drawn later per mask)
        for (int i = 0; i <= 8; i++) {
            if (i != 6) {
                setFn(m, fn, 8, i, false);
                setFn(m, fn, i, 8, false);
            }
        }
        for (int i = 0; i < 8; i++) {
            setFn(m, fn, size - 1 - i, 8, false);
            setFn(m, fn, 8, size - 1 - i, false);
        }
        // Dark module
        setFn(m, fn, 8, size - 8, true);

        // Version info for Version >= 7
        if (version >= 7) {
            int rem = version;
            for (int i = 0; i < 12; i++) {
                rem = (rem << 1) ^ ((rem >>> 11) * 0x1F25);
            }
            int bits = (version << 12) | rem;
            for (int i = 0; i < 18; i++) {
                boolean bit = ((bits >>> i) & 1) != 0;
                int a = size - 11 + (i % 3);
                int b = i / 3;
                setFn(m, fn, a, b, bit);
                setFn(m, fn, b, a, bit);
            }
        }
    }

    private static void drawFinder(boolean[][] m, boolean[][] fn, int cx, int cy, int size) {
        for (int dy = -4; dy <= 4; dy++) {
            for (int dx = -4; dx <= 4; dx++) {
                int x = cx + dx;
                int y = cy + dy;
                if (x >= 0 && x < size && y >= 0 && y < size) {
                    int dist = Math.max(Math.abs(dx), Math.abs(dy));
                    boolean dark = dist != 2 && dist != 4;
                    setFn(m, fn, x, y, dark);
                }
            }
        }
    }

    private static void drawAlignment(boolean[][] m, boolean[][] fn, int cx, int cy) {
        for (int dy = -2; dy <= 2; dy++) {
            for (int dx = -2; dx <= 2; dx++) {
                int dist = Math.max(Math.abs(dx), Math.abs(dy));
                setFn(m, fn, cx + dx, cy + dy, dist != 1);
            }
        }
    }

    private static void setFn(boolean[][] m, boolean[][] fn, int x, int y, boolean dark) {
        m[y][x] = dark;
        fn[y][x] = true;
    }

    private static void drawCodewords(boolean[][] m, boolean[][] fn, byte[] data, int size) {
        int bitIdx = 0;
        int totalBits = data.length * 8;
        for (int right = size - 1; right >= 1; right -= 2) {
            if (right == 6) right = 5;
            for (int vert = 0; vert < size; vert++) {
                boolean upward = ((right + 1) & 2) == 0;
                int y = upward ? (size - 1 - vert) : vert;
                for (int j = 0; j < 2; j++) {
                    int x = right - j;
                    if (!fn[y][x] && bitIdx < totalBits) {
                        int b = data[bitIdx >>> 3] & 0xFF;
                        m[y][x] = ((b >>> (7 - (bitIdx & 7))) & 1) != 0;
                        bitIdx++;
                    }
                }
            }
        }
    }

    private static void applyMask(boolean[][] m, boolean[][] fn, int mask, int size) {
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                if (fn[y][x]) continue;
                boolean invert;
                switch (mask) {
                    case 0: invert = (x + y) % 2 == 0; break;
                    case 1: invert = y % 2 == 0; break;
                    case 2: invert = x % 3 == 0; break;
                    case 3: invert = (x + y) % 3 == 0; break;
                    case 4: invert = (x / 3 + y / 2) % 2 == 0; break;
                    case 5: invert = (x * y) % 2 + (x * y) % 3 == 0; break;
                    case 6: invert = ((x * y) % 2 + (x * y) % 3) % 2 == 0; break;
                    case 7: invert = ((x + y) % 2 + (x * y) % 3) % 2 == 0; break;
                    default: throw new AssertionError();
                }
                if (invert) m[y][x] = !m[y][x];
            }
        }
    }

    private static void drawFormatBits(boolean[][] m, EccLevel ecc, int mask, int size) {
        int data = (ecc.formatBits << 3) | mask;
        int rem = data;
        for (int i = 0; i < 10; i++) {
            rem = (rem << 1) ^ ((rem >>> 9) * 0x537);
        }
        int bits = ((data << 10) | rem) ^ 0x5412;

        // First copy (around top-left finder)
        for (int i = 0; i <= 5; i++) m[i][8] = getBit(bits, i);
        m[7][8] = getBit(bits, 6);
        m[8][8] = getBit(bits, 7);
        m[8][7] = getBit(bits, 8);
        for (int i = 9; i < 15; i++) m[8][14 - i] = getBit(bits, i);

        // Second copy (top-right and bottom-left)
        for (int i = 0; i < 8; i++) m[8][size - 1 - i] = getBit(bits, i);
        for (int i = 8; i < 15; i++) m[size - 15 + i][8] = getBit(bits, i);
        m[size - 8][8] = true; // always dark module
    }

    private static boolean getBit(int v, int idx) {
        return ((v >>> idx) & 1) != 0;
    }

    private static int computePenalty(boolean[][] m, int size) {
        int penalty = 0;

        // Rule 1 & 3 (rows)
        for (int y = 0; y < size; y++) {
            int run = 1;
            for (int x = 1; x < size; x++) {
                if (m[y][x] == m[y][x - 1]) {
                    run++;
                } else {
                    if (run >= 5) penalty += 3 + (run - 5);
                    run = 1;
                }
            }
            if (run >= 5) penalty += 3 + (run - 5);
            penalty += countFinderLike(m, y, true, size) * 40;
        }

        // Rule 1 & 3 (cols)
        for (int x = 0; x < size; x++) {
            int run = 1;
            for (int y = 1; y < size; y++) {
                if (m[y][x] == m[y - 1][x]) {
                    run++;
                } else {
                    if (run >= 5) penalty += 3 + (run - 5);
                    run = 1;
                }
            }
            if (run >= 5) penalty += 3 + (run - 5);
            penalty += countFinderLike(m, x, false, size) * 40;
        }

        // Rule 2 (2x2 blocks)
        for (int y = 0; y < size - 1; y++) {
            for (int x = 0; x < size - 1; x++) {
                boolean c = m[y][x];
                if (c == m[y][x + 1] && c == m[y + 1][x] && c == m[y + 1][x + 1]) {
                    penalty += 3;
                }
            }
        }

        // Rule 4 (dark/light balance per ISO/IEC 18004 §7.8.3.4: floor(|%dark - 50| / 5) * 10)
        int dark = 0;
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                if (m[y][x]) dark++;
            }
        }
        int total = size * size;
        int k = Math.abs(dark * 20 - total * 10) / total;
        penalty += k * 10;
        return penalty;
    }

    private static int countFinderLike(boolean[][] m, int fixed, boolean isRow, int size) {
        int count = 0;
        for (int i = 0; i <= size - 11; i++) {
            if (matchPattern(m, fixed, i, isRow, true) || matchPattern(m, fixed, i, isRow, false)) {
                count++;
            }
        }
        return count;
    }

    private static final boolean[] FINDER_A = {true, false, true, true, true, false, true, false, false, false, false};
    private static final boolean[] FINDER_B = {false, false, false, false, true, false, true, true, true, false, true};

    private static boolean matchPattern(boolean[][] m, int fixed, int start, boolean isRow, boolean first) {
        boolean[] pat = first ? FINDER_A : FINDER_B;
        for (int k = 0; k < 11; k++) {
            boolean val = isRow ? m[fixed][start + k] : m[start + k][fixed];
            if (val != pat[k]) return false;
        }
        return true;
    }

    private static boolean[][] copyMatrix(boolean[][] src, int size) {
        boolean[][] out = new boolean[size][size];
        for (int y = 0; y < size; y++) {
            System.arraycopy(src[y], 0, out[y], 0, size);
        }
        return out;
    }

    private static final class BitBuffer {
        private final byte[] buf;
        int bitLength;

        BitBuffer(int maxBits) {
            this.buf = new byte[(maxBits + 7) / 8];
        }

        void append(int value, int numBits) {
            for (int i = numBits - 1; i >= 0; i--) {
                int bit = (value >>> i) & 1;
                if (bit == 1) {
                    buf[bitLength >>> 3] |= (byte) (1 << (7 - (bitLength & 7)));
                }
                bitLength++;
            }
        }

        byte[] toBytes(int count) {
            byte[] out = new byte[count];
            System.arraycopy(buf, 0, out, 0, Math.min(count, buf.length));
            return out;
        }
    }
}
