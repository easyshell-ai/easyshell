package com.easyshell.server.ai.team.runtime;

import com.easyshell.server.ai.team.entity.TeamTypes.RuntimeMode;
import com.easyshell.server.ai.team.model.*;
import com.easyshell.server.ai.team.service.ModelTeamRegistrationProvider.RosterRole;
import org.junit.jupiter.api.Test;
import java.time.Duration;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RuntimeTeamRosterProviderTest {
    @Test void consultationDefaultsOffAndDoesNotFallBack() {
        var catalog = mock(RuntimeTrustedCatalog.class);
        var provider = new RuntimeTeamRosterProvider(() -> true, new ConsultationRuntimePolicy(() -> true), catalog);
        assertThrows(RuntimeException.class, () -> provider.requireRoster(RuntimeMode.CONSULTATION_V1));
        verifyNoInteractions(catalog);
        assertFalse(new ConsultationRuntimePolicy(() -> false, true).enabled());
    }
    @Test void explicitNewConsultationRosterHasExactlyThreeVersionedIdentitiesAndFailsWithoutCounter() {
        var catalog = mock(RuntimeTrustedCatalog.class);
        var c = new FixedModelConfiguration("openai", "gpt-4o", "https://example.test", "/v1/chat/completions",
                0.2, 0.9, Duration.ofSeconds(1), Duration.ofSeconds(10), Duration.ofSeconds(20), 1, 1000,
                new CredentialReference("fixture", "v1"), "0".repeat(64));
        var config = new FixedModelConfiguration(c.provider(), c.model(), c.baseUrl(), c.chatCompletionsPath(), c.temperature(), c.topP(),
                c.connectTimeout(), c.readTimeout(), c.overallTimeout(), 1, 1000, c.credential(), FixedModelConfigurationDigest.compute(c));
        when(catalog.template(anyString())).thenAnswer(i -> Optional.of(new RuntimeTrustedCatalog.Template(i.getArgument(0), "v1", "safe role")));
        when(catalog.configuration(anyString())).thenReturn(Optional.of(config));
        when(catalog.counter(any())).thenReturn(Optional.of(mock(RuntimeTrustedCatalog.TokenCounter.class)));
        when(catalog.credentialAvailable(any())).thenReturn(true);
        var provider = new RuntimeTeamRosterProvider(() -> true, new ConsultationRuntimePolicy(() -> true, true), catalog);
        var roster = provider.requireRoster(RuntimeMode.CONSULTATION_V1);
        assertEquals(RuntimeMode.CONSULTATION_V1, roster.mode());
        assertEquals(List.of(RosterRole.COORDINATOR, RosterRole.OPERATIONS, RosterRole.SECURITY),
                roster.participants().stream().map(p -> p.role()).toList());
        assertEquals(List.of(ProfessionalRegistration.IDENTITY_ID, ProfessionalRegistration.operations().identityId(),
                ProfessionalRegistration.security().identityId()), roster.participants().stream().map(p -> p.registration().identityId()).toList());
        assertEquals(1, provider.requireRoster(RuntimeMode.ROOT_ONLY).participants().size());
        when(catalog.counter(any())).thenReturn(Optional.empty());
        assertThrows(RuntimeException.class, () -> provider.requireRoster(RuntimeMode.CONSULTATION_V1));
    }
}
