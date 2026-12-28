package dev.alessioc42.passcatcher;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLSocketFactory;

/**
 * Minimal HTTPS-only fetcher for adaptive wallet links (with User-Agent: iPhone)
 * and optional explicit image loads.
 */
public final class PassFetcher {
    public static final String IOS_USER_AGENT = "iPhone";
    private static final int CONNECT_TIMEOUT_MS = 10_000;
    private static final int READ_TIMEOUT_MS = 15_000;
    private static final int MAX_REDIRECTS = 5;
    private static final int MAX_PASS_BYTES = 10 * 1024 * 1024;  // 10 MB
    private static final int MAX_IMAGE_BYTES = 2 * 1024 * 1024;  // 2 MB

    public static final class FetchResult {
        public final int httpStatus;
        public final String contentType;
        public final String filename;
        public final String lastModified;
        public final String finalUrl;
        public final List<String> redirectChain;
        public final byte[] body;
        public enum Kind { CONTENT, UNCHANGED, GOOGLE, SAMSUNG, HUAWEI, BRIDGE, CONSENT }
        public final Kind kind;

        private FetchResult(Kind kind, int status, String url, List<String> chain, byte[] body,
                            String type, String filename, String modified) {
            this.kind = kind;
            this.httpStatus = status;
            this.finalUrl = url;
            this.redirectChain = java.util.Collections.unmodifiableList(new ArrayList<>(chain));
            this.body = body;
            this.contentType = type;
            this.filename = filename;
            this.lastModified = modified;
        }

        static FetchResult content(int status, String type, String filename, String modified,
                                   String url, List<String> chain, byte[] bytes) {
            return new FetchResult(Kind.CONTENT, status, url, chain, bytes, type, filename, modified);
        }

        static FetchResult unchanged(String url, List<String> chain, String modified) {
            return new FetchResult(Kind.UNCHANGED, 304, url, chain, null, null, null, modified);
        }

        static FetchResult redirect(Kind kind, int status, String url, List<String> chain) {
            if (kind == Kind.CONTENT || kind == Kind.UNCHANGED) throw new IllegalArgumentException("Expected redirect");
            return new FetchResult(kind, status, url, chain, null, null, null, null);
        }
    }

    private PassFetcher() {}

    public static FetchResult fetchPass(String startUrl) throws IOException {
        return fetchPass(startUrl, IOS_USER_AGENT);
    }

    /**
     * Fetches a pass URL (with smart handling for PassKit .pkpass suffix, Airship /ios,
     * Google/Samsung redirect interception, and HTML landing-page link extraction).
     */
    public static FetchResult fetchPass(String startUrl, String userAgent) throws IOException {
        // Prefer deterministic suffix/path shortcuts when available
        String passKitDirect = WalletUrlParser.toPassKitDirectPkpassUrl(startUrl);
        if (passKitDirect != null) {
            try {
                FetchResult direct = fetchRaw(passKitDirect, userAgent, null, null);
                if (PkPassParser.looksLikeZip(direct.body) || direct.kind != FetchResult.Kind.CONTENT) {
                    return direct;
                }
            } catch (PassExceptions.PassHttpException ex) {
                if (ex.statusCode != 404 && ex.statusCode != 405 && ex.statusCode != 410) throw ex;
            }
        }
        String airshipIos = WalletUrlParser.toAirshipIosUrl(startUrl);
        String target = airshipIos != null ? airshipIos : startUrl;
        return fetchRaw(target, userAgent, null, null);
    }

    /**
     * Builds the canonical Apple Wallet / Order Web Service endpoint URL for a pass.
     */
    public static String buildAppleWebServiceUrl(PassModel pass) throws IOException {
        if (pass == null || pass.webServiceUrl == null || pass.webServiceAuthToken == null
                || pass.passTypeIdentifier == null || pass.serialNumber == null) {
            throw new IOException("Pass does not include Apple webServiceURL polling credentials");
        }
        validateHeader(pass.webServiceAuthToken);
        if (pass.webServiceAuthToken.isEmpty() || pass.webServiceAuthToken.contains(" ")) throw new IOException("Invalid token");
        String base = pass.webServiceUrl.trim();
        URI baseUri;
        try {
            baseUri = URI.create(base).normalize();
        } catch (IllegalArgumentException ex) {
            throw new IOException("Malformed webServiceURL");
        }
        if (!"https".equalsIgnoreCase(baseUri.getScheme()) || baseUri.getHost() == null
                || baseUri.getRawUserInfo() != null || baseUri.getRawQuery() != null
                || baseUri.getRawFragment() != null || baseUri.getPort() == 0 || baseUri.getPort() > 65535) {
            throw new IOException("Invalid webServiceURL (must be plain HTTPS base URL)");
        }
        String basePath = baseUri.getRawPath() == null ? "" : baseUri.getRawPath();
        if (basePath.endsWith("/")) basePath = basePath.substring(0, basePath.length() - 1);
        String path = pass.isOrderPass
                ? "/v1/orders/" + encodeSeg(pass.passTypeIdentifier) + "/" + encodeSeg(pass.serialNumber)
                : "/v1/passes/" + encodeSeg(pass.passTypeIdentifier) + "/" + encodeSeg(pass.serialNumber);
        String port = baseUri.getPort() > 0 ? ":" + baseUri.getPort() : "";
        return "https://" + baseUri.getHost() + port + basePath + path;
    }

    /**
     * Returns the conditional If-Modified-Since header ONLY if the stored validator
     * was obtained from the exact same target resource URL (RFC 9110 §13.1.3).
     */
    static String conditionalLastModifiedFor(PassModel pass, String targetResourceUrl) {
        if (pass == null || pass.lastModifiedHeader == null || pass.lastModifiedHeader.isEmpty()) {
            return null;
        }
        if (pass.lastModifiedUrl == null || !pass.lastModifiedUrl.equals(targetResourceUrl)) {
            return null;
        }
        return pass.lastModifiedHeader;
    }

    /**
     * Polls an Apple Wallet (.pkpass) or Order (.order) Web Service API without APNs.
     */
    public static FetchResult pollAppleWebService(PassModel pass) throws IOException {
        String fullUrl = buildAppleWebServiceUrl(pass);
        String authScheme = pass.isOrderPass ? "AppleOrder " : "ApplePass ";
        String ifMod = conditionalLastModifiedFor(pass, fullUrl);
        return fetchRaw(fullUrl, "PassCatcher/" + AppVersion.NAME,
                authScheme + pass.webServiceAuthToken, ifMod);
    }

    private static String encodeSeg(String seg) throws IOException {
        if (seg == null || seg.isEmpty() || seg.equals(".") || seg.equals("..")
                || seg.contains("/") || seg.contains("\\")) {
            throw new IOException("Invalid pass path identifier");
        }
        return URLEncoder.encode(seg, StandardCharsets.UTF_8.name()).replace("+", "%20");
    }

    static FetchResult classifyRedirect(int status, String from, String to, List<String> chain) throws IOException {
        FetchResult.Kind kind;
        WalletUrlParser.UrlKind destination = WalletUrlParser.classify(to);
        switch (destination) {
            case GOOGLE_WALLET_SAVE: kind = FetchResult.Kind.GOOGLE; break;
            case SAMSUNG_WALLET_LINK: kind = FetchResult.Kind.SAMSUNG; break;
            case HUAWEI_WALLET_LINK: kind = FetchResult.Kind.HUAWEI; break;
            case WALLETPASSES_BRIDGE: kind = FetchResult.Kind.BRIDGE; break;
            default:
                // Direct download consent covers registered paths only, even on the same host.
                if (sameOrigin(from, requireHttps(to))
                        && (destination == WalletUrlParser.UrlKind.DIRECT_PKPASS
                        || WalletUrlParser.classify(from) != WalletUrlParser.UrlKind.DIRECT_PKPASS)) {
                    return null;
                }
                kind = FetchResult.Kind.CONSENT;
        }
        return FetchResult.redirect(kind, status, to, chain);
    }

    static void validateHeader(String value) throws IOException {
        if (value == null) return;
        for (int i = 0; i < value.length(); i++) {
            if (value.charAt(i) < 32 || value.charAt(i) > 126) throw new IOException("Invalid header");
        }
    }

    private static FetchResult fetchRaw(String startUrl, String userAgent,
                                        String authHeader, String ifModifiedSince) throws IOException {
        validateHeader(userAgent);
        validateHeader(authHeader);
        validateHeader(ifModifiedSince);
        String currentUrl = requireHttps(startUrl);
        List<String> chain = new ArrayList<>();
        chain.add(currentUrl);

        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            HttpsURLConnection conn = connectValidated(currentUrl, userAgent,
                    hop == 0 ? authHeader : null, hop == 0 ? ifModifiedSince : null);
            try {
                int status = conn.getResponseCode();
                if (status == HttpURLConnection.HTTP_NOT_MODIFIED) {
                    return FetchResult.unchanged(currentUrl, chain, ifModifiedSince);
                }
                if (isRedirect(status)) {
                    if (hop == MAX_REDIRECTS) {
                        throw new IOException("Too many redirects (>" + MAX_REDIRECTS + ")");
                    }
                    String loc = conn.getHeaderField("Location");
                    if (loc == null || loc.trim().isEmpty()) {
                        throw new IOException("Redirect (HTTP " + status + ") missing Location header");
                    }
                    String nextUrl = resolveUrl(currentUrl, loc.trim());
                    chain.add(nextUrl);

                    FetchResult pause = classifyRedirect(status, currentUrl, nextUrl, chain);
                    if (pause != null) return pause;
                    currentUrl = nextUrl;
                    continue;
                }

                String contentType = conn.getContentType();
                String disposition = conn.getHeaderField("Content-Disposition");
                String filename = extractFilename(disposition);
                String lastModified = conn.getHeaderField("Last-Modified");

                if (status < 200 || status >= 300) {
                    throw new PassExceptions.PassHttpException(status, safeHost(currentUrl));
                }

                byte[] body = readBounded(conn.getInputStream(), MAX_PASS_BYTES);
                return FetchResult.content(status, contentType, filename, lastModified, currentUrl, chain, body);
            } finally {
                conn.disconnect();
            }
        }
        throw new IOException("Too many redirects (>" + MAX_REDIRECTS + ")");
    }

    public static byte[] fetchImage(String rawUrl) throws IOException {
        String currentUrl = requireHttps(upgradeHttpToHttps(rawUrl));

        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            HttpsURLConnection conn = connectValidated(currentUrl, "PassCatcher/" + AppVersion.NAME, null, null);
            try {
                int status = conn.getResponseCode();
                if (isRedirect(status)) {
                    if (hop == MAX_REDIRECTS) {
                        throw new IOException("Too many image redirects");
                    }
                    String loc = conn.getHeaderField("Location");
                    if (loc == null || loc.trim().isEmpty()) {
                        throw new IOException("Image redirect missing Location header");
                    }
                    String next = resolveUrl(currentUrl, loc.trim());
                    String nextHttps = requireHttps(upgradeHttpToHttps(next));
                    if (!sameOrigin(currentUrl, nextHttps)) {
                        throw new IOException("Blocked cross-origin image redirect");
                    }
                    currentUrl = nextHttps;
                    continue;
                }
                if (status < 200 || status >= 300) {
                    throw new PassExceptions.PassHttpException(status, safeHost(currentUrl));
                }
                byte[] body = readBounded(conn.getInputStream(), MAX_IMAGE_BYTES);
                if (!looksLikeSupportedImage(body)) {
                    throw new IOException("Server did not return a valid PNG/JPEG/GIF/WebP image");
                }
                return body;
            } finally {
                conn.disconnect();
            }
        }
        throw new IOException("Too many image redirects");
    }

    private static String resolveUrl(String baseUrl, String location) throws IOException {
        try {
            return URI.create(baseUrl).resolve(location).toString();
        } catch (IllegalArgumentException ex) {
            throw new IOException("Invalid redirect Location header");
        }
    }

    static String upgradeHttpToHttps(String rawUrl) throws IOException {
        if (rawUrl == null || rawUrl.trim().isEmpty()) {
            throw new IOException("Empty URL");
        }
        try {
            URI uri = URI.create(rawUrl.trim());
            if (uri.getPort() == 0 || uri.getPort() > 65535) throw new IOException("Invalid port");
            if (uri.getRawUserInfo() != null) {
                throw new IOException("URLs with embedded credentials are not allowed");
            }
            if ("http".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null) {
                int port = uri.getPort() == 80 ? -1 : uri.getPort();
                return "https://" + uri.getHost() + (port < 0 ? "" : ":" + port) + uri.getRawPath()
                        + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery());
            }
            return uri.toString();
        } catch (IllegalArgumentException ex) {
            throw new IOException("Malformed URL");
        }
    }

    private static HttpsURLConnection connectValidated(String url, String agent, String auth, String validator)
            throws IOException {
        IOException last = new IOException("No reachable address");
        for (InetAddress address : resolveAndValidatePublic(url)) {
            HttpsURLConnection conn = openPinnedHttps(url, new InetAddress[]{address}, agent);
            if (auth != null) conn.setRequestProperty("Authorization", auth);
            if (validator != null && !validator.isEmpty()) conn.setRequestProperty("If-Modified-Since", validator);
            try {
                conn.connect();
                return conn;
            } catch (java.net.ConnectException | java.net.NoRouteToHostException | java.net.SocketTimeoutException e) {
                conn.disconnect();
                last = e;
            } catch (IOException e) {
                conn.disconnect();
                throw e;
            }
        }
        throw last;
    }

    private static InetAddress[] resolveAndValidatePublic(String urlStr) throws IOException {
        URI uri = URI.create(urlStr);
        String host = uri.getHost();
        InetAddress[] addrs = InetAddress.getAllByName(host);
        if (addrs.length == 0) {
            throw new IOException("Host did not resolve: " + host);
        }
        for (InetAddress addr : addrs) {
            if (!isPublicAddress(addr)) {
                throw new IOException("Blocked non-public target address for host: " + host);
            }
        }
        return addrs;
    }

    static boolean isPublicAddress(InetAddress addr) {
        if (addr == null) return false;
        if (addr.isAnyLocalAddress()
                || addr.isLoopbackAddress()
                || addr.isLinkLocalAddress()
                || addr.isSiteLocalAddress()
                || addr.isMulticastAddress()) {
            return false;
        }
        byte[] b = addr.getAddress();
        if (b.length == 4) {
            int o0 = b[0] & 0xFF;
            int o1 = b[1] & 0xFF;
            int o2 = b[2] & 0xFF;
            if (o0 == 0) return false;                                 // 0.0.0.0/8
            if (o0 == 100 && o1 >= 64 && o1 <= 127) return false;      // CGNAT 100.64.0.0/10
            if (o0 == 192 && o1 == 0 && o2 == 0) return false;         // IETF 192.0.0.0/24
            if (o0 == 192 && o1 == 0 && o2 == 2) return false;         // TEST-NET-1
            if (o0 == 198 && (o1 == 18 || o1 == 19)) return false;     // Benchmark 198.18.0.0/15
            if (o0 == 198 && o1 == 51 && o2 == 100) return false;      // TEST-NET-2
            if (o0 == 203 && o1 == 0 && o2 == 113) return false;       // TEST-NET-3
            if (o0 >= 240) return false;                               // Reserved 240.0.0.0/4
        } else if (b.length == 16) {
            int b0 = b[0] & 0xFF;
            int b1 = b[1] & 0xFF;
            int b2 = b[2] & 0xFF;
            int b3 = b[3] & 0xFF;
            if ((b0 & 0xFE) == 0xFC) return false;                     // ULA fc00::/7
            if (b0 == 0x20 && b1 == 0x01 && b2 == 0x0D && b3 == 0xB8) return false; // 2001:db8::/32
            if (b0 == 0x20 && b1 == 0x01 && b2 == 0x00 && b3 == 0x00) return false; // Teredo 2001::/32
            if (b0 == 0x20 && b1 == 0x01 && b2 <= 1) return false; // protocol assignments
            if (b0 == 0x3f && b1 == 0xff && (b2 & 0xf0) == 0) return false; // documentation
            if (b0 == 0x5f && b1 == 0) return false; // segment routing
            if (b0 == 0x20 && b1 == 0x02) return false;                // 6to4 2002::/16
            if (b0 == 0x01 && b1 == 0x00 && b2 == 0x00 && b3 == 0x00) return false; // Discard 0100::/64
            // NAT64: block RFC 8215 local-use 64:ff9b:1::/48; for RFC 6052 well-known 64:ff9b::/96,
            // validate the embedded IPv4 destination so IPv6-only mobile networks work for public hosts
            // while still blocking NAT64-encapsulated loopback/RFC1918/link-local SSRF targets!
            if (b0 == 0x00 && b1 == 0x64 && b2 == 0xFF && b3 == 0x9B) {
                if (b[4] == 0x00 && b[5] == 0x01) return false; // 64:ff9b:1::/48 local-use
                boolean wellKnown96 = true;
                for (int i = 4; i < 12; i++) {
                    if (b[i] != 0) {
                        wellKnown96 = false;
                        break;
                    }
                }
                if (wellKnown96) {
                    try {
                        byte[] v4 = {b[12], b[13], b[14], b[15]};
                        return isPublicAddress(InetAddress.getByAddress(v4));
                    } catch (IOException ignored) {
                        return false;
                    }
                }
                return false;
            }
            if (b0 == 0 && b1 == 0 && b2 == 0 && b3 == 0 && b[4] == 0 && b[5] == 0 && b[6] == 0
                    && b[7] == 0 && b[8] == -1 && b[9] == -1 && b[10] == 0 && b[11] == 0) return false;
            // IPv4-mapped IPv6 ::ffff:a.b.c.d and deprecated IPv4-compatible ::a.b.c.d
            boolean zeroPrefix10 = true;
            for (int i = 0; i < 10; i++) {
                if (b[i] != 0) {
                    zeroPrefix10 = false;
                    break;
                }
            }
            if (zeroPrefix10 && ((b[10] & 0xFF) == 0xFF && (b[11] & 0xFF) == 0xFF)) {
                try {
                    byte[] v4 = {b[12], b[13], b[14], b[15]};
                    return isPublicAddress(InetAddress.getByAddress(v4));
                } catch (IOException ignored) {
                    return false;
                }
            }
            if (zeroPrefix10 && b[10] == 0 && b[11] == 0) {
                // Exclude :: and ::1 (already caught above) and any non-public v4-compatible literal
                try {
                    byte[] v4 = {b[12], b[13], b[14], b[15]};
                    return isPublicAddress(InetAddress.getByAddress(v4));
                } catch (IOException ignored) {
                    return false;
                }
            }
        }
        return true;
    }

    static boolean looksLikeSupportedImage(byte[] data) {
        if (data == null || data.length < 12) return false;
        if ((data[0] & 0xFF) == 0x89 && data[1] == 'P' && data[2] == 'N' && data[3] == 'G') return true;
        if ((data[0] & 0xFF) == 0xFF && (data[1] & 0xFF) == 0xD8 && (data[2] & 0xFF) == 0xFF) return true;
        if (data[0] == 'G' && data[1] == 'I' && data[2] == 'F' && data[3] == '8') return true;
        return data[0] == 'R' && data[1] == 'I' && data[2] == 'F' && data[3] == 'F'
                && data[8] == 'W' && data[9] == 'E' && data[10] == 'B' && data[11] == 'P';
    }

    /**
     * Opens an HttpsURLConnection pinned to the previously resolved & validated public IP set
     * (enforcing both public-address validation and resolved-set membership even on Android OkHttp's
     * layered createSocket(Socket, ...) path), while preserving TLS SNI & hostname verification.
     */
    private static HttpsURLConnection openPinnedHttps(String urlStr, InetAddress[] validatedAddrs,
                                                      String userAgent) throws IOException {
        URI uri = URI.create(urlStr);
        String targetHost = uri.getHost();
        if (targetHost != null && targetHost.startsWith("[") && targetHost.endsWith("]")) {
            targetHost = targetHost.substring(1, targetHost.length() - 1);
        }
        if (uri.getPort() == 0 || uri.getPort() > 65535) throw new IOException("Invalid port");
        int targetPort = uri.getPort() > 0 ? uri.getPort() : 443;

        // The platform may connect TCP before invoking the layered TLS factory. Give it
        // only a validated numeric address, retaining the issuer authority for TLS and HTTP.
        java.net.ProxySelector selector = java.net.ProxySelector.getDefault();
        if (selector != null) {
            for (java.net.Proxy proxy : selector.select(uri)) {
                if (proxy.type() != java.net.Proxy.Type.DIRECT) {
                    throw new IOException("Cannot verify destination through configured proxy");
                }
            }
        }
        String peer = validatedAddrs[0].getHostAddress();
        String path = uri.getRawPath();
        String resource = (path == null || path.isEmpty() ? "/" : path)
                + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery());
        URL target = new URL("https", peer, targetPort, resource);
        HttpsURLConnection conn = (HttpsURLConnection) target.openConnection(java.net.Proxy.NO_PROXY);
        final String issuerHost = targetHost;
        javax.net.ssl.HostnameVerifier verifier = HttpsURLConnection.getDefaultHostnameVerifier();
        conn.setHostnameVerifier((ignored, session) -> verifier.verify(issuerHost, session));
        conn.setRequestProperty("Host", uri.getRawAuthority());
        conn.setUseCaches(false);
        conn.setSSLSocketFactory(new PinnedSSLSocketFactory(
                (SSLSocketFactory) SSLSocketFactory.getDefault(), validatedAddrs, targetHost, targetPort));
        conn.setRequestMethod("GET");
        conn.setInstanceFollowRedirects(false);
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(READ_TIMEOUT_MS);
        conn.setRequestProperty("User-Agent", userAgent);
        conn.setRequestProperty("Accept", "application/vnd.apple.pkpass, */*;q=0.8");
        return conn;
    }

    private static final class PinnedSSLSocketFactory extends SSLSocketFactory {
        private final SSLSocketFactory delegate;
        private final InetAddress primaryAddr;
        private final Set<InetAddress> allowedAddrs;
        private final String targetHost;
        private final int targetPort;

        PinnedSSLSocketFactory(SSLSocketFactory delegate, InetAddress[] validatedAddrs,
                               String targetHost, int targetPort) {
            this.delegate = delegate;
            this.primaryAddr = validatedAddrs[0];
            this.allowedAddrs = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(validatedAddrs)));
            this.targetHost = targetHost;
            this.targetPort = targetPort;
        }

        @Override public String[] getDefaultCipherSuites() { return delegate.getDefaultCipherSuites(); }
        @Override public String[] getSupportedCipherSuites() { return delegate.getSupportedCipherSuites(); }

        @Override
        public Socket createSocket(Socket s, String host, int port, boolean autoClose) throws IOException {
            // Verify BOTH public address AND membership in our pre-validated DNS answer set
            if (s != null && s.getInetAddress() != null) {
                InetAddress peer = s.getInetAddress();
                if (!isPublicAddress(peer) || !allowedAddrs.contains(peer)) {
                    try {
                        s.close();
                    } catch (IOException ignored) {
                        // Best effort close
                    }
                    throw new IOException("Blocked connection to unvalidated or non-public peer IP");
                }
            }
            return secureSocket(s, autoClose);
        }

        private Socket secureSocket(Socket raw, boolean autoClose) throws IOException {
            javax.net.ssl.SSLSocket ssl = (javax.net.ssl.SSLSocket)
                    delegate.createSocket(raw, targetHost, targetPort, autoClose);
            try {
                javax.net.ssl.SSLParameters params = ssl.getSSLParameters();
                params.setEndpointIdentificationAlgorithm("HTTPS");
                if (!targetHost.contains(":") && !targetHost.matches("[0-9.]+")) {
                    params.setServerNames(java.util.Collections.singletonList(new javax.net.ssl.SNIHostName(targetHost)));
                }
                ssl.setSSLParameters(params);
                ssl.setSoTimeout(READ_TIMEOUT_MS);
                // Complete TLS with issuer SNI before the HTTP stack sees the numeric route.
                ssl.startHandshake();
                return ssl;
            } catch (IOException | RuntimeException e) {
                ssl.close();
                throw e;
            }
        }

        @Override
        public Socket createSocket(String host, int port) throws IOException {
            return createPinned(null);
        }

        @Override
        public Socket createSocket(String host, int port, InetAddress localHost, int localPort) throws IOException {
            return createPinned(new InetSocketAddress(localHost, localPort));
        }

        @Override
        public Socket createSocket(InetAddress host, int port) throws IOException {
            return createPinned(null);
        }

        @Override
        public Socket createSocket(InetAddress addr, int port, InetAddress localAddr, int localPort) throws IOException {
            return createPinned(new InetSocketAddress(localAddr, localPort));
        }

        private Socket createPinned(InetSocketAddress localBind) throws IOException {
            Socket raw = new Socket();
            boolean wrapped = false;
            try {
                if (localBind != null) raw.bind(localBind);
                raw.connect(new InetSocketAddress(primaryAddr, targetPort), CONNECT_TIMEOUT_MS);
                Socket ssl = secureSocket(raw, true);
                wrapped = true;
                return ssl;
            } finally {
                if (!wrapped) {
                    try {
                        raw.close();
                    } catch (IOException ignored) {
                        // Best effort close
                    }
                }
            }
        }
    }

    static boolean sameOrigin(String urlA, String urlB) {
        try {
            URI a = URI.create(urlA);
            URI b = URI.create(urlB);
            if (a.getScheme() == null || b.getScheme() == null
                    || a.getHost() == null || b.getHost() == null) {
                return false;
            }
            int portA = a.getPort() > 0 ? a.getPort() : ("https".equalsIgnoreCase(a.getScheme()) ? 443 : 80);
            int portB = b.getPort() > 0 ? b.getPort() : ("https".equalsIgnoreCase(b.getScheme()) ? 443 : 80);
            return a.getScheme().equalsIgnoreCase(b.getScheme())
                    && a.getHost().equalsIgnoreCase(b.getHost())
                    && portA == portB;
        } catch (IllegalArgumentException ignored) {
            return false;
        }
    }

    private static String safeHost(String urlStr) {
        try {
            String h = URI.create(urlStr).getHost();
            return h == null ? "unknown" : h;
        } catch (IllegalArgumentException ignored) {
            return "unknown";
        }
    }

    private static String requireHttps(String urlStr) throws IOException {
        if (urlStr == null || urlStr.trim().isEmpty()) {
            throw new IOException("Empty URL");
        }
        try {
            URI uri = URI.create(urlStr.trim());
            String scheme = uri.getScheme();
            if (scheme == null || !scheme.equalsIgnoreCase("https") || uri.getHost() == null) {
                throw new IOException("Only HTTPS URLs are allowed");
            }
            if (uri.getPort() == 0 || uri.getPort() > 65535) throw new IOException("Invalid port");
            if (uri.getRawUserInfo() != null) {
                throw new IOException("URLs with embedded credentials are not allowed");
            }
            return uri.toString();
        } catch (IllegalArgumentException ex) {
            throw new IOException("Malformed URL", ex);
        }
    }

    private static boolean isRedirect(int status) {
        return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
    }

    private static byte[] readBounded(InputStream in, int maxBytes) throws IOException {
        if (in == null) {
            throw new IOException("Empty response body");
        }
        try (InputStream stream = in; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            long total = 0;
            while ((n = stream.read(buf)) != -1) {
                total += n;
                if (total > maxBytes) {
                    throw new IOException("Response exceeds maximum size (" + maxBytes + " bytes)");
                }
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }

    static String extractFilename(String contentDisposition) {
        if (contentDisposition == null) return null;
        String[] parts = contentDisposition.split(";");
        String fallback = null;
        for (String rawPart : parts) {
            String part = rawPart.trim();
            int eq = part.indexOf('=');
            if (eq <= 0) continue;
            String key = part.substring(0, eq).trim().toLowerCase(Locale.ROOT);
            String val = part.substring(eq + 1).trim();
            if (key.equals("filename*")) {
                int q1 = val.indexOf('\'');
                int q2 = q1 >= 0 ? val.indexOf('\'', q1 + 1) : -1;
                String encoded = q2 >= 0 ? val.substring(q2 + 1) : val;
                String decoded = WalletUrlParser.percentDecodeOnly(encoded);
                String clean = cleanFilename(decoded);
                if (clean != null) return clean;
            } else if (key.equals("filename") && fallback == null) {
                if (val.startsWith("\"") && val.endsWith("\"") && val.length() >= 2) {
                    val = val.substring(1, val.length() - 1);
                }
                fallback = cleanFilename(val);
            }
        }
        return fallback;
    }

    private static String cleanFilename(String value) {
        if (value == null) return null;
        int slash = Math.max(value.lastIndexOf('/'), value.lastIndexOf('\\'));
        if (slash >= 0) value = value.substring(slash + 1);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c >= 0x20 && c != 0x7F) {
                sb.append(c);
            }
        }
        String out = sb.toString().trim();
        return out.isEmpty() ? null : out;
    }
}
