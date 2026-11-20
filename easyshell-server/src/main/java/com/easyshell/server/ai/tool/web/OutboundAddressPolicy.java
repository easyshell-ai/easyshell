package com.easyshell.server.ai.tool.web;

import java.net.InetAddress;
import java.util.List;

/**
 * Pure allow/deny decision for an outbound connection address. Uses explicit CIDR tables
 * instead of {@link InetAddress#isSiteLocalAddress()}, which misses IPv6 ULA addresses,
 * carrier-grade NAT and several reserved ranges.
 */
public class OutboundAddressPolicy {

    private record Cidr(byte[] network, int prefix) {
        boolean matches(byte[] candidate) {
            if (candidate.length != network.length) {
                return false;
            }
            int fullBytes = prefix / 8;
            int remainingBits = prefix % 8;
            for (int i = 0; i < fullBytes; i++) {
                if (candidate[i] != network[i]) {
                    return false;
                }
            }
            if (remainingBits == 0) {
                return true;
            }
            int mask = 0xFF << (8 - remainingBits);
            return (candidate[fullBytes] & mask) == (network[fullBytes] & mask);
        }
    }

    private static final List<Cidr> BLOCKED_IPV4 = List.of(
            cidr("0.0.0.0", 8),
            cidr("10.0.0.0", 8),
            cidr("100.64.0.0", 10),
            cidr("127.0.0.0", 8),
            cidr("169.254.0.0", 16),
            cidr("172.16.0.0", 12),
            cidr("192.0.0.0", 24),
            cidr("192.0.2.0", 24),
            cidr("192.88.99.0", 24),
            cidr("192.168.0.0", 16),
            cidr("198.18.0.0", 15),
            cidr("198.51.100.0", 24),
            cidr("203.0.113.0", 24),
            cidr("224.0.0.0", 4),
            cidr("240.0.0.0", 4)
    );

    private static final List<Cidr> BLOCKED_IPV6 = List.of(
            cidr("::", 128),
            cidr("::1", 128),
            cidr("fc00::", 7),
            cidr("fe80::", 10),
            cidr("fec0::", 10),
            cidr("ff00::", 8),
            cidr("2001:db8::", 32),
            cidr("100::", 64)
    );

    /** Any address in the set being blocked rejects the whole request. */
    public boolean isAllowed(InetAddress[] addresses) {
        if (addresses == null || addresses.length == 0) {
            return false;
        }
        for (InetAddress address : addresses) {
            if (!isAllowed(address)) {
                return false;
            }
        }
        return true;
    }

    public boolean isAllowed(InetAddress address) {
        if (address == null) {
            return false;
        }
        byte[] bytes = address.getAddress();
        if (bytes.length == 4) {
            return !matchesAny(bytes, BLOCKED_IPV4);
        }
        if (bytes.length != 16) {
            return false;
        }
        Integer embeddedIpv4 = embeddedIpv4(bytes);
        if (embeddedIpv4 != null) {
            byte[] v4 = new byte[] {
                    (byte) (embeddedIpv4 >>> 24),
                    (byte) (embeddedIpv4 >>> 16),
                    (byte) (embeddedIpv4 >>> 8),
                    embeddedIpv4.byteValue()
            };
            return !matchesAny(v4, BLOCKED_IPV4);
        }
        return !matchesAny(bytes, BLOCKED_IPV6);
    }

    /**
     * Extracts the IPv4 address carried by an IPv4-mapped, NAT64 or 6to4 IPv6 address.
     * Those transition prefixes route to the embedded IPv4 target, so checking only the
     * IPv6 range would let {@code ::ffff:127.0.0.1} through.
     */
    private static Integer embeddedIpv4(byte[] bytes) {
        // ::ffff:0:0/96
        if (isZero(bytes, 0, 10) && (bytes[10] & 0xFF) == 0xFF && (bytes[11] & 0xFF) == 0xFF) {
            return ipv4At(bytes, 12);
        }
        // 64:ff9b::/96 (NAT64)
        if ((bytes[0] & 0xFF) == 0x00 && (bytes[1] & 0xFF) == 0x64
                && (bytes[2] & 0xFF) == 0xFF && (bytes[3] & 0xFF) == 0x9B
                && isZero(bytes, 4, 12)) {
            return ipv4At(bytes, 12);
        }
        // 2002::/16 (6to4)
        if ((bytes[0] & 0xFF) == 0x20 && (bytes[1] & 0xFF) == 0x02) {
            return ipv4At(bytes, 2);
        }
        return null;
    }

    private static int ipv4At(byte[] bytes, int offset) {
        return ((bytes[offset] & 0xFF) << 24)
                | ((bytes[offset + 1] & 0xFF) << 16)
                | ((bytes[offset + 2] & 0xFF) << 8)
                | (bytes[offset + 3] & 0xFF);
    }

    private static boolean isZero(byte[] bytes, int from, int to) {
        for (int i = from; i < to; i++) {
            if (bytes[i] != 0) {
                return false;
            }
        }
        return true;
    }

    private static boolean matchesAny(byte[] bytes, List<Cidr> ranges) {
        for (Cidr range : ranges) {
            if (range.matches(bytes)) {
                return true;
            }
        }
        return false;
    }

    private static Cidr cidr(String address, int prefix) {
        try {
            return new Cidr(InetAddress.getByName(address).getAddress(), prefix);
        } catch (Exception e) {
            throw new IllegalStateException("Invalid built-in CIDR " + address, e);
        }
    }
}
