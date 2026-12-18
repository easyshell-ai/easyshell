package com.easyshell.server.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.security.AgentCredentialContext;
import com.easyshell.server.security.AgentCredentialGenerationValidator;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AgentCredentialGateTest {
    private final HostIdentityService identities = mock(HostIdentityService.class);
    private final AgentCredentialGenerationValidator credentials = mock(AgentCredentialGenerationValidator.class);
    private final SystemConfigService configs = mock(SystemConfigService.class);
    private final AgentCredentialGate gate = new AgentCredentialGate(identities, credentials, configs);

    private AgentCredentialContext bound(long generation, Instant expiry) {
        return new AgentCredentialContext("host", AgentCredentialContext.Kind.BOUND, generation, expiry);
    }

    @Test void boundChecksExactGenerationActiveAndExpiryWithoutLegacyFallback() {
        var credential = bound(3, Instant.now().plusSeconds(60));
        assertThrows(BusinessException.class, () -> gate.configSnapshot(credential));
        verify(identities, never()).lock(anyString());
        when(identities.lockExisting("host")).thenReturn(new HostIdentityService.Identity("host", 4, true));
        assertThrows(BusinessException.class, () -> gate.configSnapshot(credential));
        when(identities.lockExisting("host")).thenReturn(new HostIdentityService.Identity("host", 3, false));
        assertThrows(BusinessException.class, () -> gate.lockCurrent(credential));
        when(identities.lockExisting("host")).thenReturn(new HostIdentityService.Identity("host", 3, true));
        assertThrows(BusinessException.class, () -> gate.lockCurrent(bound(3, Instant.EPOCH)));
        assertThrows(BusinessException.class, () -> gate.lockCurrent(null));
        verifyNoInteractions(credentials, configs);
    }

    @Test void legacyHasNoTokenGenerationAndMustRecheckBindingUnderLock() {
        var legacy = new AgentCredentialContext("host", AgentCredentialContext.Kind.LEGACY, null, Instant.now().plusSeconds(60));
        when(identities.lockExisting("host")).thenReturn(new HostIdentityService.Identity("host", 8, true));
        assertThrows(BusinessException.class, () -> gate.lockCurrent(legacy));
        when(credentials.permitsLegacyLocked("host")).thenReturn(true);
        assertEquals(8, gate.lockCurrent(legacy).generation());
        assertNull(legacy.expectedGeneration());
        assertEquals(8L, new AgentCredentialContext("host", AgentCredentialContext.Kind.LEGACY, 8L,
                Instant.now().plusSeconds(60)).expectedGeneration());
        assertThrows(IllegalArgumentException.class, () -> new AgentCredentialContext("host",
                AgentCredentialContext.Kind.LEGACY, -1L, Instant.now()));
    }

    @Test void legacyTokenGenerationMustMatchTheLiveGeneration() {
        var legacy = new AgentCredentialContext("host", AgentCredentialContext.Kind.LEGACY, 3L,
                Instant.now().plusSeconds(60));
        when(identities.lockExisting("host")).thenReturn(new HostIdentityService.Identity("host", 3, true));
        when(credentials.permitsLegacyLocked("host")).thenReturn(true);
        assertEquals(3, gate.lockCurrent(legacy).generation());

        when(identities.lockExisting("host")).thenReturn(new HostIdentityService.Identity("host", 4, true));
        assertThrows(BusinessException.class, () -> gate.lockCurrent(legacy));
    }

    @Test void configIsCopiedAfterIdentityValidation() {
        var source = new HashMap<>(Map.of("interval", "10"));
        when(identities.lockExisting("host")).thenReturn(new HostIdentityService.Identity("host", 3, true));
        when(configs.getAgentConfig()).thenReturn(source);
        var snapshot = gate.configSnapshot(bound(3, Instant.now().plusSeconds(60)));
        source.put("interval", "20");
        assertEquals("10", snapshot.get("interval"));
        var order = inOrder(identities, configs);
        order.verify(identities).lockExisting("host");
        order.verify(configs).getAgentConfig();
    }
}
