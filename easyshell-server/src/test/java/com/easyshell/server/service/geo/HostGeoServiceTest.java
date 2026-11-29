package com.easyshell.server.service.geo;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.HostAclService;
import com.easyshell.server.service.HostIdentityService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.AuthorityUtils;

import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class HostGeoServiceTest {
    private final UserRepository accounts = mock(UserRepository.class);
    private final AgentRepository agents = mock(AgentRepository.class);
    private final HostIdentityService identities = mock(HostIdentityService.class);
    private final OfflineGeoIpProvider provider = mock(OfflineGeoIpProvider.class);
    private final HostGeoService service = new HostGeoService(new LiteUserAccess(accounts),
            new HostAclService(identities, accounts), agents, provider);

    @BeforeEach
    void activeAccount() {
        User user = new User();
        user.setId(7L);
        user.setStatus(1);
        when(accounts.findById(7L)).thenReturn(Optional.of(user));
    }

    @Test
    void publicSelfReportWithoutDatabaseRemainsUnknownAndDoesNotQuery() {
        Agent host = host("8.8.8.8");
        host.setConnectionIp("127.0.0.1");
        var result = service.read("host", auth(7L));
        assertEquals("public", result.addressScope());
        assertEquals("agent_report", result.addressSource());
        assertEquals("unknown", result.source());
        assertEquals("NO_OFFLINE_DATABASE", result.unknownReason());
        assertNull(result.countryCode());
        assertNull(result.region());
        assertNull(result.city());
        assertNull(result.databaseVersion());
        assertNull(result.lookedUpAt());
        verify(provider).available();
        verifyNoMoreInteractions(provider);
    }

    @Test
    void availableProviderCannotTurnUnprovenAddressIntoGeography() {
        host("8.8.8.8");
        when(provider.available()).thenReturn(true);
        assertEquals("UNTRUSTED_ADDRESS", service.read("host", auth(7L)).unknownReason());
        verify(provider).available();
        verifyNoMoreInteractions(provider);
    }

    @Test
    void privateHostDoesNotUsePublicConnectionPeerOrProvider() {
        host("10.0.0.1").setConnectionIp("8.8.8.8");
        var result = service.read("host", auth(7L));
        assertEquals("private", result.addressScope());
        assertEquals("NON_PUBLIC_ADDRESS", result.unknownReason());
        assertNull(result.countryCode());
        verifyNoInteractions(provider);
    }

    @Test
    void migratedReportedAddressRetainsLegacySourceWithoutTrustingGeography() {
        // V1_2_2 backfills reported_ip from ip and marks ip_source as legacy.
        Agent host = host("8.8.8.8");
        host.setIp("8.8.8.8");
        host.setIpSource("legacy");
        when(provider.available()).thenReturn(true);

        var result = service.read("host", auth(7L));
        assertEquals("legacy", result.addressSource());
        assertEquals("public", result.addressScope());
        assertEquals("unknown", result.source());
        assertEquals("UNTRUSTED_ADDRESS", result.unknownReason());
        assertNull(result.countryCode());
        assertNull(result.region());
        assertNull(result.city());
        assertNull(result.lookedUpAt());
        verify(provider).available();
        verifyNoMoreInteractions(provider);
    }

    @Test
    void unrecognizedReportedAddressSourceRemainsUnknownWithoutTrustingGeography() {
        host("8.8.8.8").setIpSource("unrecognized");
        when(provider.available()).thenReturn(true);

        var result = service.read("host", auth(7L));
        assertEquals("unknown", result.addressSource());
        assertEquals("unknown", result.source());
        assertEquals("UNTRUSTED_ADDRESS", result.unknownReason());
        assertNull(result.countryCode());
        verify(provider).available();
        verifyNoMoreInteractions(provider);
    }

    @Test
    void legacyInvalidAndAbsentAddressesHaveExplicitReasons() {
        Agent host = host(null);
        host.setIp("127.0.0.1");
        assertEquals("legacy", service.read("host", auth(7L)).addressSource());
        host.setReportedIp("example.invalid");
        host.setIpSource("unrecognized");
        var invalid = service.read("host", auth(7L));
        assertEquals("unknown", invalid.addressSource());
        assertEquals("INVALID_ADDRESS", invalid.unknownReason());
        host.setReportedIp(null);
        host.setIp(null);
        assertEquals("NO_ADDRESS", service.read("host", auth(7L)).unknownReason());
        verifyNoInteractions(provider);
    }

    @Test
    void anyActiveLiteAccountCanReadSameHostWithoutOwnership() {
        host("10.0.0.1");
        User other = new User();
        other.setId(8L);
        other.setStatus(1);
        when(accounts.findById(8L)).thenReturn(Optional.of(other));
        assertEquals(service.read("host", auth(7L)), service.read("host", auth(8L)));
    }

    @Test
    void anonymousAgentDisabledAndMissingAccountsCannotReadInventory() {
        var anonymous = new AnonymousAuthenticationToken("key", "anonymousUser",
                AuthorityUtils.createAuthorityList("ROLE_ANONYMOUS"));
        for (Authentication identity : List.of(anonymous, auth("agent:host"),
                UsernamePasswordAuthenticationToken.unauthenticated(7L, null))) {
            assertEquals(401, assertThrows(BusinessException.class, () -> service.read("host", identity)).getCode());
        }
        assertEquals(403, assertThrows(BusinessException.class, () -> service.read("host", auth(9L))).getCode());
        assertThrows(BusinessException.class, () -> service.read("host", null));
        accounts.findById(7L).orElseThrow().setStatus(0);
        assertEquals(403, assertThrows(BusinessException.class, () -> service.read("host", auth(7L))).getCode());
        verifyNoInteractions(agents, identities, provider);
    }

    @Test
    void retiredMissingAndMismatchedHostsFailClosed() {
        assertEquals(403, assertThrows(BusinessException.class, () -> service.read("host", auth(7L))).getCode());
        verifyNoInteractions(agents);
        when(identities.activeGeneration("host")).thenReturn(OptionalLong.of(1));
        assertEquals(404, assertThrows(BusinessException.class, () -> service.read("host", auth(7L))).getCode());
        Agent wrong = new Agent();
        wrong.setId("other");
        when(agents.findById("host")).thenReturn(Optional.of(wrong));
        assertEquals(409, assertThrows(BusinessException.class, () -> service.read("host", auth(7L))).getCode());
        verifyNoInteractions(provider);
    }

    @Test
    void defaultProviderIsExplicitlyUnavailable() {
        var unavailable = new UnavailableOfflineGeoIpProvider();
        assertFalse(unavailable.available());
        assertThrows(IllegalStateException.class, () -> unavailable.lookup("8.8.8.8"));
    }

    private Agent host(String reportedIp) {
        Agent host = new Agent();
        host.setId("host");
        host.setReportedIp(reportedIp);
        host.setIpSource("agent_report");
        when(identities.activeGeneration("host")).thenReturn(OptionalLong.of(1));
        when(agents.findById("host")).thenReturn(Optional.of(host));
        return host;
    }

    private static Authentication auth(Object principal) {
        return UsernamePasswordAuthenticationToken.authenticated(principal, null, List.of());
    }
}
