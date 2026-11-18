package com.easyshell.server.ai.service.stream;

import java.util.List;
import java.util.Optional;

public interface ChatRunStore {
    void interruptActive();
    void save(ChatRunRecord record);
    Optional<ChatRunRecord> find(String runId);
    Optional<ChatRunRecord> latest(String sessionId);
    List<ChatRunRecord> finalized(String sessionId, List<Long> assistantMessageIds);
}
