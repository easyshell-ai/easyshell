package com.easyshell.server.ai.team.runtime;

import com.easyshell.server.ai.team.entity.AiTeamWorkItem;
import com.easyshell.server.ai.team.execution.TeamExecutionTypes.*;
import com.easyshell.server.security.LiteUserAccess;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.*;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.time.*;
import static com.easyshell.server.ai.team.entity.TeamTypes.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PhaseAwareRuntimeInputsTest {
    @AfterEach void clear() { TransactionSynchronizationManager.clear(); }
    @Test void phaseComesFromPersistedStageAndNeverGuessesWaitingPhase() {
        var w = new AiTeamWorkItem();
        assertEquals(ModelPhase.SINGLE, PhaseAwareRuntimeInputs.phase(w));
        w.setExecutionPlan(ExecutionPlan.ONE_ROUND_TWO_EXPERTS); w.setCollaborationStage(CollaborationStage.PLANNING);
        assertEquals(ModelPhase.PLANNING, PhaseAwareRuntimeInputs.phase(w));
        w.setCollaborationStage(CollaborationStage.CONSULTING);
        assertThrows(RuntimeException.class, () -> PhaseAwareRuntimeInputs.phase(w));
        w.setCollaborationStage(CollaborationStage.SUMMARIZING);
        assertEquals(ModelPhase.SUMMARY, PhaseAwareRuntimeInputs.phase(w));
        w.setParentWorkItemId("root"); w.setDepth(1);
        assertEquals(ModelPhase.EXPERT, PhaseAwareRuntimeInputs.phase(w));
        w.setDepth(2); assertThrows(RuntimeException.class, () -> PhaseAwareRuntimeInputs.phase(w));
    }
    @Test void singlePrepareDelegatesWithoutConsultationCatalogueOrPhaseStore() {
        TransactionSynchronizationManager.setActualTransactionActive(true);
        var em = mock(EntityManager.class); var single = mock(TeamRuntimeInputs.class);
        var phases = mock(ConsultationRuntimeInputs.class); var store = mock(ConsultationInputStore.class);
        var policy = mock(ConsultationRuntimePolicy.class); var manager = mock(PlatformTransactionManager.class);
        when(manager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        Clock clock = Clock.fixed(Instant.parse("2026-11-14T10:00:00Z"), ZoneOffset.UTC);
        var work = new AiTeamWorkItem(); work.setId("work"); work.setSessionId("session"); work.setTopicId("topic");
        work.setDeadlineAt(LocalDateTime.ofInstant(clock.instant().plusSeconds(60), ZoneOffset.UTC));
        when(em.find(AiTeamWorkItem.class, "work")).thenReturn(work);
        var lease = new Lease(new RunRef(new WorkRef("session", "topic", "work"), "run"), "worker", 1, 0, clock.instant().plusSeconds(30));
        var expected = new com.easyshell.server.ai.team.worker.TrustedRequestResolver.Prepared("config", "input", "digest", 1200, 1000);
        when(single.prepare(lease)).thenReturn(expected);
        var resolver = new PhaseAwareRuntimeInputs(em, single, phases, store, policy, mock(LiteUserAccess.class),
                new ObjectMapper(), clock, manager);
        assertEquals(expected, resolver.prepare(lease)); verifyNoInteractions(phases, store, policy);
    }
}
