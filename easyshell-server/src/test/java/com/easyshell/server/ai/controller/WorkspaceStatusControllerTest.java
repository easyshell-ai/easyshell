package com.easyshell.server.ai.controller;

import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.service.WorkspaceStatusService;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.security.LiteUserAccess;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class WorkspaceStatusControllerTest {
    @Test void exposesReadOnlySnapshotWithoutCaching() {
        var service = mock(WorkspaceStatusService.class);
        var auth = new UsernamePasswordAuthenticationToken(8L, null, List.of());
        var snapshot = new WorkspaceStatusService.Snapshot("now", List.of());
        when(service.snapshot(auth)).thenReturn(snapshot);
        var response = new WorkspaceStatusController(service).snapshot(auth);
        assertEquals(200, response.getStatusCode().value());
        assertEquals("no-store", response.getHeaders().getCacheControl());
        assertNotNull(response.getBody());
        verify(service).snapshot(auth);
        verifyNoMoreInteractions(service);
    }

    @Test void controllerCannotBypassActiveUserGateForAnonymousDisabledOrAgentIdentity() {
        var accounts = mock(UserRepository.class);
        var sessions = mock(AiChatSessionRepository.class);
        var jdbc = mock(JdbcTemplate.class);
        var turns = mock(com.easyshell.server.ai.service.ChatTurnService.class);
        var controller = new WorkspaceStatusController(new WorkspaceStatusService(new LiteUserAccess(accounts), sessions, jdbc, turns));
        when(accounts.findById(8L)).thenReturn(Optional.empty());
        assertThrows(BusinessException.class, () -> controller.snapshot(null));
        assertThrows(BusinessException.class, () -> controller.snapshot(
                new UsernamePasswordAuthenticationToken(8L, null, List.of())));
        assertThrows(BusinessException.class, () -> controller.snapshot(
                new UsernamePasswordAuthenticationToken("agent", null, List.of())));
        verifyNoInteractions(sessions, jdbc);
    }
}
