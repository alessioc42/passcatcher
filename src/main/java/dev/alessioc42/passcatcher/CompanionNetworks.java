package dev.alessioc42.passcatcher;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Pattern;

/** Finds local addresses another device can reach, best first. Needs no permission besides INTERNET. */
final class CompanionNetworks {
    private static final Pattern PREFERRED = Pattern.compile("(?:wlan|swlan|softap|ap|eth|rndis|usb|ncm|bt-pan)[-_.\\w]*");
    /** Apps such as Tailscale, NetBird and WireGuard. */
    private static final Pattern VPN = Pattern.compile("(?:tun|tap|wg)[-_.\\w]*");
    private static final Pattern EXCLUDED = Pattern.compile(
            "(?:lo|rmnet|r_rmnet|ccmni|wwan|clat|v4-|ppp|ipsec|dummy|p2p)[-_.\\w]*");

    enum Kind { WIFI, HOTSPOT, CABLE, USB, BLUETOOTH, VPN, OTHER }

    static final class Candidate {
        final String interfaceName;
        final InetAddress address;

        Candidate(String interfaceName, InetAddress address) {
            this.interfaceName = interfaceName;
            this.address = address;
        }

        boolean isVpn() {
            return kind() == Kind.VPN;
        }

        Kind kind() {
            if (VPN.matcher(interfaceName).matches()) return Kind.VPN;
            if (interfaceName.startsWith("wlan")) return Kind.WIFI;
            if (interfaceName.matches("(?:swlan|softap|ap).*")) return Kind.HOTSPOT;
            if (interfaceName.startsWith("eth")) return Kind.CABLE;
            if (interfaceName.matches("(?:rndis|usb|ncm).*")) return Kind.USB;
            return interfaceName.startsWith("bt-pan") ? Kind.BLUETOOTH : Kind.OTHER;
        }
    }

    private CompanionNetworks() {}

    /**
     * 0 = likely, 1 = possible, 2 = VPN, -1 = never. Mobile data does not lead to the user's computer.
     * A VPN may, but many only lead to the internet, so it comes last.
     */
    static int rank(String interfaceName) {
        if (EXCLUDED.matcher(interfaceName).matches()) return -1;
        if (VPN.matcher(interfaceName).matches()) return 2;
        return PREFERRED.matcher(interfaceName).matches() ? 0 : 1;
    }

    /** 100.64.0.0/10. Tailscale and NetBird use it, but so do mobile carriers. */
    static boolean isSharedAddress(InetAddress address) {
        if (!(address instanceof Inet4Address)) return false;
        byte[] b = address.getAddress();
        return b[0] == 100 && (b[1] & 0xC0) == 64;
    }

    static List<Candidate> find() {
        List<Candidate> likely = new ArrayList<>();
        List<Candidate> possible = new ArrayList<>();
        List<Candidate> vpn = new ArrayList<>();
        try {
            for (NetworkInterface nif : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                int rank = rank(nif.getName());
                if (rank < 0 || !nif.isUp() || nif.isLoopback() || (rank != 2 && nif.isPointToPoint())) continue;
                for (InetAddress address : Collections.list(nif.getInetAddresses())) {
                    if (address instanceof Inet4Address
                            && (address.isSiteLocalAddress() || (rank == 2 && isSharedAddress(address)))) {
                        (rank == 0 ? likely : rank == 1 ? possible : vpn).add(new Candidate(nif.getName(), address));
                    }
                }
            }
        } catch (SocketException | NullPointerException ex) {
            // Same as no network. Some devices return null instead of an empty list.
        }
        likely.addAll(possible);
        likely.addAll(vpn);
        return likely;
    }
}
