package com.easyshell.server.ai.service.stream;

import com.easyshell.server.ai.service.AiChatRuns;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** Single-server recovery store. Startup fences unfinished facts; it never resumes execution. */
@Component
@org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization
public class JdbcChatRunStore implements ChatRunStore {
    private static final Set<String> SEALED_STATUSES = Set.of("COMPLETED", "FAILED", "CANCELLED", "WAITING_INPUT", "UNKNOWN");
    private final ChatRunRepository repository;
    private final ObjectMapper json;
    private final TransactionTemplate transaction;
    private final TransactionTemplate admission;

    public JdbcChatRunStore(ChatRunRepository repository, ObjectMapper json, PlatformTransactionManager manager) {
        this.repository = repository;
        this.json = json;
        transaction = new TransactionTemplate(manager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        // Admission serializes on the session PK, not on gaps between unrelated sessions' turns.
        admission = new TransactionTemplate(manager, transaction);
        admission.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    @Override public void interruptActive() {
        transaction.executeWithoutResult(tx -> repository.interruptActive());
    }

    @Override public void save(ChatRunRecord record) {
        var row = encode(record);
        // All content, replay events and both watermarks commit as one row in one transaction.
        transaction.executeWithoutResult(tx -> repository.save(row));
    }

    @Override public void saveTerminal(ChatRunRecord record, Runnable recordOutcome) {
        terminal(record, null, recordOutcome);
    }

    @Override public Long saveDelegatedTerminal(ChatRunRecord record, Supplier<Long> writeMessage, Runnable recordOutcome) {
        return terminal(record, java.util.Objects.requireNonNull(writeMessage), recordOutcome);
    }

    private Long terminal(ChatRunRecord record, Supplier<Long> writeMessage, Runnable recordOutcome) {
        if (record == null || !record.finished() || recordOutcome == null) {
            throw new IllegalArgumentException("Finished chat run and outcome writer required");
        }
        var row = encode(record);
        if (row.id() == null || row.id().isBlank() || row.sessionId() == null || row.sessionId().isBlank()
                || row.status() == null || !SEALED_STATUSES.contains(row.status())) {
            throw new IllegalArgumentException("Invalid terminal chat run");
        }
        return transaction.execute(tx -> {
            Long messageId = null;
            if (writeMessage == null) repository.save(row);
            else messageId = repository.saveDelegated(row, writeMessage);
            recordOutcome.run();
            if (tx.isRollbackOnly()) throw new IllegalStateException("Chat run outcome marked rollback-only");
            return messageId;
        });
    }

    @Override public boolean admit(ChatRunRecord record, BooleanSupplier register) {
        var row = encode(record);
        return Boolean.TRUE.equals(admission.execute(tx -> {
            // A scan retry validates its exact snapshot and submission inside the binding
            // callback. Neither row is visible to another transaction until both succeed.
            repository.insert(row);
            if (!register.getAsBoolean() || tx.isRollbackOnly()) {
                tx.setRollbackOnly();
                return false;
            }
            return true;
        }));
    }

    @Override public void interruptAdmission(String continuationId, String runId) {
        transaction.executeWithoutResult(tx -> repository.interruptAdmission(continuationId, runId));
    }

    private ChatRunRepository.Row encode(ChatRunRecord record) {
        var s = record.snapshot();
        final String events;
        try { events = json.writeValueAsString(s.events()); }
        catch (Exception invalid) { throw new IllegalStateException("Cannot encode chat recovery events", invalid); }
        return new ChatRunRepository.Row(s.runId(), s.sessionId(), s.status(), s.oldestSequence(), s.latestSequence(),
                s.content(), s.contentTruncated(), events, record.finished(), s.assistantMessageId());
    }

    @Override public Optional<ChatRunRecord> find(String runId) {
        return repository.find(runId).stream().findFirst().map(this::decode);
    }

    @Override public Optional<ChatRunRecord> latest(String sessionId) {
        return repository.latest(sessionId).stream().findFirst().map(this::decode);
    }

    @Override public Set<String> nonIdleSessions(List<String> sessionIds) {
        return repository.nonIdleSessions(sessionIds);
    }

    @Override public List<ChatRunRecord> finalized(String sessionId, List<Long> assistantMessageIds) {
        return repository.finalized(sessionId, assistantMessageIds).stream().map(this::decode).toList();
    }

    private ChatRunRecord decode(ChatRunRepository.Row row) {
        try {
            List<AiChatRuns.Event> events = json.readValue(row.events(), new TypeReference<>() {});
            return new ChatRunRecord(new AiChatRuns.Snapshot(row.id(), row.sessionId(), row.status(), row.oldest(),
                    row.latest(), row.content(), row.truncated(), List.copyOf(events), "PERSISTENT", row.assistantMessageId()), row.finished());
        } catch (Exception invalid) {
            throw new IllegalStateException("Invalid persisted chat recovery record", invalid);
        }
    }
}
