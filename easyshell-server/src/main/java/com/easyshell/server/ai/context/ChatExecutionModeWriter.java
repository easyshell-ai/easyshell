package com.easyshell.server.ai.context;

import com.easyshell.server.ai.model.entity.AiChatMessage;
import com.easyshell.server.ai.model.vo.ChatTargetRef;
import com.easyshell.server.ai.repository.AiChatMessageRepository;
import com.easyshell.server.ai.security.AiLegacySessionWriter;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Objects;

/** Mode snapshot and the existing attachment/target binding commit in the same transaction. */
@Service
@RequiredArgsConstructor
public class ChatExecutionModeWriter {
    private final AiLegacySessionWriter writer;
    private final AiChatMessageRepository messages;

    @Transactional
    public AiChatMessage saveUserMessage(String sessionId, String content, List<String> attachmentIds,
            Long userId, List<ChatTargetRef> refs, ChatExecutionMode mode) {
        Objects.requireNonNull(mode, "Explicit execution mode required");
        AiChatMessage message = writer.saveUserMessage(sessionId, content, attachmentIds, userId, refs);
        message.setProcessData("{\"executionMode\":\"" + mode.name() + "\"}");
        return messages.saveAndFlush(message);
    }
}
