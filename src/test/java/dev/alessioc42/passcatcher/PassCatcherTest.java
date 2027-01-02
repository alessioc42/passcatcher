package dev.alessioc42.passcatcher;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Self-contained unit test runner (zero external test JARs required).
 * Exits 0 on success, non-zero on failure.
 */
public final class PassCatcherTest {
    private static int passed = 0;

    public static void main(String[] args) throws Exception {
        if (args.length > 0 && "--dump-qr".equals(args[0])) {
            dumpQrMatrices();
            return;
        }

        testMiniJson();
        testReviewRegressions();
        testConversionAndBundles();
        testGroupSourcePrivacyAndRefresh();
        testPassModelColorsAndRoundTrip();
        testWalletUrlParser();
        testJwtPassParser();
        testPkPassParser();
        testPkPassSecurity();
        testExtractFilename();
        testSsrfAndImageChecks();
        testExtendedPlatformsAndBundles();
        testAllFixtures();
        testPassStoreTransactionalAndEncrypted();
        testImportServiceIdentityAndRefetch();
        testBatchAtomicityCacheAndRecovery();
        testGoogleRenderEncodingAndMultiObjectCap();
        testHttpValidatorScopingAndAmbiguousIdentity();
        testBarcodeRefreshGuardAndContrast();
        testV15HardeningAndEdgeCases();
        testV16Regressions();
        testV17TutuCompanion();
        testTotpRfc6238();
        testCode128Encoder();
        testQrEncoderBasics();
        passed += CompanionTest.run();

        System.out.println("ALL TESTS PASSED (" + passed + " assertions)");
    }

    private static String googleTickets(int count, String state) {
        java.util.StringJoiner tickets = new java.util.StringJoiner(",");
        for (int i = 1; i <= count; i++) {
            tickets.add("{\"id\":\"1.seat" + i + "\",\"state\":\"" + state
                    + "\",\"barcode\":{\"type\":\"QR_CODE\",\"value\":\"seat-" + i + "\"}}");
        }
        String body = "{\"payload\":{\"eventTicketObjects\":[" + tickets + "]}}";
        return "https://pay.google.com/gp/v/save/eyJhbGciOiJSUzI1NiJ9."
                + Base64.getUrlEncoder().withoutPadding().encodeToString(body.getBytes(StandardCharsets.UTF_8))
                + ".sig";
    }

    private static void testConversionAndBundles() throws Exception {
        java.io.File root = java.nio.file.Files.createTempDirectory("pc-conversion").toFile();
        try {
            PassStore store = PassStore.createUnencryptedForTest(root);
            PassImportService service = new PassImportService(store);
            PassImportService.HandoffMode mode = PassImportService.HandoffMode.PASS_THROUGH;
            for (String state : new String[]{"EXPIRED", "INACTIVE", "COMPLETED"}) {
                PassImportService.Outcome out = service.importFromText(googleTickets(1, state), 1L, mode);
                assertEq(PassImportService.Outcome.Kind.SAVED, out.kind, state + " kept locally");
                assertEq(null, out.handoffPackage, state + " never forwarded without an end date");
                assertEq(TutuPassPackager.Eligibility.UNSUPPORTED_LIFECYCLE, out.handoffEligibility, state);
                PassModel p = store.load(out.savedPasses.get(0).id);
                p.expirationDate = "2999-01-01T00:00:00Z";
                assertEq(TutuPassPackager.Eligibility.UNSUPPORTED_LIFECYCLE,
                        TutuPassPackager.checkEligibility(p, false), state + " overrides future date");
                p.expirationDate = "2001-01-01T00:00:00Z";
                if (state.equals("INACTIVE")) {
                    assertEq(TutuPassPackager.Eligibility.UNSUPPORTED_LIFECYCLE,
                            TutuPassPackager.checkEligibility(p, false), "inactive is not expired");
                } else {
                    byte[] bytes = TutuPassPackager.packageSingle(p, null, null).bytes;
                    PassModel parsed = PkPassParser.parse(bytes, PassModel.SourceType.LOCAL_PKPASS, null, 1L);
                    assertEq(p.expirationDate, parsed.expirationDate, state + " preserves real expiry");
                }
            }
            PassImportService.Outcome cancelled = service.importFromText(googleTickets(1, "CANCELLED"), 1L, mode);
            assertTrue(PkPassParser.parse(cancelled.handoffPackage.bytes, PassModel.SourceType.LOCAL_PKPASS,
                    null, 1L).voided, "cancelled passes still carry the voided flag");
            for (int count : new int[]{20, 21, 50}) {
                PassImportService.Outcome out = service.importFromText(googleTickets(count, "ACTIVE"), 1L, mode);
                assertEq(PassImportService.Outcome.Kind.STAGED_HANDOFF, out.kind, "package " + count);
                PassImportService.Outcome restored = service.importLocalArchive(out.handoffPackage.bytes,
                        "test.pkpasses", null, 2L);
                assertEq(count, restored.savedPasses.size(), "reopen " + count);
                assertEq("seat-" + count, restored.savedPasses.get(count - 1).barcodeValue, "last code " + count);
            }
            ByteArrayOutputStream tooMany = new ByteArrayOutputStream();
            try (ZipOutputStream zip = new ZipOutputStream(tooMany)) {
                byte[] item = buildZip(new String[][]{{"pass.json", "{}"}});
                for (int i = 0; i < 51; i++) {
                    zip.putNextEntry(new ZipEntry(i + ".pkpass"));
                    zip.write(item);
                    zip.closeEntry();
                }
            }
            assertEq(PassImportService.PassError.ARCHIVE_READ_FAILED,
                    service.importLocalArchive(tooMany.toByteArray(), "large.pkpasses", null, 1L).errorCode,
                    "archive count remains bounded");
            String previous = null;
            for (int i = 1; i <= 2; i++) {
                byte[] train = buildZip(new String[][]{{"main.json", "{\"description\":\"Train " + i + "\"}"}});
                PassImportService.Outcome auto = service.importLocalArchive(train, "train.espass", null, 1L,
                        PassImportService.HandoffMode.SAVE_AND_PACKAGE);
                PassModel saved = store.load(auto.savedPasses.get(0).id);
                String serial = PkPassParser.parse(auto.handoffPackage.bytes,
                        PassModel.SourceType.LOCAL_PKPASS, null, 1L).serialNumber;
                assertTrue(serial != null && !serial.equals(previous), "distinct fallback serial");
                assertEq(serial, PkPassParser.parse(TutuPassPackager.packageSingle(saved, null, null).bytes,
                        PassModel.SourceType.LOCAL_PKPASS, null, 1L).serialNumber, "stable across re-export");
                previous = serial;
            }
        } finally {
            deleteDirRecursive(root);
        }
    }

    private static void testGroupSourcePrivacyAndRefresh() throws Exception {
        java.io.File root = java.nio.file.Files.createTempDirectory("pc-group").toFile();
        try {
            PassStore store = PassStore.createUnencryptedForTest(root);
            String link = googleTickets(2, "ACTIVE");
            String provider = "https://pub1.pskt.io/review";
            int[] requests = {0};
            PassImportService service = new PassImportService(store, new PassImportService.NetworkClient() {
                @Override public PassFetcher.FetchResult fetchPass(String url) {
                    assertEq(provider, url, "request uses original provider link");
                    requests[0]++;
                    return PassFetcher.FetchResult.redirect(PassFetcher.FetchResult.Kind.GOOGLE, 302, link,
                            java.util.Arrays.asList(url, link));
                }
                @Override public PassFetcher.FetchResult pollAppleWebService(PassModel p) {
                    throw new AssertionError("Unexpected poll");
                }
            });
            for (String source : new String[]{link, provider}) {
                java.util.List<PassModel> tickets = service.importFromText(source, 1L).savedPasses;
                PassModel first = tickets.get(0);
                PassModel second = store.load(tickets.get(1).id);
                assertEq(source, store.sourceFor(second), "resolve full source from sibling");
                if (source.equals(provider)) {
                    assertEq(PassImportService.Outcome.Kind.SAVED, service.refetchPass(second, 2L).kind,
                            "refresh provider redirect");
                    second = store.load(second.id);
                    assertEq(2L, second.revision, "provider refresh committed");
                    assertEq("seat-2", second.barcodeValue, "refresh selects intended member");
                    assertTrue(!second.redirectChain.contains(link), "no full group token in refreshed metadata");
                    assertEq(provider, store.sourceFor(second), "refresh preserves source reference");
                }
                assertEq(PassStore.DeleteResult.RECOVERED, store.deleteIfStillUnreadable(first.id),
                        "recovery skips readable sibling");
                assertEq(source, store.sourceFor(second), "skipped deletion preserves shared link");
                store.deleteOrThrow(first.id);
                assertTrue(!new java.io.File(root, ".bundles/" + first.bundleSourceRef).exists(),
                        "group source removed on first deletion");
                store.invalidateCache();
                assertEq(null, store.sourceFor(second), "no group link after deletion");
                assertEq(PassImportService.PassError.NO_SOURCE_URL, service.refetchPass(second, 3L).errorCode,
                        "no refresh of redacted string");
                assertEq("seat-2", store.load(second.id).barcodeValue, "sibling still readable");
                assertEq(1, store.listSummaries().get(0).bundleSize, "no stale count on home screen");
                store.deleteOrThrow(second.id);
            }
            // Simulate an older installation where only the ticket directory was deleted.
            java.util.List<PassModel> legacy = service.importFromText(link, 4L).savedPasses;
            deleteDirRecursive(new java.io.File(root, legacy.get(0).id));
            store.invalidateCache();
            assertEq(null, store.sourceFor(legacy.get(1)), "incomplete legacy group cannot reveal old link");
            deleteDirRecursive(new java.io.File(root, legacy.get(1).id));
            store.invalidateCache();
            assertEq(null, store.sourceFor(legacy.get(1)), "stale reference cannot reveal an orphaned token");
            assertEq(2, requests[0], "only provider import and refresh used network");
        } finally {
            deleteDirRecursive(root);
        }
    }

    private static void testReviewRegressions() throws Exception {
        String signed = "https://mobilepass.cineworld.co.uk/v1/Passes/pass.uk.co.cineworld.event.ticket?serialNumber=a)b,.";
        assertEq(signed, WalletUrlParser.extractInput(signed), "standalone signed URL unchanged");
        for (String url : new String[]{
                "https://mobilepass.cineworld.co.uk/v1/Passes/pass%2euk.co.cineworld.event.ticket",
                "https://mobilepass.cineworld.co.uk/v1/Passes/pass.uk.co.cineworld.event%3fticket",
                "https://wallet-api.asnapieu.com/v1%2Fpass/adaptive/id"}) {
            assertEq(WalletUrlParser.UrlKind.OTHER_HTTPS, WalletUrlParser.classify(url), "ambiguous path " + url);
        }
        assertThrows(() -> MiniJson.stringify(java.util.Collections.nCopies(100, "123456789"), 64),
                "aggregate JSON budget");
        assertThrows(() -> MiniJson.stringify(repeat("\n", 33), 64), "escaped JSON budget");
        PassModel p = new PassModel();
        p.sourceType = PassModel.SourceType.GOOGLE_WALLET_JWT;
        p.barcodeValue = "1234567890123";
        for (String format : new String[]{"EAN_13", "EAN_8", "UPC_A", "DATA_MATRIX"}) {
            p.barcodeFormat = format;
            assertEq(TutuPassPackager.Eligibility.UNSUPPORTED_BARCODE,
                    TutuPassPackager.checkEligibility(p, false), "never silently drop " + format);
        }
        p.barcodeFormat = "QR_CODE";
        p.barcodeEncoding = "not-a-charset";
        assertEq(TutuPassPackager.Eligibility.UNSUPPORTED_BARCODE,
                TutuPassPackager.checkEligibility(p, false), "unknown barcode encoding");
        p.barcodeEncoding = "US-ASCII";
        p.barcodeValue = "ä";
        assertEq(TutuPassPackager.Eligibility.UNSUPPORTED_BARCODE,
                TutuPassPackager.checkEligibility(p, false), "unencodable barcode");
        p.barcodeValue = repeat("x", TutuPassPackager.MAX_VALUE_CHARS + 1);
        assertEq(TutuPassPackager.Eligibility.UNSUPPORTED_BARCODE,
                TutuPassPackager.checkEligibility(p, false), "overlong barcode cannot be truncated");
        p.sourceType = PassModel.SourceType.LOCAL_PKPASS;
        p.payload.originalPkpassBytes = new byte[TutuPassPackager.MAX_ARCHIVE_BYTES + 1];
        assertEq(TutuPassPackager.Eligibility.OVERSIZED_ORIGINAL,
                TutuPassPackager.checkBatchEligibility(java.util.Collections.singletonList(p), null),
                "oversize archive cannot lose its signature");
        try {
            TutuPassPackager.packageSingle(p, null, null);
            throw new AssertionError("Original was replaced with a synthesis");
        } catch (IOException expected) { passed++; }
    }

    private static void testMiniJson() {
        Map<String, Object> obj = MiniJson.parseObject(
                "{\"a\":1,\"b\":2.5,\"c\":true,\"d\":null,\"e\":\"hi\\n\\\"u\\u00e9\",\"f\":[1,2,3]}");
        assertEq(1L, obj.get("a"), "int");
        assertEq(new java.math.BigDecimal("2.5"), obj.get("b"), "float");
        assertEq(Boolean.TRUE, obj.get("c"), "bool");
        assertEq(null, obj.get("d"), "null");
        assertEq("hi\n\"u\u00e9", obj.get("e"), "escape+unicode");

        String pretty = MiniJson.prettyPrint(obj);
        Map<String, Object> reparsed = MiniJson.parseObject(pretty);
        assertEq(MiniJson.stringify(obj), MiniJson.stringify(reparsed), "pretty round-trip");

        assertThrows(() -> MiniJson.parse("{\"a\":1} trailing"), "trailing chars");
        assertThrows(() -> MiniJson.parse("\"\\u+041\""), "reject signed unicode escape");
        assertThrows(() -> MiniJson.parse("\"\\u-001\""), "reject negative unicode escape");
        StringBuilder deep = new StringBuilder();
        for (int i = 0; i < 80; i++) deep.append('[');
        for (int i = 0; i < 80; i++) deep.append(']');
        assertThrows(() -> MiniJson.parse(deep.toString()), "max nesting depth");
    }

    private static void testPassModelColorsAndRoundTrip() {
        assertEq(0xFF112233, PassModel.parseColor("#112233"), "hex6");
        assertEq(0xFFFFFFFF, PassModel.parseColor("#fff"), "hex3");
        assertEq(0xFF0A141E, PassModel.parseColor("rgb(10, 20, 30)"), "rgb");
        assertEq(0xFF000000, PassModel.parseColor("#000000"), "black");
        assertEq(null, PassModel.parseColor("#-12345"), "reject signed hex color");
        assertTrue(PassModel.isDarkColor(0xFF000000), "black is dark");
        assertTrue(!PassModel.isDarkColor(0xFFFFFFFF), "white is light");

        PassModel p = new PassModel();
        p.id = "abc-123";
        p.interceptedAtMillis = 1700000000000L;
        p.sourceType = PassModel.SourceType.AIRSHIP_PKPASS;
        p.sourceUrl = "https://wallet-api.asnapieu.com/v1/pass/adaptive/TEST1234";
        p.httpStatus = 200;
        p.title = "Sample Event";
        p.backgroundColor = 0xFF123456;
        p.barcodeValue = "TESTQR99";
        p.barcodeFormat = "PKBarcodeFormatQR";
        p.redirectChain.add("https://wallet-api.asnapieu.com/v1/pass/adaptive/TEST1234");
        p.fields.add(new PassModel.PassField("Primary", "Seat", "A12"));
        p.archiveEntries.add(new PassModel.ArchiveEntryInfo("pass.json", 512));

        // WCAG 2.1 contrast & URL redaction
        assertTrue(PassModel.contrastRatio(0xFFFFFFFF, 0xFF000000) > 20.9, "WCAG max contrast");
        assertTrue(PassModel.contrastRatio(0xFF808080, 0xFF808080) < 1.01, "WCAG identical color contrast");
        String redacted = PassModel.redactUrl("https://pay.google.com/gp/v/save/eyJSECRET_TOKEN_1234567890?x=1");
        assertTrue(redacted.startsWith("https://pay.google.com/gp/v/save/"), "redacted keeps known constant prefix");
        assertTrue(!redacted.contains("SECRET_TOKEN"), "redacted hides bearer JWT");
        String redactedShort = PassModel.redactUrl("https://pub1.pskt.io/XYZ99?ref=1");
        assertTrue(!redactedShort.contains("XYZ99"), "redacted hides short PassKit token segment");
        assertTrue(redactedShort.startsWith("https://pub1.pskt.io/"), "redacted keeps scheme+host");

        String meta = MiniJson.stringify(p.toMetadataMap());
        PassModel restored = PassModel.fromMetadataMap(MiniJson.parseObject(meta));
        assertEq(p.id, restored.id, "round-trip id");
        assertEq(p.sourceType, restored.sourceType, "round-trip sourceType");
        assertEq(p.backgroundColor, restored.backgroundColor, "round-trip color");
        assertEq("A12", restored.fields.get(0).value, "round-trip field");
        assertEq(512L, restored.archiveEntries.get(0).size, "round-trip entry size");
    }

    private static void testWalletUrlParser() {
        String adaptive = "https://wallet-api.asnapieu.com/v1/pass/adaptive/AbCdEf12345";
        assertEq(WalletUrlParser.UrlKind.AIRSHIP_ADAPTIVE, WalletUrlParser.classify(adaptive), "classify adaptive");

        String gw = "https://pay.google.com/gp/v/save/eyJhbGciOiJSUzI1NiJ9.eyJ0ZXN0IjoxMjM0fQ.sig";
        assertEq(WalletUrlParser.UrlKind.GOOGLE_WALLET_SAVE, WalletUrlParser.classify(gw), "classify gw");
        assertEq(WalletUrlParser.UrlKind.INVALID, WalletUrlParser.classify("http://pay.google.com/gp/v/save/abc"), "reject http");

        String emailText = "Your ticket is ready! Open " + adaptive + ". Enjoy the show!";
        assertEq(adaptive, WalletUrlParser.extractInput(emailText), "extract from email");

        String gwEmail = "Save pass: " + gw + "!";
        assertEq(gw, WalletUrlParser.extractInput(gwEmail), "extract gw from email");
        assertEq("eyJhbGciOiJSUzI1NiJ9.eyJ0ZXN0IjoxMjM0fQ.sig", WalletUrlParser.extractJwtFromInput(gw), "extract jwt");
        assertThrows(() -> WalletUrlParser.decodeJwt("aaaa.bbbb.cccc.dddd"), "reject 4-part jwt");
        assertEq(adaptive, WalletUrlParser.extractInput("Link: " + adaptive + "\u201D"), "strip smart quote");
    }

    private static void testJwtPassParser() {
        String header = "{\"alg\":\"RS256\"}";
        String payload = "{"
                + "\"iss\":\"issuer@example.iam.gserviceaccount.com\","
                + "\"typ\":\"savetowallet\","
                + "\"iat\":1700000000,"
                + "\"payload\":{\"eventTicketObjects\":[{"
                + "\"id\":\"obj-1\","
                + "\"classId\":\"cls-1\","
                + "\"state\":\"active\","
                + "\"hexBackgroundColor\":\"#102030\","
                + "\"barcode\":{\"type\":\"qrCode\",\"value\":\"SYNTH99\",\"alternateText\":\"SYNTH99\"},"
                + "\"seatInfo\":{"
                + "\"section\":{\"defaultValue\":{\"value\":\"Hall 7\"}},"
                + "\"seat\":{\"defaultValue\":{\"value\":\"B4,B5\"}}},"
                + "\"reservationInfo\":{\"confirmationCode\":\"SYNTH99\"},"
                + "\"validTimeInterval\":{\"end\":{\"date\":\"2027-01-01T20:00:00.000Z\"}},"
                + "\"merchantLocations\":[{\"latitude\":50.11,\"longitude\":8.68}],"
                + "\"heroImage\":{\"sourceUri\":{\"uri\":\"https://example.com/hero.png\"}}"
                + "}]}}";
        Base64.Encoder enc = Base64.getUrlEncoder().withoutPadding();
        String jwt = enc.encodeToString(header.getBytes(StandardCharsets.UTF_8)) + "."
                + enc.encodeToString(payload.getBytes(StandardCharsets.UTF_8)) + ".fakesig";

        PassModel pass = JwtPassParser.parseJwt(jwt, "https://pay.google.com/gp/v/save/" + jwt, 1234L);
        assertEq("Google Event Ticket", pass.passType, "jwt passType");
        assertEq("SYNTH99", pass.barcodeValue, "jwt barcodeValue");
        assertEq("qrCode", pass.barcodeFormat, "jwt barcodeFormat");
        assertEq(0xFF102030, pass.backgroundColor, "jwt bg color");
        assertEq("Hall 7", pass.title, "jwt title fallback section");
        assertEq("Seat B4,B5", pass.subtitle, "jwt subtitle seat");
        assertEq("https://example.com/hero.png", pass.heroImageUrl, "jwt heroImageUrl");
        assertTrue(pass.payload.rawJson.contains("SYNTH99"), "jwt rawJson contains barcode");
    }

    private static void testPkPassParser() throws IOException {
        String passJson = "{"
                + "\"formatVersion\":1,"
                + "\"organizationName\":\"Example Cinema\","
                + "\"description\":\"Test Movie Ticket\","
                + "\"logoText\":\"Example\","
                + "\"serialNumber\":\"SN-42\","
                + "\"backgroundColor\":\"rgb(20, 30, 40)\","
                + "\"foregroundColor\":\"rgb(255, 255, 255)\","
                + "\"barcodes\":[{\"message\":\"PKTEST77\",\"format\":\"PKBarcodeFormatQR\",\"altText\":\"PKTEST77\"}],"
                + "\"eventTicket\":{"
                + "\"primaryFields\":[{\"key\":\"title\",\"label\":\"EVENT\",\"value\":\"Dune Test\"}],"
                + "\"secondaryFields\":[{\"key\":\"seat\",\"label\":\"SEAT\",\"value\":\"K12\"}]"
                + "}}";
        byte[] zip = buildZip(new String[][]{
                {"pass.json", passJson},
                {"logo.png", "PNG1"},
                {"logo@2x.png", "PNG2"},
                {"logo@3x.png", "PNG3"},
                {"manifest.json", "{}"},
                {"signature", "SIG"}
        });

        PassModel pass = PkPassParser.parse(zip, PassModel.SourceType.AIRSHIP_PKPASS,
                "https://wallet-api.asnapieu.com/v1/pass/adaptive/TEST", 9999L);
        assertEq("Test Movie Ticket", pass.title, "pkpass title");
        assertEq("Example Cinema", pass.organization, "pkpass org");
        assertEq(0xFF141E28, pass.backgroundColor, "pkpass rgb color");
        assertEq("PKTEST77", pass.barcodeValue, "pkpass barcode");
        assertEq("PNG3", new String(pass.payload.extractedImages.get("logo.png"), StandardCharsets.UTF_8), "prefers @3x image");
        assertEq(6, pass.archiveEntries.size(), "archive entry count");

        String dateField = "{\"dateStyle\":\"PKDateStyleMedium\",\"value\":\"2026-12-31T00:00:00Z\"}";
        String timestamp = "{\"value\":\"2026-12-31T00:00:00+02:00\"}";
        byte[] dateZip = buildZip(new String[][]{{"pass.json",
                "{\"generic\":{\"primaryFields\":[" + dateField + "," + timestamp + "]}}"}});
        PassModel dates = PkPassParser.parse(dateZip, PassModel.SourceType.LOCAL_PKPASS, "file:///test.pkpass", 0L);
        assertEq("2026-12-31", dates.fields.get(0).value, "date-only keeps issuer calendar day");
        assertEq("2026-12-31T00:00:00+02:00", dates.fields.get(1).value, "midnight remains a timestamp");

        // Localized fallback + honor first supported barcode
        String locJson = "{"
                + "\"description\":\"Localized Ticket\","
                + "\"barcodes\":["
                + "{\"message\":\"123456\",\"format\":\"PKBarcodeFormatCode128\"},"
                + "{\"message\":\"QRSECOND\",\"format\":\"PKBarcodeFormatQR\"}"
                + "]}";
        byte[] locZip = buildZip(new String[][]{
                {"pass.json", locJson},
                {"de.lproj/logo.png", "DELOGO"}
        });
        PassModel locPass = PkPassParser.parse(locZip, PassModel.SourceType.LOCAL_PKPASS, "file:///loc.pkpass", 1L);
        assertEq("123456", locPass.barcodeValue, "honors issuer barcode order");
        assertEq("DELOGO", new String(locPass.payload.extractedImages.get("logo.png"), StandardCharsets.UTF_8), "localized lproj fallback");
    }

    private static void testPkPassSecurity() throws IOException {
        assertEq(null, PkPassParser.sanitizeEntryName("../evil.json"), "reject parent traversal");
        assertEq(null, PkPassParser.sanitizeEntryName("/etc/passwd"), "reject absolute path");
        assertEq(null, PkPassParser.sanitizeEntryName("dir\\evil"), "reject backslash");
        assertEq(null, PkPassParser.sanitizeEntryName("bad\nname.txt"), "reject newline");
        assertEq(null, PkPassParser.sanitizeEntryName("bad\u202Etxt.png"), "reject bidi override");
        assertEq("pass.json", PkPassParser.sanitizeEntryName("pass.json"), "allow normal file");

        byte[] malicious = buildZip(new String[][]{{"../escape.txt", "boom"}});
        assertThrows(() -> {
            try {
                PkPassParser.parse(malicious, PassModel.SourceType.LOCAL_PKPASS, "file:///bad.pkpass", 0L);
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        }, "zip slip rejected");

        byte[] missingJson = buildZip(new String[][]{{"foo.txt", "bar"}});
        assertThrows(() -> {
            try {
                PkPassParser.parse(missingJson, PassModel.SourceType.LOCAL_PKPASS, "file:///nojson.pkpass", 0L);
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        }, "missing pass.json rejected");

        assertThrows(() -> {
            try {
                PkPassParser.parse("not a zip".getBytes(StandardCharsets.UTF_8),
                        PassModel.SourceType.LOCAL_PKPASS, "file:///bad.pkpass", 0L);
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        }, "non-zip rejected");
    }

    private static void testExtractFilename() {
        assertEq("34860653.pkpass", PassFetcher.extractFilename("attachment;filename=34860653.pkpass"), "plain filename");
        assertEq("ticket.pkpass", PassFetcher.extractFilename("attachment; filename=\"ticket.pkpass\"; foo=bar"), "quoted filename");
        assertEq("evil.pkpass", PassFetcher.extractFilename("attachment; filename=\"../../evil.pkpass\""), "strip path");
        assertEq("my ticket.pkpass", PassFetcher.extractFilename("attachment; filename*=UTF-8''my%20ticket.pkpass"), "rfc5987 filename*");
        assertEq("a.pkpass", PassFetcher.extractFilename("attachment; xfilename=nope.txt; filename=a.pkpass"), "exact param match");
        assertEq(null, PassFetcher.extractFilename(null), "null disposition");
    }

    private static void testSsrfAndImageChecks() throws Exception {
        assertTrue(!PassFetcher.isPublicAddress(java.net.InetAddress.getByName("127.0.0.1")), "block loopback v4");
        assertTrue(!PassFetcher.isPublicAddress(java.net.InetAddress.getByName("10.0.0.1")), "block rfc1918 10/8");
        assertTrue(!PassFetcher.isPublicAddress(java.net.InetAddress.getByName("192.168.1.5")), "block rfc1918 192.168/16");
        assertTrue(!PassFetcher.isPublicAddress(java.net.InetAddress.getByName("169.254.169.254")), "block link-local");
        assertTrue(!PassFetcher.isPublicAddress(java.net.InetAddress.getByName("100.64.0.1")), "block cgnat");
        assertTrue(!PassFetcher.isPublicAddress(java.net.InetAddress.getByName("::1")), "block loopback v6");
        assertTrue(!PassFetcher.isPublicAddress(java.net.InetAddress.getByName("fc00::1")), "block ula v6");
        assertTrue(!PassFetcher.isPublicAddress(java.net.InetAddress.getByName("::ffff:127.0.0.1")), "block v4-mapped loopback");
        assertTrue(!PassFetcher.isPublicAddress(java.net.InetAddress.getByName("::127.0.0.1")), "block v4-compatible loopback");
        assertTrue(!PassFetcher.isPublicAddress(java.net.InetAddress.getByName("0100::1")), "block discard-only 0100::/64");
        assertTrue(!PassFetcher.isPublicAddress(java.net.InetAddress.getByName("64:ff9b:1::1")), "block local-use NAT64");
        assertTrue(!PassFetcher.isPublicAddress(java.net.InetAddress.getByName("64:ff9b::127.0.0.1")), "block NAT64 loopback SSRF");
        assertTrue(!PassFetcher.isPublicAddress(java.net.InetAddress.getByName("64:ff9b::10.0.0.1")), "block NAT64 RFC1918 SSRF");
        assertTrue(PassFetcher.isPublicAddress(java.net.InetAddress.getByName("64:ff9b::93.184.216.34")), "allow well-known NAT64 public IPv4");
        assertTrue(PassFetcher.isPublicAddress(java.net.InetAddress.getByName("93.184.216.34")), "allow public v4");

        byte[] fakePng = {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 0};
        assertTrue(PassFetcher.looksLikeSupportedImage(fakePng), "png magic ok");
        assertTrue(!PassFetcher.looksLikeSupportedImage("<html>not an image</html>".getBytes(StandardCharsets.UTF_8)), "reject html as image");
    }

    private static void testQrEncoderBasics() {
        QrCodeEncoder.QrMatrix v1 = QrCodeEncoder.encode("WPN8N38");
        assertEq(1, v1.version, "short string uses V1");
        assertEq(21, v1.size, "V1 size 21");
        assertEq(QrCodeEncoder.EccLevel.M, v1.eccLevel, "defaults to ECC M");

        // Exact capacity boundaries (V9->V10 count bits switch + V10-M 213B / V10-L 271B)
        assertEq(9, QrCodeEncoder.encode(repeat("M", 180), QrCodeEncoder.EccLevel.M, false).version, "180B fits V9-M");
        assertEq(10, QrCodeEncoder.encode(repeat("M", 213), QrCodeEncoder.EccLevel.M, false).version, "213B fits V10-M");
        assertThrows(() -> QrCodeEncoder.encode(repeat("M", 667), QrCodeEncoder.EccLevel.M, false), "667B rejected without L fallback");
        assertEq(QrCodeEncoder.EccLevel.L, QrCodeEncoder.encode(repeat("M", 667), QrCodeEncoder.EccLevel.M, true).eccLevel, "667B falls back to L");
        assertEq(9, QrCodeEncoder.encode(repeat("L", 230), QrCodeEncoder.EccLevel.L, false).version, "230B fits V9-L");
        assertEq(10, QrCodeEncoder.encode(repeat("L", 271), QrCodeEncoder.EccLevel.L, false).version, "271B fits V10-L");
        assertThrows(() -> QrCodeEncoder.encode(repeat("L", 859), QrCodeEncoder.EccLevel.L, true), "859B rejected");

        // Invalid inputs
        assertThrows(() -> QrCodeEncoder.encode(null), "null qr rejected");
        assertThrows(() -> QrCodeEncoder.encode(""), "empty qr rejected");
        assertThrows(() -> QrCodeEncoder.encode("ok", null, false), "null ecc rejected");

        // Multibyte UTF-8 byte length governs version (5 emojis = 20 bytes -> V2-M, not V1-M)
        QrCodeEncoder.QrMatrix emoji = QrCodeEncoder.encode("\uD83C\uDFAC\uD83C\uDFAC\uD83C\uDFAC\uD83C\uDFAC\uD83C\uDFAC");
        assertEq(2, emoji.version, "5 emojis (20 UTF-8 bytes) uses V2-M");

        // Verify multiple distinct masks are selected across varied inputs
        int maskBits = 0;
        for (int i = 0; i < 64; i++) {
            QrCodeEncoder.QrMatrix q = QrCodeEncoder.encode("MASK-CHECK-" + i + "-" + (i * 17));
            maskBits |= (1 << q.mask);
        }
        assertTrue(Integer.bitCount(maskBits) >= 4, "at least 4 distinct QR masks chosen");

        // ISO-8859-1 strict byte preservation & unmappable/invalid charset rejection + ECI assignment
        QrCodeEncoder.QrMatrix iso = QrCodeEncoder.encode("\u00E4\u00F6\u00FC", "iso-8859-1");
        assertEq(1, iso.version, "iso-8859-1 encodes 3 chars as 3 bytes in V1");
        assertEq(3, iso.eciAssignment, "iso-8859-1 emits ECI 3 for non-ASCII");
        QrCodeEncoder.QrMatrix utf8NonAscii = QrCodeEncoder.encode("\u00E4\u00F6\u00FC", "UTF-8");
        assertEq(26, utf8NonAscii.eciAssignment, "UTF-8 emits ECI 26 for non-ASCII");
        QrCodeEncoder.QrMatrix asciiOnly = QrCodeEncoder.encode("ASCII-123", "UTF-8");
        assertEq(-1, asciiOnly.eciAssignment, "pure ASCII omits ECI overhead");
        assertThrows(() -> QrCodeEncoder.encode("Euro \u20AC", "iso-8859-1"), "unmappable Euro rejected in iso-8859-1");
        assertThrows(() -> QrCodeEncoder.encode("hello", "NO-SUCH-CHARSET"), "unknown charset rejected");
    }

    private static void testExtendedPlatformsAndBundles() throws Exception {
        // Airship US + /ios shortcut
        String airshipUs = "https://wallet-api.urbanairship.com/v1/pass/adaptive/ABCD123/android";
        assertEq(WalletUrlParser.UrlKind.AIRSHIP_ADAPTIVE, WalletUrlParser.classify(airshipUs), "airship US");
        assertEq("https://wallet-api.urbanairship.com/v1/pass/adaptive/ABCD123/ios",
                WalletUrlParser.toAirshipIosUrl(airshipUs), "airship /android -> /ios");
        String airshipEscaped = "https://wallet-api.asnapieu.com/v1/pass/adaptive/ID%2F1/android?sig=a%2Bb";
        assertEq("https://wallet-api.asnapieu.com/v1/pass/adaptive/ID%2F1/ios?sig=a%2Bb",
                WalletUrlParser.toAirshipIosUrl(airshipEscaped), "airship rawPath preserves percent-encoding");

        // PassKit .pkpass shortcut
        String pk = "https://pub1.pskt.io/XYZ99?ref=1";
        assertEq(WalletUrlParser.UrlKind.PASSKIT_ADAPTIVE, WalletUrlParser.classify(pk), "passkit classify");
        assertEq("https://pub1.pskt.io/XYZ99.pkpass?ref=1",
                WalletUrlParser.toPassKitDirectPkpassUrl(pk), "passkit direct .pkpass");

        // Removed routes (broken TLS / defunct WalletPasses) must not match
        assertEq(WalletUrlParser.UrlKind.OTHER_HTTPS,
                WalletUrlParser.classify("https://pskt.io/XYZ99"), "bare pskt.io removed");
        assertEq(WalletUrlParser.UrlKind.OTHER_HTTPS,
                WalletUrlParser.classify("https://walletpass.io?u=https%3A%2F%2Fexample.com%2Fpass.pkpass"),
                "walletpass.io removed");
        assertEq(WalletUrlParser.UrlKind.OTHER_HTTPS,
                WalletUrlParser.classify("https://www.walletpass.io?u=https%3A%2F%2Fexample.com%2Fpass.pkpass"),
                "www.walletpass.io removed");
        assertEq(WalletUrlParser.UrlKind.INVALID,
                WalletUrlParser.classify("walletpasses://import/https%3A%2F%2Fexample.com%2Fa.pkpass"),
                "walletpasses scheme removed");

        // Google Wallet sandbox
        String sb = "https://pay.sandbox.google.com/gp/v/save/eyJhbGciOiJSUzI1NiJ9.eyJ0ZXN0IjoxfQ.sig";
        assertEq(WalletUrlParser.UrlKind.GOOGLE_WALLET_SAVE, WalletUrlParser.classify(sb), "gw sandbox");
        assertEq("eyJhbGciOiJSUzI1NiJ9.eyJ0ZXN0IjoxfQ.sig", WalletUrlParser.extractJwtFromInput(sb), "gw sandbox jwt");

        // Samsung Wallet ATW Data Fetch & Data Transmit (3-part JWS & 5-part compact JWE + literal '+' preserved)
        String swFetch = "https://a.swallet.link/atw/v3/CERT1/CARD9#Clip?pdata=REF+123%2F4";
        assertEq(WalletUrlParser.UrlKind.SAMSUNG_WALLET_LINK, WalletUrlParser.classify(swFetch), "samsung classify");
        PassModel swModel = JwtPassParser.parseSamsungWalletLink(swFetch, 1L);
        assertEq(PassModel.SourceType.SAMSUNG_WALLET_ENCRYPTED, swModel.sourceType, "samsung source type");
        assertEq("Card ID: CARD9", swModel.subtitle, "samsung cardId");
        assertTrue(swModel.payload.rawJson.contains("REF+123/4"), "samsung pdata preserves literal '+'");

        String swEmptyCert = "https://a.swallet.link/atw/v3//CARD9#Clip?pdata=R1";
        PassModel swEmptyCertModel = JwtPassParser.parseSamsungWalletLink(swEmptyCert, 1L);
        assertTrue(swEmptyCertModel.fields.stream().noneMatch(f -> "Certificate ID".equals(f.label)), "no empty certId field");

        String jweHdr = Base64.getUrlEncoder().withoutPadding()
                .encodeToString("{\"alg\":\"RSA1_5\",\"enc\":\"A128GCM\"}".getBytes(StandardCharsets.UTF_8));
        String swJwe = "https://a.swallet.link/atw/v3/CARD7#Clip?cdata=" + jweHdr + ".cek.iv.ct.tag";
        PassModel swJweModel = JwtPassParser.parseSamsungWalletLink(swJwe, 1L);
        assertTrue(swJweModel.payload.rawJson.contains("data_transmit_jwe"), "samsung 5-part JWE labeled properly");
        assertTrue(swJweModel.jwtHeaderJson.contains("RSA1_5"), "samsung JWE header parsed");

        // Fragment parameter fallback must NOT bleed into Huawei links

        assertEq(WalletUrlParser.UrlKind.DIRECT_PKPASS,
                WalletUrlParser.classify("https://mobilepass.cineworld.co.uk/v1/Passes/pass.uk.co.cineworld.event.ticket?serialNumber=abc"),
                "direct route matches the path without query");
        for (String url : new String[] {
                "https://mobilepass.cineworld.co.uk/login",
                "https://mobilepass.cineworld.co.uk/v1/passes/pass.uk.co.cineworld.event.ticket",
                "https://mobilepass.cineworld.co.uk/v1/Passes/pass.uk.co.cineworld.event.ticket.html",
                "https://mobilepass.cineworld.co.uk/v1/Passes/pass.uk.co.cineworld.event.ticket/extra",
                "https://mobilepass.cineworld.co.uk/v1/Passes/other.ticket",
                "https://www.mobilepass.cineworld.co.uk/v1/Passes/pass.uk.co.cineworld.event.ticket",
                "https://mobilepass.cineworld.co.uk:8443/v1/Passes/pass.uk.co.cineworld.event.ticket",
                "https://mobilepass.cineworld.co.uk/v1/Passes/%2e%2e/Passes/pass.uk.co.cineworld.event.ticket",
                "https://mobilepass.cineworld.co.uk/v1/Passes/../Passes/pass.uk.co.cineworld.event.ticket",
                "https://cineworldtickets.com/show/1.pkpass?token=abc",
                "https://pay.google.com/t.pkpass", "https://walletpass-dra.cloud.huawei.com/walletkit/consumer/pass/saveOther"
        }) {
            assertEq(WalletUrlParser.UrlKind.OTHER_HTTPS, WalletUrlParser.classify(url), "unlisted route " + url);
        }

        // Third-party WaaS sites intentionally route through OTHER_HTTPS confirmation for reliability
        assertEq(WalletUrlParser.UrlKind.OTHER_HTTPS,
                WalletUrlParser.classify("https://app.passcreator.com/p/demo"), "waas routes via confirmation");
        assertEq(WalletUrlParser.UrlKind.OTHER_HTTPS,
                WalletUrlParser.classify("https://app.passcreator.com/login"), "waas login routes via confirmation");
        assertEq(WalletUrlParser.UrlKind.DIRECT_PKPASS,
                WalletUrlParser.classify("https://app.passcreator.com/passinstance/pkpass?passInstance%5B__identity%5D=1"),
                "passcreator direct pkpass");
        assertEq(WalletUrlParser.UrlKind.DIRECT_PKPASS,
                WalletUrlParser.classify("https://passworks.io/p/hello-passworks.pkpass"),
                "passworks direct pkpass");
        assertEq(WalletUrlParser.UrlKind.OTHER_HTTPS,
                WalletUrlParser.classify("https://passworks.io/p/hello-passworks"),
                "passworks landing page routes via confirmation");
        assertEq(WalletUrlParser.UrlKind.DIRECT_PKPASS,
                WalletUrlParser.classify("https://app.tickets-and-passes.com/api/ApplePass?client=test&barcode=1"),
                "spektrix ApplePass direct");
        assertEq(WalletUrlParser.UrlKind.DIRECT_PKPASS,
                WalletUrlParser.classify("https://app.tickets-and-passes.com/api/AppleCustomerPass?client=test&customerId=1&templateId=1"),
                "spektrix AppleCustomerPass direct");
        assertEq(WalletUrlParser.UrlKind.OTHER_HTTPS,
                WalletUrlParser.classify("https://app.tickets-and-passes.com/api/GooglePass?client=test&barcode=1"),
                "spektrix GooglePass unlisted");
        for (String host : new String[]{"wallet-api.urbanairship.com", "wallet-api.asnapieu.com", "reach-api.urbanairship.com"}) {
            String multi = "https://" + host + "/v1/pass/adaptive?ids=ID1,ID2";
            assertEq(WalletUrlParser.UrlKind.AIRSHIP_ADAPTIVE, WalletUrlParser.classify(multi),
                    "airship multi-pass " + host);
            assertEq(null, WalletUrlParser.toAirshipIosUrl(multi), "airship multi-pass not rewritten " + host);
        }
        assertEq(WalletUrlParser.UrlKind.OTHER_HTTPS,
                WalletUrlParser.classify("https://wallet-api.asnapieu.com/v1/pass/adaptive/../secret"), "normalize blocks traversal");
        assertEq(WalletUrlParser.UrlKind.OTHER_HTTPS,
                WalletUrlParser.classify("https://wallet-api.asnapieu.com/v1/pass/adaptive/%2e%2e/secret"), "encoded traversal blocked");

        // Huawei Wallet JWE inspector (5-part + missing content)
        String hwHdr = Base64.getUrlEncoder().withoutPadding()
                .encodeToString("{\"alg\":\"RSA-OAEP-256\",\"enc\":\"A256GCM\",\"kid\":\"k1\"}".getBytes(StandardCharsets.UTF_8));
        String hw = "wallet://com.huawei.wallet/walletkit/consumer/pass/save?content=" + hwHdr + ".a.b.c.d";
        assertEq(WalletUrlParser.UrlKind.HUAWEI_WALLET_LINK, WalletUrlParser.classify(hw), "huawei classify");
        PassModel hwModel = JwtPassParser.parseHuaweiWalletLink(hw, 1L);
        assertTrue(hwModel.jwtHeaderJson.contains("RSA-OAEP-256"), "huawei JWE header parsed");
        assertTrue(hwModel.fields.stream().anyMatch(f -> "k1".equals(f.value)), "huawei kid surfaced");

        String hwMissing = "https://walletpass-dre.cloud.huawei.com/walletkit/consumer/pass/save";
        PassModel hwMissModel = JwtPassParser.parseHuaweiWalletLink(hwMissing, 1L);
        assertEq("No content parameter present", hwMissModel.subtitle, "huawei missing content handled");

        // HTML landing-page scraping (ignores comments/scripts/data-href/İ-drift & unlisted hosts)
        String html = "\u0130<!-- <a href=\"https://evil.com/x.pkpass\">c</a> -->"
                + "<script>var u='<a href=\"https://evil.com/s.pkpass\">s</a>';</script >"
                + "<a data-href=\"https://evil.com/d.pkpass\">data</a>"
                + "<a href=\"https://walletpass.io?u=https%3A%2F%2Fevil.com%2Fb.pkpass\">Bridge</a>"
                + "<a href=\"https://example.com/t.pkpass?x=1&amp;y=2\">Apple</a>"
                + "<a href=\"" + sb + "\">Google</a>";
        WalletUrlParser.HtmlLinkHints hints = WalletUrlParser.extractLinksFromHtml(html);
        assertEq("https://example.com/t.pkpass?x=1&y=2", hints.pkpassUrl, "html pkpass unescape & hardened strip");
        assertEq(sb, hints.googleWalletUrl, "html gw link");

        // .pkpasses multi-pass bundle
        byte[] p1 = buildZip(new String[][]{{"pass.json", "{\"description\":\"Pass One\"}"}});
        byte[] p2 = buildZip(new String[][]{{"pass.json", "{\"description\":\"Pass Two\"}"}});
        ByteArrayOutputStream bOut = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(bOut)) {
            zos.putNextEntry(new ZipEntry("one.pkpass"));
            zos.write(p1);
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("two.pkpass"));
            zos.write(p2);
            zos.closeEntry();
        }
        java.util.List<PassModel> bundle = PkPassParser.parseAnyBundle(bOut.toByteArray(),
                PassModel.SourceType.LOCAL_PKPASS, "file:///b.pkpasses", 10L);
        assertEq(2, bundle.size(), "pkpasses bundle count");
        assertEq("Pass One", bundle.get(0).title, "bundle pass 1");
        assertEq("Pass Two", bundle.get(1).title, "bundle pass 2");

        // .espass (PassAndroid) & .order (Apple Order Tracking)
        byte[] espass = buildZip(new String[][]{
                {"main.json", "{\"creator\":\"DB\",\"description\":\"Test Train\",\"accentColor\":\"#cc0000\","
                        + "\"barCode\":{\"format\":\"QR_CODE\",\"message\":\"ES123\"}}"}
        });
        PassModel esModel = PkPassParser.parse(espass, PassModel.SourceType.LOCAL_PKPASS, "file:///t.espass", 1L);
        assertEq(PassModel.SourceType.LOCAL_ESPASS, esModel.sourceType, "espass sourceType");
        assertEq("ES123", esModel.barcodeValue, "espass barcode");

        byte[] order = buildZip(new String[][]{
                {"order.json", "{\"orderNumber\":\"ORD-7\",\"status\":\"shipped\","
                        + "\"merchant\":{\"displayName\":\"Acme\"},\"orderTypeIdentifier\":\"order.test\","
                        + "\"orderIdentifier\":\"id-7\",\"webServiceURL\":\"https://example.com/ws\","
                        + "\"authenticationToken\":\"tok\"}"}
        });
        PassModel ordModel = PkPassParser.parse(order, PassModel.SourceType.LOCAL_PKPASS, "file:///o.order", 1L);
        assertEq(PassModel.SourceType.APPLE_ORDER, ordModel.sourceType, "order sourceType");
        assertTrue(ordModel.isOrderPass, "order flag set");
        assertEq("Order ORD-7", ordModel.title, "order title");

        // Apple semantics + messageEncoding preservation
        byte[] semZip = buildZip(new String[][]{
                {"pass.json", "{\"description\":\"Flight\",\"webServiceURL\":\"https://example.com/ws\","
                        + "\"authenticationToken\":\"secret\",\"passTypeIdentifier\":\"pass.test\",\"serialNumber\":\"S1\","
                        + "\"barcodes\":[{\"message\":\"M1\",\"format\":\"PKBarcodeFormatAztec\",\"messageEncoding\":\"iso-8859-1\"}],"
                        + "\"semantics\":{\"flightNumber\":\"LH123\",\"departureGate\":\"A12\"}}"}
        });
        PassModel semModel = PkPassParser.parse(semZip, PassModel.SourceType.LOCAL_PKPASS, "file:///f.pkpass", 1L);
        assertEq("iso-8859-1", semModel.barcodeEncoding, "barcode encoding preserved");
        assertEq("secret", semModel.webServiceAuthToken, "webService auth token preserved");
        assertTrue(semModel.fields.stream().anyMatch(f -> "LH123".equals(f.value)), "semantics parsed");
    }

    private static void testAllFixtures() throws Exception {
        java.io.File dir = new java.io.File(System.getProperty("passcatcher.fixtures", "src/test/resources/fixtures"));
        assertTrue(dir.isDirectory(), "fixtures directory exists: " + dir.getPath());

        // 1. Real GitHub generic .pkpass (legacy singular barcode, iso-8859-1, __MACOSX/ entries)
        PassModel realGeneric = PkPassParser.parse(
                readFileBytes(new java.io.File(dir, "generic_github.pkpass")),
                PassModel.SourceType.LOCAL_PKPASS, "file:///generic_github.pkpass", 1L);
        assertEq("Staff Pass for Employee Number 001", realGeneric.title, "fixture generic_github title");
        assertEq("Passbook Example Company", realGeneric.organization, "fixture generic_github org");
        assertEq("0000001", realGeneric.barcodeValue, "fixture generic_github legacy barcode");
        assertEq("iso-8859-1", realGeneric.barcodeEncoding, "fixture generic_github encoding");
        assertTrue(realGeneric.payload.extractedImages.containsKey("icon.png"), "fixture generic_github icon");
        assertTrue(realGeneric.fields.stream().anyMatch(f -> "Peter Brooke".equals(f.value)), "fixture generic_github primary field");

        // 2. Real GitHub business card .pkpass (storeCard, barcodes[], .DS_Store, attributedValue-only backFields!)
        PassModel realCard = PkPassParser.parse(
                readFileBytes(new java.io.File(dir, "business_card_github.pkpass")),
                PassModel.SourceType.LOCAL_PKPASS, "file:///business_card_github.pkpass", 1L);
        assertEq("Tim Oliver", realCard.title, "fixture business_card title");
        assertEq("https://downloads.timoliver.com.au/tim-businesscard.pkpass", realCard.barcodeValue, "fixture business_card QR");
        assertTrue(realCard.payload.extractedImages.containsKey("strip.png"), "fixture business_card strip@3x");
        assertTrue(realCard.fields.stream().anyMatch(f -> "info@timoliver.com.au".equals(f.value)),
                "fixture business_card attributedValue email parsed");
        assertTrue(realCard.fields.stream().anyMatch(f -> "@TimOliver".equals(f.value)),
                "fixture business_card attributedValue instagram parsed");

        // 3. Synthetic event ticket .pkpass (issuer order, semantics, nfc, webServiceURL, .lproj logo)
        PassModel evt = PkPassParser.parse(
                readFileBytes(new java.io.File(dir, "sample_event_ticket.pkpass")),
                PassModel.SourceType.AIRSHIP_PKPASS, "https://wallet-api.asnapieu.com/v1/pass/adaptive/FIX", 1L);
        assertEq("Fixture Concert Ticket", evt.title, "fixture event title");
        assertEq("1234567890", evt.barcodeValue, "fixture event uses first supported barcode");
        assertEq("iso-8859-1", evt.barcodeCandidates.get(1).encoding, "fixture QR encoding");
        assertEq("fixture-auth-token", evt.webServiceAuthToken, "fixture event webService token");
        assertTrue(evt.payload.extractedImages.containsKey("logo.png"), "fixture event de.lproj fallback");
        assertTrue(evt.fields.stream().anyMatch(f -> "EVT-NFC-PAYLOAD".equals(f.value)), "fixture event nfc metadata");
        assertTrue(evt.fields.stream().anyMatch(f -> "Main Hall".equals(f.value)), "fixture event semantics venue");

        // 4. .pkpasses multi-pass bundle
        java.util.List<PassModel> bundle = PkPassParser.parseAnyBundle(
                readFileBytes(new java.io.File(dir, "sample_bundle.pkpasses")),
                PassModel.SourceType.LOCAL_PKPASS, "file:///sample_bundle.pkpasses", 1L);
        assertEq(2, bundle.size(), "fixture pkpasses count");
        assertEq("BND-1", bundle.get(0).barcodeValue, "fixture pkpasses pass 1 barcode");
        assertEq("BND-2", bundle.get(1).barcodeValue, "fixture pkpasses pass 2 barcode");

        // 5. PassAndroid .espass
        PassModel espass = PkPassParser.parse(
                readFileBytes(new java.io.File(dir, "sample_train.espass")),
                PassModel.SourceType.LOCAL_PKPASS, "file:///sample_train.espass", 1L);
        assertEq(PassModel.SourceType.LOCAL_ESPASS, espass.sourceType, "fixture espass type");
        assertEq("Berlin to Munich ICE", espass.title, "fixture espass title");
        assertEq("UIC-918-DEMO-DATA", espass.barcodeValue, "fixture espass barcode");

        // 6. Apple Wallet .order
        PassModel order = PkPassParser.parse(
                readFileBytes(new java.io.File(dir, "sample_apple.order")),
                PassModel.SourceType.LOCAL_PKPASS, "file:///sample_apple.order", 1L);
        assertEq(PassModel.SourceType.APPLE_ORDER, order.sourceType, "fixture order type");
        assertTrue(order.isOrderPass, "fixture order flag");
        assertEq("Order 42001", order.title, "fixture order title");

        // 7. Google Wallet full event JWT URL fixture
        String gwEventUrl = readFileUtf8(new java.io.File(dir, "google_wallet_event.url")).trim();
        assertEq(WalletUrlParser.UrlKind.GOOGLE_WALLET_SAVE, WalletUrlParser.classify(gwEventUrl), "fixture gw event classify");
        PassModel gwEvent = JwtPassParser.parseJwt(WalletUrlParser.extractJwtFromInput(gwEventUrl), gwEventUrl, 1L);
        assertEq("Fixture Cinema Night", gwEvent.title, "fixture gw event title");
        assertEq("GW-FIX-99", gwEvent.barcodeValue, "fixture gw event barcode");

        // 8. Google Wallet rotatingBarcode TOTP JWT URL fixture
        String gwTotpUrl = readFileUtf8(new java.io.File(dir, "google_wallet_rotating_totp.url")).trim();
        PassModel gwTotp = JwtPassParser.parseJwt(WalletUrlParser.extractJwtFromInput(gwTotpUrl), gwTotpUrl, 59_000L);
        assertEq("TKT-94287082-59", gwTotp.barcodeValue, "fixture gw rotatingBarcode RFC 6238 output");

        // 9. Google Wallet thin sandbox JWT URL fixture
        String gwThinUrl = readFileUtf8(new java.io.File(dir, "google_wallet_thin.url")).trim();
        assertEq(WalletUrlParser.UrlKind.GOOGLE_WALLET_SAVE, WalletUrlParser.classify(gwThinUrl), "fixture gw thin sandbox classify");
        PassModel gwThin = JwtPassParser.parseJwt(WalletUrlParser.extractJwtFromInput(gwThinUrl), gwThinUrl, 1L);
        assertEq(null, gwThin.barcodeValue, "fixture gw thin has no inline barcode");
        assertTrue(gwThin.payload.rawJson.contains("thin_obj"), "fixture gw thin retains object id");

        // 10-12. Samsung Wallet fixtures (pdata, 3-part JWS-JWE, 5-part compact JWE)
        String swPdataUrl = readFileUtf8(new java.io.File(dir, "samsung_wallet_pdata.url")).trim();
        PassModel swPdata = JwtPassParser.parseSamsungWalletLink(swPdataUrl, 1L);
        assertTrue(swPdata.payload.rawJson.contains("TEST+REF/123"), "fixture samsung pdata preserves + and decodes /");

        String swJwsUrl = readFileUtf8(new java.io.File(dir, "samsung_wallet_jws_jwe.url")).trim();
        PassModel swJws = JwtPassParser.parseSamsungWalletLink(swJwsUrl, 1L);
        assertTrue(swJws.payload.rawJson.contains("data_transmit_jws_jwe"), "fixture samsung 3-part flow");
        assertTrue(swJws.fields.stream().anyMatch(f -> "P-DEMO-1".equals(f.value)), "fixture samsung partnerId");

        String swJweUrl = readFileUtf8(new java.io.File(dir, "samsung_wallet_compact_jwe.url")).trim();
        PassModel swJwe = JwtPassParser.parseSamsungWalletLink(swJweUrl, 1L);
        assertTrue(swJwe.payload.rawJson.contains("data_transmit_jwe"), "fixture samsung 5-part flow");
        assertTrue(swJwe.jwtHeaderJson.contains("RSA1_5"), "fixture samsung JWE header");

        // 13. Huawei Wallet JWE fixture
        String hwUrl = readFileUtf8(new java.io.File(dir, "huawei_wallet_jwe.url")).trim();
        assertEq(WalletUrlParser.UrlKind.HUAWEI_WALLET_LINK, WalletUrlParser.classify(hwUrl), "fixture huawei classify");
        PassModel hw = JwtPassParser.parseHuaweiWalletLink(hwUrl, 1L);
        assertTrue(hw.fields.stream().anyMatch(f -> "hw-demo-k1".equals(f.value)), "fixture huawei kid");

        // 14. Adversarial WaaS HTML landing page fixture
        String html = readFileUtf8(new java.io.File(dir, "waas_landing.html"));
        WalletUrlParser.HtmlLinkHints hints = WalletUrlParser.extractLinksFromHtml(html, "https://landing.example/pass");
        assertEq("https://passes.example.com/download/ticket.pkpass?v=1&lang=en", hints.pkpassUrl, "fixture html pkpass");
        assertEq(gwEventUrl, hints.googleWalletUrl, "fixture html gw link");

        // 15. Relative & protocol-relative HTML landing page fixture
        String relHtml = readFileUtf8(new java.io.File(dir, "waas_relative_landing.html"));
        WalletUrlParser.HtmlLinkHints relHints = WalletUrlParser.extractLinksFromHtml(relHtml, "https://passes.example.com/page/show");
        assertEq("https://passes.example.com/page/dl/relative.pkpass?token=abc", relHints.pkpassUrl, "relative href resolved");

        // 16. Multi-object Google Wallet JWT fixture (both tickets parsed & grouped in a bundle!)
        String multiUrl = readFileUtf8(new java.io.File(dir, "google_wallet_multi_object.url")).trim();
        java.util.List<PassModel> multi = JwtPassParser.parseJwtAll(
                WalletUrlParser.extractJwtFromInput(multiUrl), multiUrl, 1L);
        assertEq(2, multi.size(), "fixture multi-object gw count");
        assertEq("MULTI-A", multi.get(0).barcodeValue, "fixture multi-object ticket 1");
        assertEq("MULTI-B", multi.get(1).barcodeValue, "fixture multi-object ticket 2");
        assertTrue(multi.get(0).bundleId != null && multi.get(0).bundleId.equals(multi.get(1).bundleId), "shared bundleId");

        // 17. Multi-parameter rotating TOTP fixture ({totp_value_0} AND {totp_value_1} resolved!)
        String multiTotpUrl = readFileUtf8(new java.io.File(dir, "google_wallet_multi_totp.url")).trim();
        PassModel multiTotp = JwtPassParser.parseJwt(
                WalletUrlParser.extractJwtFromInput(multiTotpUrl), multiTotpUrl, 59_000L);
        assertEq("DUAL-94287082-287082", multiTotp.barcodeValue, "fixture dual-key rotatingBarcode resolved");
        assertTrue(multiTotp.rotatingSpec != null && multiTotp.rotatingSpec.parameters.size() == 2, "2 TOTP params persisted");

        // 18. .pkpass with [Aztec, Code128] preserves ALL candidates and selects supported Code 128!
        PassModel aztecC128 = PkPassParser.parse(
                readFileBytes(new java.io.File(dir, "sample_aztec_code128.pkpass")),
                PassModel.SourceType.LOCAL_PKPASS, "file:///sample_aztec_code128.pkpass", 1L);
        assertEq(2, aztecC128.barcodeCandidates.size(), "fixture preserves all barcode candidates");
        BarcodeSymbology.RenderOutcome c128Outcome = BarcodeSymbology.resolveAndEncode(aztecC128.getEffectiveBarcodeCandidates());
        assertEq(BarcodeSymbology.RenderOutcome.State.RENDERED_CODE_128, c128Outcome.state, "Code 128 selected over unsupported Aztec");
        assertEq("LOY-128-99", c128Outcome.renderedValue, "Code 128 value rendered");
    }

    private static void testPassStoreTransactionalAndEncrypted() throws Exception {
        java.io.File tmpRoot = java.nio.file.Files.createTempDirectory("passcatcher-store-test").toFile();
        try {
            // Simple reversible XOR test cipher verifying at-rest encryption prevents plaintext on disk
            StoreCipher testCipher = new StoreCipher() {
                @Override
                public byte[] encrypt(byte[] pt) {
                    byte[] out = new byte[pt.length + 4];
                    out[0] = 'X'; out[1] = 'O'; out[2] = 'R'; out[3] = '1';
                    for (int i = 0; i < pt.length; i++) out[i + 4] = (byte) (pt[i] ^ 0x5A);
                    return out;
                }
                @Override
                public byte[] decrypt(byte[] ct) {
                    if (ct.length >= 4 && ct[0] == 'X' && ct[1] == 'O' && ct[2] == 'R' && ct[3] == '1') {
                        byte[] out = new byte[ct.length - 4];
                        for (int i = 0; i < out.length; i++) out[i] = (byte) (ct[i + 4] ^ 0x5A);
                        return out;
                    }
                    return ct;
                }
            };

            PassStore store = new PassStore(tmpRoot, testCipher);
            PassModel p = new PassModel();
            p.id = "ticket-1";
            p.title = "Original Title";
            p.webServiceAuthToken = "TOP_SECRET_TOKEN";
            p.payload.rawJson = "{\"secret\":\"TOP_SECRET_TOKEN\"}";
            p.payload.extractedImages.put("logo.png", new byte[]{(byte) 0x89, 'P', 'N', 'G'});
            store.saveNew(p);

            // Verify raw files on disk do NOT contain plaintext token
            java.io.File passDir = new java.io.File(tmpRoot, "ticket-1");
            String ptr = readFileUtf8(new java.io.File(passDir, "current")).trim();
            String rawDiskMeta = readFileUtf8(new java.io.File(new java.io.File(passDir, ptr), "meta.json"));
            assertTrue(!rawDiskMeta.contains("TOP_SECRET_TOKEN"), "meta.json encrypted on disk");

            // Lazy load omits rawJson; loadRawJson retrieves it
            PassModel metaOnly = store.load("ticket-1", false);
            assertEq("Original Title", metaOnly.title, "store load title");
            assertEq(null, metaOnly.payload.rawJson, "lazy load omits rawJson");
            assertTrue(store.loadRawJson("ticket-1").contains("TOP_SECRET_TOKEN"), "lazy loadRawJson decrypts");

            // Optimistic revision check succeeds on matching revision and increments revision
            PassModel upd = store.load("ticket-1", true);
            upd.title = "Updated Title";
            store.updateIfRevisionMatches(upd, 1L);
            PassModel afterUpd = store.load("ticket-1", false);
            assertEq("Updated Title", afterUpd.title, "revision update committed");
            assertEq(2L, afterUpd.revision, "revision incremented");

            // Stale revision rejected!
            assertThrows(() -> {
                try {
                    store.updateIfRevisionMatches(upd, 1L);
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            }, "stale revision rejected");

            // Delete-vs-update race: deleting pass prevents late update from resurrecting it!
            store.delete("ticket-1");
            assertEq(null, store.load("ticket-1", false), "deleted pass gone");
            assertThrows(() -> {
                try {
                    store.updateIfRevisionMatches(upd, 2L);
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            }, "late update cannot resurrect deleted pass");
        } finally {
            deleteDirRecursive(tmpRoot);
        }
    }

    private static void testImportServiceIdentityAndRefetch() throws Exception {
        java.io.File tmpRoot = java.nio.file.Files.createTempDirectory("passcatcher-svc-test").toFile();
        try {
            PassStore store = PassStore.createUnencryptedForTest(tmpRoot);
            byte[] tA = buildZip(new String[][]{{"pass.json", "{\"passTypeIdentifier\":\"pass.demo\",\"serialNumber\":\"SER-A\",\"description\":\"Ticket A\",\"barcode\":{\"format\":\"PKBarcodeFormatQR\",\"message\":\"CODE-A\"}}"}});
            byte[] tB = buildZip(new String[][]{{"pass.json", "{\"passTypeIdentifier\":\"pass.demo\",\"serialNumber\":\"SER-B\",\"description\":\"Ticket B\",\"barcode\":{\"format\":\"PKBarcodeFormatQR\",\"message\":\"CODE-B\"}}"}});
            byte[] tBUpdated = buildZip(new String[][]{{"pass.json", "{\"passTypeIdentifier\":\"pass.demo\",\"serialNumber\":\"SER-B\",\"description\":\"Ticket B Updated\",\"barcode\":{\"format\":\"PKBarcodeFormatQR\",\"message\":\"CODE-B-2\"}}"}});
            byte[] tEvil = buildZip(new String[][]{{"pass.json", "{\"passTypeIdentifier\":\"pass.evil\",\"serialNumber\":\"SER-999\",\"description\":\"Unrelated Pass\"}"}});

            // Build 2-ticket bundle [A, B]
            ByteArrayOutputStream bundleOut = new ByteArrayOutputStream();
            try (ZipOutputStream zos = new ZipOutputStream(bundleOut)) {
                zos.putNextEntry(new ZipEntry("a.pkpass")); zos.write(tA); zos.closeEntry();
                zos.putNextEntry(new ZipEntry("b.pkpass")); zos.write(tB); zos.closeEntry();
            }
            // Build refreshed bundle in REVERSED order [A, B-updated]
            ByteArrayOutputStream refreshedBundle = new ByteArrayOutputStream();
            try (ZipOutputStream zos = new ZipOutputStream(refreshedBundle)) {
                zos.putNextEntry(new ZipEntry("a.pkpass")); zos.write(tA); zos.closeEntry();
                zos.putNextEntry(new ZipEntry("b.pkpass")); zos.write(tBUpdated); zos.closeEntry();
            }

            PassImportService.NetworkClient mockNet = new PassImportService.NetworkClient() {
                @Override
                public PassFetcher.FetchResult fetchPass(String url) {
                    return PassFetcher.FetchResult.content(200, "application/vnd.apple.pkpasses", "b.pkpasses",
                            "Sat, 19 Dec 2026 14:00:00 GMT", url, java.util.Collections.singletonList(url),
                            refreshedBundle.toByteArray());
                }
                @Override
                public PassFetcher.FetchResult pollAppleWebService(PassModel pass) {
                    // Return an UNRELATED pass identity to verify polling rejects it!
                    return PassFetcher.FetchResult.content(200, "application/vnd.apple.pkpass", "evil.pkpass",
                            null, "https://example.com/ws", java.util.Collections.singletonList("https://example.com/ws"),
                            tEvil);
                }
            };

            PassImportService svc = new PassImportService(store, mockNet);
            PassImportService.Outcome imported = svc.importLocalArchive(
                    bundleOut.toByteArray(), "bundle.pkpasses",
                    "https://wallet-api.asnapieu.com/v1/pass/adaptive/TEST", 10L);
            assertEq(PassImportService.Outcome.Kind.SAVED, imported.kind, "bundle imported");
            assertEq(2, imported.savedPasses.size(), "2 tickets saved");

            PassModel first = imported.savedPasses.get(0);
            PassModel second = imported.savedPasses.get(1);
            String[] ids = {first.id, second.id};
            long[] revisions = {first.revision, second.revision};
            assertEq(PassStore.DeleteResult.RECOVERED, store.deleteIfStillUnreadable(first.id),
                    "recovery skips readable passes");
            assertEq(2, store.exportSnapshot(ids, revisions).size(), "snapshot includes both siblings");
            try {
                store.exportSnapshot(new String[]{first.id, "missing"}, revisions);
                throw new AssertionError("Incomplete bundle exported");
            } catch (PassStore.ConflictException expected) { passed++; }

            PassStore failing = new PassStore(tmpRoot, new StoreCipher() {
                public byte[] decrypt(byte[] data) { return data; }
                public byte[] encrypt(byte[] data) throws IOException { throw new IOException("Storage unavailable"); }
            });
            assertEq(PassImportService.PassError.STORAGE_ERROR,
                    new PassImportService(failing, mockNet).refetchPass(first, 15L).errorCode,
                    "write failure reported as storage failure");

            // Re-fetching Ticket B MUST match SER-B and NOT overwrite Ticket B with Ticket A!
            PassModel ticketB = imported.savedPasses.get(1);
            assertEq("SER-B", ticketB.serialNumber, "ticket B serial");
            PassImportService.Outcome refetched = svc.refetchPass(ticketB, 20L);
            assertEq(PassImportService.Outcome.Kind.SAVED, refetched.kind, "ticket B refetched");
            assertEq("Ticket B Updated", refetched.savedPasses.get(0).title, "ticket B updated with SER-B (not SER-A!)");
            assertEq("CODE-B-2", refetched.savedPasses.get(0).barcodeValue, "ticket B barcode updated");

            try {
                store.exportSnapshot(ids, revisions);
                throw new AssertionError("Stale bundle exported");
            } catch (PassStore.ConflictException expected) { passed++; }
            PassModel unknown = new PassModel();
            unknown.sourceUrl = "https://mobilepass.cineworld.co.uk/v1/Passes/pass.uk.co.cineworld.event.ticket?serialNumber=1";
            assertEq(PassImportService.PassError.IDENTITY_MISSING,
                    svc.refetchPass(unknown, 40L).errorCode, "unknown identity cannot be overwritten");
            PassImportService html = new PassImportService(store, new PassImportService.NetworkClient() {
                public PassFetcher.FetchResult fetchPass(String url) {
                    return PassFetcher.FetchResult.content(200, "text/html", null, null, url,
                            java.util.Collections.singletonList(url),
                            "<a href='/next.pkpass'>next</a>".getBytes(StandardCharsets.UTF_8));
                }
                public PassFetcher.FetchResult pollAppleWebService(PassModel model) {
                    throw new AssertionError("Unexpected poll");
                }
            });
            assertEq(PassImportService.PassError.NON_PASS_CONTENT,
                    html.fetchConfirmedUrl(unknown.sourceUrl, unknown.sourceUrl, PassModel.SourceType.WAAS_PKPASS,
                            java.util.Collections.emptyList(), true, 40L).errorCode, "confirmed direct rejects HTML");
            first.sourceUrl = unknown.sourceUrl;
            assertEq(PassImportService.PassError.NON_PASS_CONTENT, html.refetchPass(first, 40L).errorCode,
                    "refetch direct rejects HTML");

            // Polling returning unrelated pass identity MUST be rejected without corrupting Ticket B!
            PassModel currentB = store.load(ticketB.id, false);
            currentB.webServiceUrl = "https://example.com/ws";
            currentB.webServiceAuthToken = "tok";
            PassImportService.Outcome badPoll = svc.pollApplePass(currentB, 30L);
            assertEq(PassImportService.Outcome.Kind.ERROR, badPoll.kind, "unrelated poll pass rejected");
            assertEq(PassImportService.PassError.IDENTITY_MISMATCH, badPoll.errorCode, "typed identity mismatch error");
            assertEq("Ticket B Updated", store.load(ticketB.id, false).title, "existing ticket B preserved intact");
        } finally {
            deleteDirRecursive(tmpRoot);
        }
    }

    private static void testBatchAtomicityCacheAndRecovery() throws Exception {
        java.io.File tmpRoot = java.nio.file.Files.createTempDirectory("passcatcher-batch-test").toFile();
        try {
            final int[] decryptCount = {0};
            final int[] failAfterEncrypts = {Integer.MAX_VALUE};
            final int[] encryptCount = {0};

            StoreCipher instrumentedCipher = new StoreCipher() {
                @Override
                public byte[] encrypt(byte[] pt) throws IOException {
                    encryptCount[0]++;
                    if (encryptCount[0] > failAfterEncrypts[0]) {
                        throw new IOException("Simulated mid-batch storage failure");
                    }
                    byte[] out = new byte[pt.length + 4];
                    out[0] = 'T'; out[1] = 'E'; out[2] = 'S'; out[3] = '1';
                    for (int i = 0; i < pt.length; i++) out[i + 4] = (byte) (pt[i] ^ 0x3C);
                    return out;
                }

                @Override
                public byte[] decrypt(byte[] ct) throws IOException {
                    decryptCount[0]++;
                    if (ct.length >= 4 && ct[0] == 'T' && ct[1] == 'E' && ct[2] == 'S' && ct[3] == '1') {
                        byte[] out = new byte[ct.length - 4];
                        for (int i = 0; i < out.length; i++) out[i] = (byte) (ct[i + 4] ^ 0x3C);
                        return out;
                    }
                    if (ct.length >= 4 && ct[0] == 'B' && ct[1] == 'A' && ct[2] == 'D' && ct[3] == '!') {
                        throw new StoreCipher.DecryptionException("Simulated keystore mismatch");
                    }
                    return ct;
                }
            };

            PassStore store = new PassStore(tmpRoot, instrumentedCipher);

            // 1. Mid-batch failure MUST roll back ALL staged tickets (BUG-01)
            PassModel b1 = new PassModel();
            b1.title = "Batch Ticket 1";
            b1.bundleId = "bnd-1";
            b1.bundleIndex = 0;
            b1.bundleSize = 2;
            PassModel b2 = new PassModel();
            b2.title = "Batch Ticket 2";
            b2.bundleId = "bnd-1";
            b2.bundleIndex = 1;
            b2.bundleSize = 2;

            failAfterEncrypts[0] = 1; // Ticket 1 encrypts, Ticket 2 fails!
            assertThrows(() -> {
                try {
                    store.saveBatch(java.util.Arrays.asList(b1, b2));
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            }, "mid-batch failure throws");
            assertEq(0, store.listSummaries().size(), "rolled back batch leaves zero partial tickets");

            // Retry after clearing failure produces exact 2 tickets without duplicates
            failAfterEncrypts[0] = Integer.MAX_VALUE;
            b1.payload.extractedImages.put("logo.png", new byte[]{(byte) 0x89, 'P', 'N', 'G', 1, 2, 3, 4});
            store.saveBatch(java.util.Arrays.asList(b1, b2));
            assertEq(2, store.listSummaries().size(), "retry saves exact 2 tickets");

            // 2. Encrypted images on disk (SEC-02)
            byte[] rawImgDisk = readFileBytes(store.getImageFile(b1.id, "logo.png"));
            assertTrue(rawImgDisk[0] == 'T' && rawImgDisk[1] == 'E', "image encrypted on disk");
            byte[] decImg = store.readImageBytes(b1.id, "logo.png");
            assertEq((byte) 0x89, decImg[0], "image decrypted cleanly");

            // 3. Revision-aware summary cache avoids re-decrypting on repeated listSummaries() (PERF-02)
            int beforeList = decryptCount[0];
            store.listSummariesDetailed();
            assertEq(beforeList, decryptCount[0], "warm summary cache requires zero decryptions");
            assertEq(2, store.listBundleMembers("bnd-1").size(), "bundle index returns both members");
            assertEq(beforeList, decryptCount[0], "bundle index requires zero decryptions");

            // 4. Differentiate MISSING vs UNREADABLE_DECRYPT vs CORRUPTED (BUG-05, SEC-03)
            assertEq(PassStore.LoadResult.Status.MISSING,
                    store.loadDetailed("does-not-exist", false).status, "missing pass status");

            java.io.File badDecryptDir = new java.io.File(tmpRoot, "bad-decrypt-pass");
            //noinspection ResultOfMethodCallIgnored
            badDecryptDir.mkdirs();
            try (java.io.FileOutputStream fos = new java.io.FileOutputStream(new java.io.File(badDecryptDir, "meta.json"))) {
                fos.write(new byte[]{'B', 'A', 'D', '!', 1, 2, 3});
            }
            assertEq(PassStore.LoadResult.Status.UNREADABLE_DECRYPT,
                    store.loadDetailed("bad-decrypt-pass", false).status, "decryption error distinguished");

            java.io.File corruptDir = new java.io.File(tmpRoot, "corrupt-json-pass");
            //noinspection ResultOfMethodCallIgnored
            corruptDir.mkdirs();
            try (java.io.FileOutputStream fos = new java.io.FileOutputStream(new java.io.File(corruptDir, "meta.json"))) {
                fos.write("{not valid json".getBytes(StandardCharsets.UTF_8));
            }
            assertEq(PassStore.LoadResult.Status.CORRUPTED,
                    store.loadDetailed("corrupt-json-pass", false).status, "corrupted JSON distinguished");

            store.invalidateCache();
            PassStore.ListResult listRes = store.listSummariesDetailed();
            assertEq(2, listRes.summaries.size(), "valid summaries preserved alongside unreadable records");
            assertEq(2, listRes.unreadable.size(), "both unreadable records surfaced for recovery");

            // 5. Verified delete() returns true and removes record (UX-03)
            assertTrue(store.delete("corrupt-json-pass"), "verified delete succeeds");
            assertTrue(!corruptDir.exists(), "deleted directory removed from disk");
        } finally {
            deleteDirRecursive(tmpRoot);
        }
    }

    private static void testGoogleRenderEncodingAndMultiObjectCap() throws Exception {
        Base64.Encoder enc = Base64.getUrlEncoder().withoutPadding();
        String hdr = enc.encodeToString("{\"alg\":\"RS256\"}".getBytes(StandardCharsets.UTF_8));

        // 1. Static barcode respects ISO_8859_1 and rejects unsupported renderEncoding (CONTRACT-02)
        String isoPayload = "{\"iss\":\"t\",\"payload\":{\"eventTicketObjects\":[{"
                + "\"id\":\"enc.iso\",\"barcode\":{\"type\":\"QR_CODE\",\"value\":\"\u00E4\u00F6\u00FC\",\"renderEncoding\":\"ISO_8859_1\"}"
                + "}]}}";
        PassModel isoPass = JwtPassParser.parseJwt(
                hdr + "." + enc.encodeToString(isoPayload.getBytes(StandardCharsets.UTF_8)) + ".sig",
                "https://pay.google.com/gp/v/save/iso", 1L);
        assertEq("ISO-8859-1", isoPass.barcodeEncoding, "Google static barcode ISO_8859_1 parsed");
        BarcodeSymbology.RenderOutcome isoOut = BarcodeSymbology.resolveAndEncode(isoPass.getEffectiveBarcodeCandidates());
        assertEq(BarcodeSymbology.RenderOutcome.State.RENDERED_QR, isoOut.state, "ISO-8859-1 QR rendered");
        assertEq(3, isoOut.qrMatrix.eciAssignment, "ISO-8859-1 QR emits ECI 3");

        String badEncPayload = "{\"iss\":\"t\",\"payload\":{\"eventTicketObjects\":[{"
                + "\"id\":\"enc.bad\",\"barcode\":{\"type\":\"QR_CODE\",\"value\":\"HELLO\",\"renderEncoding\":\"EBCDIC_UNSUPPORTED_999\"}"
                + "}]}}";
        PassModel badEncPass = JwtPassParser.parseJwt(
                hdr + "." + enc.encodeToString(badEncPayload.getBytes(StandardCharsets.UTF_8)) + ".sig",
                "https://pay.google.com/gp/v/save/bad", 1L);
        BarcodeSymbology.RenderOutcome badEncOut = BarcodeSymbology.resolveAndEncode(badEncPass.getEffectiveBarcodeCandidates());
        assertEq(BarcodeSymbology.RenderOutcome.State.ENCODING_ERROR, badEncOut.state, "unsupported renderEncoding explicitly rejected");

        // 2. Rotating barcode respects renderEncoding and rejects unsupported encoding
        String badRotEnc = "{\"iss\":\"t\",\"payload\":{\"eventTicketObjects\":[{"
                + "\"id\":\"rot.bad\",\"rotatingBarcode\":{\"type\":\"QR_CODE\",\"renderEncoding\":\"UNKNOWN_ENC_X\","
                + "\"valuePattern\":\"V-{totp_value_0}\",\"totpDetails\":{\"algorithm\":\"TOTP_SHA1\",\"periodMillis\":30000,"
                + "\"parameters\":[{\"key\":\"3132333435363738393031323334353637383930\",\"valueLength\":6}]}}"
                + "}]}}";
        PassModel badRotPass = JwtPassParser.parseJwt(
                hdr + "." + enc.encodeToString(badRotEnc.getBytes(StandardCharsets.UTF_8)) + ".sig",
                "https://pay.google.com/gp/v/save/badrot", 1L);
        assertEq(null, badRotPass.rotatingSpec, "rotatingBarcode with unsupported renderEncoding rejected");
        assertTrue(badRotPass.rotatingError != null && !badRotPass.rotatingError.isEmpty(), "rotatingError populated");

        // 3. Multi-object JWT deduplicates payloads & enforces MAX_GOOGLE_OBJECTS = 50 (PERF-01)
        StringBuilder objs51 = new StringBuilder();
        for (int i = 0; i < 51; i++) {
            if (i > 0) objs51.append(',');
            objs51.append("{\"id\":\"o.").append(i).append("\",\"barcode\":{\"type\":\"QR_CODE\",\"value\":\"V").append(i).append("\"}}");
        }
        String jwt51 = hdr + "." + enc.encodeToString(("{\"iss\":\"t\",\"payload\":{\"eventTicketObjects\":[" + objs51 + "]}}").getBytes(StandardCharsets.UTF_8)) + ".sig";
        assertThrows(() -> JwtPassParser.parseJwtAll(jwt51, "https://pay.google.com/gp/v/save/" + jwt51, 1L),
                "Google JWT > 50 objects rejected");

        StringBuilder objs3 = new StringBuilder();
        for (int i = 0; i < 3; i++) {
            if (i > 0) objs3.append(',');
            objs3.append("{\"id\":\"m.").append(i).append("\",\"barcode\":{\"type\":\"QR_CODE\",\"value\":\"UNIQUE-").append(i).append("\"}}");
        }
        String jwt3 = hdr + "." + enc.encodeToString(("{\"iss\":\"t\",\"payload\":{\"eventTicketObjects\":[" + objs3 + "]}}").getBytes(StandardCharsets.UTF_8)) + ".sig";
        String fullUrl3 = "https://pay.google.com/gp/v/save/" + jwt3;
        java.util.List<PassModel> multi = JwtPassParser.parseJwtAll(jwt3, fullUrl3, 1L);
        assertEq(3, multi.size(), "3-object JWT parsed");
        assertTrue(multi.get(0).payload.rawJson.contains("UNIQUE-0") && !multi.get(0).payload.rawJson.contains("UNIQUE-2"),
                "per-ticket rawJson does not duplicate sibling objects");
        assertTrue(!multi.get(0).sourceUrl.contains(jwt3), "per-ticket sourceUrl redacted to prevent O(N^2)");
        assertEq(fullUrl3, multi.get(0).payload.sharedBundleSource, "sharedBundleSource stored once on ticket 0");
        assertEq(null, multi.get(1).payload.sharedBundleSource, "sibling ticket omits duplicate sharedBundleSource");

        java.io.File tmpRoot = java.nio.file.Files.createTempDirectory("passcatcher-dedup-test").toFile();
        try {
            PassStore store = PassStore.createUnencryptedForTest(tmpRoot);
            store.saveBatch(multi);
            assertEq(fullUrl3, store.loadBundleSource(multi.get(0).bundleSourceRef), "shared bundle source persisted once & retrievable");
        } finally {
            deleteDirRecursive(tmpRoot);
        }
    }

    private static void testHttpValidatorScopingAndAmbiguousIdentity() throws Exception {
        // 1. Last-Modified validator strictly scoped to its issuing resource URL (CONTRACT-04)
        PassModel p = new PassModel();
        p.webServiceUrl = "https://passes.example.com/ws";
        p.webServiceAuthToken = "tok";
        p.passTypeIdentifier = "pass.example.evt";
        p.serialNumber = "SER-1";
        String pollUrl = PassFetcher.buildAppleWebServiceUrl(p);
        assertEq("https://passes.example.com/ws/v1/passes/pass.example.evt/SER-1", pollUrl, "apple poll URL");

        // Validator from Airship download URL MUST NOT be sent to Apple webServiceURL!
        p.lastModifiedHeader = "Sat, 19 Dec 2026 10:00:00 GMT";
        p.lastModifiedUrl = "https://wallet-api.asnapieu.com/v1/pass/adaptive/ABC/ios";
        assertEq(null, PassFetcher.conditionalLastModifiedFor(p, pollUrl), "validator from different URL not reused");

        // Validator from same pollUrl IS sent
        p.lastModifiedUrl = pollUrl;
        assertEq("Sat, 19 Dec 2026 10:00:00 GMT", PassFetcher.conditionalLastModifiedFor(p, pollUrl), "same-resource validator sent");

        // 2. Replacement omitting Last-Modified clears stored validator + duplicate identities rejected (BUG-04)
        java.io.File tmpRoot = java.nio.file.Files.createTempDirectory("passcatcher-val-test").toFile();
        try {
            PassStore store = PassStore.createUnencryptedForTest(tmpRoot);
            byte[] t1 = buildZip(new String[][]{{"pass.json",
                    "{\"passTypeIdentifier\":\"pass.dup\",\"serialNumber\":\"S1\",\"description\":\"V1\",\"webServiceURL\":\"https://passes.example.com/ws\",\"authenticationToken\":\"tok\"}"}});
            byte[] t1UpdatedNoLm = buildZip(new String[][]{{"pass.json",
                    "{\"passTypeIdentifier\":\"pass.dup\",\"serialNumber\":\"S1\",\"description\":\"V2\",\"webServiceURL\":\"https://passes.example.com/ws\",\"authenticationToken\":\"tok\"}"}});
            byte[] t1DupA = buildZip(new String[][]{{"pass.json", "{\"passTypeIdentifier\":\"pass.dup\",\"serialNumber\":\"S1\",\"description\":\"Dup A\"}"}});
            byte[] t1DupB = buildZip(new String[][]{{"pass.json", "{\"passTypeIdentifier\":\"pass.dup\",\"serialNumber\":\"S1\",\"description\":\"Dup B\"}"}});

            ByteArrayOutputStream dupBundle = new ByteArrayOutputStream();
            try (ZipOutputStream zos = new ZipOutputStream(dupBundle)) {
                zos.putNextEntry(new ZipEntry("a.pkpass")); zos.write(t1DupA); zos.closeEntry();
                zos.putNextEntry(new ZipEntry("b.pkpass")); zos.write(t1DupB); zos.closeEntry();
            }

            PassImportService.NetworkClient mock = new PassImportService.NetworkClient() {
                @Override
                public PassFetcher.FetchResult fetchPass(String url) {
                    return PassFetcher.FetchResult.content(200, "application/vnd.apple.pkpasses", "dup.pkpasses",
                            null, url, java.util.Collections.singletonList(url),
                            dupBundle.toByteArray());
                }

                @Override
                public PassFetcher.FetchResult pollAppleWebService(PassModel pass) {
                    // Returns updated pass WITHOUT Last-Modified header!
                    return PassFetcher.FetchResult.content(200, "application/vnd.apple.pkpass", "v2.pkpass",
                            null, pollUrl, java.util.Collections.singletonList(pollUrl),
                            t1UpdatedNoLm);
                }
            };

            PassImportService svc = new PassImportService(store, mock);
            PassModel saved = svc.importLocalArchive(t1, "t1.pkpass", "https://wallet-api.asnapieu.com/v1/pass/adaptive/X", 1L).savedPasses.get(0);
            saved.lastModifiedHeader = "Sat, 19 Dec 2026 10:00:00 GMT";
            saved.lastModifiedUrl = pollUrl;
            store.updateIfRevisionMatches(saved, saved.revision);

            PassModel loaded = store.load(saved.id, false);
            PassImportService.Outcome polled = svc.pollApplePass(loaded, 2L);
            assertEq(PassImportService.Outcome.Kind.SAVED, polled.kind, "poll updated without Last-Modified");
            assertEq(null, polled.savedPasses.get(0).lastModifiedHeader, "omitted Last-Modified clears old validator");
            assertEq(null, polled.savedPasses.get(0).lastModifiedUrl, "omitted Last-Modified clears old validator URL");

            // Duplicate matching identities in response MUST be rejected ambiguously!
            PassModel latest = store.load(saved.id, false);
            PassImportService.Outcome ambig = svc.refetchPass(latest, 3L);
            assertEq(PassImportService.Outcome.Kind.ERROR, ambig.kind, "ambiguous duplicate identities rejected");
            assertEq(PassImportService.PassError.AMBIGUOUS_IDENTITY, ambig.errorCode, "AMBIGUOUS_IDENTITY error code");
            assertEq("V2", store.load(saved.id, false).title, "existing ticket untouched on ambiguity");
        } finally {
            deleteDirRecursive(tmpRoot);
        }
    }

    private static void testBarcodeRefreshGuardAndContrast() {
        // 1. BarcodeRefreshGuard prevents out-of-order updates, period-rollover staleness, and caches cleanly (BUG-02, CONTRACT-03)
        RotatingBarcodeSpec spec = new RotatingBarcodeSpec("QR_CODE", "T-{totp_value_0}", "KEEP ALT",
                "UTF-8", "TOTP_SHA1", 30_000L,
                java.util.Collections.singletonList(new RotatingBarcodeSpec.TotpParam("3132333435363738393031323334353637383930", 6)));
        assertEq("KEEP ALT", spec.displayLabel("T-123456"), "alternateText preserved over raw value");

        BarcodeRefreshGuard guard = new BarcodeRefreshGuard();
        guard.bindPass("p1", 1L);
        BarcodeRefreshGuard.RequestToken t1 = guard.tryBegin("p1", 1L);
        assertTrue(t1 != null, "first request accepted");
        assertEq(null, guard.tryBegin("p1", 1L), "second concurrent request coalesced");

        BarcodeSymbology.RenderOutcome okOutcome = BarcodeSymbology.resolveAndEncode(
                BarcodeSymbology.singleCandidateList("QR_CODE", "T-123456", "UTF-8", "KEEP ALT"));
        assertEq("KEEP ALT", okOutcome.selectDisplayLabel(), "RenderOutcome preserves altText");

        // Period rolled over between compute (29_500ms -> bucket 0) and apply (30_100ms -> bucket 1) -> MUST clear & rerun!
        BarcodeRefreshGuard.Completion rolledOver = guard.complete(t1, 29_500L, 30_100L, spec, okOutcome);
        assertEq(BarcodeRefreshGuard.Decision.CLEAR_AND_SHOW_ERROR, rolledOver.decision, "expired rollover clears stale code");
        assertTrue(rolledOver.rerunQueued, "expired rollover triggers immediate rerun");

        // Valid completion within same period applies & caches
        BarcodeRefreshGuard.RequestToken t2 = guard.tryBegin("p1", 1L);
        BarcodeRefreshGuard.Completion applied = guard.complete(t2, 31_000L, 31_200L, spec, okOutcome);
        assertEq(BarcodeRefreshGuard.Decision.APPLY, applied.decision, "valid same-period result applied");
        assertTrue(guard.getReusableOutcome("p1", 1L, spec, 40_000L) != null, "reusable within same period");
        assertEq(null, guard.getReusableOutcome("p1", 1L, spec, 61_000L), "not reusable in next period");

        // Stale token from previous sequence or revision ignored
        BarcodeRefreshGuard.Completion stale = guard.complete(t1, 31_000L, 31_200L, spec, okOutcome);
        assertEq(BarcodeRefreshGuard.Decision.IGNORE_STALE, stale.decision, "stale token ignored");

        // Error clears cached barcode immediately
        BarcodeRefreshGuard.RequestToken t3 = guard.tryBegin("p1", 1L);
        BarcodeRefreshGuard.Completion errComp = guard.complete(t3, 61_000L, 61_100L, spec,
                BarcodeSymbology.RenderOutcome.rotatingError("QR_CODE", "KEEP ALT", "boom"));
        assertEq(BarcodeRefreshGuard.Decision.CLEAR_AND_SHOW_ERROR, errComp.decision, "error clears previous barcode");
        assertEq(null, guard.getReusableOutcome("p1", 1L, spec, 61_200L), "cache cleared on error");

        // 2. Exhaustive contrast >= 4.5:1 across all 256 grays (specifically including #777777!) (A11Y-01)
        int chosenOn777 = PassModel.ensureReadableText(0xFF777777, 0xFF777777);
        assertEq(0xFF000000, chosenOn777, "#777777 falls back to pure black");
        assertTrue(PassModel.contrastRatio(chosenOn777, 0xFF777777) >= 4.5, "#777777 contrast >= 4.5:1");
        for (int g = 0; g <= 255; g++) {
            int bg = (0xFF << 24) | (g << 16) | (g << 8) | g;
            int fg = PassModel.ensureReadableText(bg, bg);
            assertTrue(PassModel.contrastRatio(fg, bg) >= 4.5, "gray " + g + " contrast >= 4.5");
        }
    }

    private static void testV17TutuCompanion() throws Exception {
        // 1. Original signed Apple .pkpass is preserved byte-for-byte through PassStore (encrypted on disk)
        byte[] origZip = buildZip(new String[][]{
                {"pass.json", "{\"formatVersion\":1,\"serialNumber\":\"SN-1\",\"description\":\"Concert\",\"organizationName\":\"Venue\",\"eventTicket\":{\"primaryFields\":[{\"key\":\"p1\",\"label\":\"SHOW\",\"value\":\"Live\"}]}}"},
                {"manifest.json", "{\"pass.json\":\"0000000000000000000000000000000000000000\"}"},
                {"signature", "FAKE-PKCS7-SIGNATURE-BYTES"}
        });
        java.io.File root = java.nio.file.Files.createTempDirectory("pc-v17-tutu").toFile();
        try {
            StoreCipher xorCipher = new StoreCipher() {
                @Override public byte[] encrypt(byte[] pt) {
                    byte[] out = new byte[pt.length + 4];
                    out[0] = 'P'; out[1] = 'C'; out[2] = 'E'; out[3] = '1';
                    for (int i = 0; i < pt.length; i++) out[i + 4] = (byte) (pt[i] ^ 0x5A);
                    return out;
                }
                @Override public byte[] decrypt(byte[] st) throws IOException {
                    if (st.length < 4 || st[0] != 'P') throw new DecryptionException("bad");
                    byte[] out = new byte[st.length - 4];
                    for (int i = 0; i < out.length; i++) out[i] = (byte) (st[i + 4] ^ 0x5A);
                    return out;
                }
                @Override public boolean isEncryptedEnvelope(byte[] st) {
                    return st != null && st.length >= 4 && st[0] == 'P' && st[1] == 'C' && st[2] == 'E' && st[3] == '1';
                }
            };
            PassStore store = new PassStore(root, xorCipher);
            store.initializeAndMigrate();

            PassImportService svc = new PassImportService(store);
            PassImportService.Outcome saved = svc.importLocalArchive(
                    origZip, "concert.pkpass", "content://test/concert.pkpass", 1000L,
                    PassImportService.HandoffMode.SAVE_AND_PACKAGE);
            assertEq(PassImportService.Outcome.Kind.SAVED, saved.kind, "v17 save+package saved");
            assertTrue(saved.handoffPackage != null, "v17 save+package produced handoff package");
            assertTrue(saved.handoffPackage.preservedOriginalSignature, "v17 preserves original signature flag");
            assertEq(TutuPassPackager.MIME_PKPASS, saved.handoffPackage.mimeType, "v17 single pkpass mime");
            assertTrue(java.util.Arrays.equals(origZip, saved.handoffPackage.bytes), "v17 byte-exact original pkpass");

            String savedId = saved.savedPasses.get(0).id;
            assertTrue(store.hasOriginalPkpass(savedId), "v17 archive.pkpass persisted");
            assertTrue(java.util.Arrays.equals(origZip, store.readOriginalPkpass(savedId)), "v17 decrypted original matches");
            // Verify archive.pkpass on disk is NOT plaintext ZIP!
            java.io.File passDir = new java.io.File(root, savedId);
            boolean foundEncryptedArchive = false;
            for (java.io.File child : passDir.listFiles()) {
                java.io.File arch = new java.io.File(child, "archive.pkpass");
                if (arch.isFile()) {
                    byte[] onDisk = java.nio.file.Files.readAllBytes(arch.toPath());
                    assertTrue(onDisk[0] == 'P' && onDisk[1] == 'C' && onDisk[2] == 'E' && onDisk[3] == '1',
                            "v17 archive.pkpass encrypted on disk");
                    foundEncryptedArchive = true;
                }
            }
            assertTrue(foundEncryptedArchive, "v17 archive.pkpass found in active generation");

            // 2. PASS_THROUGH mode stages eligible pass WITHOUT persisting to PassStore
            PassImportService.Outcome pt = svc.importLocalArchive(
                    origZip, "concert2.pkpass", "content://test/concert2.pkpass", 2000L,
                    PassImportService.HandoffMode.PASS_THROUGH);
            assertEq(PassImportService.Outcome.Kind.STAGED_HANDOFF, pt.kind, "v17 pass-through returns STAGED_HANDOFF");
            assertTrue(pt.handoffPackage != null && java.util.Arrays.equals(origZip, pt.handoffPackage.bytes),
                    "v17 pass-through bytes exact");
            assertEq(1, store.listSummaries().size(), "v17 pass-through wrote 0 extra passes to store");

            // 3. Static Google Wallet JWT (with Aztec & PDF417 + valid PNG + invalid PNG + expiration + surrogates)
            Base64.Encoder b64 = Base64.getUrlEncoder().withoutPadding();
            String hdr = b64.encodeToString("{\"alg\":\"RS256\"}".getBytes(StandardCharsets.UTF_8));
            String gwPayload = "{\"iss\":\"rail@example.com\",\"typ\":\"savetowallet\",\"payload\":{\"transitObjects\":[{"
                    + "\"id\":\"rail.aztec.1\",\"issuerName\":\"EuroRail\",\"tripType\":\"ONE_WAY\","
                    + "\"validTimeInterval\":{\"end\":{\"date\":\"2027-06-15T12:30:00+02:00\"}},"
                    + "\"barcode\":{\"type\":\"AZTEC\",\"value\":\"AZTEC-TICKET-99\",\"renderEncoding\":\"UTF_8\",\"alternateText\":\"TKT-99\"}"
                    + "}]}}";
            String gwUrl = "https://pay.google.com/gp/v/save/" + hdr + "."
                    + b64.encodeToString(gwPayload.getBytes(StandardCharsets.UTF_8)) + ".sig";
            PassImportService.Outcome gwPt = svc.importFromText(gwUrl, 3000L, PassImportService.HandoffMode.PASS_THROUGH);
            assertEq(PassImportService.Outcome.Kind.STAGED_HANDOFF, gwPt.kind, "v17 static Google JWT pass-through");
            assertTrue(gwPt.handoffPackage != null && !gwPt.handoffPackage.preservedOriginalSignature,
                    "v17 Google JWT synthesized as unsigned");
            assertEq(TutuPassPackager.MIME_PKPASS, gwPt.handoffPackage.mimeType, "v17 single Google JWT mime");
            // Validate Tutu manifest.json SHA-1 integrity, no signature entry, Aztec format, ISO-8601 UTC date
            Map<String, byte[]> synthEntries = readZipEntries(gwPt.handoffPackage.bytes);
            assertTrue(synthEntries.containsKey("pass.json") && synthEntries.containsKey("manifest.json"),
                    "v17 synthesized has pass.json + manifest.json");
            assertTrue(!synthEntries.containsKey("signature"), "v17 synthesized omits signature (honest Unsigned)");
            Map<String, Object> manifest = MiniJson.parseObject(new String(synthEntries.get("manifest.json"), StandardCharsets.UTF_8));
            assertEq(1, manifest.size(), "v17 manifest lists exact entries");
            assertEq(sha1HexTest(synthEntries.get("pass.json")), manifest.get("pass.json"), "v17 manifest SHA-1 exact match");
            Map<String, Object> passJson = MiniJson.parseObject(new String(synthEntries.get("pass.json"), StandardCharsets.UTF_8));
            assertEq(1L, passJson.get("formatVersion"), "v17 formatVersion == 1");
            assertEq("EuroRail", passJson.get("organizationName"), "v17 organizationName preserved");
            assertEq("2027-06-15T10:30:00Z", passJson.get("expirationDate"), "v17 expirationDate UTC ISO-8601");
            assertTrue(passJson.containsKey("boardingPass"), "v17 transit mapped to boardingPass");
            Map<String, Object> bcNode = MiniJson.getObject(passJson, "barcode");
            assertEq("PKBarcodeFormatAztec", bcNode.get("format"), "v17 Aztec barcode preserved for Tutu");
            assertEq("AZTEC-TICKET-99", bcNode.get("message"), "v17 Aztec payload preserved");
            assertEq("UTF-8", bcNode.get("messageEncoding"), "v17 Tutu allowed encoding");
            // Round-trip synthesized .pkpass back through PkPassParser
            PassModel reparsed = PkPassParser.parse(gwPt.handoffPackage.bytes, PassModel.SourceType.LOCAL_PKPASS, "file:///s.pkpass", 0L);
            assertEq("AZTEC-TICKET-99", reparsed.barcodeValue, "v17 synthesized round-trips through PkPassParser");

            // 4. Multi-object Google Wallet JWT -> .pkpasses bundle matching BundleEntryAllowlist.PkpassOnly
            String multiPayload = "{\"iss\":\"venue@example.com\",\"typ\":\"savetowallet\",\"payload\":{\"eventTicketObjects\":["
                    + "{\"id\":\"v.1\",\"eventName\":{\"defaultValue\":{\"value\":\"Show A\"}},\"barcode\":{\"type\":\"QR_CODE\",\"value\":\"QR-A\"}},"
                    + "{\"id\":\"v.2\",\"eventName\":{\"defaultValue\":{\"value\":\"Show B\"}},\"barcode\":{\"type\":\"PDF_417\",\"value\":\"PDF-B\"}}"
                    + "]}}";
            String multiUrl = "https://pay.google.com/gp/v/save/" + hdr + "."
                    + b64.encodeToString(multiPayload.getBytes(StandardCharsets.UTF_8)) + ".sig";
            PassImportService.Outcome multiPt = svc.importFromText(multiUrl, 4000L, PassImportService.HandoffMode.PASS_THROUGH);
            assertEq(PassImportService.Outcome.Kind.STAGED_HANDOFF, multiPt.kind, "v17 multi Google JWT staged");
            assertEq(TutuPassPackager.MIME_PKPASSES, multiPt.handoffPackage.mimeType, "v17 multi uses pkpasses mime");
            assertEq(2, multiPt.handoffPackage.passCount, "v17 multi count == 2");
            Map<String, byte[]> bundleEntries = readZipEntries(multiPt.handoffPackage.bytes);
            assertTrue(bundleEntries.containsKey("pass-01.pkpass") && bundleEntries.containsKey("pass-02.pkpass"),
                    "v17 bundle root-level .pkpass entries");
            assertEq(2, PkPassParser.parseAnyBundle(multiPt.handoffPackage.bytes, PassModel.SourceType.LOCAL_PKPASS, "f", 0L).size(),
                    "v17 synthesized pkpasses parses cleanly");

            // 5. Rotating TOTP ticket in PASS_THROUGH mode MUST NOT forward; MUST fall back to SAVED!
            String rotPayload = "{\"iss\":\"tix@example.com\",\"typ\":\"savetowallet\",\"payload\":{\"eventTicketObjects\":[{"
                    + "\"id\":\"rot.1\",\"eventName\":{\"defaultValue\":{\"value\":\"Dynamic Show\"}},"
                    + "\"rotatingBarcode\":{\"type\":\"QR_CODE\",\"valuePattern\":\"{totp_value_0}\","
                    + "\"totpDetails\":{\"algorithm\":\"TOTP_SHA1\",\"periodMillis\":30000,"
                    + "\"parameters\":[{\"key\":\"3132333435363738393031323334353637383930\",\"valueLength\":6}]}}"
                    + "}]}}";
            String rotUrl = "https://pay.google.com/gp/v/save/" + hdr + "."
                    + b64.encodeToString(rotPayload.getBytes(StandardCharsets.UTF_8)) + ".sig";
            PassImportService.Outcome rotOut = svc.importFromText(rotUrl, 59000L, PassImportService.HandoffMode.PASS_THROUGH);
            assertEq(PassImportService.Outcome.Kind.SAVED, rotOut.kind, "v17 rotating TOTP falls back to SAVED");
            assertEq(TutuPassPackager.Eligibility.UNSUPPORTED_ROTATING, rotOut.handoffEligibility,
                    "v17 rotating marked UNSUPPORTED_ROTATING");
            assertEq(null, rotOut.handoffPackage, "v17 rotating produces no handoff package");

            // 6. Thin ID-only Google JWT, Samsung encrypted, Huawei encrypted, and Apple .order are blocked
            String thinPayload = "{\"iss\":\"tix@example.com\",\"typ\":\"savetowallet\",\"payload\":{\"eventTicketObjects\":[{\"id\":\"3388.thin1\"}]}}";
            PassModel thinPass = JwtPassParser.parseJwt(hdr + "." + b64.encodeToString(thinPayload.getBytes(StandardCharsets.UTF_8)) + ".sig",
                    "https://pay.google.com/gp/v/save/thin", 0L);
            assertEq(TutuPassPackager.Eligibility.UNSUPPORTED_THIN_JWT,
                    TutuPassPackager.checkEligibility(thinPass, false), "v17 thin JWT blocked");

            PassModel sw = JwtPassParser.parseSamsungWalletLink("https://a.swallet.link/atw/v1/abc?cardId=1", 0L);
            assertEq(TutuPassPackager.Eligibility.UNSUPPORTED_ENCRYPTED,
                    TutuPassPackager.checkEligibility(sw, false), "v17 Samsung encrypted blocked");

            PassModel hw = JwtPassParser.parseHuaweiWalletLink("wallet://com.huawei.wallet/walletkit/consumer/pass/save?jwt=a.b.c", 0L);
            assertEq(TutuPassPackager.Eligibility.UNSUPPORTED_ENCRYPTED,
                    TutuPassPackager.checkEligibility(hw, false), "v17 Huawei encrypted blocked");

            PassModel ord = new PassModel();
            ord.isOrderPass = true;
            ord.sourceType = PassModel.SourceType.APPLE_ORDER;
            assertEq(TutuPassPackager.Eligibility.UNSUPPORTED_ORDER,
                    TutuPassPackager.checkEligibility(ord, false), "v17 Apple order blocked");

            String unsupported = hdr + "." + b64.encodeToString(gwPayload.replace("AZTEC", "EAN_13")
                    .getBytes(StandardCharsets.UTF_8)) + ".sig";
            PassImportService.Outcome kept = svc.importFromText(unsupported, 60000L, PassImportService.HandoffMode.PASS_THROUGH);
            assertEq(PassImportService.Outcome.Kind.SAVED, kept.kind, "ineligible barcode saved locally");
            assertEq("EAN_13-TICKET-99", store.load(kept.savedPasses.get(0).id).barcodeValue,
                    "unsupported barcode value preserved");

            // 7. PNG header validator accepts genuine PNG header and rejects non-PNG & oversized PNG
            byte[] validPng = new byte[]{
                    (byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A,
                    0, 0, 0, 13, 'I', 'H', 'D', 'R',
                    0, 0, 0, 16, 0, 0, 0, 16, 8, 6, 0, 0, 0
            };
            byte[] hugePng = java.util.Arrays.copyOf(validPng, validPng.length);
            hugePng[16] = 0; hugePng[17] = 0; hugePng[18] = 0x20; hugePng[19] = 0x00; // 8192
            hugePng[20] = 0; hugePng[21] = 0; hugePng[22] = 0x20; hugePng[23] = 0x00; // 8192 (> 4096*4096)
            assertTrue(TutuPassPackager.isValidTutuPng(validPng), "v17 valid PNG accepted");
            assertTrue(!TutuPassPackager.isValidTutuPng(hugePng), "v17 >16MP PNG rejected");
            assertTrue(!TutuPassPackager.isValidTutuPng("not a png".getBytes(StandardCharsets.UTF_8)), "v17 non-PNG rejected");

            // 8. Surrogate stripping & length clamping
            String weird = "Hi\uD800Bad" + repeat("a", 300);
            String clamped = TutuPassPackager.clampText(weird, 256);
            assertEq(256, clamped.length(), "v17 name clamped to 256");
            assertTrue(clamped.indexOf('\uD800') < 0, "v17 unpaired high surrogate stripped");

            // 9. Google Wallet field label humanization & readable nested field extraction
            String nicePayload = "{\"iss\":\"rail@example.com\",\"typ\":\"savetowallet\",\"payload\":{\"transitObjects\":[{"
                    + "\"id\":\"rail.nice.1\",\"tripType\":\"ONE_WAY\",\"passengerNames\":\"A. Example\","
                    + "\"origin\":{\"airportIataCode\":\"BER\"},\"destination\":{\"airportIataCode\":\"MUC\"},"
                    + "\"flightHeader\":{\"carrier\":{\"carrierIataCode\":\"LH\"},\"flightNumber\":\"194\"},"
                    + "\"balance\":{\"currencyCode\":\"EUR\",\"micros\":12500000},"
                    + "\"loyaltyPoints\":{\"label\":\"pts\",\"balance\":{\"int\":420}}"
                    + "}]}}";
            PassModel nice = JwtPassParser.parseJwt(hdr + "."
                    + b64.encodeToString(nicePayload.getBytes(StandardCharsets.UTF_8)) + ".sig",
                    "https://pay.google.com/gp/v/save/nice", 0L);
            assertTrue(hasField(nice, "Origin", "BER"), "origin IATA humanized");
            assertTrue(hasField(nice, "Destination", "MUC"), "destination IATA humanized");
            assertTrue(hasField(nice, "Trip Type", "ONE_WAY"), "tripType humanized");
            assertTrue(hasField(nice, "Passenger Names", "A. Example"), "passengerNames humanized");
            assertTrue(hasField(nice, "Flight Header", "LH 194"), "flightHeader humanized");
            assertTrue(hasField(nice, "Balance", "12.5 EUR"), "balance formatted");
            assertTrue(hasField(nice, "Loyalty Points", "420 pts"), "loyaltyPoints formatted");
        } finally {
            PassStore.deleteRecursiveVerified(root);
        }
    }

    private static boolean hasField(PassModel pass, String label, String value) {
        for (PassModel.PassField f : pass.fields) {
            if (label.equals(f.label) && value.equals(f.value)) return true;
        }
        return false;
    }

    private static Map<String, byte[]> readZipEntries(byte[] zipBytes) throws IOException {
        Map<String, byte[]> map = new java.util.LinkedHashMap<>();
        try (java.util.zip.ZipInputStream zis = new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(zipBytes))) {
            ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                while ((n = zis.read(buf)) != -1) out.write(buf, 0, n);
                map.put(e.getName(), out.toByteArray());
                zis.closeEntry();
            }
        }
        return map;
    }

    private static String sha1HexTest(byte[] data) throws Exception {
        byte[] d = java.security.MessageDigest.getInstance("SHA-1").digest(data);
        StringBuilder sb = new StringBuilder(40);
        for (byte b : d) sb.append(String.format(java.util.Locale.ROOT, "%02x", b & 0xFF));
        return sb.toString();
    }

    private static void testV16Regressions() throws Exception {
        String issuer = "https://issuer.example/ticket";
        String google = "https://pay.google.com/gp/v/save/short";
        String masked = PassModel.redactUrl(google);
        assertEq(masked, PassModel.redactUrl(masked), "idempotent multi-object redaction");
        assertEq("https://cdn.example/a%20b?k=a%2Bb", PassFetcher.upgradeHttpToHttps(
                "http://cdn.example:80/a%20b?k=a%2Bb"), "preserve raw escapes on upgrade");
        for (String host : new String[]{"https://pub1.pskt.io/a", "https://wallet-api.asnapieu.com/v1/pass/adaptive/short",
                "https://issuer.example:8443/ticket", "https://other.example/path"}) {
            assertEq(PassFetcher.FetchResult.Kind.CONSENT, PassFetcher.classifyRedirect(
                    302, issuer, host, java.util.Collections.singletonList(issuer)).kind, "all new origins pause");
        }
        String direct = "https://mobilepass.cineworld.co.uk/v1/Passes/pass.uk.co.cineworld.event.ticket?serialNumber=1";
        assertEq(PassFetcher.FetchResult.Kind.CONSENT, PassFetcher.classifyRedirect(
                302, direct, "https://mobilepass.cineworld.co.uk/login", java.util.Collections.emptyList()).kind,
                "same host outside direct route needs consent");
        assertEq(null, PassFetcher.classifyRedirect(302, direct,
                "https://mobilepass.cineworld.co.uk/v1/Passes/pass.uk.co.cineworld.event.ticket?serialNumber=2",
                java.util.Collections.emptyList()), "same host direct route redirect");
        assertEq(null, PassFetcher.classifyRedirect(302, issuer, "https://issuer.example:443/file",
                java.util.Collections.emptyList()), "same origin redirect");
        for (String invalid : new String[]{"x\ry", "x\ny", "a\u0000b", "ö"}) {
            try {
                PassFetcher.validateHeader(invalid);
                throw new AssertionError("Invalid header accepted");
            } catch (IOException expected) { passed++; }
        }
        for (String ip : new String[]{"2001:2::1", "2001:10::1", "2001:20::1", "3fff::1", "::ffff:0:1:1"}) {
            assertTrue(!PassFetcher.isPublicAddress(java.net.InetAddress.getByName(ip)), "reserved IPv6 rejected");
        }
        assertEq("https://issuer.example/file.pkpass#open",
                WalletUrlParser.extractLinksFromHtml("<a href='/file.pkpass#open'>Download</a>", issuer).pkpassUrl,
                "fragment preserved for HTML");
        String raw = "{ \"description\" : \"name\", \"serialNumber\":\"1\", \"extra\":18446744073709551619 }";
        PassModel localized = PkPassParser.parse(buildZip(new String[][]{{"pass.json", raw},
                {"Base.lproj/pass.strings", "\"name\" = \"My ticket\";"}}), PassModel.SourceType.LOCAL_PKPASS, issuer, 0);
        assertEq(raw, localized.payload.rawJson, "exact Apple JSON preserved");
        assertEq("My ticket", localized.title, "Apple strings substitution");
        assertEq("18446744073709551619", MiniJson.stringify(MiniJson.parse("18446744073709551619")), "lossless integer");
        assertThrows(() -> MiniJson.parse("\"" + repeat("x", 524289) + "\""), "string limit");
        assertEq(PassModel.parseIsoTimestampMillis("2026-03-01T10:00:00Z"),
                PassModel.parseIsoTimestampMillis("2026-03-01T11:00:00+0100"), "compact timezone");
        localized.isOrderPass = true;
        localized.lifecycleState = "completed";
        assertTrue(localized.computeLifecycleStatus(0) != PassModel.LifecycleStatus.EXPIRED, "completed order");
        PassModel legacy = PassModel.fromMetadataMap(MiniJson.parseObject(
                "{\"rotatingTotpKeyHex\":\"bad\",\"rotatingValuePattern\":\"{totp_value_0}\"}"));
        assertTrue(legacy.rotatingError != null, "legacy error retained");
        for (String bad : new String[]{"1", "1.5", "1500.2", "null", "\"abc\"", "999999999999999999999"}) {
            String json = "{\"type\":\"QR_CODE\",\"valuePattern\":\"{totp_value_0}\",\"totpDetails\":{\"periodMillis\":"
                    + bad + ",\"parameters\":[{\"key\":\"3132333435363738393031323334353637383930\"}]}}";
            assertThrows(() -> RotatingBarcodeSpec.parseFromGoogleJson(MiniJson.parseObject(json)), "invalid period " + bad);
        }
        RotatingBarcodeSpec spec = new RotatingBarcodeSpec("QR_CODE", "{totp_value_0}-{totp_timestamp_seconds}",
                null, "TOTP_SHA1", 30000L, java.util.Collections.singletonList(
                new RotatingBarcodeSpec.TotpParam("3132333435363738393031323334353637383930", 6)));
        BarcodeRefreshGuard guard = new BarcodeRefreshGuard();
        guard.bindPass("ts", 1L);
        guard.complete(guard.tryBegin("ts", 1L), 5500, 5600, spec, BarcodeSymbology.resolveAndEncode(
                BarcodeSymbology.singleCandidateList("QR_CODE", "code", "UTF-8", null)));
        assertTrue(!guard.isDisplayedExpired(spec, 6000), "timestamp swap keeps valid pixels");
        assertTrue(guard.isDisplayedExpired(spec, 30000), "timestamp period rollover clears pixels");

        java.io.File root = java.nio.file.Files.createTempDirectory("pc-v16").toFile();
        try {
            PassStore store = PassStore.createUnencryptedForTest(root);
            PassModel first = new PassModel();
            first.id = "one";
            first.heroImageUrl = "https://example.com/image";
            first.payload.rawJson = raw;
            for (int i = 0; i < 40; i++) first.barcodeCandidates.addAll(
                    BarcodeSymbology.singleCandidateList("AZTEC", "abc", null, null));
            first.barcodeCandidates.addAll(BarcodeSymbology.singleCandidateList("QR_CODE", "valid", null, null));
            store.saveNew(first);
            assertEq(41, first.barcodeCandidates.size(), "serialization leaves input unchanged");
            assertEq("valid", BarcodeSymbology.resolveAndEncode(store.load(first.id).barcodeCandidates).renderedValue,
                    "late QR survives persistence");
            try {
                store.saveNew(first);
                throw new AssertionError("Existing ID reused");
            } catch (IOException expected) { passed++; }
            PassModel next = new PassModel();
            next.id = "two";
            try {
                store.saveBatch(java.util.Arrays.asList(next, next));
                throw new AssertionError("Duplicate ID allowed");
            } catch (IOException expected) { passed++; }
            assertEq(1, store.listSummaries().size(), "ID collision preserves existing batch");
            checkSlowImages();
            byte[] image = {1, 2, 3};
            store.saveImageIfRevisionMatches("one", 1L, "hero.png", image);
            PassModel current = store.load("one");
            assertEq(2L, current.revision, "hero save advances revision");
            assertEq(raw, current.payload.rawJson, "hero save preserves raw payload");
            store.updateIfRevisionMatches(current, 2L);
            assertTrue(java.util.Arrays.equals(image, store.readImageBytes("one", "hero.png")), "hero survives update");
            current = store.load("one");
            current.heroImageUrl += "2";
            store.updateIfRevisionMatches(current, 3L);
            assertTrue(!store.hasImage("one", "hero.png"), "changed hero URL invalidates cache");
            String payload = "{\"payload\":{\"loyaltyClasses\":[{\"id\":\"c\",\"programName\":\"Rewards\"}],"
                    + "\"loyaltyObjects\":[{\"id\":\"t\",\"classId\":\"c\",\"accountName\":\"Tester\"}]}}";
            Base64.Encoder enc = Base64.getUrlEncoder().withoutPadding();
            String jwt = "eyJhbGciOiJSUzI1NiJ9." + enc.encodeToString(payload.getBytes(StandardCharsets.UTF_8)) + ".sig";
            PassModel member = JwtPassParser.parseJwt(jwt, google, 0);
            assertEq("Rewards", member.title, "matched class fields");
            assertEq(payload, member.payload.rawJson, "decoded JWT payload preserved");
            assertTrue(member.fields.stream().anyMatch(f -> "Tester".equals(f.value)), "loyalty account");
            assertThrows(() -> JwtPassParser.parseJwt("eyJhbGciOiJSUzI1NiJ9.eyJpc3MiOiJhIn0.sig", google, 0),
                    "unrelated JWT rejected");
            PassImportService offline = new PassImportService(store, new PassImportService.NetworkClient() {
                public PassFetcher.FetchResult fetchPass(String url) { throw new AssertionError("Offline URL contacted"); }
                public PassFetcher.FetchResult pollAppleWebService(PassModel pass) { throw new AssertionError(); }
            });
            assertEq(PassImportService.Outcome.Kind.SAVED, offline.fetchConfirmedUrl(issuer,
                    "https://pay.google.com/gp/v/save/" + jwt, PassModel.SourceType.WAAS_PKPASS,
                    java.util.Collections.singletonList(issuer), true, 0).kind, "confirmed redirect dispatches offline");
        } finally {
            PassStore.deleteRecursiveVerified(root);
        }
    }

    private static void testV15HardeningAndEdgeCases() throws Exception {
        // 1. PassStore rejects null cipher (ARCH-03)
        java.io.File tmpRoot = java.nio.file.Files.createTempDirectory("passcatcher-v15-test").toFile();
        try {
            assertThrows(() -> new PassStore(tmpRoot, null), "PassStore rejects null cipher");

            // 2. Journal recovery ordering: pending + committed preserves batch and deletes pending FIRST (BUG-01)
            java.io.File journalRoot = new java.io.File(tmpRoot, "journal-store");
            PassStore jStore = PassStore.createUnencryptedForTest(journalRoot);
            PassModel committedPass = new PassModel();
            committedPass.id = "keep-me";
            committedPass.title = "Committed Pass";
            jStore.saveNew(committedPass);

            // Simulate crash AFTER commit marker was written but BEFORE pending was deleted
            java.io.File pendingBoth = new java.io.File(journalRoot, ".batch-abc.pending");
            java.io.File committedBoth = new java.io.File(journalRoot, ".batch-abc.committed");
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(pendingBoth)) {
                out.write("pass:keep-me\n".getBytes(StandardCharsets.UTF_8));
            }
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(committedBoth)) {
                out.write("ok".getBytes(StandardCharsets.UTF_8));
            }
            PassStore recoveredStore = PassStore.createUnencryptedForTest(journalRoot);
            recoveredStore.initializeAndMigrate();
            assertEq("Committed Pass", recoveredStore.load("keep-me", false).title, "committed batch preserved on recovery");
            assertTrue(!pendingBoth.exists() && !committedBoth.exists(), "both journal files cleaned up safely");

            // Simulate crash BEFORE commit marker (pending-only -> MUST roll back incomplete pass)
            PassModel orphanPass = new PassModel();
            orphanPass.id = "orphan-pass";
            orphanPass.title = "Orphan";
            recoveredStore.saveNew(orphanPass);
            java.io.File pendingOnly = new java.io.File(journalRoot, ".batch-xyz.pending");
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(pendingOnly)) {
                out.write("pass:orphan-pass\n".getBytes(StandardCharsets.UTF_8));
            }
            PassStore recoveredStore2 = PassStore.createUnencryptedForTest(journalRoot);
            recoveredStore2.initializeAndMigrate();
            assertEq(PassStore.LoadResult.Status.MISSING, recoveredStore2.loadDetailed("orphan-pass", false).status,
                    "pending-only incomplete batch rolled back");
            assertTrue(!pendingOnly.exists(), "pending-only journal cleaned after rollback");

            // 3. Aggregate >2048 fields in .pkpass capped safely so saved pass always reloads (BUG-02)
            StringBuilder manyFields = new StringBuilder();
            for (int i = 0; i < 1200; i++) {
                if (i > 0) manyFields.append(',');
                manyFields.append("{\"key\":\"k").append(i).append("\",\"label\":\"L\",\"value\":\"V").append(i).append("\"}");
            }
            String bigPassJson = "{\"description\":\"Big Fields Pass\",\"eventTicket\":{"
                    + "\"secondaryFields\":[" + manyFields + "],"
                    + "\"backFields\":[" + manyFields + "]}}";
            byte[] bigZip = buildZip(new String[][]{{"pass.json", bigPassJson}});
            PassModel bigModel = PkPassParser.parse(bigZip, PassModel.SourceType.LOCAL_PKPASS, "file:///big.pkpass", 1L);
            assertTrue(bigModel.fields.size() <= PassModel.MAX_PERSISTED_FIELDS, "aggregate fields capped <= 1024");
            recoveredStore2.saveNew(bigModel);
            PassModel reloadedBig = recoveredStore2.load(bigModel.id, true);
            assertTrue(reloadedBig != null && "Big Fields Pass".equals(reloadedBig.title), "big pass reloads cleanly");
            assertTrue(reloadedBig.payload.rawJson.contains("V1199"), "full original rawJson preserved beyond display cap");

            // 4. Legacy plaintext migration re-encrypts files automatically (SEC-04)
            java.io.File migRoot = new java.io.File(tmpRoot, "mig-store");
            PassStore plainStore = PassStore.createUnencryptedForTest(migRoot);
            PassModel legacyPass = new PassModel();
            legacyPass.id = "legacy-1";
            legacyPass.title = "Legacy Plain";
            legacyPass.payload.rawJson = "{\"plain\":true}";
            legacyPass.bundleSourceRef = "source1";
            legacyPass.payload.sharedBundleSource = "legacy-source";
            plainStore.saveNew(legacyPass);
            java.io.File obsolete = new java.io.File(migRoot, "legacy-1/gen-old");
            assertTrue(obsolete.mkdirs(), "create legacy generation");
            java.nio.file.Files.writeString(new java.io.File(obsolete, "raw.json").toPath(), "old plaintext");
            StoreCipher envCipher = new StoreCipher() {
                @Override
                public byte[] encrypt(byte[] pt) {
                    byte[] out = new byte[pt.length + 4];
                    out[0] = 'E'; out[1] = 'N'; out[2] = 'V'; out[3] = '1';
                    for (int i = 0; i < pt.length; i++) out[i + 4] = (byte) (pt[i] ^ 0x2A);
                    return out;
                }
                @Override
                public byte[] decrypt(byte[] ct) {
                    if (isEncryptedEnvelope(ct)) {
                        byte[] out = new byte[ct.length - 4];
                        for (int i = 0; i < out.length; i++) out[i] = (byte) (ct[i + 4] ^ 0x2A);
                        return out;
                    }
                    return ct;
                }
                @Override
                public boolean isEncryptedEnvelope(byte[] s) {
                    return s != null && s.length >= 4 && s[0] == 'E' && s[1] == 'N' && s[2] == 'V' && s[3] == '1';
                }
            };
            PassStore encStore = new PassStore(migRoot, envCipher);
            encStore.initializeAndMigrate();
            assertTrue(!obsolete.exists(), "obsolete plaintext removed");
            assertTrue(envCipher.isEncryptedEnvelope(java.nio.file.Files.readAllBytes(
                    new java.io.File(migRoot, ".bundles/source1/source.json").toPath())), "bundle encrypted");
            assertEq("legacy-source", encStore.loadBundleSource("source1"), "bundle survives migration");
            assertTrue(new java.io.File(migRoot, ".migrated-v2").exists(), "verified migration recorded");
            PassModel afterMig = encStore.load("legacy-1", true);
            assertEq("Legacy Plain", afterMig.title, "migrated legacy pass readable");
            assertEq(2L, afterMig.revision, "legacy pass re-encrypted into new revision");

            // 5. BarcodeRefreshGuard expiry detection & exact period deadline (CONTRACT-01)
            RotatingBarcodeSpec rotSpec = new RotatingBarcodeSpec("QR_CODE", "X-{totp_value_0}", "ALT",
                    "UTF-8", "TOTP_SHA1", 30_000L,
                    java.util.Collections.singletonList(new RotatingBarcodeSpec.TotpParam("3132333435363738393031323334353637383930", 6)));
            BarcodeRefreshGuard g = new BarcodeRefreshGuard();
            g.bindPass("rot1", 1L);
            BarcodeRefreshGuard.RequestToken rt = g.tryBegin("rot1", 1L);
            BarcodeSymbology.RenderOutcome okOut = BarcodeSymbology.resolveAndEncode(
                    BarcodeSymbology.singleCandidateList("QR_CODE", "X-123456", "UTF-8", "ALT"));
            g.complete(rt, 29_500L, 29_600L, rotSpec, okOut);
            assertTrue(!g.isDisplayedExpired(rotSpec, 29_999L), "valid before 30_000ms boundary");
            assertTrue(g.isDisplayedExpired(rotSpec, 30_000L), "expired at exact 30_000ms boundary");
            assertEq(400L, g.millisUntilNextTick(rotSpec, 29_600L), "next tick aligned to exact 30_000ms rollover");

            // 6. Malformed TOTP parameter at index 0 rejected without shifting indices (CONTRACT-02)
            Base64.Encoder b64 = Base64.getUrlEncoder().withoutPadding();
            String hdr = b64.encodeToString("{\"alg\":\"RS256\"}".getBytes(StandardCharsets.UTF_8));
            String shiftPay = "{\"iss\":\"t\",\"payload\":{\"eventTicketObjects\":[{\"id\":\"s.1\",\"rotatingBarcode\":{"
                    + "\"type\":\"QR_CODE\",\"valuePattern\":\"{totp_value_0}\",\"totpDetails\":{\"algorithm\":\"TOTP_SHA1\",\"periodMillis\":30000,"
                    + "\"parameters\":[\"not-an-object\",{\"key\":\"3132333435363738393031323334353637383930\",\"valueLength\":6}]}}}]}}";
            PassModel shifted = JwtPassParser.parseJwt(hdr + "." + b64.encodeToString(shiftPay.getBytes(StandardCharsets.UTF_8)) + ".sig",
                    "https://pay.google.com/gp/v/save/s", 1L);
            assertEq(null, shifted.rotatingSpec, "malformed TOTP parameter rejected without index shift");

            // 7. giftCardObjects & initialRotatingBarcodeValues explicit handling (CONTRACT-03)
            String gcPay = "{\"iss\":\"t\",\"payload\":{\"giftCardObjects\":[{\"id\":\"gc.1\","
                    + "\"cardTitle\":{\"defaultValue\":{\"value\":\"Coffee Gift Card\"}},"
                    + "\"rotatingBarcode\":{\"type\":\"QR_CODE\",\"initialRotatingBarcodeValues\":{\"startDateTime\":\"2026-01-01T00:00:00Z\",\"periodMillis\":30000,\"values\":[\"A\",\"B\"]}}}]}}";
            PassModel gcPass = JwtPassParser.parseJwt(hdr + "." + b64.encodeToString(gcPay.getBytes(StandardCharsets.UTF_8)) + ".sig",
                    "https://pay.google.com/gp/v/save/gc", 1L);
            assertEq("Google Gift Card", gcPass.passType, "giftCardObjects parsed");
            assertEq("Coffee Gift Card", gcPass.title, "gift card title parsed");
            assertTrue(gcPass.rotatingError != null && gcPass.rotatingError.contains("initialRotatingBarcodeValues"),
                    "initialRotatingBarcodeValues explicitly reported");

            // 8. QR charset whitelist rejects Java charsets without ECI mapping (CONTRACT-04)
            assertThrows(() -> QrCodeEncoder.encode("HELLO", "UTF-16LE"), "UTF-16LE without ECI rejected");
            assertThrows(() -> BarcodeSymbology.normalizeRenderEncoding("UTF_16LE"), "normalizeRenderEncoding rejects UTF_16LE");
            assertEq(3, QrCodeEncoder.encode("ASCII", "ISO-8859-1").eciAssignment, "explicit ISO-8859-1 emits ECI 3");

            // 9. Cross-origin redirect pauses for explicit user consent (SEC-02)
            PassImportService.NetworkClient crossOriginNet = new PassImportService.NetworkClient() {
                @Override
                public PassFetcher.FetchResult fetchPass(String url) {
                    return PassFetcher.FetchResult.redirect(PassFetcher.FetchResult.Kind.CONSENT, 302,
                            "https://third-party.example/p.pkpass", java.util.Collections.singletonList(url));
                }
                @Override
                public PassFetcher.FetchResult pollAppleWebService(PassModel pass) throws IOException {
                    throw new PassExceptions.PassHttpException(401, "passes.example.com");
                }
            };
            PassImportService crossSvc = new PassImportService(recoveredStore2, crossOriginNet);
            PassImportService.Outcome crossOut = crossSvc.importFromText(
                    "https://wallet-api.asnapieu.com/v1/pass/adaptive/TEST123", 10L);
            assertEq(PassImportService.Outcome.Kind.NEEDS_CONFIRMATION, crossOut.kind, "cross-origin redirect requires consent");
            assertEq(PassImportService.ConfirmationKind.CROSS_ORIGIN_REDIRECT, crossOut.confirmationKind, "CROSS_ORIGIN_REDIRECT kind");

            assertEq(PassImportService.ConfirmationKind.CROSS_ORIGIN_REDIRECT,
                    crossSvc.importFromText("https://mobilepass.cineworld.co.uk/v1/Passes/pass.uk.co.cineworld.event.ticket?serialNumber=1", 10L).confirmationKind,
                    "direct route fetches but still asks before changing origin");
            assertEq(PassImportService.ConfirmationKind.NON_STANDARD_HOST,
                    crossSvc.importFromText("https://mobilepass.cineworld.co.uk/login", 10L).confirmationKind,
                    "other paths require consent before the first fetch");

            // Typed HTTP error classification without substring matching (ARCH-01)
            PassModel authPass = new PassModel();
            authPass.passTypeIdentifier = "pass.x";
            authPass.serialNumber = "1";
            PassImportService.Outcome httpErr = crossSvc.pollApplePass(authPass, 10L);
            assertEq(PassImportService.PassError.HTTP_ERROR, httpErr.errorCode, "typed PassHttpException mapped to HTTP_ERROR");
            assertEq("401", httpErr.errorDetail, "HTTP status code preserved cleanly");

            // 10. Lifecycle status detection (UX-03)
            PassModel life = new PassModel();
            life.voided = true;
            assertEq(PassModel.LifecycleStatus.VOIDED, life.computeLifecycleStatus(1_700_000_000_000L), "voided detected");
            life.voided = false;
            life.expirationDate = "2020-01-01T00:00:00Z";
            assertEq(PassModel.LifecycleStatus.EXPIRED, life.computeLifecycleStatus(1_700_000_000_000L), "expired detected");
            PassModel cached = new PassModel();
            cached.expirationDate = "2026-01-01T00:00:00Z";
            for (String section : new String[]{"JWT", "Header", "Primary", "Back Fields", "Primary", "Primary"}) {
                cached.fields.add(new PassModel.PassField(section, section, "v"));
            }
            PassModel.Summary card = cached.toSummary();
            assertEq(PassModel.LifecycleStatus.ACTIVE, card.lifecycleStatus(1_700_000_000_000L), "summary still valid");
            assertEq(PassModel.LifecycleStatus.EXPIRED, card.lifecycleStatus(1_800_000_000_000L), "cached summary expires");
            assertEq(3, card.highlights.size(), "card fields capped");
            assertEq("Header", card.highlights.get(0).section, "card fields skip technical sections");
            life.expirationDate = "2030-01-01T00:00:00Z";
            assertEq(PassModel.LifecycleStatus.ACTIVE, life.computeLifecycleStatus(1_700_000_000_000L), "active detected");
            life.lifecycleState = "INACTIVE";
            assertEq(PassModel.LifecycleStatus.INACTIVE, life.computeLifecycleStatus(1_700_000_000_000L), "inactive detected");
        } finally {
            deleteDirRecursive(tmpRoot);
        }
    }

    private static void deleteDirRecursive(java.io.File f) {
        if (f == null || !f.exists()) return;
        java.io.File[] children = f.listFiles();
        if (children != null) {
            for (java.io.File c : children) deleteDirRecursive(c);
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    private static byte[] readFileBytes(java.io.File file) throws IOException {
        try (java.io.FileInputStream in = new java.io.FileInputStream(file);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            return out.toByteArray();
        }
    }

    private static String readFileUtf8(java.io.File file) throws IOException {
        return new String(readFileBytes(file), StandardCharsets.UTF_8);
    }

    private static void testTotpRfc6238() throws Exception {
        // RFC 6238 Appendix B full test vector set across multiple timestamps & all 3 SHA algorithms
        String key20 = "3132333435363738393031323334353637383930";
        String key32 = key20 + "313233343536373839303132";
        String key64 = key32 + "3334353637383930313233343536373839303132333435363738393031323334";

        long[] timesSec = {59L, 1111111109L, 1111111111L, 1234567890L, 2000000000L, 20000000000L};
        String[] expSha1 = {"94287082", "07081804", "14050471", "89005924", "69279037", "65353130"};
        String[] expSha256 = {"46119246", "68084774", "67062674", "91819424", "90698825", "77737706"};
        String[] expSha512 = {"90693936", "25091201", "99943326", "93441116", "38618901", "47863826"};
        for (int i = 0; i < timesSec.length; i++) {
            long ms = timesSec[i] * 1000L;
            assertEq(expSha1[i], TotpGenerator.generateCode(key20, "TOTP_SHA1", 30_000L, 8, ms), "RFC6238 SHA1 @" + timesSec[i]);
            assertEq(expSha256[i], TotpGenerator.generateCode(key32, "TOTP_SHA256", 30_000L, 8, ms), "RFC6238 SHA256 @" + timesSec[i]);
            assertEq(expSha512[i], TotpGenerator.generateCode(key64, "TOTP_SHA512", 30_000L, 8, ms), "RFC6238 SHA512 @" + timesSec[i]);
        }

        // Strict digit length validation (reject < 4 or > 8, never silently clamp!)
        assertThrows(() -> {
            try { TotpGenerator.generateCode(key20, "TOTP_SHA1", 30_000L, 3, 59_000L); }
            catch (java.security.GeneralSecurityException e) { throw new RuntimeException(e); }
        }, "reject 3-digit TOTP");
        assertThrows(() -> {
            try { TotpGenerator.generateCode(key20, "TOTP_SHA1", 30_000L, 9, 59_000L); }
            catch (java.security.GeneralSecurityException e) { throw new RuntimeException(e); }
        }, "reject 9-digit TOTP");

        // Strict multi-param placeholder resolution (unresolved {totp_value_1} MUST throw!)
        String applied = TotpGenerator.applyPattern("TICKET-{totp_value_0}-{totp_timestamp_seconds}", "94287082", 59_000L);
        assertEq("TICKET-94287082-59", applied, "rotatingBarcode pattern");
        assertEq("P-AAA-BBB", TotpGenerator.applyPatterns("P-{totp_value_0}-{totp_value_1}", new String[]{"AAA", "BBB"}, 1000L),
                "multi-param placeholder resolved");
        assertThrows(() -> TotpGenerator.applyPattern("P-{totp_value_0}-{totp_value_1}", "AAA", 1000L),
                "unresolved {totp_value_1} strictly rejected");
        assertEq("VAL-$1\\2", TotpGenerator.applyPattern("VAL-{totp_value_0}", "$1\\2", 0L), "regex chars quoted");
        assertEq(1000L, TotpGenerator.millisRemaining(30_000L, 59_000L), "millis remaining");
        assertEq(30_000L, TotpGenerator.millisRemaining(30_000L, 60_000L), "millis remaining at boundary");
        assertThrows(() -> {
            try {
                TotpGenerator.generateCode(key20, "TOTP_SHA384", 30_000L, 6, 59_000L);
            } catch (java.security.GeneralSecurityException e) {
                throw new RuntimeException(e);
            }
        }, "reject unsupported SHA384");
    }

    private static void testCode128Encoder() {
        boolean[] bars = Code128Encoder.encode("ABC-123");
        assertEq(112, bars.length, "Code128 length");
        assertTrue(bars[0] && bars[1] && !bars[2], "Code128 starts with 2-bar 1-space");
        // Max length boundary (80 chars allowed, 81 rejected — no checksum overflow!)
        assertEq((80 + 3) * 11 + 2, Code128Encoder.encode(repeat("A", 80)).length, "Code128 max 80 chars");
        assertThrows(() -> Code128Encoder.encode(repeat("A", 81)), "Code128 > 80 chars rejected");
        assertThrows(() -> Code128Encoder.encode(null), "null Code128 rejected");
        assertThrows(() -> Code128Encoder.encode(""), "empty Code128 rejected");
        assertThrows(() -> Code128Encoder.encode("bad\nchar"), "control char rejected");
        assertThrows(() -> Code128Encoder.encode("\u00E4"), "non-ASCII rejected");
    }

    private static void dumpQrMatrices() {
        // Cover V1..V10 at ECC M
        String[] samplesM = {
                "WPN8N38",                                      // V1 M
                "HELLO WORLD 1234567890",                       // V2 M
                "PassCatcher \u00e4\u00f6\u00fc\u00df UTF-8!",  // V3 M
                "https://wallet-api.asnapieu.com/v1/pass/TEST", // V4 M
                "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ-_.~:/?#[]@!$&'()*+,;=%", // V4 M
                repeat("V5M-", 18),                             // V5 M (72 B)
                repeat("V6M-", 24),                             // V6 M (96 B)
                repeat("V7M-", 29),                             // V7 M (116 B)
                repeat("V8M-", 36),                             // V8 M (144 B)
                repeat("V9M-", 43),                             // V9 M (172 B)
                repeat("M", 213),                               // V10 M exact max (213 B)
                "EUR \u20AC Ticket \uD83C\uDFAC"                // 3-byte & 4-byte UTF-8
        };
        for (String s : samplesM) {
            dumpMatrix(s, "UTF-8", QrCodeEncoder.encode(s, QrCodeEncoder.EccLevel.M, false));
        }

        for (int len : new int[]{240, 280, 320, 350, 400, 440, 490, 540, 600, 660}) {
            String sample = ticketSample(len);
            dumpMatrix(sample, "UTF-8", QrCodeEncoder.encode(sample, QrCodeEncoder.EccLevel.M, false));
        }
        // Verify ISO-8859-1 explicit charset with ECI 3
        String isoSample = "Ticket \u00E4\u00F6\u00FC\u00DF ISO-8859-1";
        dumpMatrix(isoSample, "ISO-8859-1", QrCodeEncoder.encode(isoSample, "ISO-8859-1"));

        // Cover V1..V20 at ECC L (exercises entire RS_L table!)
        int[] lengthsL = {10, 25, 45, 70, 95, 120, 145, 180, 215, 271, 310, 350, 400, 450, 500, 570, 630, 700, 770, 858};
        for (int len : lengthsL) {
            String s = len > 271 ? ticketSample(len) : repeat("L", len);
            dumpMatrix(s, "UTF-8", QrCodeEncoder.encode(s, QrCodeEncoder.EccLevel.L, false));
        }

        // Also dump Code 128 patterns (covering all 95 printable ASCII chars 0x20..0x7E in <=80-char chunks!)
        StringBuilder part1 = new StringBuilder();
        for (char c = 0x20; c <= 0x4F; c++) part1.append(c);
        StringBuilder part2 = new StringBuilder();
        for (char c = 0x50; c <= 0x7E; c++) part2.append(c);
        String[] c128Samples = {"ABC-123", "PASSCATCHER-2026", "4006381333931", "AA12345678901234BB", repeat("42", 80), part1.toString(), part2.toString()};
        for (String s : c128Samples) {
            boolean[] bars = Code128Encoder.encode(s);
            StringBuilder sb = new StringBuilder(bars.length);
            for (boolean b : bars) sb.append(b ? '1' : '0');
            System.out.println("C128:" + Base64.getEncoder().encodeToString(s.getBytes(StandardCharsets.UTF_8)) + ":" + sb);
        }
    }

    private static String ticketSample(int length) {
        byte[] source = new byte[length];
        new java.util.Random(19L + length).nextBytes(source);
        return Base64.getUrlEncoder().encodeToString(source).substring(0, length);
    }

    private static void dumpMatrix(String s, String charset, QrCodeEncoder.QrMatrix q) {
        System.out.println("PAYLOAD:" + charset + ":" + Base64.getEncoder().encodeToString(s.getBytes(StandardCharsets.UTF_8)));
        System.out.println("META:" + q.version + "," + q.size + "," + q.eccLevel + "," + q.eciAssignment);
        for (int y = 0; y < q.size; y++) {
            StringBuilder row = new StringBuilder(q.size);
            for (int x = 0; x < q.size; x++) {
                row.append(q.modules[y][x] ? '1' : '0');
            }
            System.out.println(row);
        }
        System.out.println("END");
    }

    private static String repeat(String s, int count) {
        StringBuilder sb = new StringBuilder(s.length() * count);
        for (int i = 0; i < count; i++) sb.append(s);
        return sb.toString();
    }

    private static byte[] buildZip(String[][] entries) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(out)) {
            for (String[] e : entries) {
                ZipEntry ze = new ZipEntry(e[0]);
                zos.putNextEntry(ze);
                zos.write(e[1].getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }
        }
        return out.toByteArray();
    }

    private static void assertEq(Object expected, Object actual, String label) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError("FAIL [" + label + "]: expected=" + expected + " actual=" + actual);
        }
        passed++;
    }

    private static void assertTrue(boolean cond, String label) {
        if (!cond) throw new AssertionError("FAIL [" + label + "]");
        passed++;
    }

    private static void assertThrows(Runnable r, String label) {
        try {
            r.run();
        } catch (RuntimeException expected) {
            passed++;
            return;
        }
        throw new AssertionError("FAIL [" + label + "]: expected exception");
    }

    /** While the secure hardware works on a large image, other passes must still open. */
    private static void checkSlowImages() throws Exception {
        java.io.File root = java.nio.file.Files.createTempDirectory("pc-slow").toFile();
        java.util.concurrent.CountDownLatch started = new java.util.concurrent.CountDownLatch(2);
        java.util.concurrent.CountDownLatch finish = new java.util.concurrent.CountDownLatch(1);
        boolean[] slow = {false};
        byte[] image = new byte[5000];
        java.util.concurrent.ExecutorService threads = java.util.concurrent.Executors.newCachedThreadPool();
        try {
            PassStore store = new PassStore(root, new StoreCipher() {
                private byte[] work(byte[] data) throws IOException {
                    if (slow[0] && data.length == image.length) {
                        started.countDown();
                        try {
                            finish.await();
                        } catch (InterruptedException ex) {
                            throw new IOException(ex);
                        }
                    }
                    return data.clone();
                }
                @Override public byte[] encrypt(byte[] data) throws IOException { return work(data); }
                @Override public byte[] decrypt(byte[] data) throws IOException { return work(data); }
            });
            for (String id : new String[]{"large", "other"}) {
                PassModel p = new PassModel();
                p.id = id;
                p.title = id;
                p.payload.rawJson = "{\"id\":1}";
                p.payload.originalPkpassBytes = new byte[]{7, 7};
                p.payload.extractedImages.put("strip.png", image);
                store.saveNew(p);
            }
            slow[0] = true;
            java.util.concurrent.Future<byte[]> reading = threads.submit(() -> store.readImageBytes("large", "strip.png"));
            java.util.concurrent.Future<?> saving = threads.submit(() -> {
                store.saveImageIfRevisionMatches("large", 1L, "hero.png", image);
                return null;
            });
            assertTrue(started.await(5, java.util.concurrent.TimeUnit.SECONDS), "both images are being worked on");
            PassModel other = threads.submit(() -> store.load("other")).get(5, java.util.concurrent.TimeUnit.SECONDS);
            assertEq("other", other.title, "another pass opens meanwhile");
            finish.countDown();
            assertEq(image.length, reading.get(5, java.util.concurrent.TimeUnit.SECONDS).length, "image read");
            saving.get(5, java.util.concurrent.TimeUnit.SECONDS);
            PassModel saved = store.load("large");
            assertEq(2L, saved.revision, "revision after saving an image");
            assertEq("{\"id\":1}", saved.payload.rawJson, "raw data kept");
            assertEq(2, store.readOriginalPkpass("large").length, "original kept");
            assertTrue(store.hasImage("large", "strip.png") && store.hasImage("large", "hero.png"), "both images there");
        } finally {
            finish.countDown();
            threads.shutdownNow();
            PassStore.deleteRecursiveVerified(root);
        }
    }
}
