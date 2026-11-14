package com.easyshell.server.ai.team.execution;

import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.team.entity.*;
import com.easyshell.server.ai.team.service.TeamDigests;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.security.LiteUserAccess;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import org.hibernate.SessionFactory;
import org.hibernate.cfg.Configuration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;

import java.time.LocalDateTime;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class TeamExecutionQueriesJpaTest {
    private SessionFactory factory;
    private EntityManager em;
    private TeamExecutionQueries queries;
    private final UsernamePasswordAuthenticationToken auth = new UsernamePasswordAuthenticationToken(2L, null, List.of());
    private final LocalDateTime now = LocalDateTime.now(java.time.ZoneOffset.UTC).minusMinutes(5);

    @BeforeEach void setup() {
        var config = new Configuration();
        for (var type : List.of(User.class, AiChatSession.class, AiTeamTopic.class, AiTeamWorkItem.class, AiTeamCall.class))
            config.addAnnotatedClass(type);
        config.setProperty("hibernate.connection.url", "jdbc:h2:mem:query_" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        config.setProperty("hibernate.connection.driver_class", "org.h2.Driver");
        config.setProperty("hibernate.hbm2ddl.auto", "create-drop");
        factory = config.buildSessionFactory();
        em = factory.createEntityManager();
        em.getTransaction().begin();
        var users = mock(UserRepository.class);
        var user = new User(); user.setId(2L); user.setStatus(1);
        when(users.findById(2L)).thenReturn(Optional.of(user));
        var digests = mock(TeamDigests.class);
        when(digests.request(eq("EXECUTION_CURSOR"), anyString(), anyString(), eq(1)))
                .thenAnswer(i -> "signature-" + i.getArgument(1) + "-" + i.getArgument(2));
        queries = new TeamExecutionQueries(em, new LiteUserAccess(users), digests, new ObjectMapper().findAndRegisterModules());
    }

    @AfterEach void close() {
        if (em != null) { if (em.getTransaction().isActive()) em.getTransaction().rollback(); em.close(); }
        if (factory != null) factory.close();
    }

    @Test void realJpqlDerivesRootUsageAcrossPagesAndPreservesHistoricalAccess() {
        session("s"); session("other");
        topic("t", "s"); topic("other-topic", "s"); topic("foreign-topic", "other");
        work("a-root", "s", "t", "a-root", null, 1);
        work("b-root", "s", "t", "b-root", null, 2);
        work("c-root", "s", "t", "c-root", null, 3);
        work("d-root", "s", "t", "d-root", null, 4);
        work("e-root", "s", "t", "e-root", null, 5);
        work("z-child", "s", "t", "b-root", "b-root", 6);
        // Deliberately inconsistent historical rows probe each join boundary independently.
        work("wrong-topic-child", "s", "other-topic", "d-root", "d-root", 7);
        work("wrong-session-child", "other", "foreign-topic", "e-root", "e-root", 8);
        call("root-call", "s", "t", "a-root", TeamTypes.UsageStatus.REPORTED, 101);
        call("child-call", "s", "t", "z-child", TeamTypes.UsageStatus.REPORTED, 101);
        call("unknown-call", "s", "t", "c-root", TeamTypes.UsageStatus.UNKNOWN, 101);
        call("wrong-topic-call", "s", "other-topic", "wrong-topic-child", TeamTypes.UsageStatus.REPORTED, 101);
        call("wrong-session-call", "other", "foreign-topic", "wrong-session-child", TeamTypes.UsageStatus.REPORTED, 101);
        call("mismatched-call-topic", "s", "other-topic", "d-root", TeamTypes.UsageStatus.REPORTED, 101);
        call("mismatched-call-session", "other", "t", "e-root", TeamTypes.UsageStatus.REPORTED, 101);
        em.flush(); em.clear();

        var first = queries.works("s", "t", 3, null, auth);
        assertTrue(first.hasMore());
        assertEquals(List.of("a-root", "b-root", "c-root"), first.items().stream().map(TeamExecutionViews.Work::id).toList());
        assertEquals(List.of(true, true, false), first.items().stream().map(TeamExecutionViews.Work::usageOverReservation).toList());
        var second = queries.works("s", "t", 3, first.nextCursor(), auth);
        assertFalse(second.hasMore());
        assertEquals(List.of("d-root", "e-root", "z-child"), second.items().stream().map(TeamExecutionViews.Work::id).toList());
        assertEquals(List.of(false, false, false), second.items().stream().map(TeamExecutionViews.Work::usageOverReservation).toList());
        for (var item : first.items()) assertEquals(item.usageOverReservation(), queries.work("s", item.id(), auth).usageOverReservation());
        for (var item : second.items()) assertEquals(item.usageOverReservation(), queries.work("s", item.id(), auth).usageOverReservation());
        assertFalse(queries.work("s", "z-child", auth).root());
        assertThrows(RuntimeException.class, () -> queries.work("other", "a-root", auth));
        assertThrows(RuntimeException.class, () -> queries.works("other", "t", 3, null, auth));
    }

    private void session(String id) {
        var s = new AiChatSession(); s.setId(id); s.setUserId(1L); s.setTitle(id); s.setArchivedAt(now); em.persist(s);
    }

    private void topic(String id, String session) {
        var t = new AiTeamTopic(); t.setId(id); t.setSessionId(session); t.setTitle(id); t.setCoordinatorParticipantId("retired");
        t.setState(TeamTypes.TopicState.OPEN); t.setCreatedAt(now); t.setUpdatedAt(now); em.persist(t);
    }

    private void work(String id, String session, String topic, String root, String parent, int seconds) {
        var w = new AiTeamWorkItem(); w.setId(id); w.setSessionId(session); w.setTopicId(topic);
        w.setRootWorkItemId(root); w.setParentWorkItemId(parent); w.setRecipientParticipantId("retired");
        w.setCoordinatorParticipantId("retired"); w.setExecutionOwnerId("retired"); w.setInitiatorUserId(1L);
        w.setState(TeamTypes.ExecutionState.QUEUED); w.setScopeSnapshotId("scope"); w.setScopeSchemaVersion(1);
        w.setScopeDigest("digest"); w.setScopeCapturedAt(now); w.setScopeSnapshotJson("{}"); w.setBudgetJson("{}");
        w.setMaxModelCalls(4L); w.setMaxTokens(1000L); w.setMaxCalls(4L); w.setDeadlineAt(now.plusDays(1));
        w.setCreatedAt(now.plusSeconds(seconds)); w.setUpdatedAt(now); em.persist(w);
    }

    private void call(String id, String session, String topic, String work, TeamTypes.UsageStatus usage, long settled) {
        var c = new AiTeamCall(); c.setId(id); c.setSessionId(session); c.setTopicId(topic); c.setWorkItemId(work);
        c.setRunId("historical-run"); c.setCallKind(TeamTypes.CallKind.MODEL); c.setStatus(TeamTypes.CallStatus.RUNNING);
        c.setScopeSnapshotId("scope"); c.setAdmissionFence(1L); c.setSpeakerParticipantId("retired");
        c.setSpeakerAgentIdentityId("retired"); c.setRequesterParticipantId("retired"); c.setRequestDigest("digest");
        c.setReservationId(id); c.setReservedModelCalls(1L); c.setReservedTokens(100L);
        c.setSettlementState(TeamTypes.SettlementState.RESERVED); c.setUsageStatus(usage); c.setSettledTokens(settled);
        c.setCreatedAt(now); em.persist(c);
    }
}
