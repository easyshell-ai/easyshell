package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.vo.AiChatSessionVO.OpsSession;
import com.easyshell.server.ai.resource.ResourceScope;
import com.easyshell.server.ai.resource.ResourceType;
import com.easyshell.server.ai.risk.CommandRiskEngine;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.DispatchProvenance;
import com.easyshell.server.model.dto.DispatchSource;
import com.easyshell.server.model.entity.DispatchConfirmation;
import com.easyshell.server.model.entity.Task;
import com.easyshell.server.repository.TaskRepository;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.DispatchProvenanceCodec;
import com.easyshell.server.service.TaskService;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class AiExecutionServiceSessionApprovalTest {
    private final SessionApprovalQuery query = mock(SessionApprovalQuery.class);
    private final TaskService taskService = mock(TaskService.class);
    private final AiExecutionService service = new AiExecutionService(
            mock(CommandRiskEngine.class), taskService, mock(TaskRepository.class),
            mock(AuditLogService.class), query);

    private Task task(String id, String sessionId, boolean malformed) {
        var task = new Task();
        task.setId(id);
        task.setCreatedBy(1L);
        task.setName("Pending " + id);
        task.setRiskLevel("MEDIUM");
        task.setApprovalStatus("pending");
        task.setCreatedAt(LocalDateTime.parse("2026-11-17T10:00:00"));
        if (malformed) {
            task.setProvenanceJson("{broken");
        } else {
            var source = DispatchSource.chatSession(sessionId, "127.0.0.1");
            task.setProvenanceJson(new DispatchProvenanceCodec().encode(new DispatchProvenance(
                    1, DispatchProvenance.Mode.GLOBAL, 1L, source, sessionId,
                    null, null, null, null, 0, 0, null)));
        }
        return task;
    }

    @Test void sessionApprovalsUseFrozenProvenanceAndNeverLeakCommands() {
        var wrongActor = task("changed", "chat_1", false);
        wrongActor.setCreatedBy(2L);
        when(query.candidates(anySet(), any())).thenReturn(List.of(wrongActor,
                task("one", "chat_1", false), task("other", "chat_2", false), task("broken", "chat_1", true)));
        var result = service.getPendingApprovalsForSession("chat_1", 1L);
        assertThat(result).extracting(com.easyshell.server.ai.model.vo.PendingApprovalVO::id).containsExactly("one");
        assertThat(result.get(0).sessionId()).isEqualTo("chat_1");
        assertThat(result.get(0).riskLevel()).isEqualTo("MEDIUM");
        assertThat(service.getPendingApprovalsForSession("chat_1", 2L)).isEmpty();
        assertThat(service.getPendingApprovalsForSession("missing", 1L)).isEmpty();
        assertThat(service.getPendingApprovalsForSession(null, 1L)).isEmpty();
    }

    @Test void treeApprovalsMatchEverySessionInTheScope() {
        when(query.candidates(anySet(), any())).thenReturn(List.of(
                task("root", "chat_1", false), task("child", "child_1", false), task("other", "chat_2", false)));

        var result = service.getPendingApprovalsForSessions(List.of("chat_1", "child_1"), 1L);

        assertThat(result).extracting(com.easyshell.server.ai.model.vo.PendingApprovalVO::id)
                .containsExactly("root", "child");
        assertThat(result).extracting(com.easyshell.server.ai.model.vo.PendingApprovalVO::sessionId)
                .containsExactly("chat_1", "child_1");
        assertThat(service.getPendingApprovalsForSessions(List.of(), 1L)).isEmpty();
        verify(taskService).confirmationSummaries(List.of("root", "child"));
        verifyNoMoreInteractions(taskService);
    }

    @Test void incidentShellIsNotOrdinaryEvenWhenTheConfirmationSourceIsAiAuto() {
        var proof = new ResourceScope("ra", ResourceType.HOST, "host", 7, 1L, "ip",
                List.of(new ResourceScope.HostTarget("host", 7)));
        var incident = new DispatchProvenance(3, DispatchProvenance.Mode.HOST_SELECTION, 1L,
                DispatchSource.chatSession("opaque", "ip"), "opaque", null, null, null, null, 0, 0,
                null, List.of(proof), new DispatchProvenance.Incident(8, 2, 13, "first-run"));
        var shell = task("shell", "opaque", false);
        shell.setProvenanceJson(new DispatchProvenanceCodec().encode(incident));
        shell.setSource("ai_auto");
        var ordinary = task("ordinary", "ops_incident_1", false);
        ordinary.setSource("ai_auto");
        var repair = task("repair", "legacy", false);
        repair.setSource("ai_ops");
        when(query.candidates(anySet(), any())).thenReturn(List.of(shell, ordinary, repair));
        var views = service.getPendingApprovalsForSessions(List.of("ops_incident_1", "opaque", "legacy"), 1L);
        assertThat(views).extracting(view -> view.opsSession()).containsExactly(OpsSession.INCIDENT, null, OpsSession.INCIDENT);
        assertThat(views.get(0).source()).isEqualTo("ai_auto");
        assertThat(views.get(0).eligible()).isFalse();

        var confirmation = new DispatchConfirmation();
        confirmation.setSource("ai_auto");
        confirmation.setPendingTaskId("shell");
        confirmation.setSubmittedBy(1L);
        var waits = mock(AiChatContinuationService.class);
        var policies = new ScopedApprovalPolicies(mock(org.springframework.jdbc.core.JdbcTemplate.class), mock(AuditLogService.class));
        for (String mode : List.of("FRONTEND", "BACKEND")) {
            assertThatThrownBy(() -> policies.requireDecision(confirmation, incident, incident.allowedTargets(),
                    waits, mode, "opaque", 1)).isInstanceOfSatisfying(BusinessException.class,
                    failure -> assertThat(failure.getCode()).isEqualTo(409));
        }
        verifyNoInteractions(waits);
    }

    @Test void teamWorkIdCannotRedirectAnApprovalIntoAnUnrelatedChat() {
        var work = task("task", "real-chat", false);
        work.setProvenanceJson(new DispatchProvenanceCodec().encode(new DispatchProvenance(
                1, DispatchProvenance.Mode.GLOBAL, 1L, DispatchSource.teamWork("other-chat", "call", "ip"),
                "real-chat", "root", null, "snapshot", "a".repeat(64), 0, 0, null)));
        when(query.candidates(anySet(), any())).thenReturn(List.of(work));
        assertThat(service.getPendingApprovalsForSession("other-chat", 1L)).isEmpty();
        assertThat(service.getPendingApprovalsForSession("real-chat", 1L)).singleElement()
                .satisfies(view -> assertThat(view.sessionId()).isEqualTo("real-chat"));
    }
}
