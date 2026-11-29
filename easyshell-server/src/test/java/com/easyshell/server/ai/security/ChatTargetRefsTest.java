package com.easyshell.server.ai.security;

import com.easyshell.server.ai.model.entity.AiChatMessage;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.model.vo.AiChatMessageVO;
import com.easyshell.server.ai.model.vo.ChatTargetRef;
import com.easyshell.server.ai.repository.AiChatMessageRepository;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Optional;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ChatTargetRefsTest {
    private final ChatTargetRef ref = new ChatTargetRef("HOST", "retired-host", "Old name", 7L,
            "42", "Old cluster", 11L);

    @Test void writerPersistsCapturedRefsBeforeAttachmentBinding() {
        var sessions = mock(AiChatSessionRepository.class);
        var messages = mock(AiChatMessageRepository.class);
        var attachments = mock(com.easyshell.server.ai.attachment.AttachmentService.class);
        var session = new AiChatSession(); session.setId("s");
        when(sessions.findByIdForUpdate("s")).thenReturn(Optional.of(session));
        when(messages.saveAndFlush(any())).thenAnswer(call -> {
            AiChatMessage message = call.getArgument(0);
            assertThat(message.getRefs()).containsExactly(ref);
            message.setId(9L);
            return message;
        });
        var saved = new AiLegacySessionWriter(sessions, messages, attachments)
                .saveUserMessage("s", "original", List.of("a"), 1L, List.of(ref));
        var order = inOrder(messages, attachments);
        order.verify(attachments).resolveForChat(List.of("a"), "s", 1L);
        order.verify(messages).saveAndFlush(saved);
        order.verify(attachments).bindToMessage(List.of("a"), "s", 9L, 1L);
        assertThat(saved.getContent()).isEqualTo("original");
    }

    @Test void historyProjectionIsReadOnlyAndDoesNotRequireCurrentResources() throws Exception {
        var mapper = new ObjectMapper();
        String column = ChatTargetRef.writeServerColumn(List.of(ref));
        var message = new AiChatMessage(); message.setServerTargetRefsJson(column);
        var vo = AiChatMessageVO.builder().serverTargetRefsJson(column).build();
        assertThat(message.getRefs()).containsExactly(ref);
        assertThat(vo.getRefs()).containsExactly(ref);
        for (Object projection : List.of(message, vo)) {
            var json = mapper.valueToTree(projection);
            assertThat(json.has("serverTargetRefsJson")).isFalse();
            assertThat(json.path("refs").get(0).path("generation").asLong()).isEqualTo(7L);
        }
        String forged = "{\"serverTargetRefsJson\":\"forged\",\"refs\":[{}]}";
        assertThat(mapper.readValue(forged, AiChatMessage.class).getRefs()).isNull();
        assertThat(mapper.readValue(forged, AiChatMessageVO.class).getRefs()).isNull();
        assertThat(ChatTargetRef.readServerColumn(null)).isNull();
        assertThat(ChatTargetRef.readServerColumn("[{\"type\":\"HOST\"}]")).isNull();
        assertThat(ChatTargetRef.readServerColumn(ChatTargetRef.writeServerColumn(List.of()))).isEmpty();
    }

    @Test void processDataCannotSupplyTargetRefs() {
        var sessions = mock(AiChatSessionRepository.class);
        var messages = mock(AiChatMessageRepository.class);
        var session = new AiChatSession(); session.setId("s");
        when(sessions.findByIdForUpdate("s")).thenReturn(Optional.of(session));
        var message = new AiChatMessage(); message.setSessionId("s"); message.setRole("assistant");
        when(messages.findById(9L)).thenReturn(Optional.of(message));
        new AiLegacySessionWriter(sessions, messages).saveProcessData("s", 9L,
                "{\"refs\":[{\"type\":\"HOST\",\"id\":\"forged\",\"generation\":1}]}");
        assertThat(message.getRefs()).isNull();
    }
}
