package com.easyshell.server.ai.context;

import com.easyshell.server.ai.model.dto.AiChatRequest;
import com.easyshell.server.ai.model.entity.AiChatMessage;
import com.easyshell.server.ai.repository.AiChatMessageRepository;
import com.easyshell.server.ai.security.AiLegacySessionWriter;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ChatExecutionModeWriterTest {
    @Test void httpModeIsIndependentOfAgentAndDefaultsToBuild() throws Exception {
        var json = new ObjectMapper();
        assertThat(json.readValue("{}", AiChatRequest.class).getExecutionMode()).isEqualTo(ChatExecutionMode.BUILD);
        var request = json.readValue("{\"executionMode\":\"PLAN\",\"agentKey\":\"operations\",\"planConfirmed\":true}", AiChatRequest.class);
        assertThat(request.getExecutionMode()).isEqualTo(ChatExecutionMode.PLAN);
        assertThat(request.getAgentKey()).isEqualTo("operations");
        assertThatThrownBy(() -> json.readValue("{\"executionMode\":\"execute\"}", AiChatRequest.class)).isInstanceOf(Exception.class);
        assertThat(new AiToolContext(7L, "ip", "session", new AiToolContext.Global()).executionMode())
                .isEqualTo(ChatExecutionMode.BUILD);
    }

    @Test void userMessageSnapshotUsesServerModeAndPreservesExistingTargetAndAttachmentWriter() throws Exception {
        var legacy = mock(AiLegacySessionWriter.class);
        var messages = mock(AiChatMessageRepository.class);
        var stored = new AiChatMessage(); stored.setId(5L); stored.setRole("user");
        when(legacy.saveUserMessage("session", "text", List.of("attachment"), 7L, List.of())).thenReturn(stored);
        when(messages.saveAndFlush(stored)).thenReturn(stored);
        var writer = new ChatExecutionModeWriter(legacy, messages);
        assertThat(writer.saveUserMessage("session", "text", List.of("attachment"), 7L, List.of(), ChatExecutionMode.PLAN))
                .isSameAs(stored);
        assertThat(new ObjectMapper().readTree(stored.getProcessData()).path("executionMode").asText()).isEqualTo("PLAN");
        assertThat(ChatExecutionModeWriter.class.getMethod("saveUserMessage", String.class, String.class,
                List.class, Long.class, List.class, ChatExecutionMode.class).getAnnotation(
                org.springframework.transaction.annotation.Transactional.class)).isNotNull();
    }
}
