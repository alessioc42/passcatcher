package dev.alessioc42.passcatcher;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.KeyPair;
import java.security.interfaces.ECPublicKey;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Host tests for the companion receiver. A Java re-implementation of the browser drives it. */
final class CompanionTest {
    private static int passed;

    private CompanionTest() {}

    static int run() throws Exception {
        testHkdfVectors();
        testSharedVectors();
        testPointsAndCodes();
        testCleaning();
        testPairingAndTransfer();
        testSessionRules();
        testRetriesAndConsent();
        testPairingsFile();
        testHttp();
        testHttpLimits();
        testPreview();
        testTimeLimits();
        testNetworkRanking();
        testReceiver();
        return passed;
    }

    /** In-memory stand-in for the receiver. */
    static final class FakeHost implements CompanionProtocol.Host {
        final List<CompanionPairings.Pairing> pairings = new ArrayList<>();
        final List<CompanionProtocol.Incoming> offered = new ArrayList<>();
        byte[] boot;
        boolean busy;

        @Override public synchronized List<CompanionPairings.Pairing> pairings() { return new ArrayList<>(pairings); }
        @Override public synchronized byte[] bootKey() { return boot; }
        @Override public String phoneName() { return "Test phone"; }

        @Override
        public synchronized CompanionProtocol.PairResult completePairing(byte[] used, String name, byte[] key) {
            if (boot == null || !Arrays.equals(boot, used)) return CompanionProtocol.PairResult.REJECTED;
            if (pairings.size() >= CompanionPairings.MAX_PAIRINGS) return CompanionProtocol.PairResult.FULL;
            boot = null;
            pairings.add(new CompanionPairings.Pairing("id" + pairings.size(), name, key, 1L));
            return CompanionProtocol.PairResult.PAIRED;
        }

        @Override
        public synchronized boolean offer(CompanionProtocol.Incoming incoming) {
            if (busy) return false;
            offered.add(incoming);
            return true;
        }
    }

    /** The browser half of one session, written from the specification. */
    static final class Browser {
        final KeyPair pair;
        final byte[] key;
        final byte[] hello;
        CompanionCrypto.SessionKeys keys;
        byte[] sid;

        Browser(byte[] key) throws Exception {
            this.key = key;
            pair = CompanionCrypto.newKeyPair();
            byte[] point = CompanionCrypto.encodePoint((ECPublicKey) pair.getPublic());
            byte[] nonce = CompanionCrypto.random(32);
            hello = join(point, nonce, CompanionCrypto.helloTag(key, point, nonce));
        }

        void accept(byte[] response) throws Exception {
            check(response.length == 145, "hello response length");
            sid = Arrays.copyOfRange(response, 0, 16);
            byte[] point = Arrays.copyOfRange(response, 16, 81);
            keys = CompanionCrypto.deriveSession(key, CompanionCrypto.ecdh(pair, point), hello, sid, point,
                    Arrays.copyOfRange(response, 81, 113));
            check(Arrays.equals(keys.confirm, Arrays.copyOfRange(response, 113, 145)), "phone confirmation");
        }

        byte[] seal(String header, byte[] content) throws Exception {
            byte[] h = header.getBytes(StandardCharsets.UTF_8);
            return CompanionCrypto.seal(keys.browserToPhone, keys.transcript, join(CompanionCrypto.u32(h.length), h, content));
        }

        Map<String, Object> read(CompanionProtocol.Reply reply) throws Exception {
            eq(200, reply.status, "transfer status");
            return MiniJson.parseObject(new String(CompanionCrypto.open(keys.phoneToBrowser, keys.transcript,
                    reply.body, 0, reply.body.length), StandardCharsets.UTF_8));
        }
    }

    private static String exchange(CompanionProtocol protocol, byte[] key, String header, byte[] content) throws Exception {
        Browser b = new Browser(key);
        CompanionProtocol.Reply hello = protocol.hello(b.hello);
        eq(200, hello.status, "hello status");
        b.accept(hello.body);
        byte[] sealed = b.seal(header, content);
        return String.valueOf(b.read(protocol.transfer(protocol.claim(b.sid), sealed, 0, sealed.length)).get("result"));
    }

    static String header(String kind, int id, String extra) {
        return "{\"v\":1,\"kind\":\"" + kind + "\",\"transferId\":\"" + String.format("%032x", id) + "\"" + extra + "}";
    }

    private static void testHkdfVectors() throws Exception {
        eq("3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865",
                hex(CompanionCrypto.hkdf(unhex("0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b"),
                        unhex("000102030405060708090a0b0c"), unhex("f0f1f2f3f4f5f6f7f8f9"), 42)), "RFC 5869 case 1");
        eq("8da4e775a563c18f715f802a063c5a31b8a11f5c5ee1879ec3454e5f3c738d2d9d201395faa4b61a96c8",
                hex(CompanionCrypto.hkdf(unhex("0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b"),
                        new byte[0], new byte[0], 42)), "RFC 5869 case 3");
    }

    /** The same file is checked by the JavaScript side in src/test/companion/interop.test.mjs. */
    private static void testSharedVectors() throws Exception {
        String path = System.getProperty("passcatcher.companionVectors");
        check(path != null, "companion vectors configured");
        Map<String, Object> v = MiniJson.parseObject(new String(Files.readAllBytes(new File(path).toPath()), StandardCharsets.UTF_8));
        byte[] boot = CompanionCrypto.bootKey(CompanionCrypto.normalizeCode(MiniJson.getString(v, "codeTyped")));
        eq(MiniJson.getString(v, "bootKey"), hex(boot), "vector boot key");
        byte[] hello = unhex(MiniJson.getString(v, "hello"));
        byte[] response = unhex(MiniJson.getString(v, "helloResponse"));
        eq(hex(Arrays.copyOfRange(hello, 97, 129)), hex(CompanionCrypto.helloTag(boot,
                Arrays.copyOf(hello, 65), Arrays.copyOfRange(hello, 65, 97))), "vector tag");
        java.security.spec.ECParameterSpec curve = ((ECPublicKey) CompanionCrypto.newKeyPair().getPublic()).getParams();
        java.security.PrivateKey priv = java.security.KeyFactory.getInstance("EC").generatePrivate(
                new java.security.spec.ECPrivateKeySpec(new java.math.BigInteger(MiniJson.getString(v, "phonePrivate"), 16), curve));
        KeyPair phone = new KeyPair(CompanionCrypto.newKeyPair().getPublic(), priv);
        CompanionCrypto.SessionKeys k = CompanionCrypto.deriveSession(boot, CompanionCrypto.ecdh(phone, Arrays.copyOf(hello, 65)),
                hello, Arrays.copyOf(response, 16), Arrays.copyOfRange(response, 16, 81), Arrays.copyOfRange(response, 81, 113));
        eq(hex(Arrays.copyOfRange(response, 113, 145)), hex(k.confirm), "vector confirm");
        eq(MiniJson.getString(v, "pairingKey"), hex(k.pairingKey), "vector pairing key");
        byte[] sealed = unhex(MiniJson.getString(v, "sealedRequest"));
        eq(MiniJson.getString(v, "request"), hex(CompanionCrypto.open(k.browserToPhone, k.transcript, sealed, 0, sealed.length)), "vector request");
        eq(MiniJson.getString(v, "sealedReply"), hex(CompanionCrypto.seal(k.phoneToBrowser, k.transcript,
                unhex(MiniJson.getString(v, "reply")))), "vector reply");
    }

    private static void testPointsAndCodes() throws Exception {
        KeyPair own = CompanionCrypto.newKeyPair();
        for (int i = 0; i < 40; i++) { // Exercises coordinates with leading zero or sign bytes.
            KeyPair peer = CompanionCrypto.newKeyPair();
            byte[] a = CompanionCrypto.ecdh(own, CompanionCrypto.encodePoint((ECPublicKey) peer.getPublic()));
            byte[] b = CompanionCrypto.ecdh(peer, CompanionCrypto.encodePoint((ECPublicKey) own.getPublic()));
            check(a.length == 32 && Arrays.equals(a, b), "ECDH agrees");
        }
        byte[] good = CompanionCrypto.encodePoint((ECPublicKey) own.getPublic());
        byte[] offCurve = good.clone();
        offCurve[64] ^= 1;
        byte[] compressed = good.clone();
        compressed[0] = 2;
        byte[] outOfField = good.clone();
        Arrays.fill(outOfField, 1, 33, (byte) 0xff);
        for (byte[] bad : new byte[][]{offCurve, compressed, outOfField, new byte[65], Arrays.copyOf(good, 64), new byte[0]}) {
            try {
                CompanionCrypto.ecdh(own, bad);
                check(false, "invalid point accepted");
            } catch (java.security.GeneralSecurityException expected) {
                passed++;
            }
        }
        String code = CompanionCrypto.newPairingCode();
        eq(code, CompanionCrypto.normalizeCode(" " + CompanionCrypto.formatCode(code).toLowerCase(java.util.Locale.ROOT) + "\n"), "code round trip");
        eq("ABCD-EFGH-JKMN-PQRS", CompanionCrypto.formatCode("ABCDEFGHJKMNPQRS"), "code format");
        eq("0011000000000000", CompanionCrypto.normalizeCode("oOiL-0000-0000-0000"), "look-alikes");
        for (String bad : new String[]{null, "", "ABCD", "ABCDEFGHJKMNPQRU", "ABCDEFGHJKMNPQRSS"}) {
            eq(null, CompanionCrypto.normalizeCode(bad), "bad code " + bad);
        }
        check(!CompanionCrypto.newPairingCode().equals(code), "codes differ");
    }

    private static void testCleaning() {
        eq("ab c", CompanionProtocol.cleanText("a\u202Eb\u0000\n\t c\u200B ", 99), "bidi and control removed");
        eq("Browser", CompanionProtocol.cleanName(" \u200F "), "empty name");
        check(CompanionProtocol.cleanName("\uD83D\uDE00".repeat(40)).getBytes(StandardCharsets.UTF_8).length <= 64, "name bytes");
        eq("x.pkpass", CompanionProtocol.cleanFilename("../../a\\b/x.pkpass"), "path removed");
        eq(null, CompanionProtocol.cleanFilename("a/"), "empty filename");
        eq(255, CompanionProtocol.cleanFilename("n".repeat(400)).length(), "filename length");
    }

    private static void testPairingAndTransfer() throws Exception {
        FakeHost host = new FakeHost();
        CompanionProtocol protocol = new CompanionProtocol(host, () -> 0L);
        String code = CompanionCrypto.newPairingCode();
        host.boot = CompanionCrypto.bootKey(code);

        Browser b = new Browser(CompanionCrypto.bootKey(code));
        b.accept(protocol.hello(b.hello).body);
        byte[] sealed = b.seal("{\"v\":1,\"kind\":\"pair\",\"name\":\"Fire\u202Efox\"}", new byte[0]);
        Map<String, Object> reply = b.read(protocol.transfer(protocol.claim(b.sid), sealed, 0, sealed.length));
        eq("paired", reply.get("result"), "pairing");
        eq("Test phone", reply.get("name"), "phone name");
        eq("Firefox", host.pairings.get(0).name, "browser name cleaned");
        check(Arrays.equals(b.keys.pairingKey, host.pairings.get(0).key), "both sides share the pairing key");
        eq(403, protocol.hello(new Browser(CompanionCrypto.bootKey(code)).hello).status, "code works once");

        byte[] key = host.pairings.get(0).key;
        byte[] zip = zip("pass.json", "{}");
        eq("received", exchange(protocol, key, header("archive", 1, ",\"filename\":\"/tmp/t.pkpass\""), zip), "archive");
        check(Arrays.equals(zip, host.offered.get(0).archive), "archive bytes intact");
        eq("t.pkpass", host.offered.get(0).filename, "filename");
        eq("Firefox", host.offered.get(0).sender, "sender is the paired name");
        eq("received", exchange(protocol, key, header("text", 2, ""), "https://example.com/ü".getBytes(StandardCharsets.UTF_8)), "text");
        eq("https://example.com/ü", host.offered.get(1).text, "text intact");

        eq("unsupported", exchange(protocol, key, header("archive", 3, ""), new byte[]{1, 2, 3, 4}), "not a zip");
        eq("unsupported", exchange(protocol, key, header("text", 4, ""), new byte[]{(byte) 0xff}), "bad UTF-8");
        eq("unsupported", exchange(protocol, key, header("pair", 5, ""), new byte[0]), "pairing key cannot pair");
        eq("unsupported", exchange(protocol, key, header("other", 6, ""), new byte[0]), "unknown kind");
        eq("unsupported", exchange(protocol, key, "{\"v\":2,\"kind\":\"text\"}", new byte[0]), "unknown version");
        eq("unsupported", exchange(protocol, key, "{\"v\":1,\"kind\":\"archive\",\"transferId\":\"x\"}", zip), "bad transfer id");
        eq("unsupported", exchange(protocol, key, "not json", new byte[0]), "broken header");
        eq("too_large", exchange(protocol, key, header("text", 7, ""), new byte[CompanionProtocol.MAX_TEXT_BYTES + 1]), "text limit");
        eq(2, host.offered.size(), "rejected transfers never reach the user");

        host.boot = CompanionCrypto.bootKey(code);
        eq("unsupported", exchange(protocol, host.boot, header("archive", 8, ""), zip), "code cannot send passes");
        while (host.pairings.size() < 8) host.pairings.add(new CompanionPairings.Pairing("x", "x", CompanionCrypto.random(32), 1L));
        eq("full", exchange(protocol, host.boot, "{\"v\":1,\"kind\":\"pair\",\"name\":\"b\"}", new byte[0]), "limit");
        check(host.boot != null, "code stays valid when full");
    }

    private static void testSessionRules() throws Exception {
        FakeHost host = new FakeHost();
        AtomicLong now = new AtomicLong();
        CompanionProtocol protocol = new CompanionProtocol(host, now::get);
        byte[] key = CompanionCrypto.random(32);
        host.pairings.add(new CompanionPairings.Pairing("a", "A", key, 1L));

        eq(403, protocol.hello(new Browser(CompanionCrypto.random(32)).hello).status, "wrong key");
        eq(400, protocol.hello(new byte[128]).status, "short hello");
        Browser b = new Browser(key);
        CompanionProtocol.Reply first = protocol.hello(b.hello);
        eq(403, protocol.hello(b.hello).status, "replayed hello");
        b.accept(first.body);
        CompanionProtocol.Session s = protocol.claim(b.sid);
        check(s != null, "session exists");
        eq(null, protocol.claim(b.sid), "session works once");
        byte[] sealed = b.seal(header("text", 1, ""), new byte[]{'x'});
        for (int i : new int[]{0, sealed.length / 2, sealed.length - 1}) {
            byte[] bad = sealed.clone();
            bad[i] ^= 1;
            eq(400, protocol.transfer(s, bad, 0, bad.length).status, "changed byte " + i);
        }
        eq(400, protocol.transfer(s, b.seal("{}", new byte[0]), 0, 8).status, "truncated");
        eq(400, protocol.transfer(s, CompanionCrypto.seal(b.keys.phoneToBrowser, b.keys.transcript, sealed), 0,
                sealed.length + 16).status, "reflected direction");

        // A point that is valid for the MAC but not on the curve must not create a session.
        byte[] point = new byte[65];
        point[0] = 4;
        byte[] nonce = CompanionCrypto.random(32);
        eq(400, protocol.hello(join(point, nonce, CompanionCrypto.helloTag(key, point, nonce))).status, "invalid point");

        Browser late = new Browser(key);
        late.accept(protocol.hello(late.hello).body);
        now.addAndGet(60_000);
        eq(null, protocol.claim(late.sid), "session expires");
        List<Browser> many = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            Browser x = new Browser(key);
            x.accept(protocol.hello(x.hello).body);
            many.add(x);
        }
        eq(null, protocol.claim(many.get(0).sid), "oldest of five sessions dropped");
        check(protocol.claim(many.get(4).sid) != null, "newest session kept");
        protocol.reset();
        eq(null, protocol.claim(many.get(3).sid), "reset ends sessions");

        // A phone that does not know the key cannot produce the confirmation.
        Browser victim = new Browser(key);
        KeyPair fake = CompanionCrypto.newKeyPair();
        byte[] fakePoint = CompanionCrypto.encodePoint((ECPublicKey) fake.getPublic());
        byte[] sid = new byte[16];
        CompanionCrypto.SessionKeys guess = CompanionCrypto.deriveSession(CompanionCrypto.random(32),
                CompanionCrypto.ecdh(fake, Arrays.copyOf(victim.hello, 65)), victim.hello, sid, fakePoint, nonce);
        CompanionCrypto.SessionKeys real = CompanionCrypto.deriveSession(key,
                CompanionCrypto.ecdh(victim.pair, fakePoint), victim.hello, sid, fakePoint, nonce);
        check(!Arrays.equals(guess.confirm, real.confirm), "fake phone detected");
    }

    private static void testRetriesAndConsent() throws Exception {
        FakeHost host = new FakeHost();
        AtomicLong now = new AtomicLong();
        CompanionProtocol protocol = new CompanionProtocol(host, now::get);
        byte[] a = CompanionCrypto.random(32);
        byte[] b = CompanionCrypto.random(32);
        host.pairings.add(new CompanionPairings.Pairing("a", "A", a, 1L));
        host.pairings.add(new CompanionPairings.Pairing("b", "B", b, 1L));
        byte[] zip = zip("pass.json", "{}");
        host.busy = true;
        eq("busy", exchange(protocol, a, header("archive", 1, ""), zip), "busy");
        host.busy = false;
        eq("received", exchange(protocol, a, header("archive", 1, ""), zip), "busy attempt was not remembered");
        host.busy = true; // Still waiting for the user while the browser repeats a lost response.
        eq("received", exchange(protocol, a, header("archive", 1, ""), zip), "retry is acknowledged");
        host.busy = false;
        protocol.reset();
        eq("received", exchange(protocol, a, header("archive", 1, ""), zip), "retry after receiver restart");
        eq(1, host.offered.size(), "user asked once");
        eq("received", exchange(protocol, a, header("archive", 2, ""), zip), "send again");
        eq("received", exchange(protocol, b, header("archive", 1, ""), zip), "same id from another browser");
        eq(3, host.offered.size(), "both shown");
        now.addAndGet(15 * 60_000);
        eq("received", exchange(protocol, a, header("archive", 1, ""), zip), "forgotten after 15 minutes");
        eq(4, host.offered.size(), "shown again");
    }

    private static StoreCipher xorCipher() {
        return new StoreCipher() {
            @Override public byte[] encrypt(byte[] p) { return flip(p); }
            @Override public byte[] decrypt(byte[] s) { return flip(s); }
            private byte[] flip(byte[] in) {
                byte[] out = in.clone();
                for (int i = 0; i < out.length; i++) out[i] ^= 0x5a;
                return out;
            }
        };
    }

    private static void testPairingsFile() throws Exception {
        File dir = Files.createTempDirectory("pc-companion").toFile();
        StoreCipher xor = xorCipher();
        try {
            CompanionPairings store = new CompanionPairings(dir, xor);
            eq(0, store.load().size(), "empty");
            byte[] key = CompanionCrypto.random(32);
            for (int i = 0; i < 8; i++) check(store.add("B" + i, i == 0 ? key : CompanionCrypto.random(32), i), "add " + i);
            check(!store.add("ninth", key, 9), "limit");
            CompanionPairings again = new CompanionPairings(dir, xor);
            eq(0, again.snapshot().size(), "snapshot does not read the disk");
            eq(8, again.load().size(), "reload");
            check(Arrays.equals(key, again.load().get(0).key) && again.load().get(0).name.equals("B0"), "content");
            File[] files = dir.listFiles();
            check(files != null && files.length == 1, "no temporary file left");
            check(!new String(Files.readAllBytes(files[0].toPath()), StandardCharsets.ISO_8859_1).contains("pairings"), "encrypted");
            again.remove(again.load().get(0).id);
            eq(7, new CompanionPairings(dir, xor).load().size(), "remove");

            Files.write(files[0].toPath(), new byte[]{1, 2, 3});
            CompanionPairings damaged = new CompanionPairings(dir, xor);
            for (int i = 0; i < 2; i++) {
                try {
                    if (i == 0) damaged.load(); else damaged.add("x", key, 1);
                    check(false, "damaged file accepted");
                } catch (IOException expected) {
                    passed++;
                }
            }
            eq(3L, files[0].length(), "damaged file untouched");
            damaged.reset();
            eq(0, damaged.load().size(), "explicit reset");
        } finally {
            File[] files = dir.listFiles();
            if (files != null) for (File f : files) Files.delete(f.toPath());
            Files.delete(dir.toPath());
        }
    }

    private static final String ORIGIN = "Origin: chrome-extension://abcdefghijklmnop\r\n";

    private static void testHttp() throws Exception {
        FakeHost host = new FakeHost();
        byte[] key = CompanionCrypto.random(32);
        host.pairings.add(new CompanionPairings.Pairing("a", "A", key, 1L));
        CompanionProtocol protocol = new CompanionProtocol(host, System::currentTimeMillis);
        InetAddress local = InetAddress.getByName("127.0.0.1");
        for (String open : new String[]{"0.0.0.0", "::", "8.8.8.8", "fe80::1"}) {
            try {
                new CompanionHttpServer(protocol, InetAddress.getByName(open), 0).close();
                check(false, "listens on " + open);
            } catch (IOException expected) {
                eq("Not a private address", expected.getMessage(), "refuses " + open);
            }
        }
        CompanionHttpServer server = new CompanionHttpServer(protocol, local, 0);
        server.start();
        try {
            int port = server.port();
            String h = "Host: 127.0.0.1:" + port + "\r\n";
            String hello = "POST /pcc1/hello HTTP/1.1\r\n";

            Http ok = call(port, "OPTIONS /pcc1/hello HTTP/1.1\r\n" + h + ORIGIN + "\r\n", null);
            eq(204, ok.status, "preflight");
            eq(403, call(port, "OPTIONS /pcc1/hello HTTP/1.1\r\n" + h + "Origin: https://evil.example\r\n\r\n", null).status, "preflight from a website");
            eq(403, call(port, "OPTIONS /pcc1/hello HTTP/1.1\r\nHost: rebind.example\r\n" + ORIGIN + "\r\n", null).status, "preflight with a host name");
            check(ok.head.contains("Access-Control-Allow-Origin: chrome-extension://abcdefghijklmnop\r\n")
                    && ok.head.contains("Access-Control-Allow-Headers: content-type"), "preflight headers");

            for (String origin : new String[]{"", "Origin: https://evil.example\r\n", "Origin: null\r\n",
                    "Origin: chrome-extension://a.evil/\r\n", "Origin: http://192.168.1.2\r\n"}) {
                Http r = call(port, hello + h + origin + "Content-Length: 129\r\n\r\n", new byte[129]);
                eq(403, r.status, "origin " + origin.trim());
                check(!r.head.contains("Access-Control"), "no CORS for " + origin.trim());
            }
            eq(403, call(port, hello + "Host: rebind.example:" + port + "\r\n" + ORIGIN + "Content-Length: 129\r\n\r\n", new byte[129]).status, "rebinding host");
            eq(403, call(port, hello + ORIGIN + "Content-Length: 129\r\n\r\n", new byte[129]).status, "missing host");
            eq(404, call(port, "POST /other HTTP/1.1\r\n" + h + ORIGIN + "Content-Length: 0\r\n\r\n", null).status, "path");
            eq(405, call(port, "GET /pcc1/hello HTTP/1.1\r\n" + h + ORIGIN + "\r\n", null).status, "method");
            eq(411, call(port, hello + h + ORIGIN + "\r\n", null).status, "no length");
            eq(411, call(port, hello + h + ORIGIN + "Transfer-Encoding: chunked\r\nContent-Length: 129\r\n\r\n", null).status, "chunked");
            eq(400, call(port, hello + h + h + ORIGIN + "\r\n", null).status, "duplicate header");
            eq(400, call(port, "nonsense\r\n\r\n", null).status, "garbage");
            eq(400, call(port, hello + "X: " + "a".repeat(9000) + "\r\n\r\n", null).status, "long head");
            eq(400, call(port, hello + h + ORIGIN + "Content-Length: 5\r\n\r\n", new byte[5]).status, "hello length");
            eq(413, call(port, "POST /pcc1/transfer HTTP/1.1\r\n" + h + ORIGIN + "Content-Length: 99999999\r\n\r\n", null).status, "too long");
            eq(410, call(port, "POST /pcc1/transfer HTTP/1.1\r\n" + h + ORIGIN + "Content-Length: 40\r\n\r\n", new byte[40]).status, "unknown session");

            byte[] big = Arrays.copyOf(zip("pass.json", "{}"), CompanionProtocol.MAX_ARCHIVE_BYTES);
            Browser b = new Browser(key);
            b.accept(call(port, hello + h + ORIGIN + "Content-Length: 129\r\n\r\n", b.hello).body);
            byte[] body = join(b.sid, b.seal(header("archive", 1, ""), big));
            Http done = call(port, "POST /pcc1/transfer HTTP/1.1\r\n" + h + ORIGIN + "Content-Length: " + body.length + "\r\n\r\n", body);
            eq("received", b.read(new CompanionProtocol.Reply(done.status, done.body)).get("result"), "16 MiB over HTTP");
            check(Arrays.equals(big, host.offered.get(0).archive), "16 MiB intact");
            Http replay = call(port, "POST /pcc1/transfer HTTP/1.1\r\n" + h + ORIGIN + "Content-Length: " + body.length + "\r\n\r\n", body);
            eq(410, replay.status, "replayed transfer");
        } finally {
            server.close();
        }
        try {
            new Socket(local, server.port()).close();
            check(false, "still listening after close");
        } catch (IOException expected) {
            passed++;
        }
        InetAddress lan = InetAddress.getByName("192.168.3.1");
        InetAddress vpn = InetAddress.getByName("100.101.102.103");
        check(CompanionHttpServer.isAllowedPeer(InetAddress.getByName("192.168.3.4"), lan), "LAN peer");
        check(CompanionHttpServer.isAllowedPeer(InetAddress.getByName("100.64.0.1"), vpn), "VPN peer");
        for (String peer : new String[]{"8.8.8.8", "100.63.0.1", "100.128.0.1", "127.0.0.1", "fd00::1"}) {
            check(!CompanionHttpServer.isAllowedPeer(InetAddress.getByName(peer), vpn), "VPN peer " + peer);
        }
        for (String peer : new String[]{"8.8.8.8", "100.64.0.1", "169.254.1.1", "127.0.0.1", "fe80::1", "fd00::1"}) {
            check(!CompanionHttpServer.isAllowedPeer(InetAddress.getByName(peer), lan), "peer " + peer);
        }
    }

    private static void testHttpLimits() throws Exception {
        FakeHost host = new FakeHost();
        byte[] key = CompanionCrypto.random(32);
        host.pairings.add(new CompanionPairings.Pairing("a", "A", key, 1L));
        CompanionProtocol protocol = new CompanionProtocol(host, System::currentTimeMillis);
        InetAddress local = InetAddress.getByName("127.0.0.1");
        CompanionHttpServer server = new CompanionHttpServer(protocol, local, 0);
        server.start();
        int port = server.port();
        String head = " HTTP/1.1\r\nHost: 127.0.0.1\r\n" + ORIGIN;
        try {
            // Anyone on the network can connect and say nothing. That must not keep a paired browser out.
            try (Socket silent = new Socket(local, port)) {
                silent.getOutputStream().write(("POST /pcc1/transfer" + head + "Content-Length: 1000\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                silent.getOutputStream().flush();
                Thread.sleep(150);
                Browser paired = new Browser(key);
                paired.accept(call(port, "POST /pcc1/hello" + head + "Content-Length: 129\r\n\r\n", paired.hello).body);
                byte[] sent = join(paired.sid, paired.seal(header("text", 9, ""), "https://a.example".getBytes(StandardCharsets.UTF_8)));
                eq(200, call(port, "POST /pcc1/transfer" + head + "Content-Length: " + sent.length + "\r\n\r\n", sent).status, "a silent connection blocks nobody");
            }
            Browser slow = new Browser(key);
            slow.accept(call(port, "POST /pcc1/hello" + head + "Content-Length: 129\r\n\r\n", slow.hello).body);
            Browser second = new Browser(key);
            second.accept(call(port, "POST /pcc1/hello" + head + "Content-Length: 129\r\n\r\n", second.hello).body);
            byte[] body = join(slow.sid, slow.seal(header("text", 1, ""), "https://a.example".getBytes(StandardCharsets.UTF_8)));
            try (Socket s = new Socket(local, port)) {
                s.setSoTimeout(5000);
                s.getOutputStream().write(("POST /pcc1/transfer" + head + "Content-Length: " + body.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                s.getOutputStream().write(body, 0, 20);
                s.getOutputStream().flush();
                Thread.sleep(150);
                byte[] other = join(second.sid, second.seal(header("text", 2, ""), new byte[]{'x'}));
                String request = "POST /pcc1/transfer" + head + "Content-Length: " + other.length + "\r\n\r\n";
                eq(503, call(port, request, other).status, "one upload at a time");
                // Stopping while a response is outstanding must not cut it off.
                server.stopListening();
                Thread.sleep(150);
                s.getOutputStream().write(body, 20, body.length - 20);
                s.getOutputStream().flush();
                Http r = parse(s.getInputStream().readAllBytes());
                eq("received", slow.read(new CompanionProtocol.Reply(r.status, r.body)).get("result"), "drained response");
            }

            CompanionHttpServer again = new CompanionHttpServer(protocol, local, port);
            again.start();
            try {
                eq(port, again.port(), "same port right after a transfer");
                List<Socket> idle = new ArrayList<>();
                for (int i = 0; i < 4; i++) idle.add(new Socket(local, port));
                Thread.sleep(100);
                try (Socket fifth = new Socket(local, port)) {
                    fifth.setSoTimeout(2000);
                    int end;
                    try { end = fifth.getInputStream().read(); } catch (java.net.SocketException reset) { end = -1; }
                    eq(-1, end, "connections per peer are limited");
                }
                for (Socket s : idle) s.close();
                CompanionHttpServer moved = new CompanionHttpServer(protocol, local, port);
                check(moved.port() != port && moved.port() > 0, "taken port falls back");
                moved.close();
            } finally {
                again.close();
            }
        } finally {
            server.close();
        }
    }

    private static CompanionPreview preview(byte[] archive, String text) throws Exception {
        return CompanionPreview.of(new CompanionProtocol.Incoming("B", archive, null, text), 1766400000000L);
    }

    private static CompanionPreview apple(String json) throws Exception {
        return preview(zip("pass.json", json), null);
    }

    private static String jwt(String payload) {
        java.util.Base64.Encoder b64 = java.util.Base64.getUrlEncoder().withoutPadding();
        return b64.encodeToString("{\"alg\":\"RS256\"}".getBytes(StandardCharsets.UTF_8)) + "."
                + b64.encodeToString(payload.getBytes(StandardCharsets.UTF_8)) + ".c2ln";
    }

    private static void testPreview() throws Exception {
        String secret = "SECRET-4711";
        String fields = "\"barcodes\":[{\"message\":\"" + secret + "\",\"altText\":\"" + secret + "\",\"format\":\"PKBarcodeFormatQR\"}],"
                + "\"serialNumber\":\"" + secret + "\",\"eventTicket\":{\"primaryFields\":[{\"key\":\"a\",\"label\":\"Code\",\"value\":\"" + secret + "\"}]}";
        CompanionPreview p = apple("{\"organizationName\":\"Acme\",\"description\":\"Summer\\u202e Party\\n\"," + fields + "}");
        eq("Summer Party", p.title, "title without hidden characters");
        eq("Acme", p.issuer, "issuer");
        eq(1, p.count, "count");
        eq(null, p.link, "no link");
        p = apple("{\"logoText\":\"Logo\"," + fields + "}");
        eq("Logo", p.title, "logo text before field values");
        eq(null, p.issuer, "missing issuer");
        p = apple("{" + fields + "}");
        eq(null, p.title, "field value is no title");
        check(p.type != null && !p.type.contains(secret), "type label");
        eq(200, apple("{\"description\":\"" + "x".repeat(5000) + "\"," + fields + "}").title.length(), "long title");

        p = preview(zip("order.json", "{\"orderNumber\":\"" + secret + "\",\"orderIdentifier\":\"" + secret
                + "\",\"orderTypeIdentifier\":\"order.x\",\"merchant\":{\"displayName\":\"Shop\"}}"), null);
        eq(null, p.title, "order number is no title");
        eq("Shop", p.issuer, "merchant");
        p = preview(zip("main.json", "{\"barCode\":{\"message\":\"" + secret + "\",\"format\":\"QR_CODE\"}}"), null);
        eq(null, p.title, "espass without description");

        String base = "{\"iss\":\"svc@example.com\",\"payload\":{\"eventTicketObjects\":[{\"id\":\"1." + secret + "\",\"barcode\":{\"type\":\"QR_CODE\",\"value\":\""
                + secret + "\",\"alternateText\":\"" + secret + "\"},\"reservationInfo\":{\"confirmationCode\":\"" + secret + "\"},"
                + "\"seatInfo\":{\"section\":{\"defaultValue\":{\"value\":\"" + secret + "\"}}}";
        p = preview(null, "https://pay.google.com/gp/v/save/" + jwt(base + "}]}}"));
        eq(null, p.title, "seat, confirmation code and barcode text are no title");
        check(!p.type.contains(secret), "Google type label");
        p = preview(null, jwt(base + ",\"issuerName\":\"Venue\",\"eventName\":{\"defaultValue\":{\"value\":\"Concert\"}}}]}}"));
        eq("Concert", p.title, "Google title");
        eq("Venue", p.issuer, "Google issuer");

        File fixtures = new File(System.getProperty("passcatcher.fixtures"));
        p = preview(Files.readAllBytes(new File(fixtures, "sample_bundle.pkpasses").toPath()), null);
        check(p.count > 1 && p.title != null, "bundle count");
        for (File f : fixtures.listFiles()) {
            String name = f.getName();
            if (!name.matches(".*\\.(pkpass|pkpasses|order|espass|url)")) continue;
            boolean isText = name.endsWith(".url");
            byte[] data = Files.readAllBytes(f.toPath());
            String text = isText ? new String(data, StandardCharsets.UTF_8) : null;
            try {
                p = preview(isText ? null : data, text);
            } catch (IOException | RuntimeException ex) {
                check(name.contains("thin"), "preview of " + name + ": " + ex);
                continue;
            }
            check(p.link == null && p.type != null, "offline preview of " + name);
            String shown = p.title + p.issuer + p.type;
            List<PassModel> passes = isText ? new ArrayList<>() : PkPassParser.parseAnyBundle(data, PassModel.SourceType.LOCAL_PKPASS, null, 1L);
            for (PassModel m : passes) check(m.barcodeValue == null || !shown.contains(m.barcodeValue), "barcode hidden in " + name);
        }

        p = preview(null, "look: https://wallet-pass.example/dl/" + secret + "?token=" + secret);
        eq(200, preview(null, "https://" + "a".repeat(100_000) + ".example/x").link.length(), "long link");
        check(p.link.startsWith("https://wallet-pass.example/") && !p.link.contains(secret), "redacted link");
        eq(null, p.title, "link has no title");
        for (String bad : new String[]{"hello", "http://plain.example/x", "javascript:alert(1)", "https://pay.google.com/gp/v/save/abc.def.ghi"}) {
            try {
                preview(null, bad);
                check(false, "accepted " + bad);
            } catch (IOException | RuntimeException expected) {
                passed++;
            }
        }
        try {
            preview(zip("readme.txt", "x"), null);
            check(false, "plain ZIP accepted");
        } catch (IOException | RuntimeException expected) {
            passed++;
        }

        Map<String, Object> saved = PkPassParser.parse(zip("pass.json", "{\"description\":\"D\"," + fields + "}"),
                PassModel.SourceType.LOCAL_PKPASS, null, 1L).toMetadataMap();
        check(!saved.toString().contains("safeTitle"), "preview title is not stored");
    }

    /** A client that keeps sending a little must not get around the total time limit. */
    private static void testTimeLimits() throws Exception {
        InetAddress local = InetAddress.getByName("127.0.0.1");
        try (java.net.ServerSocket listener = new java.net.ServerSocket(0, 1, local);
             Socket client = new Socket(local, listener.getLocalPort()); Socket accepted = listener.accept()) {
            Thread drip = new Thread(() -> {
                try {
                    for (int i = 0; i < 100; i++) {
                        client.getOutputStream().write(1);
                        Thread.sleep(20);
                    }
                } catch (IOException | InterruptedException ignored) { /* The test is over. */ }
            });
            drip.start();
            CompanionHttpServer.TimedInput in = new CompanionHttpServer.TimedInput(accepted, 200);
            long start = System.nanoTime();
            try {
                in.readFully(new byte[1000], 0, 1000);
                check(false, "slow client accepted");
            } catch (java.net.SocketTimeoutException expected) {
                passed++;
            }
            check(System.nanoTime() - start < 1_500_000_000L, "stopped in time");
            drip.interrupt();
        }
    }

    private static void testNetworkRanking() {
        for (String good : new String[]{"wlan0", "wlan1", "swlan0", "ap0", "softap0", "ap_br_wlan2", "eth0", "rndis0", "usb0"}) {
            eq(0, CompanionNetworks.rank(good), good);
        }
        for (String bad : new String[]{"lo", "rmnet0", "rmnet_data2", "r_rmnet_data0", "ccmni1", "wwan0", "v4-rmnet0", "clat4", "ppp0", "ipsec0", "p2p-wlan0-0"}) {
            eq(-1, CompanionNetworks.rank(bad), bad);
        }
        eq(1, CompanionNetworks.rank("br0"), "unknown interface");
        for (String vpn : new String[]{"tun0", "tap0", "wg0"}) eq(2, CompanionNetworks.rank(vpn), vpn);
        for (CompanionNetworks.Candidate c : CompanionNetworks.find()) {
            check(c.address.isSiteLocalAddress() || (c.isVpn() && CompanionNetworks.isSharedAddress(c.address)), "private address " + c.address);
        }
    }

    /** A receiver with a fake clock and main thread, and a real server on loopback. */
    private static final class Rig implements AutoCloseable {
        final File dir;
        final AtomicLong now = new AtomicLong(1_000_000L);
        final java.util.concurrent.ExecutorService worker = java.util.concurrent.Executors.newSingleThreadExecutor();
        final List<Object[]> scheduled = new ArrayList<>();
        final CompanionReceiver receiver;
        volatile List<CompanionNetworks.Candidate> networks = new ArrayList<>();
        int renders;
        volatile InetAddress bound;
        /** Further addresses of the phone. This computer does not have them: macOS only has 127.0.0.1. */
        static final List<String> MADE_UP = Arrays.asList("192.168.1.2", "192.168.1.3", "100.101.102.103");

        Rig(File dir) throws Exception {
            this.dir = dir;
            networks.add(candidate("127.0.0.1"));
            receiver = new CompanionReceiver(new CompanionPairings(dir, xorCipher()), () -> "Pixel\u202e", () -> networks, worker,
                    (task, delay) -> { synchronized (scheduled) { scheduled.add(new Object[]{now.get() + delay, task}); } }, now::get) {
                @Override
                CompanionHttpServer bind(CompanionProtocol protocol, InetAddress address) throws IOException {
                    bound = address;
                    boolean made = MADE_UP.contains(address.getHostAddress());
                    return super.bind(protocol, made ? InetAddress.getByName("127.0.0.1") : address);
                }
            };
            receiver.setListener(() -> renders++);
        }

        static CompanionNetworks.Candidate candidate(String ip) throws IOException {
            return new CompanionNetworks.Candidate("wlan0", InetAddress.getByName(ip));
        }

        void settle() throws Exception {
            for (int i = 0; i < 6; i++) {
                worker.submit(() -> { }).get();
                List<Object[]> due = new ArrayList<>();
                synchronized (scheduled) {
                    for (Object[] s : scheduled) if ((Long) s[0] <= now.get()) due.add(s);
                    scheduled.removeAll(due);
                }
                for (Object[] s : due) ((Runnable) s[1]).run();
            }
        }

        CompanionReceiver.State advance(long millis) throws Exception {
            for (long left = millis; left > 0; left -= 2000) {
                now.addAndGet(Math.min(left, 2000));
                settle();
            }
            settle();
            return receiver.state();
        }

        CompanionReceiver.State state() throws Exception {
            settle();
            return receiver.state();
        }

        /** Time passes, but timers on the main thread do not. */
        void sleep(long millis) {
            synchronized (scheduled) {
                for (Object[] s : scheduled) s[0] = (Long) s[0] + millis;
            }
            now.addAndGet(millis);
        }

        int waitingTasks() {
            synchronized (scheduled) {
                return scheduled.size();
            }
        }

        int port() {
            String address = receiver.state().address;
            int colon = address.indexOf(':');
            return colon < 0 ? CompanionReceiver.PREFERRED_PORT : Integer.parseInt(address.substring(colon + 1));
        }

        Http post(String route, byte[] body) throws IOException {
            return call(port(), "POST /pcc1/" + route + " HTTP/1.1\r\nHost: 127.0.0.1\r\n" + ORIGIN
                    + "Content-Length: " + body.length + "\r\n\r\n", body);
        }

        String send(byte[] key, String header, byte[] content) throws Exception {
            Browser b = new Browser(key);
            Http hello = post("hello", b.hello);
            if (hello.status != 200) return "HTTP " + hello.status;
            b.accept(hello.body);
            Http r = post("transfer", join(b.sid, b.seal(header, content)));
            String result = String.valueOf(b.read(new CompanionProtocol.Reply(r.status, r.body)).get("result"));
            lastPairingKey = b.keys.pairingKey;
            return result;
        }

        byte[] lastPairingKey;

        boolean reachable(int port) {
            try {
                new Socket(InetAddress.getByName("127.0.0.1"), port).close();
                return true;
            } catch (IOException ex) {
                return false;
            }
        }

        @Override public void close() {
            receiver.close();
            worker.shutdown();
        }
    }

    private static void testReceiver() throws Exception {
        File dir = Files.createTempDirectory("pc-receiver").toFile();
        byte[] ticket = zip("pass.json", "{\"description\":\"Party\",\"organizationName\":\"Acme\",\"generic\":{}}");
        try (Rig rig = new Rig(dir)) {
            CompanionReceiver r = rig.receiver;
            CompanionReceiver.Phase listening = CompanionReceiver.Phase.LISTENING;
            eq(CompanionReceiver.Phase.OFF, rig.state().phase, "off at start");

            r.open();
            CompanionReceiver.State s = rig.state();
            eq(listening, s.phase, "listening");
            check(s.address.startsWith("127.0.0.1"), "address");
            check(s.code != null && s.code.length() == 19, "first use shows a code");
            byte[] boot = CompanionCrypto.bootKey(CompanionCrypto.normalizeCode(s.code));
            int port = rig.port();

            // Leaving the app stops listening, and the code survives until the user is back.
            r.pause();
            rig.settle();
            check(!rig.reachable(port), "closed while in the background");
            eq(null, r.bootKey(), "no pairing in the background");
            check(!r.offer(new CompanionProtocol.Incoming("x", ticket, null, null)), "no pass in the background");
            r.resume();
            eq(s.code, rig.state().code, "same code after coming back");
            check(rig.reachable(rig.port()), "listening again");

            eq("paired", rig.send(boot, "{\"v\":1,\"kind\":\"pair\",\"name\":\"Firefox\"}", new byte[0]), "pair");
            byte[] key = rig.lastPairingKey;
            s = rig.state();
            eq(listening, s.phase, "keeps listening after pairing");
            eq(null, s.code, "code is gone");
            eq("Firefox", s.pairedName, "paired name");
            eq(1, s.pairings.size(), "one browser");
            eq("HTTP 403", rig.send(boot, "{}", new byte[0]), "code works once");
            eq("Pixel", r.phoneName(), "phone name is cleaned");

            int before = rig.renders;
            rig.advance(20_000);
            eq(before, rig.renders, "no needless redraws");

            port = rig.port();
            eq("received", rig.send(key, header("archive", 1, ""), ticket), "archive");
            s = rig.state();
            eq(CompanionReceiver.Phase.PASS, s.phase, "waiting for the user");
            eq("Firefox", s.sender, "sender");
            eq("Party", s.preview.title, "preview title");
            check(!rig.reachable(port), "not listening while a pass waits");
            check(!r.accept(r.state().preview, pass -> false), "busy importer");
            CompanionPreview sameLooking = CompanionPreview.of(new CompanionProtocol.Incoming("Firefox", ticket, null, null), 0);
            check(!r.accept(sameLooking, pass -> { throw new AssertionError(); }), "only the pass on screen");
            eq(CompanionReceiver.Phase.PASS, rig.state().phase, "pass still waits");
            r.pause();
            r.resume();
            eq(CompanionReceiver.Phase.PASS, rig.state().phase, "pass survives leaving the app");
            byte[][] imported = new byte[1][];
            check(r.accept(r.state().preview, pass -> { imported[0] = pass.archive; return true; }), "accept");
            check(Arrays.equals(ticket, imported[0]), "imported bytes");
            eq(CompanionReceiver.Phase.OFF, rig.state().phase, "closed after import");
            check(!r.accept(r.state().preview, pass -> true), "accept only once");

            // Declining returns to listening. The same transfer is not shown twice, a new one is.
            r.open();
            s = rig.state();
            eq(null, s.code, "no code if a browser is paired");
            eq(null, s.pairedName, "old message is gone");
            eq("received", rig.send(key, header("archive", 1, ""), ticket), "late retry");
            eq(listening, rig.state().phase, "late retry is not shown again");
            eq("received", rig.send(key, header("text", 2, ""), "not a pass".getBytes(StandardCharsets.UTF_8)), "text");
            s = rig.state();
            check(s.unreadable && s.preview == null, "unreadable");
            check(!r.accept(r.state().preview, pass -> true), "unreadable cannot be imported");
            r.decline();
            eq(listening, rig.state().phase, "listening after decline");

            // A waiting pass is dropped after five minutes, even in the background.
            eq("received", rig.send(key, header("archive", 3, ""), ticket), "third");
            rig.settle();
            r.pause();
            rig.advance(CompanionReceiver.WINDOW_MILLIS + 4000);
            r.resume();
            eq(listening, rig.state().phase, "old pass dropped");

            // Time limit
            port = rig.port();
            eq(listening, rig.advance(CompanionReceiver.WINDOW_MILLIS - 20_000).phase, "still listening");
            eq(CompanionReceiver.Phase.TIMED_OUT, rig.advance(24_000).phase, "timed out");
            check(!rig.reachable(port), "closed after timeout");
            r.startAgain();
            eq(listening, rig.state().phase, "started again");

            // A second code works next to paired browsers and expires on its own.
            r.startPairing();
            s = rig.state();
            String second = s.code;
            check(second != null, "second code");
            eq("received", rig.send(key, header("archive", 4, ""), ticket), "paired browser works during pairing");
            rig.settle();
            rig.advance(10_000);
            r.decline();
            eq(second, rig.state().code, "code survives a pass");
            s = rig.advance(CompanionReceiver.WINDOW_MILLIS - 6000);
            eq(null, s.code, "code expired");
            eq(listening, s.phase, "window is longer than the code");
            eq("HTTP 403", rig.send(CompanionCrypto.bootKey(CompanionCrypto.normalizeCode(second)), "{}", new byte[0]), "expired code");

            // Networks
            r.startAgain();
            rig.networks = new ArrayList<>();
            eq(CompanionReceiver.Phase.NO_NETWORK, rig.advance(4000).phase, "network lost");
            rig.networks = Arrays.asList(Rig.candidate("127.0.0.1"), Rig.candidate("192.168.1.2"));
            s = rig.advance(4000);
            eq(listening, s.phase, "network is back");
            eq(2, s.addresses.size(), "two addresses");
            r.choose(s.addresses.get(1).address);
            check(rig.state().address.startsWith("192.168.1.2"), "alternative chosen");
            eq("192.168.1.2", rig.bound.getHostAddress(), "listens on the chosen address");
            rig.networks = Arrays.asList(Rig.candidate("127.0.0.1"));
            check(rig.advance(4000).address.startsWith("127.0.0.1"), "falls back");
            rig.networks = Arrays.asList(Rig.candidate("192.168.1.3"), Rig.candidate("127.0.0.1"));
            check(rig.advance(4000).address.startsWith("127.0.0.1"), "a new network does not move a working one");
            CompanionNetworks.Candidate vpn = new CompanionNetworks.Candidate("tun0", InetAddress.getByName("100.101.102.103"));
            rig.networks = Arrays.asList(vpn);
            check(rig.advance(4000).address.startsWith("100.101.102.103"), "only a VPN");
            rig.networks = Arrays.asList(Rig.candidate("127.0.0.1"), vpn);
            check(rig.advance(4000).address.startsWith("127.0.0.1"), "Wi-Fi goes before a VPN nobody chose");
            r.choose(vpn.address);
            check(rig.advance(4000).address.startsWith("100.101.102.103"), "a chosen VPN stays");
            rig.networks = Arrays.asList(Rig.candidate("127.0.0.1"));
            check(rig.advance(4000).address.startsWith("127.0.0.1"), "VPN turned off");

            // Removing
            r.remove(r.state().pairings.get(0).id);
            s = rig.state();
            eq(0, s.pairings.size(), "removed");
            eq("HTTP 403", rig.send(key, header("archive", 5, ""), ticket), "removed browser");
            r.close();
            eq(CompanionReceiver.Phase.OFF, rig.state().phase, "closed");
            eq(null, r.state().code, "code forgotten");

            // Leaving the app or running into the time limit leaves nothing running.
            r.open();
            rig.settle();
            r.pause();
            rig.advance(4000);
            eq(0, rig.waitingTasks(), "idle in the background");
            r.resume();
            eq(CompanionReceiver.Phase.TIMED_OUT, rig.advance(CompanionReceiver.WINDOW_MILLIS + 4000).phase, "timed out again");
            eq(0, rig.waitingTasks(), "idle after the time limit");

            // Turning the phone goes on, but only if a window shows the sheet again.
            r.startAgain();
            rig.settle();
            Runnable window = () -> { };
            r.setListener(window);
            r.clearListener(window);
            r.pauseUnlessShownAgain();
            rig.now.addAndGet(500);
            eq(listening, rig.state().phase, "listening while the window is rebuilt");
            r.setListener(window);
            eq(listening, rig.advance(4000).phase, "the new window shows it");
            port = rig.port();
            check(rig.reachable(port), "still listening in the new window");
            r.clearListener(window);
            r.pauseUnlessShownAgain();
            rig.advance(4000);
            check(!rig.reachable(port), "closed if no window comes back");
            r.setListener(window);
            r.resume();
            rig.advance(CompanionReceiver.WINDOW_MILLIS + 4000);
            check(!r.offer(new CompanionProtocol.Incoming("x", ticket, null, null)), "no pass after the time limit");

            // After sleep the main thread's timer lags behind the clock. An old check must not stop new ones.
            r.startAgain();
            rig.settle();
            check(r.offer(new CompanionProtocol.Incoming("x", ticket, null, null)), "offer before sleep");
            rig.settle();
            r.decline();
            r.pause();
            rig.sleep(10 * 60_000L);
            r.close();
            r.open();
            eq(listening, rig.state().phase, "listening after sleep");
            rig.networks = new ArrayList<>();
            eq(CompanionReceiver.Phase.NO_NETWORK, rig.advance(4000).phase, "network checks go on after sleep");
            rig.networks = Arrays.asList(Rig.candidate("127.0.0.1"));
            rig.advance(4000);
            check(r.offer(new CompanionProtocol.Incoming("x", ticket, null, null)), "offer before a nap");
            rig.settle();
            r.pause();
            rig.sleep(CompanionReceiver.WINDOW_MILLIS - 10_000);
            r.resume();
            eq(CompanionReceiver.Phase.PASS, rig.state().phase, "still waiting");
            eq(CompanionReceiver.Phase.TIMED_OUT, rig.advance(12_000).phase, "pass and code expire on time although the timer slept");

            // One code, several browsers at once: exactly one is paired.
            r.startAgain();
            byte[] shared = CompanionCrypto.bootKey(CompanionCrypto.normalizeCode(rig.state().code));
            java.util.concurrent.atomic.AtomicInteger winners = new java.util.concurrent.atomic.AtomicInteger();
            List<Thread> rivals = new ArrayList<>();
            for (int i = 0; i < 6; i++) {
                Thread t = new Thread(() -> {
                    if (r.completePairing(shared, "Rival", CompanionCrypto.random(32)) == CompanionProtocol.PairResult.PAIRED) winners.incrementAndGet();
                });
                rivals.add(t);
                t.start();
            }
            for (Thread t : rivals) t.join();
            eq(1, winners.get(), "one winner per code");
            eq(1, rig.state().pairings.size(), "one pairing per code");

            // While a pass waits, a code on screen must not work.
            r.startPairing();
            byte[] open = CompanionCrypto.bootKey(CompanionCrypto.normalizeCode(rig.state().code));
            check(Arrays.equals(open, r.bootKey()), "code is active");
            check(r.offer(new CompanionProtocol.Incoming("x", ticket, null, null)), "offer");
            eq(null, r.bootKey(), "no pairing while a pass waits");
            eq(CompanionProtocol.PairResult.REJECTED, r.completePairing(open, "y", new byte[32]), "late pairing");
            r.decline();

            // The address exists but cannot be used, as without the Network permission on GrapheneOS.
            rig.networks = Arrays.asList(Rig.candidate("10.255.255.254"));
            eq(CompanionReceiver.Phase.BLOCKED, rig.advance(4000).phase, "blocked");
            rig.networks = Arrays.asList(Rig.candidate("127.0.0.1"));
            eq(listening, rig.advance(4000).phase, "works once allowed");

            // An old screen cannot remove the listener of its successor.
            Runnable mine = () -> rig.renders++;
            r.setListener(mine);
            r.clearListener(() -> { });
            before = rig.renders;
            r.startAgain();
            r.close();
            rig.settle();
            check(rig.renders > before, "listener kept");

            // A second window takes over. The first one is told and is no longer in charge.
            int[] otherRenders = {0};
            Runnable other = () -> otherRenders[0]++;
            before = rig.renders;
            long firstWindow = r.setListener(mine);
            check(r.wasLastShownBy(firstWindow), "first window showed it");
            long secondWindow = r.setListener(other);
            check(!r.wasLastShownBy(firstWindow) && r.wasLastShownBy(secondWindow), "second window showed it last");
            rig.settle();
            check(rig.renders == before + 1 && r.isListener(other) && !r.isListener(mine), "taken over");
            check(!r.clearListener(mine) && r.hasListener(), "first window cannot remove it");
            check(r.clearListener(other) && !r.hasListener(), "second window can");
            r.setListener(other);
            int shown = otherRenders[0];
            r.hideSheet();
            rig.settle();
            check(!r.hasListener() && otherRenders[0] == shown + 1, "hidden sheet is told once");
            r.setListener(mine);
            r.clearListener(mine);
            before = rig.renders;
            r.open();
            rig.settle();
            eq(before, rig.renders, "listener removed");
            r.remove(r.state().pairings.get(0).id);
            r.close();
            rig.settle();

            // Limit
            CompanionPairings disk = new CompanionPairings(dir, xorCipher());
            for (int i = 0; i < CompanionPairings.MAX_PAIRINGS; i++) disk.add("B" + i, CompanionCrypto.random(32), i);
        }
        try (Rig rig = new Rig(dir)) {
            rig.receiver.open();
            CompanionReceiver.State s = rig.state();
            eq(8, s.pairings.size(), "loaded from disk");
            check(!s.canPair(), "full");
            rig.receiver.startPairing();
            eq(null, rig.state().code, "no code when full");
        }
        // A damaged list is never replaced without asking.
        Files.write(new File(dir, "companion-pairings.bin").toPath(), new byte[]{1, 2, 3});
        try (Rig rig = new Rig(dir)) {
            rig.receiver.open();
            CompanionReceiver.State s = rig.state();
            eq(CompanionReceiver.Phase.LOAD_FAILED, s.phase, "damaged list");
            eq(null, s.code, "no pairing over a damaged list");
            rig.receiver.retryLoading();
            eq(CompanionReceiver.Phase.LOAD_FAILED, rig.state().phase, "still damaged");
            rig.now.addAndGet(CompanionReceiver.WINDOW_MILLIS); // The user took a while to decide.
            rig.receiver.resetPairings();
            s = rig.state();
            eq(CompanionReceiver.Phase.LISTENING, s.phase, "usable after reset");
            check(s.code != null, "pairing offered after reset");
        } finally {
            for (File f : dir.listFiles()) Files.delete(f.toPath());
            Files.delete(dir.toPath());
        }
    }

    static final class Http {
        int status;
        String head;
        byte[] body;
    }

    private static Http call(int port, String head, byte[] body) throws IOException {
        try (Socket s = new Socket(InetAddress.getByName("127.0.0.1"), port)) {
            s.setSoTimeout(15000);
            s.getOutputStream().write(head.getBytes(StandardCharsets.ISO_8859_1));
            if (body != null) s.getOutputStream().write(body);
            s.getOutputStream().flush();
            s.shutdownOutput();
            InputStream in = s.getInputStream();
            return parse(in.readAllBytes());
        }
    }

    private static Http parse(byte[] raw) {
        String text = new String(raw, StandardCharsets.ISO_8859_1);
        int end = text.indexOf("\r\n\r\n");
        check(end > 0, "complete response head");
        Http r = new Http();
        r.head = text.substring(0, end + 2);
        r.status = Integer.parseInt(text.substring(9, 12));
        r.body = Arrays.copyOfRange(raw, end + 4, raw.length);
        return r;
    }

    static byte[] zip(String name, String content) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            zip.putNextEntry(new ZipEntry(name));
            zip.write(content.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        return out.toByteArray();
    }

    private static byte[] join(byte[]... parts) {
        int n = 0;
        for (byte[] p : parts) n += p.length;
        ByteBuffer out = ByteBuffer.allocate(n);
        for (byte[] p : parts) out.put(p);
        return out.array();
    }

    private static String hex(byte[] data) {
        StringBuilder out = new StringBuilder();
        for (byte b : data) out.append(String.format("%02x", b));
        return out.toString();
    }

    private static byte[] unhex(String s) {
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        return out;
    }

    private static void eq(Object expected, Object actual, String label) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError("FAIL [" + label + "]: expected=" + expected + " actual=" + actual);
        }
        passed++;
    }

    private static void check(boolean condition, String label) {
        if (!condition) throw new AssertionError("FAIL [" + label + "]");
        passed++;
    }
}
