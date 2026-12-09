package com.easyshell.server.ai.tool.scope;

import com.easyshell.server.ai.resource.ResourceScope;
import com.easyshell.server.ai.resource.ResourceType;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.DispatchProvenance;
import com.easyshell.server.model.dto.DispatchSource;
import com.easyshell.server.model.entity.Task;
import com.easyshell.server.repository.TaskRepository;
import com.easyshell.server.service.DispatchProvenanceCodec;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class SoftwareInventoryEvidenceTest {
    private final TaskRepository tasks = mock(TaskRepository.class);
    private final DispatchProvenanceCodec provenance = new DispatchProvenanceCodec();
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final SoftwareInventoryEvidence evidence = new SoftwareInventoryEvidence(tasks, provenance, jdbc);
    private final ResourceScope.HostTarget target = new ResourceScope.HostTarget("host-1", 7);
    private final ResourceScope proof = new ResourceScope("resource-1", ResourceType.HOST, "host-1",
            7, 1L, "192.0.2.1", List.of(target));
    private final AiToolContext context = new AiToolContext(1L, "192.0.2.1", "chat-1",
            new AiToolContext.Hosts(new HostSelection(List.of(proof))));

    private void prepareTask(String session) {
        var task = new Task();
        task.setId("task-1");
        task.setTotalCount(1);
        task.setCreatedBy(1L);
        task.setProvenanceJson(provenance.encode(dispatchProof(session)));
        when(tasks.findById("task-1")).thenReturn(Optional.of(task));
    }

    @Test
    void acceptsOnlyAnAcceptedReceiptForTheExactChatAndHost() {
        prepareTask("chat-1");
        when(jdbc.queryForList(anyString(), eq(String.class), eq("task-1"), eq("host-1"), eq(7L)))
                .thenReturn(List.of("job-1")).thenReturn(List.of());

        evidence.requireSuccessfulReceipt(context, target, "task-1");
        assertThatThrownBy(() -> evidence.requireSuccessfulReceipt(context, target, "task-1"))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    void rejectsAReceiptFromAnotherChatBeforeLookingAtTheJob() {
        prepareTask("chat-2");
        assertThatThrownBy(() -> evidence.requireSuccessfulReceipt(context, target, "task-1"))
                .isInstanceOf(BusinessException.class);
        verifyNoInteractions(jdbc);
    }

    private DispatchProvenance dispatchProof(String session) {
        return new DispatchProvenance(2, DispatchProvenance.Mode.HOST_SELECTION, 1L,
                DispatchSource.chatSession(session, "192.0.2.1"), session,
                null, null, null, null, 0, 0, null, List.of(proof));
    }
}
