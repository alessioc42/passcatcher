package dev.alessioc42.passcatcher;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A phone without Android: the production server and protocol, driven by one-word commands on stdin
 * with one JSON line per answer. Used by the interop and browser tests.
 */
public final class CompanionHarness {
    private CompanionHarness() {}

    public static void main(String[] args) throws Exception {
        CompanionTest.FakeHost host = new CompanionTest.FakeHost();
        CompanionProtocol protocol = new CompanionProtocol(host, System::currentTimeMillis);
        InetAddress address = InetAddress.getByName(args.length > 0 ? args[0] : "127.0.0.1");
        CompanionHttpServer server = new CompanionHttpServer(protocol, address, 0);
        server.start();
        int port = server.port();
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        for (String line; (line = in.readLine()) != null; ) {
            Map<String, Object> out = new LinkedHashMap<>();
            switch (line.trim()) {
                case "port":
                    break;
                case "code":
                    String code = CompanionCrypto.newPairingCode();
                    synchronized (host) { host.boot = CompanionCrypto.bootKey(code); }
                    out.put("code", CompanionCrypto.formatCode(code));
                    break;
                case "busy":
                    synchronized (host) { host.busy = true; }
                    break;
                case "free":
                    synchronized (host) { host.busy = false; }
                    break;
                case "forget":
                    synchronized (host) { host.pairings.clear(); }
                    break;
                case "stop":
                    server.stopListening();
                    protocol.reset();
                    break;
                case "start":
                    server = new CompanionHttpServer(protocol, address, port);
                    server.start();
                    break;
                default:
                    out.put("error", line);
            }
            synchronized (host) {
                out.put("port", server.port());
                out.put("pairings", host.pairings.size());
                out.put("offers", host.offered.size());
                if (!host.offered.isEmpty()) {
                    CompanionProtocol.Incoming last = host.offered.get(host.offered.size() - 1);
                    out.put("sender", last.sender);
                    out.put("text", last.text);
                    out.put("filename", last.filename);
                    if (last.archive != null) {
                        StringBuilder hash = new StringBuilder();
                        for (byte b : MessageDigest.getInstance("SHA-256").digest(last.archive)) hash.append(String.format("%02x", b));
                        out.put("sha256", hash.toString());
                    }
                }
            }
            System.out.println(MiniJson.stringify(out));
        }
        System.exit(0);
    }
}
