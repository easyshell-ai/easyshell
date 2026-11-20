package com.easyshell.server.ai.service;

import com.easyshell.server.ai.tool.web.OutboundAddressPolicy;
import com.easyshell.server.common.exception.BusinessException;
import org.junit.jupiter.api.Test;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ModelOutboundPolicyTest {

    private static ModelOutboundPolicy policy(String allowlist) {
        return policy(allowlist, InetAddress::getAllByName);
    }

    private static ModelOutboundPolicy policy(String allowlist, ModelOutboundPolicy.HostResolver resolver) {
        return new ModelOutboundPolicy(() -> allowlist, resolver, new OutboundAddressPolicy());
    }

    private static InetAddress address(String literal) throws UnknownHostException {
        return InetAddress.getByName(literal);
    }

    /** Builds a 16-byte ::ffff:0:0/96 address; InetAddress normalizes literals to IPv4. */
    private static InetAddress mappedIpv4(String ipv4) throws Exception {
        byte[] v4 = InetAddress.getByName(ipv4).getAddress();
        byte[] v6 = new byte[16];
        v6[10] = (byte) 0xFF;
        v6[11] = (byte) 0xFF;
        System.arraycopy(v4, 0, v6, 12, 4);
        return Inet6Address.getByAddress(null, v6, -1);
    }

    @Test
    void privateAndReservedTargetsAreDeniedByDefault() throws Exception {
        ModelOutboundPolicy empty = policy("");
        for (String target : List.of(
                "10.0.0.1",
                "127.0.0.1",
                "169.254.169.254",
                "192.168.1.1",
                "::1",
                "fd00::1",
                "fe80::1")) {
            assertFalse(empty.isAllowed(address(target)), target + " must be denied by the default model policy");
        }
        assertFalse(empty.isAllowed(mappedIpv4("10.0.0.1")), "IPv4-mapped private address must be denied");
        assertFalse(empty.isAllowed(address("64:ff9b::a00:1")), "NAT64-embedded private address must be denied");
        assertFalse(empty.isAllowed(address("2002:7f00:1::")), "6to4-embedded loopback address must be denied");
    }

    @Test
    void publicAddressesRemainAllowedByDefault() throws Exception {
        ModelOutboundPolicy empty = policy("");
        for (String target : List.of(
                "1.1.1.1",
                "8.8.8.8",
                "2001:4860:4860::8888")) {
            assertTrue(empty.isAllowed(address(target)), target + " must remain allowed by default");
        }
        assertTrue(empty.isAllowed(address("64:ff9b::808:808")));
        assertTrue(empty.isAllowed(address("2002:808:808::")));
        ModelOutboundPolicy stub = policy("", host -> new InetAddress[] {address("93.184.216.34")});
        assertDoesNotThrow(() -> stub.assertAllowed("https://model.example/v1"));
    }

    @Test
    void allowlistedPrivateCidrOnlyOpensThatRange() throws Exception {
        ModelOutboundPolicy restricted = policy("10.2.0.0/16");
        assertTrue(restricted.isAllowed(address("10.2.0.1")));
        assertTrue(restricted.isAllowed(address("10.2.255.255")));
        assertFalse(restricted.isAllowed(address("10.1.255.255")));
        assertFalse(restricted.isAllowed(address("10.3.0.1")));
        assertTrue(restricted.isAllowed(mappedIpv4("10.2.3.4")));
        assertFalse(restricted.isAllowed(mappedIpv4("10.3.3.4")));
        assertTrue(restricted.isAllowed(address("64:ff9b::a02:304")));
        assertFalse(restricted.isAllowed(address("64:ff9b::a03:304")));
    }

    @Test
    void loopbackAllowlistIsTheExplicitLocalModelOptIn() throws Exception {
        ModelOutboundPolicy denied = policy("");
        assertFalse(denied.isAllowed(address("127.0.0.1")));
        BusinessException deniedError = assertThrows(BusinessException.class,
                () -> denied.assertAllowed("http://127.0.0.1:11434"));
        assertTrue(deniedError.getMessage().contains(ModelOutboundPolicy.ALLOWLIST_KEY));

        ModelOutboundPolicy allowed = policy("127.0.0.1/32, ::1/128");
        assertTrue(allowed.isAllowed(address("127.0.0.1")));
        assertTrue(allowed.isAllowed(address("::1")));
        assertDoesNotThrow(() -> allowed.assertAllowed("http://127.0.0.1:11434"));
        assertFalse(allowed.isAllowed(address("127.0.0.2")));
        assertThrows(BusinessException.class, () -> allowed.assertAllowed("http://127.0.0.2:11434"));
        assertFalse(allowed.isAllowed(address("10.0.0.1")), "loopback opt-in must not open private networks");
    }

    @Test
    void aHostWithAnyBlockedAddressIsRejectedAsAWhole() throws Exception {
        InetAddress[] mixed = {address("8.8.8.8"), address("127.0.0.1")};
        ModelOutboundPolicy blocked = policy("", host -> mixed);
        assertThrows(BusinessException.class, () -> blocked.assertAllowed("https://model.example/v1"));
        assertThrows(UnknownHostException.class, () -> blocked.resolveAllowed("model.example"));

        ModelOutboundPolicy publicOnly = policy("", host -> new InetAddress[] {address("8.8.8.8")});
        assertDoesNotThrow(() -> publicOnly.resolveAllowed("model.example"));
    }

    @Test
    void configurationParsesCommaWhitespaceAndJsonLists() {
        assertDoesNotThrow(() -> ModelOutboundPolicy.validateAllowlist("10.0.0.0/8, 127.0.0.1/32\n::1/128"));
        assertDoesNotThrow(() -> ModelOutboundPolicy.validateAllowlist("10.0.0.0/8 127.0.0.1/32"));
        assertDoesNotThrow(() -> ModelOutboundPolicy.validateAllowlist("[\"10.0.0.0/8\", \"::1/128\"]"));
        assertDoesNotThrow(() -> ModelOutboundPolicy.validateAllowlist(""));
        assertThrows(IllegalArgumentException.class, () -> ModelOutboundPolicy.validateAllowlist("10.0.0.0/33"));
        assertThrows(IllegalArgumentException.class, () -> ModelOutboundPolicy.validateAllowlist("not-a-cidr"));
        assertThrows(IllegalArgumentException.class, () -> ModelOutboundPolicy.validateAllowlist("10.0.0.0/8, bad"));
    }

    @Test
    void malformedStoredAllowlistFailsClosed() throws Exception {
        ModelOutboundPolicy invalid = policy("10.0.0.0/33");
        assertFalse(invalid.isAllowed(address("10.0.0.1")));
        assertTrue(invalid.isAllowed(address("8.8.8.8")));
    }
}
