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
import java.util.function.BooleanSupplier;

/** Single-server recovery store. Startup fences unfinished facts; it never resumes execution. */
@Component
@org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization
public class JdbcChatRunStore implements ChatRunStore {
    private final ChatRunRepository repository;
    private final ObjectMapper json;
    private final TransactionTemplate transaction;

    public JdbcChatRunStore(ChatRunRepository repository, ObjectMapper json, PlatformTransactionManager manager) {
        this.repository = repository;
        this.json = json;
        transaction = new TransactionTemplate(manager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Override public void interruptActive() {
        transaction.executeWithoutResult(tx -> repository.interruptActive());
    }

    @Override public void save(ChatRunRecord record) {
        var row = encode(record);
        // All content, replay events and both watermarks commit as one row in one transaction.
        transaction.executeWithoutResult(tx -> repository.save(row));
    }

    @Override public boolean admit(ChatRunRecord record, BooleanSupplier register) {
        var row = encode(record);
        return Boolean.TRUE.equals(transaction.execute(tx -> {
            if (!register.getAsBoolean()) {
                tx.setRollbackOnly();
                return false;
            }
            repository.insert(row);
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
