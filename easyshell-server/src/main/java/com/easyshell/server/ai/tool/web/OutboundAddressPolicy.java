package com.easyshell.server.ai.tool.web;

import java.net.InetAddress;
import java.util.List;

/**
 * Pure allow/deny decision for an outbound connection address. Uses explicit CIDR tables
 * instead of {@link InetAddress#isSiteLocalAddress()}, which misses IPv6 ULA addresses,
 * carrier-grade NAT and several reserved ranges.
 */
public class OutboundAddressPolicy {

    private static final List<CidrRange> BLOCKED_IPV4 = List.of(
            CidrRange.parse("0.0.0.0/8"),
            CidrRange.parse("10.0.0.0/8"),
            CidrRange.parse("100.64.0.0/10"),
            CidrRange.parse("127.0.0.0/8"),
            CidrRange.parse("169.254.0.0/16"),
            CidrRange.parse("172.16.0.0/12"),
            CidrRange.parse("192.0.0.0/24"),
            CidrRange.parse("192.0.2.0/24"),
            CidrRange.parse("192.88.99.0/24"),
            CidrRange.parse("192.168.0.0/16"),
            CidrRange.parse("198.18.0.0/15"),
            CidrRange.parse("198.51.100.0/24"),
            CidrRange.parse("203.0.113.0/24"),
            CidrRange.parse("224.0.0.0/4"),
            CidrRange.parse("240.0.0.0/4")
    );

    private static final List<CidrRange> BLOCKED_IPV6 = List.of(
            CidrRange.parse("::/128"),
            CidrRange.parse("::1/128"),
            CidrRange.parse("fc00::/7"),
            CidrRange.parse("fe80::/10"),
            CidrRange.parse("fec0::/10"),
            CidrRange.parse("ff00::/8"),
            CidrRange.parse("2001:db8::/32"),
            CidrRange.parse("100::/64")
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
        byte[] embeddedIpv4 = CidrRange.embeddedIpv4(bytes);
        if (embeddedIpv4 != null) {
            return !matchesAny(embeddedIpv4, BLOCKED_IPV4);
        }
        return !matchesAny(bytes, BLOCKED_IPV6);
    }

    private static boolean matchesAny(byte[] candidate, List<CidrRange> ranges) {
        for (CidrRange range : ranges) {
            if (range.matches(candidate)) {
                return true;
            }
        }
        return false;
    }
}
