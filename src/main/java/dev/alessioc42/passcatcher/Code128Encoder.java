package dev.alessioc42.passcatcher;

import java.util.ArrayList;
import java.util.List;

/**
 * Pure-Java ISO/IEC 15417 Code 128 encoder (Sets B and C).
 * Enforces an explicit length bound and safe modulo-103 checksum accumulation.
 */
public final class Code128Encoder {
    public static final int MAX_LENGTH = 80;
    private static final int START_B = 104;
    private static final int STOP = 106;

    // Width strings for symbols 0..106 (alternating bar/space widths)
    private static final String[] PATTERNS = {
            "212222", "222122", "222221", "121223", "121322", "131222", "122213", "122312",
            "132212", "221213", "221312", "231212", "112232", "122132", "122231", "113222",
            "123122", "123221", "223211", "221132", "221231", "213212", "223112", "312131",
            "311222", "321122", "321221", "312212", "322112", "322211", "212123", "212321",
            "232121", "111323", "131123", "131321", "112313", "132113", "132311", "211313",
            "231113", "231311", "112133", "112331", "132131", "113123", "113321", "133121",
            "313121", "211331", "231131", "213113", "213311", "213131", "311123", "311321",
            "331121", "312113", "312311", "332111", "314111", "221411", "431111", "111224",
            "111422", "121124", "121421", "141122", "141221", "112214", "112412", "122114",
            "122411", "142112", "142211", "241211", "221114", "413111", "241112", "134111",
            "111242", "121142", "121241", "114212", "124112", "124211", "411212", "421112",
            "421211", "212141", "214121", "412121", "111143", "111341", "131141", "114113",
            "114311", "411113", "411311", "113141", "114131", "311141", "411131", "211412",
            "211214", "211232", "2331112"
    };

    private Code128Encoder() {}

    public static boolean[] encode(String text) {
        if (text == null || text.isEmpty()) {
            throw new IllegalArgumentException("Code 128 content must not be empty");
        }
        if (text.length() > 2 * MAX_LENGTH) throw new IllegalArgumentException("Code 128 content too long");
        List<Integer> codes = new ArrayList<>(text.length() + 3);
        boolean numeric = false;
        for (int i = 0; i < text.length();) {
            int end = i;
            while (end < text.length() && text.charAt(end) >= '0' && text.charAt(end) <= '9') end++;
            int pairs = (end - i) / 2;
            if (pairs >= 2 || (i == 0 && end == text.length() && end == 2)) {
                codes.add(i == 0 ? 105 : 99); // Start C or switch B to C
                numeric = true;
                for (int j = 0; j < pairs; j++, i += 2) {
                    codes.add(10 * (text.charAt(i) - '0') + text.charAt(i + 1) - '0');
                }
                if (i == text.length()) break;
            }
            if (i == 0) codes.add(START_B);
            if (numeric) codes.add(100); // switch C to B
            numeric = false;
            char c = text.charAt(i++);
            if (c < 0x20 || c > 0x7E) throw new IllegalArgumentException("Code 128 supports printable ASCII only");
            codes.add(c - 0x20);
        }
        if (codes.size() > MAX_LENGTH + 1) throw new IllegalArgumentException("Code 128 content too long");
        int checksum = codes.get(0) % 103;
        for (int i = 1; i < codes.size(); i++) checksum = (checksum + i * codes.get(i)) % 103;

        codes.add(checksum);
        codes.add(STOP);

        int totalModules = 0;
        for (int code : codes) {
            String pat = PATTERNS[code];
            for (int i = 0; i < pat.length(); i++) {
                totalModules += pat.charAt(i) - '0';
            }
        }

        boolean[] bars = new boolean[totalModules];
        int pos = 0;
        for (int code : codes) {
            String pat = PATTERNS[code];
            boolean isBar = true;
            for (int i = 0; i < pat.length(); i++) {
                int w = pat.charAt(i) - '0';
                for (int k = 0; k < w; k++) {
                    bars[pos++] = isBar;
                }
                isBar = !isBar;
            }
        }
        return bars;
    }
}
