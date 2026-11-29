package com.easyshell.server.service.geo;

/** Parses only IP literals. Never delegates to InetAddress, DNS, or a network service. */
public final class IpLiteralClassifier {
    private IpLiteralClassifier() { }

    public static String classify(String value) {
        if (value == null || value.isBlank()) return "unknown";
        if (!value.equals(value.trim()) || value.length() > 45) return "invalid";
        if (!value.contains(":")) {
            byte[] bytes = ipv4(value);
            return bytes == null ? "invalid" : classifyV4(bytes);
        }
        byte[] bytes = ipv6(value);
        if (bytes == null) return "invalid";
        boolean firstTenZero = true;
        for (int i = 0; i < 10; i++) firstTenZero &= bytes[i] == 0;
        if (firstTenZero && u(bytes[10]) == 255 && u(bytes[11]) == 255) {
            return classifyV4(new byte[]{bytes[12], bytes[13], bytes[14], bytes[15]});
        }
        boolean firstFifteenZero = true;
        for (int i = 0; i < 15; i++) firstFifteenZero &= bytes[i] == 0;
        if (firstFifteenZero && bytes[15] == 1) return "loopback";
        int a = u(bytes[0]), b = u(bytes[1]);
        if ((a & 0xfe) == 0xfc) return "private";
        if (a == 0xfe && (b & 0xc0) == 0x80) return "link_local";
        // Only global-unicast space is a public candidate. Special-use blocks stay reserved.
        if ((a & 0xe0) != 0x20) return "reserved";
        if (a == 0x20 && b == 0x01 && u(bytes[2]) < 2) return "reserved"; // 2001::/23
        if (a == 0x20 && b == 0x01 && u(bytes[2]) == 0x0d && u(bytes[3]) == 0xb8) return "reserved";
        if (a == 0x20 && b == 0x02) return "reserved"; // deprecated 6to4
        if (a == 0x3f && b == 0xff && (u(bytes[2]) & 0xf0) == 0) return "reserved";
        return "public";
    }

    private static String classifyV4(byte[] bytes) {
        int a = u(bytes[0]), b = u(bytes[1]), c = u(bytes[2]);
        if (a == 127) return "loopback";
        if (a == 169 && b == 254) return "link_local";
        if (a == 10 || (a == 172 && b >= 16 && b <= 31) || (a == 192 && b == 168)) return "private";
        if (a == 0 || a >= 224 || (a == 100 && b >= 64 && b <= 127)
                || (a == 192 && b == 0 && (c == 0 || c == 2))
                || (a == 192 && b == 88 && c == 99)
                || (a == 198 && (b == 18 || b == 19))
                || (a == 198 && b == 51 && c == 100)
                || (a == 203 && b == 0 && c == 113)) return "reserved";
        return "public";
    }

    private static byte[] ipv4(String value) {
        String[] parts = value.split("\\.", -1);
        if (parts.length != 4) return null;
        byte[] bytes = new byte[4];
        for (int i = 0; i < 4; i++) {
            String part = parts[i];
            if (part.isEmpty() || part.length() > 3 || (part.length() > 1 && part.charAt(0) == '0')) return null;
            int n = 0;
            for (int j = 0; j < part.length(); j++) {
                char ch = part.charAt(j);
                if (ch < '0' || ch > '9') return null;
                n = n * 10 + ch - '0';
            }
            if (n > 255) return null;
            bytes[i] = (byte) n;
        }
        return bytes;
    }

    private static byte[] ipv6(String value) {
        // Embedded IPv4 is allowed only in the final 32 bits, with strict decimal syntax.
        if (value.contains(".")) {
            int lastColon = value.lastIndexOf(':');
            byte[] tail = ipv4(value.substring(lastColon + 1));
            if (tail == null) return null;
            value = value.substring(0, lastColon + 1)
                    + Integer.toHexString(u(tail[0]) * 256 + u(tail[1])) + ":"
                    + Integer.toHexString(u(tail[2]) * 256 + u(tail[3]));
        }
        int compression = value.indexOf("::");
        if (compression >= 0 && value.indexOf("::", compression + 2) >= 0) return null;
        String left = compression < 0 ? value : value.substring(0, compression);
        String right = compression < 0 ? "" : value.substring(compression + 2);
        String[] leading = left.isEmpty() ? new String[0] : left.split(":", -1);
        String[] trailing = right.isEmpty() ? new String[0] : right.split(":", -1);
        int count = leading.length + trailing.length;
        if (compression < 0 ? count != 8 : count >= 8) return null;
        byte[] bytes = new byte[16];
        for (int i = 0; i < count; i++) {
            String part = i < leading.length ? leading[i] : trailing[i - leading.length];
            if (part.isEmpty() || part.length() > 4) return null;
            int n = 0;
            for (int j = 0; j < part.length(); j++) {
                char ch = part.charAt(j);
                int digit = ch >= '0' && ch <= '9' ? ch - '0'
                        : ch >= 'a' && ch <= 'f' ? ch - 'a' + 10
                        : ch >= 'A' && ch <= 'F' ? ch - 'A' + 10 : -1;
                if (digit < 0) return null;
                n = n * 16 + digit;
            }
            int index = i < leading.length ? i : 8 - trailing.length + i - leading.length;
            bytes[index * 2] = (byte) (n >>> 8);
            bytes[index * 2 + 1] = (byte) n;
        }
        return bytes;
    }

    private static int u(byte value) { return value & 255; }
}
