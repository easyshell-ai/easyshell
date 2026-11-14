package com.easyshell.server.ai.team.service;

import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.team.dto.TeamRequests;
import com.easyshell.server.ai.team.entity.AiTeamReceptionOperation;
import com.easyshell.server.ai.team.entity.TeamTypes.*;
import com.easyshell.server.ai.team.repository.AiTeamReceptionOperationRepository;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.security.LiteUserAccess;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TeamServiceTest {
    private final EntityManager em = mock(EntityManager.class);
    private final LiteUserAccess users = mock(LiteUserAccess.class);
    private final AiTeamReceptionOperationRepository receptions = mock(AiTeamReceptionOperationRepository.class);
    private final Authentication auth = mock(Authentication.class);
    private final User user = new User();

    private TeamService service(boolean enabled) {
        user.setId(2L); user.setUsername("actual-account"); when(users.requireActive(auth)).thenReturn(user);
        var json = new ObjectMapper(); var digests = new TeamDigests(json, "", 1);
        var sessions = mock(AiChatSessionRepository.class);
        when(sessions.findByIdForUpdate("s")).thenReturn(Optional.of(new com.easyshell.server.ai.model.entity.AiChatSession()));
        var manager = mock(PlatformTransactionManager.class);
        when(manager.getTransaction(any())).thenAnswer(invocation -> new SimpleTransactionStatus());
        @SuppressWarnings("unchecked")
        jakarta.persistence.TypedQuery<AiTeamReceptionOperation> query = mock(jakarta.persistence.TypedQuery.class);
        when(em.createQuery(anyString(), eq(AiTeamReceptionOperation.class))).thenReturn(query);
        when(query.setParameter(anyString(), any())).thenReturn(query);
        when(query.getResultList()).thenReturn(java.util.List.of());
        return new TeamService(em, users, new TeamFeaturePolicy(enabled), digests, new SensitiveDataFilter(), json,
                receptions, sessions, new TeamCursor(json, digests), manager, mock(TeamTranscriptAppender.class),
                new org.springframework.beans.factory.support.DefaultListableBeanFactory().getBeanProvider(ModelExecutionPolicy.class),
                new org.springframework.beans.factory.support.DefaultListableBeanFactory().getBeanProvider(TeamMessageAcceptedHook.class),
                new org.springframework.beans.factory.support.DefaultListableBeanFactory().getBeanProvider(ModelTeamRegistrationProvider.class),
                new org.springframework.beans.factory.support.DefaultListableBeanFactory().getBeanProvider(ModelTeamQualificationProvider.class));
    }

    @Test void creationOffAndBoundStorageRefuseBeforeAnyPersistence() {
        var request = new TeamRequests.CreateSession(); request.setTitle("team");
        // This fixture has no lookup key: creation remains fail-closed before any persistence.
        assertThrows(TeamFailure.class, () -> service(false).create(request, "key", auth));
        request.setResourceAgentId("resource");
        assertEquals("MESSAGE_STORE_UNAVAILABLE", assertThrows(TeamFailure.class, () -> service(true).create(request, "key", auth)).getMessage());
        verify(em, never()).persist(any());
    }

    @Test void conversionCannotBeEnabledByOpeningStorageFeature() {
        assertEquals("CONVERSION_UNAVAILABLE", assertThrows(TeamFailure.class, () -> service(true).convert("old", auth)).getMessage());
        verifyNoInteractions(em, receptions);
    }

    @Test void knownReceptionIdIsReadableAcrossUsersWithoutCreatorAcl() {
        var r = new AiTeamReceptionOperation(); r.setId("r"); r.setSessionId("s"); r.setRequesterUserId(1L);
        r.setOperationType(OperationType.SEND_MESSAGE); r.setStatus(ReceptionStatus.ACCEPTED);
        var now = LocalDateTime.now(ZoneOffset.UTC); r.setCreatedAt(now); r.setUpdatedAt(now); r.setIdempotencyExpiresAt(now.plusHours(1));
        when(receptions.findBySessionIdAndId("s", "r")).thenReturn(Optional.of(r));
        when(receptions.findBySessionIdAndIdForUpdate("s", "r")).thenReturn(Optional.of(r));
        r.setApplyDeadlineAt(now.plusMinutes(1));
        assertEquals("1", service(false).reception("s", "r", auth).requesterUserId());
        verifyNoInteractions(em);
    }
}
