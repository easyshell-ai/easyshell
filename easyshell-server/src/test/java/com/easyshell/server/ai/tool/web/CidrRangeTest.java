package com.easyshell.server.ai.tool.web;

import org.junit.jupiter.api.Test;

import java.net.Inet6Address;
import java.net.InetAddress;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CidrRangeTest {

    private static InetAddress mappedIpv4(String ipv4) throws Exception {
        byte[] v4 = InetAddress.getByName(ipv4).getAddress();
        byte[] v6 = new byte[16];
        v6[10] = (byte) 0xFF;
        v6[11] = (byte) 0xFF;
        System.arraycopy(v4, 0, v6, 12, 4);
        return Inet6Address.getByAddress(null, v6, -1);
    }

    @Test
    void parsesIpv4AndIpv6WithImplicitHostPrefix() throws Exception {
        assertEquals(32, CidrRange.parse("127.0.0.1").prefixLength());
        assertEquals(128, CidrRange.parse("::1").prefixLength());
        assertTrue(CidrRange.parse("10.0.0.0/8").contains(InetAddress.getByName("10.1.2.3")));
        assertFalse(CidrRange.parse("10.0.0.0/8").contains(InetAddress.getByName("11.1.2.3")));
        assertTrue(CidrRange.parse("::1/128").contains(InetAddress.getByName("::1")));
        assertFalse(CidrRange.parse("::1/128").contains(InetAddress.getByName("::2")));
    }

    @Test
    void ipv4RangesMatchEmbeddedTransitionAddresses() throws Exception {
        assertTrue(CidrRange.parse("10.0.0.0/8").contains(mappedIpv4("10.1.2.3")));
        assertFalse(CidrRange.parse("10.0.0.0/8").contains(mappedIpv4("11.1.2.3")));
        assertTrue(CidrRange.parse("10.2.0.0/16").contains(InetAddress.getByName("64:ff9b::a02:304")));
        assertFalse(CidrRange.parse("10.2.0.0/16").contains(InetAddress.getByName("64:ff9b::a03:304")));
        assertTrue(CidrRange.parse("127.0.0.1/32").contains(InetAddress.getByName("2002:7f00:1::")));
    }

    @Test
    void rejectsHostnamesBadPrefixesAndZoneIds() {
        assertThrows(IllegalArgumentException.class, () -> CidrRange.parse("example.com/24"));
        assertThrows(IllegalArgumentException.class, () -> CidrRange.parse("0x7f.1"));
        assertThrows(IllegalArgumentException.class, () -> CidrRange.parse("999.999.999.999/24"));
        assertThrows(IllegalArgumentException.class, () -> CidrRange.parse("010.0.0.1/8"));
        assertThrows(IllegalArgumentException.class, () -> CidrRange.parse("10.0.0.0/33"));
        assertThrows(IllegalArgumentException.class, () -> CidrRange.parse("::1/129"));
        assertThrows(IllegalArgumentException.class, () -> CidrRange.parse("10.0.0.0/-1"));
        assertThrows(IllegalArgumentException.class, () -> CidrRange.parse("10.0.0.0/8/9"));
        assertThrows(IllegalArgumentException.class, () -> CidrRange.parse("fe80::1%eth0"));
        assertThrows(IllegalArgumentException.class, () -> CidrRange.parse("::ffff:10.0.0.1/96"));
        assertThrows(IllegalArgumentException.class, () -> CidrRange.parse(" "));
    }
}
