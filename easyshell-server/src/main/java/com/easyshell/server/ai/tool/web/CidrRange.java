package com.easyshell.server.ai.tool.web;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Arrays;

/**
 * Immutable CIDR block with no DNS side effects. Values are IP literals only; hostnames are
 * rejected so a malformed allowlist entry cannot trigger a lookup while configuration is
 * being validated.
 */
public final class CidrRange {

    private final byte[] network;
    private final int prefix;

    private CidrRange(byte[] network, int prefix) {
        this.network = network;
        this.prefix = prefix;
    }

    public static CidrRange parse(String value) {
        if (value == null) {
            throw new IllegalArgumentException("CIDR 不能为空");
        }
        String text = value.trim();
        if (text.isEmpty()) {
            throw new IllegalArgumentException("CIDR 不能为空");
        }
        if (text.indexOf('%') >= 0) {
            throw new IllegalArgumentException("CIDR 不能包含 IPv6 zone id: " + value);
        }
        int slash = text.indexOf('/');
        if (slash >= 0 && text.indexOf('/', slash + 1) >= 0) {
            throw new IllegalArgumentException("CIDR 格式无效: " + value);
        }
        String addressPart = slash < 0 ? text : text.substring(0, slash).trim();
        String prefixPart = slash < 0 ? null : text.substring(slash + 1).trim();
        if (addressPart.isEmpty() || (slash >= 0 && prefixPart.isEmpty())) {
            throw new IllegalArgumentException("CIDR 格式无效: " + value);
        }
        if (!isIpLiteral(addressPart)) {
            throw new IllegalArgumentException("CIDR 必须是 IP 字面量: " + value);
        }

        boolean ipv6Literal = addressPart.indexOf(':') >= 0;
        byte[] bytes;
        if (ipv6Literal) {
            try {
                bytes = InetAddress.getByName(addressPart).getAddress();
            } catch (UnknownHostException invalid) {
                throw new IllegalArgumentException("CIDR 地址无效: " + value, invalid);
            }
            if (bytes.length != 16) {
                // InetAddress normalizes ::ffff:a.b.c.d to Inet4Address; allowing the mapped
                // prefix itself would be ambiguous, so callers allow the embedded IPv4 CIDR.
                throw new IllegalArgumentException(
                        "IPv4-mapped IPv6 CIDR 不受支持，请直接允许其内嵌 IPv4 网段: " + value);
            }
        } else {
            bytes = parseIpv4(addressPart);
            if (bytes == null) {
                throw new IllegalArgumentException("CIDR 地址无效: " + value);
            }
        }

        int maxPrefix = bytes.length * 8;
        int prefix = maxPrefix;
        if (prefixPart != null) {
            try {
                prefix = Integer.parseInt(prefixPart);
            } catch (NumberFormatException invalid) {
                throw new IllegalArgumentException("CIDR 前缀无效: " + value, invalid);
            }
            if (prefix < 0 || prefix > maxPrefix) {
                throw new IllegalArgumentException("CIDR 前缀超出范围: " + value);
            }
        }
        return new CidrRange(Arrays.copyOf(bytes, bytes.length), prefix);
    }

    private static boolean isIpLiteral(String text) {
        if (text.indexOf(':') >= 0) {
            return true;
        }
        return text.matches("\\d{1,3}(?:\\.\\d{1,3}){3}");
    }

    /** Parses an IPv4 literal without consulting the system resolver. */
    private static byte[] parseIpv4(String text) {
        String[] parts = text.split("\\.", -1);
        if (parts.length != 4) {
            return null;
        }
        byte[] bytes = new byte[4];
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i];
            if (part.isEmpty() || part.length() > 3
                    || (part.length() > 1 && part.charAt(0) == '0')) {
                return null;
            }
            int value = 0;
            for (int j = 0; j < part.length(); j++) {
                char character = part.charAt(j);
                if (character < '0' || character > '9') {
                    return null;
                }
                value = value * 10 + (character - '0');
            }
            if (value > 255) {
                return null;
            }
            bytes[i] = (byte) value;
        }
        return bytes;
    }

    /**
     * IPv4 allowlist entries also match the IPv4 address embedded in IPv4-mapped, NAT64 and
     * 6to4 IPv6 targets. This keeps a loopback/private IPv4 entry effective when the same
     * service is reached through a transition prefix.
     */
    public boolean contains(InetAddress address) {
        if (address == null) {
            return false;
        }
        byte[] candidate = address.getAddress();
        if (matches(candidate)) {
            return true;
        }
        if (network.length == 4) {
            byte[] embedded = embeddedIpv4(candidate);
            return embedded != null && matches(embedded);
        }
        return false;
    }

    boolean matches(byte[] candidate) {
        if (candidate == null || candidate.length != network.length) {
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

    /** Extracts the IPv4 address carried by mapped, NAT64 or 6to4 IPv6 bytes. */
    static byte[] embeddedIpv4(byte[] bytes) {
        if (bytes == null || bytes.length != 16) {
            return null;
        }
        // ::ffff:0:0/96
        if (isZero(bytes, 0, 10) && (bytes[10] & 0xFF) == 0xFF && (bytes[11] & 0xFF) == 0xFF) {
            return Arrays.copyOfRange(bytes, 12, 16);
        }
        // 64:ff9b::/96 (NAT64)
        if ((bytes[0] & 0xFF) == 0x00 && (bytes[1] & 0xFF) == 0x64
                && (bytes[2] & 0xFF) == 0xFF && (bytes[3] & 0xFF) == 0x9B
                && isZero(bytes, 4, 12)) {
            return Arrays.copyOfRange(bytes, 12, 16);
        }
        // 2002::/16 (6to4)
        if ((bytes[0] & 0xFF) == 0x20 && (bytes[1] & 0xFF) == 0x02) {
            return Arrays.copyOfRange(bytes, 2, 6);
        }
        return null;
    }

    private static boolean isZero(byte[] bytes, int from, int to) {
        for (int i = from; i < to; i++) {
            if (bytes[i] != 0) {
                return false;
            }
        }
        return true;
    }

    public int prefixLength() {
        return prefix;
    }

    @Override
    public String toString() {
        try {
            return InetAddress.getByAddress(network).getHostAddress() + "/" + prefix;
        } catch (UnknownHostException impossible) {
            return Arrays.toString(network) + "/" + prefix;
        }
    }
}
