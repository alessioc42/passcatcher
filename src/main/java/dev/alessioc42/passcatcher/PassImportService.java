package dev.alessioc42.passcatcher;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Unified, pure-Java import, refresh, and Apple Web Service polling service.
 * - Centralizes batch persistence (PassStore.saveBatch) across all import paths.
 * - Enforces strict unambiguous single-match PassIdentity validation on updates.
 * - Associates HTTP Last-Modified validators strictly with the resource URL that issued them
 *   and clears validators when replacement responses omit Last-Modified (RFC 9110 §13.1.3).
 * - Returns typed PassError codes with redacted, non-sensitive details so raw exception
 *   messages (URIs, file paths, tokens) never leak into user-facing UI.
 */
public final class PassImportService {
    public interface NetworkClient {
        PassFetcher.FetchResult fetchPass(String url) throws IOException;
        PassFetcher.FetchResult pollAppleWebService(PassModel pass) throws IOException;
    }

    public static final NetworkClient DEFAULT_NETWORK = new NetworkClient() {
        @Override
        public PassFetcher.FetchResult fetchPass(String url) throws IOException {
            return PassFetcher.fetchPass(url);
        }

        @Override
        public PassFetcher.FetchResult pollAppleWebService(PassModel pass) throws IOException {
            return PassFetcher.pollAppleWebService(pass);
        }
    };

    public enum PassError {
        NONE,
        NO_VALID_URL,
        UNSUPPORTED_URL,
        BRIDGE_UNWRAP_FAILED,
        ARCHIVE_READ_FAILED,
        JWT_DECODE_FAILED,
        JWT_TOO_MANY_OBJECTS,
        NETWORK_ERROR,
        HTTP_ERROR,
        NON_PASS_CONTENT,
        IDENTITY_MISSING,
        IDENTITY_MISMATCH,
        AMBIGUOUS_IDENTITY,
        CONFLICT_CONCURRENT,
        STORAGE_ERROR,
        NO_SOURCE_URL,
        WALLETPASSES_REFETCH_UNSUPPORTED,
        FILE_OPEN_FAILED,
        FILE_TOO_LARGE,
        PRIVATE_PATH_BLOCKED,
        UNEXPECTED_ERROR
    }

    public enum ConfirmationKind {
        NONE,
        WALLETPASSES_BRIDGE,
        NON_STANDARD_HOST,
        HTML_LANDING_PKPASS,
        CROSS_ORIGIN_REDIRECT
    }

    public static final class Outcome {
        public enum Kind {
            SAVED,
            STAGED_HANDOFF,
            NEEDS_CONFIRMATION,
            NOT_MODIFIED,
            ERROR
        }

        public final Kind kind;
        public final List<PassModel> savedPasses;
        public final TutuPassPackager.PackageResult handoffPackage;
        public final TutuPassPackager.Eligibility handoffEligibility;
        public final ConfirmationKind confirmationKind;
        public final String confirmDisplayUrl;
        public final String pendingUrl;
        public final String originalUrl;
        public final PassModel.SourceType pendingSourceType;
        public final List<String> outerChain;
        public final PassError errorCode;
        public final String errorDetail; // Sanitized, non-sensitive detail (e.g., HTTP code or content type)
        public final String errorMessage; // Safe English fallback (never raw exception text)

        private Outcome(Kind kind, List<PassModel> savedPasses,
                        TutuPassPackager.PackageResult handoffPackage,
                        TutuPassPackager.Eligibility handoffEligibility,
                        ConfirmationKind confirmationKind, String confirmDisplayUrl,
                        String pendingUrl, String originalUrl, PassModel.SourceType pendingSourceType,
                        List<String> outerChain, PassError errorCode, String errorDetail, String errorMessage) {
            this.kind = kind;
            this.savedPasses = savedPasses == null ? Collections.emptyList() : Collections.unmodifiableList(savedPasses);
            this.handoffPackage = handoffPackage;
            this.handoffEligibility = handoffEligibility;
            this.confirmationKind = confirmationKind == null ? ConfirmationKind.NONE : confirmationKind;
            this.confirmDisplayUrl = confirmDisplayUrl;
            this.pendingUrl = pendingUrl;
            this.originalUrl = originalUrl;
            this.pendingSourceType = pendingSourceType;
            this.outerChain = outerChain == null ? Collections.emptyList() : Collections.unmodifiableList(outerChain);
            this.errorCode = errorCode == null ? PassError.NONE : errorCode;
            this.errorDetail = errorDetail;
            this.errorMessage = errorMessage;
        }

        public static Outcome saved(List<PassModel> passes) {
            return saved(passes, null, null);
        }

        public static Outcome saved(List<PassModel> passes,
                                    TutuPassPackager.PackageResult handoffPackage,
                                    TutuPassPackager.Eligibility handoffEligibility) {
            return new Outcome(Kind.SAVED, passes, handoffPackage, handoffEligibility,
                    ConfirmationKind.NONE, null, null, null, null, null,
                    PassError.NONE, null, null);
        }

        public static Outcome stagedHandoff(List<PassModel> passes,
                                            TutuPassPackager.PackageResult handoffPackage,
                                            TutuPassPackager.Eligibility handoffEligibility) {
            return new Outcome(Kind.STAGED_HANDOFF, passes, handoffPackage, handoffEligibility,
                    ConfirmationKind.NONE, null, null, null, null, null,
                    PassError.NONE, null, null);
        }

        public static Outcome needsConfirmation(ConfirmationKind cKind, String pendingUrl,
                                                String originalUrl, PassModel.SourceType srcType,
                                                List<String> outerChain) {
            return new Outcome(Kind.NEEDS_CONFIRMATION, null, null, null, cKind, PassModel.redactUrl(pendingUrl),
                    pendingUrl, originalUrl, srcType, outerChain, PassError.NONE, null, null);
        }

        public static Outcome notModified() {
            return new Outcome(Kind.NOT_MODIFIED, null, null, null, ConfirmationKind.NONE, null, null, null, null, null,
                    PassError.NONE, null, null);
        }

        public static Outcome error(PassError code, String safeDetail, String fallbackMessage) {
            return new Outcome(Kind.ERROR, null, null, null, ConfirmationKind.NONE, null, null, null, null, null,
                    code, safeDetail, fallbackMessage);
        }

        public static Outcome error(PassError code, String fallbackMessage) {
            return error(code, null, fallbackMessage);
        }
    }

    private final PassStore store;
    private final NetworkClient network;

    public PassImportService(PassStore store) {
        this(store, DEFAULT_NETWORK);
    }

    public PassImportService(PassStore store, NetworkClient network) {
        this.store = store;
        this.network = network;
    }

    public enum HandoffMode {
        NONE,
        SAVE_AND_PACKAGE,
        PASS_THROUGH
    }

    public Outcome importFromText(String rawText, long nowMillis) {
        return importFromText(rawText, nowMillis, HandoffMode.NONE);
    }

    public Outcome importFromText(String rawText, long nowMillis, HandoffMode handoffMode) {
        if (rawText != null && rawText.length() > 524288) return Outcome.error(PassError.FILE_TOO_LARGE, "Input too large");
        String extracted = WalletUrlParser.extractInput(rawText);
        if (extracted == null) {
            return Outcome.error(PassError.NO_VALID_URL, "No valid HTTPS wallet URL or JWT found.");
        }
        WalletUrlParser.UrlKind kind = WalletUrlParser.classify(extracted);
        switch (kind) {
            case GOOGLE_WALLET_SAVE:
            case RAW_JWT:
                return importGoogleWalletJwt(extracted, nowMillis, handoffMode);
            case SAMSUNG_WALLET_LINK:
                return finalizeBatch(Collections.singletonList(
                        JwtPassParser.parseSamsungWalletLink(extracted, nowMillis)),
                        0, null, null, null, null, null, handoffMode);
            case HUAWEI_WALLET_LINK:
                return finalizeBatch(Collections.singletonList(
                        JwtPassParser.parseHuaweiWalletLink(extracted, nowMillis)),
                        0, null, null, null, null, null, handoffMode);
            case WALLETPASSES_BRIDGE: {
                String unwrapped = WalletUrlParser.unwrapWalletPassesBridge(extracted);
                if (unwrapped == null) {
                    return Outcome.error(PassError.BRIDGE_UNWRAP_FAILED, "Could not unwrap WalletPasses bridge URL.");
                }
                return Outcome.needsConfirmation(
                        ConfirmationKind.WALLETPASSES_BRIDGE,
                        unwrapped, unwrapped, PassModel.SourceType.WAAS_PKPASS,
                        Collections.singletonList(extracted));
            }
            case AIRSHIP_ADAPTIVE:
                return fetchAndImport(extracted, extracted, PassModel.SourceType.AIRSHIP_PKPASS,
                        Collections.emptyList(), true, nowMillis, handoffMode);
            case PASSKIT_ADAPTIVE:
                return fetchAndImport(extracted, extracted, PassModel.SourceType.WAAS_PKPASS,
                        Collections.emptyList(), true, nowMillis, handoffMode);
            case DIRECT_PKPASS:
                return fetchAndImport(extracted, extracted, PassModel.SourceType.WAAS_PKPASS,
                        Collections.emptyList(), false, nowMillis, handoffMode);
            case OTHER_HTTPS:
                return Outcome.needsConfirmation(
                        ConfirmationKind.NON_STANDARD_HOST,
                        extracted, extracted, PassModel.SourceType.WAAS_PKPASS,
                        Collections.emptyList());
            default:
                return Outcome.error(PassError.UNSUPPORTED_URL, "Unsupported URL format.");
        }
    }

    public Outcome fetchConfirmedUrl(String originalUrl, String targetUrl,
                                     PassModel.SourceType srcType, List<String> outerChain,
                                     boolean allowHtmlFollow, long nowMillis) {
        return fetchConfirmedUrl(originalUrl, targetUrl, srcType, outerChain, allowHtmlFollow, nowMillis, HandoffMode.NONE);
    }

    public Outcome fetchConfirmedUrl(String originalUrl, String targetUrl,
                                     PassModel.SourceType srcType, List<String> outerChain,
                                     boolean allowHtmlFollow, long nowMillis, HandoffMode handoffMode) {
        if (outerChain != null && outerChain.size() > 32) return Outcome.error(PassError.UNSUPPORTED_URL, "Too many redirects");
        switch (WalletUrlParser.classify(targetUrl)) {
            case GOOGLE_WALLET_SAVE:
            case SAMSUNG_WALLET_LINK:
            case HUAWEI_WALLET_LINK:
            case RAW_JWT:
            case WALLETPASSES_BRIDGE:
                return importFromText(targetUrl, nowMillis, handoffMode);
            default:
                return fetchAndImport(originalUrl, targetUrl, srcType, outerChain, allowHtmlFollow, nowMillis, handoffMode);
        }
    }

    public Outcome importLocalArchive(byte[] bytes, String filename, String sourceUri, long nowMillis) {
        return importLocalArchive(bytes, filename, sourceUri, nowMillis, HandoffMode.NONE);
    }

    public Outcome importLocalArchive(byte[] bytes, String filename, String sourceUri,
                                      long nowMillis, HandoffMode handoffMode) {
        try {
            List<PassModel> passes = PkPassParser.parseAnyBundle(
                    bytes, PassModel.SourceType.LOCAL_PKPASS, sourceUri, nowMillis);
            return finalizeBatch(passes, 0, null, filename, null, null, null, handoffMode);
        } catch (IOException | RuntimeException ex) {
            return Outcome.error(PassError.ARCHIVE_READ_FAILED, "Failed to read pass archive.");
        }
    }

    /**
     * Polls Apple Wallet / Order Web Service API and enforces strict unambiguous single-match
     * PassIdentity validation + optimistic revision check before replacing the stored pass.
     */
    public Outcome pollApplePass(PassModel existing, long nowMillis) {
        return pollApplePass(existing, nowMillis, null);
    }

    Outcome pollApplePass(PassModel existing, long nowMillis, String confirmed) {
        if (existing == null) {
            return Outcome.error(PassError.STORAGE_ERROR, "Pass not found.");
        }
        PassModel.PassIdentity expectedId = existing.getIdentity();
        if (!expectedId.isKnown()) {
            return Outcome.error(PassError.IDENTITY_MISSING, "Pass lacks stable issuer identity for safe polling.");
        }
        try {
            PassFetcher.FetchResult res = confirmed == null ? network.pollAppleWebService(existing) : fetchUpdateTarget(confirmed);
            Outcome pause = updateConsent(res, existing);
            if (pause != null) return pause;
            if (res.kind == PassFetcher.FetchResult.Kind.UNCHANGED) {
                return Outcome.notModified();
            }
            if (!PkPassParser.looksLikeZip(res.body)) {
                return Outcome.error(PassError.NON_PASS_CONTENT, safeContentType(res.contentType),
                        "Web service returned non-pass content.");
            }
            List<PassModel> parsed = PkPassParser.parseAnyBundle(
                    res.body, existing.sourceType, existing.sourceUrl, nowMillis);
            MatchResult match = findUniqueMatchingPass(parsed, expectedId, existing.isOrderPass);
            if (match.ambiguous) {
                return Outcome.error(PassError.AMBIGUOUS_IDENTITY,
                        "Polling returned multiple matching ticket identities; kept existing ticket untouched.");
            }
            if (match.pass == null) {
                return Outcome.error(PassError.IDENTITY_MISMATCH,
                        "Polling returned an unrelated pass identity; kept existing ticket untouched.");
            }
            copyPersistentMetadata(existing, match.pass, res);
            return persistUpdate(match.pass, existing.revision);
        } catch (PassExceptions.PassHttpException ex) {
            return Outcome.error(PassError.HTTP_ERROR, String.valueOf(ex.statusCode),
                    "Server returned an HTTP error (" + ex.statusCode + ").");
        } catch (PassExceptions.PassArchiveException ex) {
            return Outcome.error(PassError.ARCHIVE_READ_FAILED, "Downloaded pass archive is invalid.");
        } catch (IOException ex) {
            return Outcome.error(PassError.NETWORK_ERROR, "Network request failed.");
        } catch (RuntimeException ex) {
            return Outcome.error(PassError.ARCHIVE_READ_FAILED, "Failed to parse updated pass.");
        }
    }

    /**
     * Re-fetches an existing pass's sourceUrl using the SAME parser pipeline as importFromText,
     * requiring an unambiguous single PassIdentity match before overwriting.
     */
    private PassFetcher.FetchResult fetchUpdateTarget(String target) throws IOException {
        PassFetcher.FetchResult offline = PassFetcher.classifyRedirect(302, target, target, Collections.singletonList(target));
        return offline == null ? network.fetchPass(target) : offline;
    }

    private static Outcome updateConsent(PassFetcher.FetchResult res, PassModel existing) {
        String target = res.kind == PassFetcher.FetchResult.Kind.CONSENT ? res.finalUrl : null;
        if (res.kind == PassFetcher.FetchResult.Kind.BRIDGE) {
            target = WalletUrlParser.unwrapWalletPassesBridge(res.finalUrl);
            if (target == null) return Outcome.error(PassError.BRIDGE_UNWRAP_FAILED, "Invalid bridge");
        }
        if (target == null) return null;
        return Outcome.needsConfirmation(ConfirmationKind.CROSS_ORIGIN_REDIRECT, target,
                existing.sourceUrl, existing.sourceType, res.redirectChain);
    }

    public Outcome refetchPass(PassModel existing, long nowMillis) {
        return refetchPass(existing, nowMillis, null);
    }

    Outcome refetchPass(PassModel existing, long nowMillis, String confirmed) {
        String original = store.sourceFor(existing);
        if (original == null || original.isEmpty()) {
            return Outcome.error(PassError.NO_SOURCE_URL, "Pass has no source URL to re-fetch.");
        }
        PassModel.PassIdentity expectedId = existing.getIdentity();
        if (!expectedId.isKnown()) {
            return Outcome.error(PassError.IDENTITY_MISSING, "Cannot replace a pass without a stable identity.");
        }
        try {
            String target = confirmed == null ? original : confirmed;
            if (WalletUrlParser.classify(target) == WalletUrlParser.UrlKind.WALLETPASSES_BRIDGE) {
                String inner = WalletUrlParser.unwrapWalletPassesBridge(target);
                if (inner == null) return Outcome.error(PassError.BRIDGE_UNWRAP_FAILED, "Invalid bridge");
                return Outcome.needsConfirmation(ConfirmationKind.WALLETPASSES_BRIDGE, inner, existing.sourceUrl,
                        existing.sourceType, Collections.singletonList(target));
            }
            PassFetcher.FetchResult res = fetchUpdateTarget(target);
            Outcome pause = updateConsent(res, existing);
            if (pause != null) return pause;
            List<PassModel> candidates = interpretFetchResult(existing.sourceUrl, existing.sourceType, res, nowMillis);
            if (candidates == null) {
                if (allowsHtml(target, res)) {
                    WalletUrlParser.HtmlLinkHints hints = WalletUrlParser.extractLinksFromHtml(
                            new String(res.body, 0, Math.min(res.body.length, 524288), StandardCharsets.UTF_8), res.finalUrl);
                    String link = hints.pkpassUrl;
                    if (link != null) return Outcome.needsConfirmation(ConfirmationKind.HTML_LANDING_PKPASS,
                            link, existing.sourceUrl, existing.sourceType, res.redirectChain);
                    String offline = hints.googleWalletUrl != null ? hints.googleWalletUrl
                            : hints.samsungWalletUrl != null ? hints.samsungWalletUrl : hints.huaweiWalletUrl;
                    if (offline != null) {
                        PassFetcher.FetchResult embedded = PassFetcher.classifyRedirect(
                                302, res.finalUrl, offline, res.redirectChain);
                        if (embedded != null) {
                            candidates = interpretFetchResult(existing.sourceUrl, existing.sourceType, embedded, nowMillis);
                        }
                    }
                }
                if (candidates == null) return Outcome.error(PassError.NON_PASS_CONTENT,
                        safeContentType(res.contentType), "Endpoint returned non-pass content.");
            }

            MatchResult mr = findUniqueMatchingPass(candidates, expectedId, existing.isOrderPass);
            if (mr.ambiguous) return Outcome.error(PassError.AMBIGUOUS_IDENTITY, "Multiple matching tickets.");
            if (mr.pass == null) return Outcome.error(PassError.IDENTITY_MISMATCH, "No matching ticket.");
            PassModel match = mr.pass;
            copyPersistentMetadata(existing, match, res);
            return persistUpdate(match, existing.revision);
        } catch (PassExceptions.PassHttpException ex) {
            return Outcome.error(PassError.HTTP_ERROR, String.valueOf(ex.statusCode),
                    "Server returned an HTTP error (" + ex.statusCode + ").");
        } catch (PassExceptions.PassArchiveException ex) {
            return Outcome.error(PassError.ARCHIVE_READ_FAILED, "Downloaded pass archive is invalid.");
        } catch (IOException ex) {
            return Outcome.error(PassError.NETWORK_ERROR, "Network request failed.");
        } catch (RuntimeException ex) {
            return Outcome.error(PassError.ARCHIVE_READ_FAILED, "Failed to parse refreshed pass.");
        }
    }

    private Outcome importGoogleWalletJwt(String input, long nowMillis, HandoffMode handoffMode) {
        try {
            String jwt = WalletUrlParser.extractJwtFromInput(input);
            if (jwt == null) {
                return Outcome.error(PassError.JWT_DECODE_FAILED, "Could not find JWT in Google Wallet URL.");
            }
            List<PassModel> passes = JwtPassParser.parseJwtAll(jwt, input, nowMillis);
            return finalizeBatch(passes, 0, null, null, null, null, Collections.singletonList(input), handoffMode);
        } catch (PassExceptions.PassValidationException ex) {
            return Outcome.error(ex.errorCode, ex.safeDetail, "Google Wallet JWT validation failed.");
        } catch (RuntimeException ex) {
            return Outcome.error(PassError.JWT_DECODE_FAILED, "Could not decode Google Wallet JWT.");
        }
    }

    private Outcome persistUpdate(PassModel updated, long revision) {
        try {
            return Outcome.saved(Collections.singletonList(store.updateIfRevisionMatches(updated, revision)));
        } catch (PassStore.ConflictException ex) {
            return Outcome.error(PassError.CONFLICT_CONCURRENT, "Pass changed or was deleted concurrently.");
        } catch (IOException ex) {
            return Outcome.error(PassError.STORAGE_ERROR, "Could not save the updated pass.");
        }
    }

    private static boolean allowsHtml(String target, PassFetcher.FetchResult result) {
        return result.body != null && result.contentType != null
                && result.contentType.toLowerCase(Locale.ROOT).contains("html")
                && WalletUrlParser.classify(target) != WalletUrlParser.UrlKind.DIRECT_PKPASS
                && WalletUrlParser.classify(result.finalUrl) != WalletUrlParser.UrlKind.DIRECT_PKPASS;
    }

    private Outcome fetchAndImport(String originalUrl, String targetUrl, PassModel.SourceType srcType,
                                   List<String> outerChain, boolean allowHtmlFollow, long nowMillis,
                                   HandoffMode handoffMode) {
        try {
            PassFetcher.FetchResult res = network.fetchPass(targetUrl);
            List<String> mergedChain = mergeChains(outerChain, res.redirectChain);

            if (res.kind == PassFetcher.FetchResult.Kind.BRIDGE) {
                String unwrapped = WalletUrlParser.unwrapWalletPassesBridge(res.finalUrl);
                if (unwrapped == null) {
                    return Outcome.error(PassError.BRIDGE_UNWRAP_FAILED, "Redirected WalletPasses bridge could not be unwrapped.");
                }
                return Outcome.needsConfirmation(
                        ConfirmationKind.WALLETPASSES_BRIDGE,
                        unwrapped, originalUrl, srcType, mergedChain);
            }

            if (res.kind == PassFetcher.FetchResult.Kind.CONSENT) {
                return Outcome.needsConfirmation(
                        ConfirmationKind.CROSS_ORIGIN_REDIRECT,
                        res.finalUrl, originalUrl, srcType, mergedChain);
            }

            List<PassModel> parsed = interpretFetchResult(originalUrl, srcType, res, nowMillis);
            if (parsed != null) {
                return finalizeBatch(parsed, res.httpStatus, res.contentType, res.filename,
                        res.lastModified, res.finalUrl, mergedChain, handoffMode);
            }

            // HTML landing page fallback (resolves relative & protocol-relative <a href> against finalUrl)
            if (allowHtmlFollow && allowsHtml(targetUrl, res)) {
                int maxHtml = Math.min(res.body.length, 512 * 1024);
                String html = new String(res.body, 0, maxHtml, StandardCharsets.UTF_8);
                WalletUrlParser.HtmlLinkHints hints = WalletUrlParser.extractLinksFromHtml(html, res.finalUrl);
                if (hints.pkpassUrl != null) {
                    List<String> nextChain = new ArrayList<>(mergedChain);
                    nextChain.add(hints.pkpassUrl);
                    return Outcome.needsConfirmation(
                            ConfirmationKind.HTML_LANDING_PKPASS,
                            hints.pkpassUrl, originalUrl, srcType, nextChain);
                }
                if (hints.googleWalletUrl != null) {
                    String jwt = WalletUrlParser.extractJwtFromInput(hints.googleWalletUrl);
                    if (jwt != null) {
                        List<PassModel> gwPasses = JwtPassParser.parseJwtAll(jwt, originalUrl, nowMillis);
                        List<String> gwChain = new ArrayList<>(mergedChain);
                        gwChain.add(hints.googleWalletUrl);
                        return finalizeBatch(gwPasses, res.httpStatus, null, null, null, null, gwChain, handoffMode);
                    }
                }
                if (hints.samsungWalletUrl != null) {
                    PassModel sw = JwtPassParser.parseSamsungWalletLink(hints.samsungWalletUrl, nowMillis);
                    sw.sourceUrl = originalUrl;
                    List<String> swChain = new ArrayList<>(mergedChain);
                    swChain.add(hints.samsungWalletUrl);
                    return finalizeBatch(Collections.singletonList(sw), res.httpStatus, null, null, null, null, swChain, handoffMode);
                }
                if (hints.huaweiWalletUrl != null) {
                    PassModel hw = JwtPassParser.parseHuaweiWalletLink(hints.huaweiWalletUrl, nowMillis);
                    hw.sourceUrl = originalUrl;
                    List<String> hwChain = new ArrayList<>(mergedChain);
                    hwChain.add(hints.huaweiWalletUrl);
                    return finalizeBatch(Collections.singletonList(hw), res.httpStatus, null, null, null, null, hwChain, handoffMode);
                }
            }

            return Outcome.error(PassError.NON_PASS_CONTENT, safeContentType(res.contentType),
                    "Endpoint returned non-pass content.");
        } catch (PassExceptions.PassValidationException ex) {
            return Outcome.error(ex.errorCode, ex.safeDetail, "Could not parse wallet pass payload.");
        } catch (PassExceptions.PassHttpException ex) {
            return Outcome.error(PassError.HTTP_ERROR, String.valueOf(ex.statusCode),
                    "Server returned an HTTP error (" + ex.statusCode + ").");
        } catch (PassExceptions.PassArchiveException ex) {
            return Outcome.error(PassError.ARCHIVE_READ_FAILED, "Downloaded pass archive is invalid.");
        } catch (IOException ex) {
            return Outcome.error(PassError.NETWORK_ERROR, "Network request failed.");
        } catch (RuntimeException ex) {
            return Outcome.error(PassError.UNEXPECTED_ERROR, "Failed to process wallet pass.");
        }
    }

    /**
     * Single centralized batch persistence + optional Tutu companion packaging path.
     * In PASS_THROUGH mode, eligible passes are packaged directly for Tutu without writing to PassStore,
     * while ineligible passes (e.g. rotating TOTP tickets) are safely persisted in PassStore instead.
     */
    private Outcome finalizeBatch(List<PassModel> passes, int httpStatus, String contentType,
                                  String filename, String lastModified, String lastModifiedUrl,
                                  List<String> redirectChain, HandoffMode handoffMode) {
        if (passes == null || passes.isEmpty()) {
            return Outcome.error(PassError.UNEXPECTED_ERROR, "No pass data to save.");
        }
        HandoffMode mode = handoffMode == null ? HandoffMode.NONE : handoffMode;
        TutuPassPackager.Eligibility eligibility = null;
        TutuPassPackager.PackageResult pkg = null;
        if (mode != HandoffMode.NONE) {
            eligibility = TutuPassPackager.checkBatchEligibility(passes, null);
            if (eligibility.isExportable()) {
                try {
                    pkg = TutuPassPackager.packageBundle(passes, null, null);
                } catch (IOException ignored) {
                    eligibility = TutuPassPackager.Eligibility.PACKAGING_FAILED;
                    pkg = null;
                }
            }
            if (mode == HandoffMode.PASS_THROUGH && pkg != null) {
                for (PassModel p : passes) {
                    p.payload.originalPkpassBytes = null;
                    p.payload.sharedBundleSource = null;
                }
                return Outcome.stagedHandoff(passes, pkg, eligibility);
            }
        }
        // Keep full group tokens out of per-ticket metadata, including HTML landing pages.
        if (passes.size() > 1 && redirectChain != null) redirectChain = redactChainForMulti(redirectChain);
        for (PassModel p : passes) {
            if (httpStatus > 0) p.httpStatus = httpStatus;
            if (contentType != null) p.fetchContentType = contentType;
            if (filename != null) p.fetchFilename = filename;
            if (p.bundleSourceRef == null && lastModified != null && lastModifiedUrl != null) {
                p.lastModifiedHeader = lastModified;
                p.lastModifiedUrl = lastModifiedUrl;
            }
            if (redirectChain != null && !redirectChain.isEmpty()) {
                p.redirectChain = new ArrayList<>(redirectChain);
            }
        }
        try {
            return Outcome.saved(store.saveBatch(passes), pkg, eligibility);
        } catch (IOException ex) {
            return Outcome.error(PassError.STORAGE_ERROR, "Failed to save pass securely to local storage.");
        }
    }

    private List<PassModel> interpretFetchResult(String originalUrl, PassModel.SourceType srcType,
                                                 PassFetcher.FetchResult res, long nowMillis) throws IOException {
        if (res.kind == PassFetcher.FetchResult.Kind.GOOGLE) {
            String jwt = WalletUrlParser.extractJwtFromInput(res.finalUrl);
            if (jwt == null) {
                throw new IllegalArgumentException("Redirected Google Wallet URL contained no JWT");
            }
            return JwtPassParser.parseJwtAll(jwt, originalUrl, nowMillis);
        }
        if (res.kind == PassFetcher.FetchResult.Kind.SAMSUNG) {
            PassModel sw = JwtPassParser.parseSamsungWalletLink(res.finalUrl, nowMillis);
            sw.sourceUrl = originalUrl;
            return Collections.singletonList(sw);
        }
        if (res.kind == PassFetcher.FetchResult.Kind.HUAWEI) {
            PassModel hw = JwtPassParser.parseHuaweiWalletLink(res.finalUrl, nowMillis);
            hw.sourceUrl = originalUrl;
            return Collections.singletonList(hw);
        }
        if (PkPassParser.looksLikeZip(res.body)) {
            return PkPassParser.parseAnyBundle(res.body, srcType, originalUrl, nowMillis);
        }
        return null;
    }

    private static final class MatchResult {
        final PassModel pass;
        final boolean ambiguous;

        MatchResult(PassModel pass, boolean ambiguous) {
            this.pass = pass;
            this.ambiguous = ambiguous;
        }
    }

    private static MatchResult findUniqueMatchingPass(List<PassModel> candidates,
                                                      PassModel.PassIdentity expected,
                                                      boolean expectedIsOrder) {
        if (candidates == null) return new MatchResult(null, false);
        PassModel match = null;
        for (PassModel c : candidates) {
            if (c.isOrderPass == expectedIsOrder && expected.matches(c.getIdentity())) {
                if (match != null) {
                    return new MatchResult(null, true); // Ambiguous duplicate identity
                }
                match = c;
            }
        }
        return new MatchResult(match, false);
    }

    private static void copyPersistentMetadata(PassModel existing, PassModel updated, PassFetcher.FetchResult res) {
        boolean sharedSource = existing.bundleSourceRef != null || updated.bundleSourceRef != null;
        updated.id = existing.id;
        updated.bundleId = existing.bundleId;
        updated.bundleIndex = existing.bundleIndex;
        updated.bundleSize = existing.bundleSize;
        updated.bundleSourceRef = existing.bundleSourceRef;
        updated.sourceUrl = existing.sourceUrl;
        updated.payload.sharedBundleSource = null;
        updated.httpStatus = res.httpStatus;
        updated.fetchContentType = res.contentType != null ? res.contentType : existing.fetchContentType;
        updated.fetchFilename = res.filename != null ? res.filename : existing.fetchFilename;
        // RFC 9110 §13.1.3: strictly bind validator to replacement response's resource;
        // clear validator if the replacement representation omitted Last-Modified!
        if (!sharedSource && res.lastModified != null && !res.lastModified.isEmpty() && res.finalUrl != null) {
            updated.lastModifiedHeader = res.lastModified;
            updated.lastModifiedUrl = res.finalUrl;
        } else {
            updated.lastModifiedHeader = null;
            updated.lastModifiedUrl = null;
        }
        if (res.redirectChain != null && !res.redirectChain.isEmpty()) {
            updated.redirectChain = sharedSource
                    ? redactChainForMulti(res.redirectChain) : new ArrayList<>(res.redirectChain);
        }
    }

    private static String safeContentType(String contentType) {
        if (contentType == null) return "unknown";
        int semi = contentType.indexOf(';');
        String base = (semi >= 0 ? contentType.substring(0, semi) : contentType).trim();
        if (base.length() > 64) base = base.substring(0, 64);
        return base.isEmpty() ? "unknown" : base;
    }

    private static List<String> redactChainForMulti(List<String> chain) {
        List<String> out = new ArrayList<>(chain.size());
        for (String url : chain) {
            out.add(PassModel.redactUrl(url));
        }
        return out;
    }

    private static List<String> mergeChains(List<String> outer, List<String> inner) {
        List<String> merged = new ArrayList<>();
        if (outer != null) merged.addAll(outer);
        if (inner != null) {
            for (String s : inner) {
                if (!merged.contains(s)) merged.add(s);
            }
        }
        return merged;
    }
}
