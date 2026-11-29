package com.easyshell.server.ai.service;

import com.easyshell.server.ai.risk.CommandRiskEngine;
import com.easyshell.server.model.dto.DispatchProvenance;
import com.easyshell.server.model.dto.DispatchSource;
import com.easyshell.server.model.entity.Task;
import com.easyshell.server.repository.TaskRepository;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.DispatchProvenanceCodec;
import com.easyshell.server.service.TaskService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class AiExecutionServiceSessionApprovalTest {
    private final TaskRepository tasks = mock(TaskRepository.class);
    private final AiExecutionService service = new AiExecutionService(
            mock(CommandRiskEngine.class), mock(TaskService.class), tasks,
            mock(AuditLogService.class), new ObjectMapper());

    private Task task(String id, String sessionId, boolean malformed) {
        var task = new Task();
        task.setId(id);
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
        when(tasks.findByApprovalStatusInOrderByCreatedAtDesc(List.of("pending", "expired"))).thenReturn(List.of(
                task("one", "chat_1", false), task("other", "chat_2", false), task("broken", "chat_1", true)));
        var result = service.getPendingApprovalsForSession("chat_1");
        assertThat(result).extracting(com.easyshell.server.ai.model.vo.PendingApprovalVO::id).containsExactly("one");
        assertThat(result.get(0).sessionId()).isEqualTo("chat_1");
        assertThat(result.get(0).riskLevel()).isEqualTo("MEDIUM");
        assertThat(service.getPendingApprovalsForSession("missing")).isEmpty();
        assertThat(service.getPendingApprovalsForSession(null)).isEmpty();
    }

    @Test void treeApprovalsMatchEverySessionInTheScope() {
        when(tasks.findByApprovalStatusInOrderByCreatedAtDesc(List.of("pending", "expired"))).thenReturn(List.of(
                task("root", "chat_1", false), task("child", "child_1", false), task("other", "chat_2", false)));

        var result = service.getPendingApprovalsForSessions(List.of("chat_1", "child_1"));

        assertThat(result).extracting(com.easyshell.server.ai.model.vo.PendingApprovalVO::id)
                .containsExactly("root", "child");
        assertThat(result).extracting(com.easyshell.server.ai.model.vo.PendingApprovalVO::sessionId)
                .containsExactly("chat_1", "child_1");
        assertThat(service.getPendingApprovalsForSessions(List.of())).isEmpty();
    }
}
