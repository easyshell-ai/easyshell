package com.easyshell.server.ai.tool.web;

import org.junit.jupiter.api.Test;

import java.net.InetAddress;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OutboundAddressPolicyTest {

    private final OutboundAddressPolicy policy = new OutboundAddressPolicy();

    private void blocked(String address) throws Exception {
        assertFalse(policy.isAllowed(InetAddress.getByName(address)), address + " must be blocked");
    }

    private void allowed(String address) throws Exception {
        assertTrue(policy.isAllowed(InetAddress.getByName(address)), address + " must be allowed");
    }

    @Test
    void ipv4ReservedRangesAndTheirNeighbours() throws Exception {
        for (String address : new String[] {
                "0.0.0.0", "0.255.255.255",
                "10.0.0.0", "10.255.255.255",
                "100.64.0.0", "100.127.255.255",
                "127.0.0.0", "127.255.255.255",
                "169.254.0.0", "169.254.255.255",
                "172.16.0.0", "172.31.255.255",
                "192.0.0.0", "192.0.0.255",
                "192.0.2.0", "192.0.2.255",
                "192.88.99.0", "192.88.99.255",
                "192.168.0.0", "192.168.255.255",
                "198.18.0.0", "198.19.255.255",
                "198.51.100.0", "198.51.100.255",
                "203.0.113.0", "203.0.113.255",
                "224.0.0.0", "239.255.255.255",
                "240.0.0.0", "255.255.255.255"
        }) {
            blocked(address);
        }

        for (String address : new String[] {
                "1.0.0.0", "8.8.8.8", "11.0.0.0",
                "100.63.255.255", "100.128.0.0",
                "128.0.0.0", "172.15.255.255", "172.32.0.0",
                "192.0.1.1", "192.88.98.1", "192.88.100.1",
                "198.17.255.255", "198.20.0.0",
                "198.51.99.255", "198.51.101.0",
                "203.0.112.255", "203.0.114.0",
                "223.255.255.255"
        }) {
            allowed(address);
        }
    }

    @Test
    void ipv6ReservedRangesAndTheirNeighbours() throws Exception {
        for (String address : new String[] {
                "::", "::1",
                "fc00::", "fdff:ffff:ffff:ffff:ffff:ffff:ffff:ffff",
                "fe80::", "febf:ffff:ffff:ffff:ffff:ffff:ffff:ffff",
                "fec0::", "feff:ffff:ffff:ffff:ffff:ffff:ffff:ffff",
                "ff00::", "ff02::1",
                "2001:db8::", "2001:db8:ffff:ffff:ffff:ffff:ffff:ffff",
                "100::", "100::ffff:ffff:ffff:ffff"
        }) {
            blocked(address);
        }

        for (String address : new String[] {
                "2001:db9::", "2001:4860:4860::8888",
                "fbff:ffff:ffff:ffff:ffff:ffff:ffff:ffff",
                "fe00::", "100:0:0:1::"
        }) {
            allowed(address);
        }
    }

    @Test
    void ipv4EmbeddedInTransitionPrefixesIsChecked() throws Exception {
        for (String address : new String[] {
                "::ffff:127.0.0.1",
                "::ffff:10.0.0.1",
                "64:ff9b::a00:1",
                "64:ff9b::7f00:1",
                "2002:7f00:1::",
                "2002:a00:1::"
        }) {
            blocked(address);
        }

        for (String address : new String[] {
                "::ffff:8.8.8.8",
                "64:ff9b::808:808",
                "2002:808:808::"
        }) {
            allowed(address);
        }
    }

    @Test
    void aSingleBlockedAddressRejectsTheWholeSet() throws Exception {
        assertTrue(policy.isAllowed(new InetAddress[] {InetAddress.getByName("8.8.8.8")}));
        assertFalse(policy.isAllowed(new InetAddress[] {
                InetAddress.getByName("8.8.8.8"),
                InetAddress.getByName("127.0.0.1")
        }));
        assertFalse(policy.isAllowed(new InetAddress[0]));
        assertFalse(policy.isAllowed((InetAddress[]) null));
    }
}
