package com.easyshell.server.ai.team.runtime;

import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.resource.*;
import com.easyshell.server.ai.team.execution.ResourceScopeVerifier;
import com.easyshell.server.ai.team.runtime.facts.*;
import com.easyshell.server.ai.team.service.TeamAdmissionContext;
import com.easyshell.server.security.LiteUserAccess;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.time.*;
import java.util.List;
import static com.easyshell.server.ai.team.entity.TeamTypes.RuntimeMode;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class BoundReadFactsPolicyTest {
    @Test void readOnlyHintNeverAcquiresResourceAuthority() {
        var resources = mock(BoundFactsPorts.Resources.class);
        var verifier = mock(ResourceScopeVerifier.class);
        var bound = bound(resources, verifier);
        TransactionSynchronizationManager.setActualTransactionActive(true);
        TransactionSynchronizationManager.setCurrentTransactionReadOnly(true);
        try {
            bound.requireReadOnlyHint(session());
            assertThrows(RuntimeException.class, () -> bound.verifyDocument(new com.easyshell.server.ai.team.entity.AiTeamWorkItem()));
            verifyNoInteractions(resources, verifier);
        } finally { TransactionSynchronizationManager.clear(); }
    }
    @Test void admissionChecksActualActorAndIpBeforeResourceValidation() {
        var resources = mock(BoundFactsPorts.Resources.class);
        var verifier = mock(ResourceScopeVerifier.class);
        var policy = new TeamRuntimePolicy(TeamRuntimePolicy.Options.disabled(), mock(EntityManager.class),
                mock(LiteUserAccess.class), mock(RuntimeTrustedCatalog.class), Clock.systemUTC(), bound(resources, verifier));
        var scope = new ResourceScope("binding", ResourceType.CLUSTER, "1", 0, 7L, "192.0.2.7", List.of(), 1);
        var context = new TeamAdmissionContext.Bound(scope);
        assertThrows(RuntimeException.class, () -> policy.requireAdmissionContext(session(), 8, "192.0.2.7", context));
        assertThrows(RuntimeException.class, () -> policy.requireAdmissionContext(session(), 7, "192.0.2.8", context));
        assertThrows(RuntimeException.class, () -> policy.requireAdmissionContext(session(), 7, "192.0.2.7", new TeamAdmissionContext.Global()));
        verifyNoInteractions(resources, verifier);
        policy.requireAdmissionContext(session(), 7, "192.0.2.7", context);
        verify(resources).requireExactReadScopeInCurrentTransaction(scope);
        verifyNoMoreInteractions(resources);
    }
    private static BoundReadFactsPolicy bound(BoundFactsPorts.Resources resources, ResourceScopeVerifier verifier) {
        return new BoundReadFactsPolicy(true, new ConsultationRuntimePolicy(() -> true, true), resources, verifier,
                new RuntimeBoundModelScopeCodec(new ObjectMapper()));
    }
    private static AiChatSession session() {
        var session = new AiChatSession(); session.setId("s"); session.setResourceAgentId("binding");
        session.setRuntimeMode(RuntimeMode.CONSULTATION_V1); session.setTeamEnabledAt(LocalDateTime.now());
        return session;
    }
}
