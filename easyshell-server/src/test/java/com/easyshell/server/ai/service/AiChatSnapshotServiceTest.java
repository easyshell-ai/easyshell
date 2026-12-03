package com.easyshell.server.ai.service;

import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.data.domain.PageRequest;

import java.util.Set;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

class AiChatSnapshotServiceTest {
    @Test
    void includesOnlyLiveDescendantsOfTheRequestedSession() {
        var sessions = mock(AiChatSessionRepository.class);
        var executions = mock(AiExecutionService.class);
        when(sessions.findActiveChildIds(7L, List.of("investigation"), Set.of("investigation"),
                PageRequest.of(0, 1000))).thenReturn(List.of("child"));
        when(sessions.findActiveChildIds(7L, List.of("child"), Set.of("investigation", "child"),
                PageRequest.of(0, 999))).thenReturn(List.of("grandchild"));
        var service = new AiChatSnapshotService(sessions, mock(AiChatQuestionService.class),
                mock(ChatWorkStateService.class), executions, mock(HostSecurityScanRepository.class));

        service.pendingApprovals("investigation", 7L);

        verify(executions).getPendingApprovalsForSessions(Set.of("investigation", "child", "grandchild"));
    }

    @Test
    void oversizedSessionTreeNeverReachesApprovalLookup() {
        var sessions = mock(AiChatSessionRepository.class);
        var executions = mock(AiExecutionService.class);
        var children = java.util.stream.IntStream.range(0, AiChatSnapshotService.MAX_SCOPE_SESSIONS)
                .mapToObj(index -> "child-" + index).toList();
        when(sessions.findActiveChildIds(7L, List.of("root"), Set.of("root"),
                PageRequest.of(0, AiChatSnapshotService.MAX_SCOPE_SESSIONS))).thenReturn(children);
        var service = new AiChatSnapshotService(sessions, mock(AiChatQuestionService.class),
                mock(ChatWorkStateService.class), executions, mock(HostSecurityScanRepository.class));

        assertThatThrownBy(() -> service.pendingApprovals("root", 7L))
                .hasMessage("CHAT_SNAPSHOT_SCOPE_TOO_LARGE");
        verifyNoInteractions(executions);
    }

    @ParameterizedTest
    @CsvSource({"normal-chat,false", "manual-investigation,true", "scan_5_7,true"})
    void classifiesSessionsFromPersistedInvestigationLinks(String sessionId, boolean investigation) {
        var scans = mock(HostSecurityScanRepository.class);
        var service = new AiChatSnapshotService(mock(AiChatSessionRepository.class),
                mock(AiChatQuestionService.class), mock(ChatWorkStateService.class),
                mock(AiExecutionService.class), scans);
        when(scans.existsByAiSessionIdIn(Set.of(sessionId))).thenReturn(investigation);

        assertThat(service.snapshot(sessionId, 7L).securityInvestigation()).isEqualTo(investigation);
    }
}
