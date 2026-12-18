package com.easyshell.server.ai.service.stream;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

public interface ChatRunStore {
    void interruptActive();
    void save(ChatRunRecord record);
    /** Commit the finished snapshot and its idempotent outcome together, including on exact retry. */
    void saveTerminal(ChatRunRecord record, Runnable recordOutcome);
    /** Commit the child transcript and audit once. A resumed run with no output has no message ID. */
    Long saveDelegatedTerminal(ChatRunRecord record, Supplier<Long> writeMessage, Runnable recordOutcome);
    /** Insert the snapshot, then register ownership in that transaction. False rolls back both. */
    boolean admit(ChatRunRecord record, BooleanSupplier register);
    /** Interrupt only this unstarted run; a null continuation ID denotes ordinary admission. */
    void interruptAdmission(String continuationId, String runId);
    Optional<ChatRunRecord> find(String runId);
    Optional<ChatRunRecord> latest(String sessionId);
    /** Same precedence as latest. Legacy recovery-only stores must not silently approve a scan. */
    default Set<String> nonIdleSessions(List<String> sessionIds) {
        throw new UnsupportedOperationException("Chat run status projection unavailable");
    }
    List<ChatRunRecord> finalized(String sessionId, List<Long> assistantMessageIds);
}
