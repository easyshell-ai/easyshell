package com.easyshell.server.ai.team.runtime;

import com.easyshell.server.ai.team.execution.TeamExecutionTypes.BudgetLimits;
import org.junit.jupiter.api.Test;
import java.time.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ConsultationAwareAdmissionTest {
    @Test void singleDelegatesAndConsultationUsesExactlyFourCallsUnderSameRootEnvelope() {
        var model = mock(TeamRuntimePolicy.class);
        Clock clock = Clock.fixed(Instant.parse("2026-11-14T10:00:00Z"), ZoneOffset.UTC);
        when(model.options()).thenReturn(new TeamRuntimePolicy.Options(true, true, 10_000, 8000, 1000, Duration.ofSeconds(30)));
        var single = new BudgetLimits(1, 20_000, clock.instant().plusSeconds(60));
        when(model.clamp(single)).thenReturn(single);
        var admission = new ConsultationAwareAdmission(model, new ConsultationRuntimePolicy(() -> true, true), clock);
        assertSame(single, admission.clamp(single));
        var result = admission.clamp(new BudgetLimits(4, 20_000, clock.instant().plusSeconds(60)));
        assertEquals(4, result.maxModelCalls()); assertEquals(10_000, result.maxTokens());
        assertEquals(clock.instant().plusSeconds(30), result.deadlineAt());
        assertThrows(RuntimeException.class, () -> admission.clamp(new BudgetLimits(3, 20_000, clock.instant().plusSeconds(60))));
        assertThrows(RuntimeException.class, () -> new ConsultationAwareAdmission(model,
                new ConsultationRuntimePolicy(() -> true), clock).clamp(new BudgetLimits(4, 1000, clock.instant().plusSeconds(10))));
    }
}
