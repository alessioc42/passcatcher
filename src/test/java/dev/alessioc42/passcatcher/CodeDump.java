package dev.alessioc42.passcatcher;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

/** Encodes what codes.test.mjs asks for: a kind, a character set and a text in Base64 per line, one line back each. */
public final class CodeDump {
    private CodeDump() {}

    public static void main(String[] args) throws IOException {
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.US_ASCII));
        StringBuilder out = new StringBuilder();
        for (String line = in.readLine(); line != null; line = in.readLine()) {
            String[] parts = line.split(" ", -1);
            String text = new String(Base64.getDecoder().decode(parts[2]), StandardCharsets.UTF_8);
            try {
                if (parts[0].equals("QR")) {
                    String separator = "";
                    for (boolean[] row : QrCodeEncoder.encode(text, parts[1]).modules) {
                        out.append(separator).append(bits(row));
                        separator = "/";
                    }
                } else {
                    out.append(bits(Code128Encoder.encode(text)));
                }
            } catch (IllegalArgumentException ex) {
                out.append("refused");
            }
            out.append('\n');
        }
        System.out.print(out);
    }

    private static String bits(boolean[] row) {
        StringBuilder out = new StringBuilder();
        for (boolean dark : row) out.append(dark ? '1' : '0');
        return out.toString();
    }
}
