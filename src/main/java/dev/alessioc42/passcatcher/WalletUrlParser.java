package dev.alessioc42.passcatcher;

import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Classifies standardized wallet URLs (Google Wallet, Airship, PassKit, WalletPasses,
 * Samsung Wallet, Huawei Wallet). All other HTTPS web-provider links route through
 * explicit user confirmation via Share/Paste for maximum reliability.
 */
public final class WalletUrlParser {
    public enum UrlKind {
        AIRSHIP_ADAPTIVE,
        PASSKIT_ADAPTIVE,
        WALLETPASSES_BRIDGE,
        GOOGLE_WALLET_SAVE,
        SAMSUNG_WALLET_LINK,
        HUAWEI_WALLET_LINK,
        RAW_JWT,
        OTHER_HTTPS,
        INVALID
    }

    public static final class DecodedJwt {
        public final String headerJson;
        public final String payloadJson;
        public final boolean hasSignature;

        public DecodedJwt(String headerJson, String payloadJson, boolean hasSignature) {
            this.headerJson = headerJson;
            this.payloadJson = payloadJson;
            this.hasSignature = hasSignature;
        }
    }

    public static final class HtmlLinkHints {
        public final String googleWalletUrl;
        public final String pkpassUrl;
        public final String samsungWalletUrl;
        public final String huaweiWalletUrl;

        public HtmlLinkHints(String googleWalletUrl, String pkpassUrl,
                             String samsungWalletUrl, String huaweiWalletUrl) {
            this.googleWalletUrl = googleWalletUrl;
            this.pkpassUrl = pkpassUrl;
            this.samsungWalletUrl = samsungWalletUrl;
            this.huaweiWalletUrl = huaweiWalletUrl;
        }
    }

    private static final Set<String> AIRSHIP_HOSTS = new HashSet<>(Arrays.asList(
            "wallet-api.asnapieu.com",
            "wallet-api.urbanairship.com",
            "reach-api.urbanairship.com"
    ));

    private static final Set<String> GOOGLE_WALLET_HOSTS = new HashSet<>(Arrays.asList(
            "pay.google.com",
            "pay.sandbox.google.com"
    ));

    private static final Set<String> PASSKIT_HOSTS = new HashSet<>(Arrays.asList(
            "pub1.pskt.io",
            "pub2.pskt.io",
            "pskt.io"
    ));

    private static final Set<String> HUAWEI_HOSTS = new HashSet<>(Arrays.asList(
            "walletpass-dre.cloud.huawei.com",
            "walletpass-drcn.cloud.huawei.com",
            "walletpass-drru.cloud.huawei.com",
            "walletpass-dra.cloud.huawei.com"
    ));

    private static final Pattern ANY_WALLET_URL_PATTERN = Pattern.compile(
            "(?:https://|walletpasses://|wallet://)[^\\s<>\"'\\])]+", Pattern.CASE_INSENSITIVE);
    private static final Pattern RAW_JWT_PATTERN = Pattern.compile(
            "^[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}(?:\\.[A-Za-z0-9_-]*)?$");
    // Only extract URLs inside <a ... href="..."> attributes (avoids data-href, comments, scripts)
    private static final Pattern HTML_HREF_PATTERN = Pattern.compile(
            "<a\\b[^>]*\\s+href\\s*=\\s*(?:\"([^\"]+)\"|'([^']+)')",
            Pattern.CASE_INSENSITIVE);

    private static final String GOOGLE_WALLET_SAVE_PREFIX = "/gp/v/save/";
    private static final String AIRSHIP_ADAPTIVE_PREFIX = "/v1/pass/adaptive/";
    private static final String AIRSHIP_DOWNLOAD_PREFIX = "/v1/download/pass/";
    private static final String HUAWEI_SAVE_PATH = "/walletkit/consumer/pass/save";

    private WalletUrlParser() {}

    /**
     * Extracts the most relevant wallet URL (or raw JWT) from arbitrary text or share intents.
     */
    public static String extractInput(String rawText) {
        if (rawText == null) return null;
        String trimmed = rawText.trim();
        if (trimmed.isEmpty()) return null;

        if (RAW_JWT_PATTERN.matcher(trimmed).matches()) {
            return trimmed;
        }

        Matcher m = ANY_WALLET_URL_PATTERN.matcher(trimmed);
        String firstHttps = null;
        while (m.find()) {
            String candidate = stripTrailingPunctuation(m.group());
            UrlKind kind = classify(candidate);
            if (kind != UrlKind.OTHER_HTTPS && kind != UrlKind.INVALID) {
                return candidate;
            }
            if (firstHttps == null && kind == UrlKind.OTHER_HTTPS) {
                firstHttps = candidate;
            }
        }
        return firstHttps;
    }

    private static String stripTrailingPunctuation(String url) {
        while (!url.isEmpty()) {
            char last = url.charAt(url.length() - 1);
            if (last == '.' || last == ',' || last == ';' || last == '!' || last == '?'
                    || last == '\u201D' || last == '\u2019' || last == '\u00BB') {
                url = url.substring(0, url.length() - 1);
            } else {
                break;
            }
        }
        return url;
    }

    public static UrlKind classify(String input) {
        if (input == null) return UrlKind.INVALID;
        String s = input.trim();
        if (s.isEmpty()) return UrlKind.INVALID;
        if (RAW_JWT_PATTERN.matcher(s).matches()) {
            return UrlKind.RAW_JWT;
        }
        try {
            URI uri = URI.create(s).normalize();
            String scheme = uri.getScheme();
            String host = uri.getHost();
            String path = uri.getPath();
            if (scheme == null || host == null) return UrlKind.INVALID;

            String lowerScheme = scheme.toLowerCase(Locale.ROOT);
            String lowerHost = host.toLowerCase(Locale.ROOT);
            // Reject dot-segments even when percent-encoded (%2e%2e)
            if (hasDotSegments(path)) {
                return lowerScheme.equals("https") ? UrlKind.OTHER_HTTPS : UrlKind.INVALID;
            }

            if (lowerScheme.equals("walletpasses") && lowerHost.equals("import")) {
                return UrlKind.WALLETPASSES_BRIDGE;
            }
            if (lowerScheme.equals("wallet") && lowerHost.equals("com.huawei.wallet")
                    && isHuaweiSavePath(path)) {
                return UrlKind.HUAWEI_WALLET_LINK;
            }
            if (!lowerScheme.equals("https")) {
                return UrlKind.INVALID;
            }

            if (AIRSHIP_HOSTS.contains(lowerHost)
                    && path != null
                    && ((path.startsWith(AIRSHIP_ADAPTIVE_PREFIX) && path.length() > AIRSHIP_ADAPTIVE_PREFIX.length())
                    || (path.startsWith(AIRSHIP_DOWNLOAD_PREFIX) && path.length() > AIRSHIP_DOWNLOAD_PREFIX.length()))) {
                return UrlKind.AIRSHIP_ADAPTIVE;
            }
            if (GOOGLE_WALLET_HOSTS.contains(lowerHost)
                    && path != null && path.startsWith(GOOGLE_WALLET_SAVE_PREFIX)
                    && path.length() > GOOGLE_WALLET_SAVE_PREFIX.length()) {
                return UrlKind.GOOGLE_WALLET_SAVE;
            }
            if (PASSKIT_HOSTS.contains(lowerHost) && path != null && path.length() > 1) {
                return UrlKind.PASSKIT_ADAPTIVE;
            }
            if ((lowerHost.equals("walletpass.io") || lowerHost.equals("www.walletpass.io"))
                    && findParamInQuery(uri.getRawQuery(), "u") != null) {
                return UrlKind.WALLETPASSES_BRIDGE;
            }
            if (lowerHost.equals("a.swallet.link") && path != null && path.startsWith("/atw/")) {
                return UrlKind.SAMSUNG_WALLET_LINK;
            }
            if (HUAWEI_HOSTS.contains(lowerHost) && isHuaweiSavePath(path)) {
                return UrlKind.HUAWEI_WALLET_LINK;
            }
            return UrlKind.OTHER_HTTPS;
        } catch (IllegalArgumentException ex) {
            return UrlKind.INVALID;
        }
    }

    private static boolean isHuaweiSavePath(String path) {
        if (path == null) return false;
        return path.equals(HUAWEI_SAVE_PATH) || path.startsWith(HUAWEI_SAVE_PATH + "/");
    }

    /**
     * Unwraps walletpass.io?u=<encoded> or walletpasses://import/<encoded> into the inner HTTPS URL.
     */
    public static String unwrapWalletPassesBridge(String bridgeUrl) {
        if (bridgeUrl == null) return null;
        try {
            URI uri = URI.create(bridgeUrl.trim());
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme == null || host == null) return null;

            String encoded = null;
            if (scheme.equalsIgnoreCase("walletpasses") && host.equalsIgnoreCase("import")) {
                String ssp = uri.getRawSchemeSpecificPart(); // preserves unencoded ?query too
                int idx = ssp.toLowerCase(Locale.ROOT).indexOf("import/");
                if (idx >= 0) {
                    encoded = ssp.substring(idx + "import/".length());
                }
            } else if (scheme.equalsIgnoreCase("https")
                    && (host.equalsIgnoreCase("walletpass.io") || host.equalsIgnoreCase("www.walletpass.io"))) {
                encoded = findParamInQuery(uri.getRawQuery(), "u");
            }
            if (encoded == null || encoded.isEmpty()) return null;
            String decoded = percentDecodeOnly(encoded).trim();
            URI inner = URI.create(decoded).normalize();
            if ("https".equalsIgnoreCase(inner.getScheme()) && inner.getHost() != null
                    && inner.getRawUserInfo() == null) {
                return inner.toString();
            }
        } catch (IllegalArgumentException ignored) {
            return null;
        }
        return null;
    }

    /**
     * Returns the direct ".pkpass" PassKit URL variant (e.g. pub1.pskt.io/ID.pkpass),
     * preserving port, query, and fragment.
     */
    public static String toPassKitDirectPkpassUrl(String url) {
        if (classify(url) != UrlKind.PASSKIT_ADAPTIVE) return null;
        try {
            URI uri = URI.create(url.trim()).normalize();
            String path = uri.getRawPath();
            if (path == null || path.isEmpty() || path.endsWith("/")) return null;
            String lower = path.toLowerCase(Locale.ROOT);
            if (lower.endsWith(".pkpass")) return null;
            if (lower.endsWith(".gpay")) {
                path = path.substring(0, path.length() - 5);
            }
            String port = uri.getPort() > 0 ? ":" + uri.getPort() : "";
            String query = uri.getRawQuery() != null ? "?" + uri.getRawQuery() : "";
            String frag = uri.getRawFragment() != null ? "#" + uri.getRawFragment() : "";
            return "https://" + uri.getHost() + port + path + ".pkpass" + query + frag;
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    /**
     * If an Airship adaptive URL ends with "/android", returns the "/ios" sibling URL,
     * rewriting only the terminal platform segment of getRawPath() so escaped identifiers stay intact.
     */
    public static String toAirshipIosUrl(String url) {
        if (classify(url) != UrlKind.AIRSHIP_ADAPTIVE) return null;
        try {
            URI uri = URI.create(url.trim()).normalize();
            String rawPath = uri.getRawPath();
            if (rawPath == null) return null;
            if (rawPath.startsWith(AIRSHIP_ADAPTIVE_PREFIX)
                    && rawPath.toLowerCase(Locale.ROOT).endsWith("/android")) {
                String iosPath = rawPath.substring(0, rawPath.length() - "/android".length()) + "/ios";
                String port = uri.getPort() > 0 ? ":" + uri.getPort() : "";
                String query = uri.getRawQuery() != null ? "?" + uri.getRawQuery() : "";
                String frag = uri.getRawFragment() != null ? "#" + uri.getRawFragment() : "";
                return "https://" + uri.getHost() + port + iosPath + query + frag;
            }
        } catch (IllegalArgumentException ignored) {
            return null;
        }
        return null;
    }

    public static HtmlLinkHints extractLinksFromHtml(String html) {
        return extractLinksFromHtml(html, null);
    }

    /**
     * Extracts Google Wallet, direct .pkpass, Samsung Wallet, or Huawei Wallet links
     * strictly from HTML <a href="..."> attributes, resolving relative and protocol-relative
     * hrefs against baseUrl when provided (does NOT auto-unwrap bridge URLs).
     */
    public static HtmlLinkHints extractLinksFromHtml(String html, String baseUrl) {
        if (html == null || html.isEmpty()) return new HtmlLinkHints(null, null, null, null);
        String cleaned = stripHtmlCommentsAndScripts(html);
        URI baseUri = null;
        if (baseUrl != null && !baseUrl.trim().isEmpty()) {
            try {
                baseUri = URI.create(baseUrl.trim());
            } catch (IllegalArgumentException ignored) {
                baseUri = null;
            }
        }
        String gw = null;
        String pk = null;
        String sw = null;
        String hw = null;

        Matcher m = HTML_HREF_PATTERN.matcher(cleaned);
        while (m.find()) {
            String raw = m.group(1) != null ? m.group(1) : m.group(2);
            if (raw == null) continue;
            raw = unescapeBasicHtmlEntities(raw.trim());
            if (raw.isEmpty() || raw.startsWith("#") || raw.toLowerCase(Locale.ROOT).startsWith("javascript:")) {
                continue;
            }
            String resolved = resolveHref(raw, baseUri);
            if (resolved == null) continue;
            UrlKind kind = classify(resolved);
            if (gw == null && kind == UrlKind.GOOGLE_WALLET_SAVE) {
                gw = resolved;
            } else if (sw == null && kind == UrlKind.SAMSUNG_WALLET_LINK) {
                sw = resolved;
            } else if (hw == null && kind == UrlKind.HUAWEI_WALLET_LINK) {
                hw = resolved;
            } else if (pk == null && kind != UrlKind.WALLETPASSES_BRIDGE) {
                String lower = resolved.toLowerCase(Locale.ROOT);
                if (lower.startsWith("https://")) {
                    String pathPart = URI.create(lower).getRawPath();
                    if (kind == UrlKind.AIRSHIP_ADAPTIVE || kind == UrlKind.PASSKIT_ADAPTIVE
                            || (pathPart != null && (pathPart.endsWith(".pkpass") || pathPart.endsWith(".pkpasses")))) {
                        pk = resolved;
                    }
                }
            }
            if (gw != null && pk != null && sw != null && hw != null) break;
        }
        return new HtmlLinkHints(gw, pk, sw, hw);
    }

    private static String resolveHref(String rawHref, URI baseUri) {
        try {
            if (rawHref.startsWith("//")) {
                return URI.create("https:" + rawHref).normalize().toString();
            }
            URI candidate = URI.create(rawHref);
            if (candidate.isAbsolute()) {
                return candidate.toString();
            }
            if (baseUri != null) {
                return baseUri.resolve(candidate).normalize().toString();
            }
            return null;
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private static boolean hasDotSegments(String decodedPath) {
        if (decodedPath == null) return false;
        for (String seg : decodedPath.split("/")) {
            if (seg.equals(".") || seg.equals("..")) return true;
        }
        return false;
    }

    private static String stripHtmlCommentsAndScripts(String html) {
        StringBuilder out = new StringBuilder(html.length());
        int i = 0;
        int len = html.length();
        while (i < len) {
            if (html.regionMatches(i, "<!--", 0, 4)) {
                int end = html.indexOf("-->", i + 4);
                i = end >= 0 ? end + 3 : len;
                continue;
            }
            if (matchesOpenTag(html, i, "script")) {
                int end = findClosingTagEnd(html, i + 7, "script");
                i = end >= 0 ? end : len;
                continue;
            }
            if (matchesOpenTag(html, i, "style")) {
                int end = findClosingTagEnd(html, i + 6, "style");
                i = end >= 0 ? end : len;
                continue;
            }
            out.append(html.charAt(i++));
        }
        return out.toString();
    }

    private static boolean matchesOpenTag(String html, int i, String tag) {
        int tagLen = tag.length();
        if (i + 1 + tagLen >= html.length()) return false;
        if (html.charAt(i) != '<' || !html.regionMatches(true, i + 1, tag, 0, tagLen)) return false;
        char next = html.charAt(i + 1 + tagLen);
        return next == '>' || next == '/' || Character.isWhitespace(next);
    }

    private static int findClosingTagEnd(String html, int from, String tag) {
        int len = html.length();
        int tagLen = tag.length();
        for (int i = from; i < len - tagLen - 2; i++) {
            if (html.charAt(i) == '<' && html.charAt(i + 1) == '/'
                    && html.regionMatches(true, i + 2, tag, 0, tagLen)) {
                int j = i + 2 + tagLen;
                while (j < len && Character.isWhitespace(html.charAt(j))) j++;
                if (j < len && html.charAt(j) == '>') return j + 1;
            }
        }
        return -1;
    }

    private static String unescapeBasicHtmlEntities(String s) {
        return s.replace("&amp;", "&")
                .replace("&AMP;", "&")
                .replace("&#38;", "&")
                .replace("&#x26;", "&");
    }

    public static String extractJwtFromInput(String input) {
        if (input == null) return null;
        String s = input.trim();
        if (RAW_JWT_PATTERN.matcher(s).matches()) {
            return s;
        }
        try {
            URI uri = URI.create(s).normalize();
            String host = uri.getHost();
            String path = uri.getPath();
            if (host != null
                    && GOOGLE_WALLET_HOSTS.contains(host.toLowerCase(Locale.ROOT))
                    && path != null
                    && path.startsWith(GOOGLE_WALLET_SAVE_PREFIX)) {
                String token = path.substring(GOOGLE_WALLET_SAVE_PREFIX.length());
                int slash = token.indexOf('/');
                if (slash >= 0) token = token.substring(0, slash);
                token = token.trim();
                return token.isEmpty() ? null : token;
            }
        } catch (IllegalArgumentException ignored) {
            return null;
        }
        return null;
    }

    /**
     * Reads a query parameter strictly from the URI query string.
     */
    public static String getRawQueryParam(URI uri, String key) {
        if (uri == null || key == null) return null;
        return findParamInQuery(uri.getRawQuery(), key);
    }

    /**
     * Reads a Samsung Wallet parameter from query string OR #Clip?key=val fragment.
     */
    public static String getSamsungRawParam(URI uri, String key) {
        if (uri == null || key == null) return null;
        String found = findParamInQuery(uri.getRawQuery(), key);
        if (found != null) return found;
        String frag = uri.getRawFragment();
        if (frag != null) {
            int q = frag.indexOf('?');
            if (q >= 0 && q + 1 < frag.length()) {
                return findParamInQuery(frag.substring(q + 1), key);
            }
        }
        return null;
    }

    /**
     * RFC 3986 percent-decoding that preserves literal '+' characters (unlike URLDecoder).
     */
    public static String percentDecodeOnly(String s) {
        if (s == null) return null;
        byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        ByteBuffer out = ByteBuffer.allocate(bytes.length);
        for (int i = 0; i < bytes.length; i++) {
            byte b = bytes[i];
            if (b == '%' && i + 2 < bytes.length) {
                int hi = Character.digit((char) bytes[i + 1], 16);
                int lo = Character.digit((char) bytes[i + 2], 16);
                if (hi >= 0 && lo >= 0) {
                    out.put((byte) ((hi << 4) | lo));
                    i += 2;
                    continue;
                }
            }
            out.put(b);
        }
        out.flip();
        return StandardCharsets.UTF_8.decode(out).toString();
    }

    private static String findParamInQuery(String query, String key) {
        if (query == null || query.isEmpty()) return null;
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq <= 0) continue;
            if (pair.substring(0, eq).equals(key)) {
                return pair.substring(eq + 1);
            }
        }
        return null;
    }

    public static DecodedJwt decodeJwt(String jwt) {
        if (jwt == null) {
            throw new IllegalArgumentException("JWT is null");
        }
        String[] parts = jwt.trim().split("\\.", -1);
        if (parts.length != 2 && parts.length != 3) {
            throw new IllegalArgumentException("Invalid JWT format (expected 2 or 3 segments)");
        }
        String header = decodeBase64UrlToUtf8(parts[0]);
        String payload = decodeBase64UrlToUtf8(parts[1]);
        boolean hasSig = parts.length >= 3 && !parts[2].isEmpty();
        return new DecodedJwt(header, payload, hasSig);
    }

    public static String decodeBase64UrlToUtf8(String segment) {
        if (segment == null || segment.isEmpty()) {
            throw new IllegalArgumentException("Empty base64url segment");
        }
        byte[] bytes = Base64.getUrlDecoder().decode(segment);
        return new String(bytes, StandardCharsets.UTF_8);
    }
}
