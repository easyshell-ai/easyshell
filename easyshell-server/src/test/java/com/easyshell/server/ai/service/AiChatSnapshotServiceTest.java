package com.easyshell.server.ai.service;

import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.model.vo.AiChatSessionVO.OpsSession;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.data.domain.PageRequest;

import java.util.Set;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

class AiChatSnapshotServiceTest {
    @Test
    void sessionOnlySnapshotReusesOneScopeWithoutReadingPersonalWork() {
        var sessions = mock(AiChatSessionRepository.class);
        var questions = mock(AiChatQuestionService.class);
        var work = mock(ChatWorkStateService.class);
        var executions = mock(AiExecutionService.class);
        var business = mock(ChatBusinessProjection.class);
        when(business.read("root")).thenReturn(new ChatBusinessProjection.View(OpsSession.INCIDENT, false));
        when(business.read("child")).thenReturn(new ChatBusinessProjection.View(null, true));
        var scope = Set.of("root", "child");
        when(sessions.findActiveChildIds(7L, List.of("root"), Set.of("root"), PageRequest.of(0, 1000)))
                .thenReturn(List.of("child"));
        when(questions.snapshot(new AiChatReadScope("root", 7L, scope)))
                .thenReturn(new AiChatQuestionService.QuestionLists(List.of(), List.of()));
        var service = new AiChatSnapshotService(sessions, questions, work, executions, business);

        var snapshot = service.snapshot("root", 7L, false);
        assertThat(snapshot.workStates()).isNull();
        assertThat(snapshot.opsSession()).isEqualTo(OpsSession.INCIDENT);
        assertThat(snapshot.securityInvestigation()).isFalse();
        verify(sessions, times(2)).findActiveChildIds(eq(7L), anyList(), anySet(), any());
        verify(executions).getPendingApprovalsForSessions(scope, 7L);
        verify(business).read("root");
        verifyNoInteractions(work);
    }

    @Test
    void includesOnlyLiveDescendantsOfTheRequestedSession() {
        var sessions = mock(AiChatSessionRepository.class);
        var executions = mock(AiExecutionService.class);
        when(sessions.findActiveChildIds(7L, List.of("investigation"), Set.of("investigation"),
                PageRequest.of(0, 1000))).thenReturn(List.of("child"));
        when(sessions.findActiveChildIds(7L, List.of("child"), Set.of("investigation", "child"),
                PageRequest.of(0, 999))).thenReturn(List.of("grandchild"));
        var service = new AiChatSnapshotService(sessions, mock(AiChatQuestionService.class),
                mock(ChatWorkStateService.class), executions, mock(ChatBusinessProjection.class));

        service.pendingApprovals("investigation", 7L);

        verify(executions).getPendingApprovalsForSessions(Set.of("investigation", "child", "grandchild"), 7L);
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
                mock(ChatWorkStateService.class), executions, mock(ChatBusinessProjection.class));

        assertThatThrownBy(() -> service.pendingApprovals("root", 7L))
                .hasMessage("CHAT_SNAPSHOT_SCOPE_TOO_LARGE");
        verifyNoInteractions(executions);
    }

    @ParameterizedTest
    @CsvSource({"normal-chat,false", "manual-investigation,true", "scan_5_7,true"})
    void classifiesSessionsFromPersistedInvestigationLinks(String sessionId, boolean investigation) {
        var business = mock(ChatBusinessProjection.class);
        var questions = mock(AiChatQuestionService.class);
        var work = mock(ChatWorkStateService.class);
        var service = new AiChatSnapshotService(mock(AiChatSessionRepository.class), questions, work,
                mock(AiExecutionService.class), business);
        when(questions.snapshot(any())).thenReturn(new AiChatQuestionService.QuestionLists(List.of(), List.of()));
        when(business.read(sessionId)).thenReturn(new ChatBusinessProjection.View(null, investigation));

        assertThat(service.snapshot(sessionId, 7L).securityInvestigation()).isEqualTo(investigation);
        verify(work).list(7L);
    }
}
