package dev.alessioc42.passcatcher;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Minimal HTTP/1.1 endpoint for PCC1. It understands exactly two POST routes plus their CORS
 * preflights, one request per connection. Confidentiality and authentication come from the protocol,
 * not from this class: the header checks only keep web pages out.
 */
final class CompanionHttpServer implements Closeable {
    private static final int MAX_HEAD_BYTES = 8 * 1024;
    private static final int MAX_CONNECTIONS = 8;
    private static final int MAX_CONNECTIONS_PER_PEER = 4;
    private static final int IDLE_MILLIS = 10_000;
    private static final long SMALL_REQUEST_MILLIS = 10_000L;
    private static final long TRANSFER_MILLIS = 120_000L;
    private static final long DRAIN_MILLIS = 2_000L;
    private static final Pattern EXTENSION_ORIGIN =
            Pattern.compile("(?:chrome|moz)-extension://[A-Za-z0-9-]{1,64}");
    private static final Pattern IPV4_HOST = Pattern.compile("(?:\\d{1,3}\\.){3}\\d{1,3}(?::\\d{1,5})?");

    private final CompanionProtocol protocol;
    private final ServerSocket socket;
    private final InetAddress address;
    private final ExecutorService workers = Executors.newFixedThreadPool(MAX_CONNECTIONS);
    private final Semaphore upload = new Semaphore(1);
    private final Set<Socket> open = new HashSet<>();
    private boolean stopped;

    /** Binds immediately. Falls back to a free port if the preferred one is taken. */
    CompanionHttpServer(CompanionProtocol protocol, InetAddress address, int preferredPort) throws IOException {
        if (!isAllowedAddress(address)) throw new IOException("Not a private address");
        this.protocol = protocol;
        this.address = address;
        ServerSocket bound;
        try {
            bound = bind(address, preferredPort);
        } catch (java.net.BindException taken) {
            if (preferredPort == 0) throw taken;
            bound = bind(address, 0);
        }
        socket = bound;
    }

    private static ServerSocket bind(InetAddress address, int port) throws IOException {
        ServerSocket s = new ServerSocket();
        try {
            s.setReuseAddress(true);
            s.bind(new InetSocketAddress(address, port), MAX_CONNECTIONS);
            return s;
        } catch (IOException | RuntimeException ex) {
            s.close();
            throw ex;
        }
    }

    int port() {
        return socket.getLocalPort();
    }

    void start() {
        Thread acceptor = new Thread(this::acceptLoop, "companion-accept");
        acceptor.setDaemon(true);
        acceptor.start();
    }

    private void acceptLoop() {
        while (true) {
            Socket client;
            try {
                client = socket.accept();
            } catch (IOException closed) {
                return;
            }
            boolean accepted = false;
            synchronized (open) {
                if (!stopped && isAllowedPeer(client.getInetAddress(), address)
                        && open.size() < MAX_CONNECTIONS && connectionsFrom(client.getInetAddress()) < MAX_CONNECTIONS_PER_PEER) {
                    open.add(client);
                    workers.execute(() -> serve(client));
                    accepted = true;
                }
            }
            if (!accepted) closeQuietly(client);
        }
    }

    private int connectionsFrom(InetAddress peer) {
        int n = 0;
        for (Socket s : open) if (peer.equals(s.getInetAddress())) n++;
        return n;
    }

    /** Never all addresses at once, and never one that the internet can reach. */
    static boolean isAllowedAddress(InetAddress address) {
        return address instanceof Inet4Address && (address.isLoopbackAddress() || address.isSiteLocalAddress()
                || CompanionNetworks.isSharedAddress(address));
    }

    static boolean isAllowedPeer(InetAddress peer, InetAddress boundTo) {
        if (boundTo.isLoopbackAddress()) return peer.isLoopbackAddress();
        if (CompanionNetworks.isSharedAddress(peer)) return CompanionNetworks.isSharedAddress(boundTo); // Same VPN
        return peer instanceof Inet4Address && peer.isSiteLocalAddress(); // RFC 1918
    }

    /** Stops accepting, but gives running responses a moment to finish. Returns immediately. */
    void stopListening() {
        synchronized (open) {
            if (stopped) return;
            stopped = true;
        }
        try {
            socket.close();
        } catch (IOException ignored) {
            // Already closed.
        }
        workers.shutdown();
        Thread drain = new Thread(() -> {
            try {
                workers.awaitTermination(DRAIN_MILLIS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
            closeConnections();
        }, "companion-drain");
        drain.setDaemon(true);
        drain.start();
    }

    @Override
    public void close() {
        stopListening();
        closeConnections();
    }

    private void closeConnections() {
        synchronized (open) {
            for (Socket s : open) closeQuietly(s);
        }
    }

    private static void closeQuietly(Socket s) {
        try {
            s.close();
        } catch (IOException ignored) {
            // Nothing left to do.
        }
    }

    /** Reads with both an idle timeout and an absolute deadline. */
    static final class TimedInput {
        private final Socket socket;
        private final InputStream in;
        private long deadline;

        TimedInput(Socket socket, long millis) throws IOException {
            this.socket = socket;
            this.in = new java.io.BufferedInputStream(socket.getInputStream(), 16 * 1024);
            allow(millis);
        }

        void allow(long millis) {
            deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
        }

        private void arm() throws IOException {
            long left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            if (left <= 0) throw new SocketTimeoutException("Request took too long");
            socket.setSoTimeout((int) Math.min(IDLE_MILLIS, left));
        }

        int read() throws IOException {
            arm();
            return in.read();
        }

        void readFully(byte[] target, int offset, int length) throws IOException {
            while (length > 0) {
                arm();
                int n = in.read(target, offset, length);
                if (n < 0) throw new EOFException();
                offset += n;
                length -= n;
            }
        }
    }

    private void serve(Socket client) {
        try (Socket s = client) {
            s.setTcpNoDelay(true);
            respond(s, new TimedInput(s, SMALL_REQUEST_MILLIS));
        } catch (IOException | RuntimeException ignored) {
            // The browser reports a failed connection. Nothing about it is logged.
        } finally {
            synchronized (open) {
                open.remove(client);
            }
        }
    }

    private void respond(Socket s, TimedInput in) throws IOException {
        String[] lines = readHead(in);
        if (lines == null) {
            write(s, null, CompanionProtocol.Reply.error(400), false);
            return;
        }
        String[] request = lines[0].split(" ", -1);
        Map<String, String> headers = parseHeaders(lines);
        if (request.length != 3 || !request[2].startsWith("HTTP/1.") || headers == null) {
            write(s, null, CompanionProtocol.Reply.error(400), false);
            return;
        }
        String origin = headers.get("origin");
        String host = headers.get("host");
        if (origin == null || !EXTENSION_ORIGIN.matcher(origin).matches()
                || host == null || !IPV4_HOST.matcher(host).matches()) {
            write(s, null, CompanionProtocol.Reply.error(403), false);
            return;
        }
        boolean hello = "/pcc1/hello".equals(request[1]);
        if (!hello && !"/pcc1/transfer".equals(request[1])) {
            write(s, origin, CompanionProtocol.Reply.error(404), false);
            return;
        }
        if ("OPTIONS".equals(request[0])) {
            write(s, origin, new CompanionProtocol.Reply(204, CompanionProtocol.Reply.EMPTY), true);
            return;
        }
        if (!"POST".equals(request[0])) {
            write(s, origin, CompanionProtocol.Reply.error(405), false);
            return;
        }
        int length = contentLength(headers);
        if (length < 0) {
            write(s, origin, CompanionProtocol.Reply.error(411), false);
            return;
        }
        if (hello) {
            if (length != CompanionCrypto.HELLO_BYTES) {
                write(s, origin, CompanionProtocol.Reply.error(400), false);
                return;
            }
            byte[] body = new byte[length];
            in.readFully(body, 0, length);
            write(s, origin, protocol.hello(body), false);
            return;
        }
        if (length > CompanionProtocol.MAX_TRANSFER_BODY) {
            write(s, origin, CompanionProtocol.Reply.error(413), false);
            return;
        }
        if (length < CompanionCrypto.SID_BYTES + 16) {
            write(s, origin, CompanionProtocol.Reply.error(400), false);
            return;
        }
        write(s, origin, receive(in, length), false);
    }

    private CompanionProtocol.Reply receive(TimedInput in, int length) throws IOException {
        // Before taking the slot, or a silent connection without a session could keep everyone else out.
        byte[] sid = new byte[CompanionCrypto.SID_BYTES];
        in.readFully(sid, 0, sid.length);
        // One upload at a time bounds memory: a sniffed session id is enough to start sending bytes.
        if (!upload.tryAcquire()) return CompanionProtocol.Reply.error(503);
        try {
            CompanionProtocol.Session session = protocol.claim(sid);
            if (session == null) return CompanionProtocol.Reply.error(410);
            in.allow(TRANSFER_MILLIS);
            byte[] sealed = new byte[length - sid.length];
            in.readFully(sealed, 0, sealed.length);
            return protocol.transfer(session, sealed, 0, sealed.length);
        } catch (OutOfMemoryError ex) {
            return CompanionProtocol.Reply.error(503);
        } finally {
            upload.release();
        }
    }

    /** Request line and headers without the final empty line, or null if malformed or too long. */
    private static String[] readHead(TimedInput in) throws IOException {
        ByteArrayOutputStream head = new ByteArrayOutputStream(1024);
        int matched = 0;
        while (matched < 4) {
            int b = in.read();
            if (b < 0) throw new EOFException();
            if (head.size() >= MAX_HEAD_BYTES) return null;
            head.write(b);
            if (b == "\r\n\r\n".charAt(matched)) matched++;
            else matched = b == '\r' ? 1 : 0;
        }
        String text = new String(head.toByteArray(), 0, head.size() - 4, StandardCharsets.ISO_8859_1);
        return text.split("\r\n", -1);
    }

    private static Map<String, String> parseHeaders(String[] lines) {
        Map<String, String> out = new HashMap<>();
        for (int i = 1; i < lines.length; i++) {
            int colon = lines[i].indexOf(':');
            if (colon < 1) return null;
            String name = lines[i].substring(0, colon).toLowerCase(Locale.ROOT);
            if (!name.matches("[!#$%&'*+.^_`|~0-9a-z-]+")) return null;
            if (out.put(name, lines[i].substring(colon + 1).trim()) != null) return null; // No duplicates.
        }
        return out;
    }

    private static int contentLength(Map<String, String> headers) {
        if (headers.containsKey("transfer-encoding")) return -1;
        String value = headers.get("content-length");
        return value != null && value.matches("\\d{1,9}") ? Integer.parseInt(value) : -1;
    }

    private static void write(Socket s, String origin, CompanionProtocol.Reply reply, boolean preflight)
            throws IOException {
        StringBuilder head = new StringBuilder("HTTP/1.1 ").append(reply.status).append(' ')
                .append(reply.status < 300 ? "OK" : "Error").append("\r\n")
                .append("Content-Type: application/octet-stream\r\n")
                .append("Cache-Control: no-store\r\n")
                .append("X-Content-Type-Options: nosniff\r\n")
                .append("Connection: close\r\n");
        if (reply.status != 204) head.append("Content-Length: ").append(reply.body.length).append("\r\n");
        if (origin != null) {
            head.append("Access-Control-Allow-Origin: ").append(origin).append("\r\nVary: Origin\r\n");
            if (preflight) {
                head.append("Access-Control-Allow-Methods: POST\r\n")
                        .append("Access-Control-Allow-Headers: content-type\r\n")
                        .append("Access-Control-Max-Age: 600\r\n");
            }
        }
        OutputStream out = s.getOutputStream();
        ByteArrayOutputStream all = new ByteArrayOutputStream(head.length() + 2 + reply.body.length);
        all.write(head.append("\r\n").toString().getBytes(StandardCharsets.US_ASCII));
        all.write(reply.body);
        all.writeTo(out);
        out.flush();
        if (reply.status >= 400) discardInput(s);
    }

    /**
     * Closing with unread input resets the connection, and the browser would then report a network
     * error instead of the status. Read a bounded amount first.
     */
    private static void discardInput(Socket s) {
        try {
            s.shutdownOutput();
            s.setSoTimeout(500);
            InputStream in = s.getInputStream();
            byte[] sink = new byte[16 * 1024];
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (System.nanoTime() < until && in.read(sink) >= 0) { /* Drop it. */ }
        } catch (IOException ignored) {
            // The response is already out.
        }
    }
}
