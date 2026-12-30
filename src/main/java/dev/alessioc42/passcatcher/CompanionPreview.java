package dev.alessioc42.passcatcher;

import java.io.IOException;
import java.util.List;

/**
 * What the confirmation screen may show about a received pass: title, issuer, kind and count.
 * Barcodes, numbers, codes and field values never get here, not even as a replacement for a missing title.
 */
final class CompanionPreview {
    private static final int MAX_CHARS = 200;

    /** Null if the pass has no title that is safe to show. */
    final String title;
    /** As stated in the pass. Not verified. Null if absent. */
    final String issuer;
    /** Null for a link that still has to be downloaded. */
    final String type;
    final int count;
    /** Redacted address, only for links that still have to be downloaded. */
    final String link;

    private CompanionPreview(String title, String issuer, String type, int count, String link) {
        this.title = emptyToNull(title);
        this.issuer = emptyToNull(issuer);
        this.type = type;
        this.count = count;
        this.link = link;
    }

    /** Works offline. Throws if the content cannot be a pass. */
    static CompanionPreview of(CompanionProtocol.Incoming incoming, long nowMillis) throws IOException {
        if (incoming.archive != null) {
            return ofPasses(PkPassParser.parseAnyBundle(incoming.archive, PassModel.SourceType.LOCAL_PKPASS, null, nowMillis));
        }
        String input = WalletUrlParser.extractInput(incoming.text);
        if (input == null) throw new IOException("No wallet link");
        switch (WalletUrlParser.classify(input)) {
            case GOOGLE_WALLET_SAVE:
            case RAW_JWT:
                return ofPasses(JwtPassParser.parseJwtAll(WalletUrlParser.extractJwtFromInput(input), input, nowMillis));
            case SAMSUNG_WALLET_LINK:
                return new CompanionPreview(null, null, JwtPassParser.parseSamsungWalletLink(input, nowMillis).passType, 1, null);
            case HUAWEI_WALLET_LINK:
                return new CompanionPreview(null, null, JwtPassParser.parseHuaweiWalletLink(input, nowMillis).passType, 1, null);
            case INVALID:
                throw new IOException("No wallet link");
            default:
                return new CompanionPreview(null, null, null, 1,
                        CompanionProtocol.cleanText(PassModel.redactUrl(input), MAX_CHARS));
        }
    }

    private static CompanionPreview ofPasses(List<PassModel> passes) {
        PassModel first = passes.get(0);
        return new CompanionPreview(first.safeTitle, first.organization, first.passType, passes.size(), null);
    }

    private static String emptyToNull(String value) {
        String clean = CompanionProtocol.cleanText(value, MAX_CHARS);
        return clean.isEmpty() ? null : clean;
    }
}
