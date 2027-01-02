package dev.alessioc42.passcatcher;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.MessageDigest;
import java.security.interfaces.ECPublicKey;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * Phone side of PCC1, independent of sockets and Android. One instance lives as long as the app, so
 * the memory of received transfers survives restarts of the receiver.
 */
final class CompanionProtocol {
    static final int MAX_ARCHIVE_BYTES = 16 * 1024 * 1024;
    static final int MAX_TEXT_BYTES = 512 * 1024;
    static final int MAX_HEADER_BYTES = 4096;
    static final int MAX_TRANSFER_BODY = CompanionCrypto.SID_BYTES + 4 + MAX_HEADER_BYTES + MAX_ARCHIVE_BYTES + 16;
    static final int MAX_NAME_BYTES = 64;
    private static final int MAX_SESSIONS = 4;
    private static final int MAX_REMEMBERED = 256;
    private static final long SESSION_MILLIS = 60_000L;
    private static final long RETRY_MILLIS = 15 * 60_000L;

    /** What the protocol needs from the receiver. Called from HTTP worker threads. */
    interface Host {
        List<CompanionPairings.Pairing> pairings();

        /** The key of the code currently on screen, or null. */
        byte[] bootKey();

        String phoneName();

        PairResult completePairing(byte[] usedBootKey, String browserName, byte[] pairingKey);

        /** Returns false if another pass is still waiting for the user. */
        boolean offer(Incoming incoming);
    }

    enum PairResult { PAIRED, FULL, REJECTED }

    /** A decrypted pass or link that still needs the user's consent. */
    static final class Incoming {
        final String sender;
        final byte[] archive;
        final String filename;
        final String text;

        Incoming(String sender, byte[] archive, String filename, String text) {
            this.sender = sender;
            this.archive = archive;
            this.filename = filename;
            this.text = text;
        }
    }

    static final class Reply {
        static final byte[] EMPTY = new byte[0];
        final int status;
        final byte[] body;

        Reply(int status, byte[] body) {
            this.status = status;
            this.body = body;
        }

        static Reply error(int status) {
            return new Reply(status, EMPTY);
        }
    }

    static final class Session {
        private final CompanionPairings.Pairing pairing; // null when authenticated by the boot key
        private final byte[] bootKey;
        private final CompanionCrypto.SessionKeys keys;
        private final long expiresAt;

        private Session(CompanionPairings.Pairing pairing, byte[] bootKey,
                        CompanionCrypto.SessionKeys keys, long expiresAt) {
            this.pairing = pairing;
            this.bootKey = bootKey;
            this.keys = keys;
            this.expiresAt = expiresAt;
        }
    }

    private final Host host;
    private final LongSupplier clock;
    private final Map<ByteBuffer, Session> sessions = new LinkedHashMap<>();
    private final Map<ByteBuffer, Boolean> seenHellos = boundedMap();
    private final Map<String, Long> received = boundedMap();

    CompanionProtocol(Host host, LongSupplier monotonicMillis) {
        this.host = host;
        this.clock = monotonicMillis;
    }

    private static <K, V> Map<K, V> boundedMap() {
        return new LinkedHashMap<K, V>() {
            private static final long serialVersionUID = 1L;

            @Override
            protected boolean removeEldestEntry(Map.Entry<K, V> eldest) {
                return size() > MAX_REMEMBERED;
            }
        };
    }

    /** Ends all sessions. Received transfers stay known so that a late retry is not shown twice. */
    synchronized void reset() {
        sessions.clear();
        seenHellos.clear();
    }

    Reply hello(byte[] request) {
        if (request.length != CompanionCrypto.HELLO_BYTES) return Reply.error(400);
        try {
            byte[] point = Arrays.copyOfRange(request, 0, 65);
            byte[] nonce = Arrays.copyOfRange(request, 65, 97);
            byte[] tag = Arrays.copyOfRange(request, 97, 129);

            CompanionPairings.Pairing pairing = null;
            byte[] key = null;
            for (CompanionPairings.Pairing candidate : host.pairings()) {
                if (MessageDigest.isEqual(tag, CompanionCrypto.helloTag(candidate.key, point, nonce))) {
                    pairing = candidate;
                    key = candidate.key;
                    break;
                }
            }
            byte[] boot = key == null ? host.bootKey() : null;
            if (boot != null && MessageDigest.isEqual(tag, CompanionCrypto.helloTag(boot, point, nonce))) key = boot;
            if (key == null) return Reply.error(403);

            synchronized (this) {
                if (seenHellos.put(ByteBuffer.wrap(tag), Boolean.TRUE) != null) return Reply.error(403);
            }

            KeyPair own = CompanionCrypto.newKeyPair();
            byte[] secret = CompanionCrypto.ecdh(own, point);
            byte[] ownPoint = CompanionCrypto.encodePoint((ECPublicKey) own.getPublic());
            byte[] ownNonce = CompanionCrypto.random(CompanionCrypto.NONCE_BYTES);
            byte[] sid = CompanionCrypto.random(CompanionCrypto.SID_BYTES);
            CompanionCrypto.SessionKeys keys =
                    CompanionCrypto.deriveSession(key, secret, request, sid, ownPoint, ownNonce);
            synchronized (this) {
                dropExpired();
                while (sessions.size() >= MAX_SESSIONS) {
                    Iterator<ByteBuffer> oldest = sessions.keySet().iterator();
                    oldest.next();
                    oldest.remove();
                }
                sessions.put(ByteBuffer.wrap(sid), new Session(pairing, pairing == null ? boot : null, keys,
                        clock.getAsLong() + SESSION_MILLIS));
            }
            return new Reply(200, ByteBuffer.allocate(145)
                    .put(sid).put(ownPoint).put(ownNonce).put(keys.confirm).array());
        } catch (GeneralSecurityException | RuntimeException ex) {
            return Reply.error(400);
        }
    }

    /** Takes the session out of circulation. Must happen before the rest of the body is read. */
    synchronized Session claim(byte[] sid) {
        dropExpired();
        return sessions.remove(ByteBuffer.wrap(sid.clone()));
    }

    private void dropExpired() {
        long now = clock.getAsLong();
        sessions.values().removeIf(s -> s.expiresAt <= now);
        received.values().removeIf(until -> until <= now);
    }

    /** Handles the encrypted part of a transfer for a claimed session. */
    Reply transfer(Session session, byte[] body, int offset, int length) {
        byte[] plain;
        try {
            plain = CompanionCrypto.open(session.keys.browserToPhone, session.keys.transcript, body, offset, length);
        } catch (GeneralSecurityException | RuntimeException ex) {
            return Reply.error(400);
        }
        Map<String, Object> reply = new HashMap<>();
        reply.put("v", 1);
        try {
            reply.put("result", handle(session, plain, reply));
        } catch (RuntimeException ex) { // Malformed header from an authenticated browser.
            reply.put("result", "unsupported");
        }
        try {
            return new Reply(200, CompanionCrypto.seal(session.keys.phoneToBrowser, session.keys.transcript,
                    MiniJson.stringify(reply).getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException ex) {
            return Reply.error(400);
        }
    }

    private String handle(Session session, byte[] plain, Map<String, Object> reply) {
        if (plain.length < 4) return "unsupported";
        int headerLength = ByteBuffer.wrap(plain).getInt();
        if (headerLength < 2 || headerLength > MAX_HEADER_BYTES || headerLength > plain.length - 4) return "unsupported";
        Map<String, Object> header = MiniJson.parseObject(
                new String(plain, 4, headerLength, StandardCharsets.UTF_8));
        Long version = MiniJson.asLong(header.get("v"));
        if (version == null || version != 1L) return "unsupported";
        String kind = MiniJson.getString(header, "kind");
        int start = 4 + headerLength;
        int size = plain.length - start;

        if (session.pairing == null) {
            if (!"pair".equals(kind) || size != 0) return "unsupported";
            PairResult result = host.completePairing(session.bootKey,
                    cleanName(MiniJson.getString(header, "name")), session.keys.pairingKey);
            if (result == PairResult.PAIRED) {
                reply.put("name", host.phoneName());
                return "paired";
            }
            return result == PairResult.FULL ? "full" : "unsupported";
        }

        String transferId = MiniJson.getString(header, "transferId");
        if (transferId == null || !transferId.matches("[0-9a-f]{32}")) return "unsupported";
        Incoming incoming;
        if ("archive".equals(kind)) {
            if (size > MAX_ARCHIVE_BYTES) return "too_large";
            byte[] archive = Arrays.copyOfRange(plain, start, plain.length);
            if (!PkPassParser.looksLikeZip(archive)) return "unsupported";
            incoming = new Incoming(session.pairing.name, archive,
                    cleanFilename(MiniJson.getString(header, "filename")), null);
        } else if ("text".equals(kind)) {
            if (size > MAX_TEXT_BYTES) return "too_large";
            String text = decodeStrict(plain, start, size);
            if (text == null || text.trim().isEmpty()) return "unsupported";
            incoming = new Incoming(session.pairing.name, null, null, text);
        } else {
            return "unsupported";
        }

        synchronized (this) {
            dropExpired();
            String memory = session.pairing.id + ":" + transferId;
            if (received.containsKey(memory)) return "received";
            if (!host.offer(incoming)) return "busy";
            received.put(memory, clock.getAsLong() + RETRY_MILLIS);
            return "received";
        }
    }

    private static String decodeStrict(byte[] data, int offset, int length) {
        try {
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(data, offset, length)).toString();
        } catch (CharacterCodingException ex) {
            return null;
        }
    }

    /** Removes characters that could disguise the text on screen, and collapses whitespace. */
    static String cleanText(String value, int maxChars) {
        if (value == null) return "";
        StringBuilder out = new StringBuilder();
        boolean space = false;
        for (int i = 0; i < value.length() && out.length() < maxChars; ) {
            int c = value.codePointAt(i);
            i += Character.charCount(c);
            if (Character.isWhitespace(c) || Character.isSpaceChar(c)) {
                space = out.length() > 0;
                continue;
            }
            int type = Character.getType(c);
            if (type == Character.CONTROL || type == Character.FORMAT || type == Character.SURROGATE
                    || type == Character.PRIVATE_USE || type == Character.UNASSIGNED) {
                continue;
            }
            if (space) out.append(' ');
            space = false;
            out.appendCodePoint(c);
        }
        return out.toString();
    }

    static String cleanName(String value) {
        String name = cleanText(value, MAX_NAME_BYTES);
        while (name.getBytes(StandardCharsets.UTF_8).length > MAX_NAME_BYTES) {
            name = name.substring(0, name.offsetByCodePoints(name.length(), -1));
        }
        return name.isEmpty() ? "Browser" : name;
    }

    static String cleanFilename(String value) {
        if (value == null) return null;
        String name = cleanText(value.replace('\\', '/').replaceAll("^.*/", ""), 255);
        return name.isEmpty() ? null : name;
    }
}
