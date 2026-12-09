package com.easyshell.server.ai.service.stream;

import java.util.List;
import java.util.Optional;
import java.util.function.BooleanSupplier;

public interface ChatRunStore {
    void interruptActive();
    void save(ChatRunRecord record);
    /** Commit the claim, turn registration and initial snapshot together. */
    boolean admit(ChatRunRecord record, BooleanSupplier register);
    void interruptAdmission(String continuationId, String runId);
    Optional<ChatRunRecord> find(String runId);
    Optional<ChatRunRecord> latest(String sessionId);
    List<ChatRunRecord> finalized(String sessionId, List<Long> assistantMessageIds);
}
