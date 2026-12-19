package com.easyshell.server.ai.tool.scope;

import com.easyshell.server.common.exception.BusinessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Objects;
import java.util.function.Supplier;
import java.util.function.Function;

/** Durable at-most-once admission. STARTED after interruption is UNKNOWN, never a retry permit. */
@Service
public class ScopedOperationCallStore {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final TransactionTemplate lookup;

    public ScopedOperationCallStore(JdbcTemplate jdbc, PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(transactions);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.lookup = new TransactionTemplate(transactions);
        this.lookup.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.lookup.setReadOnly(true);
    }

    /** Only a freshly committed insert issues a completion capability. Never reconstruct one from a read. */
    public LocalReservation reserveLocal(String id, String digest) {
        if (id == null || id.isBlank() || id.length() > 128 || digest == null || digest.length() != 64) {
            throw new IllegalArgumentException("Invalid local invocation");
        }
        transaction.executeWithoutResult(status -> {
            if (insert(id, digest) != 1) throw new IllegalStateException("Invocation not reserved");
        });
        return new LocalReservation(id, digest);
    }

    public final class LocalReservation {
        private final String id;
        private final String digest;

        private LocalReservation(String id, String digest) {
            this.id = id;
            this.digest = digest;
        }

        /** The local domain writer owns this transaction. A receipt failure rolls its changes back. */
        public void complete(String result) {
            if (!TransactionSynchronizationManager.isActualTransactionActive()
                    || !TransactionSynchronizationManager.hasResource(jdbc.getDataSource())) {
                throw new IllegalStateException("Missing writer transaction");
            }
            recordResult(id, digest, Objects.requireNonNull(result));
        }
    }

    /** A duplicate or a lost acknowledgement permits only a fresh, exact read, even on folding collations. */
    public String committedResult(String id, String digest) {
        return lookup.execute(status -> {
            var rows = jdbc.query("SELECT invocation_id,intent_digest,state,result_text FROM ai_resource_tool_call WHERE invocation_id=?",
                    (rs, n) -> id.equals(rs.getString(1)) && digest.equals(rs.getString(2))
                            && "SUCCEEDED".equals(rs.getString(3)) ? rs.getString(4) : null, id);
            return rows.size() == 1 ? rows.get(0) : null;
        });
    }

    private int insert(String id, String digest) {
        return jdbc.update("INSERT INTO ai_resource_tool_call(invocation_id,intent_digest,state) VALUES(?,?,'STARTED')",
                id, digest);
    }

    public String execute(String id, String intentDigest, Supplier<String> operation,
                          Function<BusinessException, String> confirmation) {
        if (id == null || id.isBlank() || id.length() > 128) {
            throw new BusinessException(409, "Trusted tool invocation required");
        }
        try {
            transaction.executeWithoutResult(status -> insert(id, intentDigest));
        } catch (DuplicateKeyException duplicate) {
            var rows = jdbc.query("SELECT intent_digest,state,result_text FROM ai_resource_tool_call WHERE invocation_id=?",
                    (rs, n) -> new Entry(rs.getString(1), rs.getString(2), rs.getString(3)), id);
            if (rows.size() != 1 || !Objects.equals(rows.get(0).digest(), intentDigest)) {
                throw new BusinessException(409, "Tool invocation intent changed");
            }
            var entry = rows.get(0);
            return "SUCCEEDED".equals(entry.state()) && entry.result() != null
                    ? entry.result() : "{\"status\":\"UNKNOWN\",\"retryable\":false}";
        }
        // Task creation/confirmation and recording its result share one transaction. The committed
        // STARTED reservation survives any exception, including an uncertain commit acknowledgement.
        try {
            return finish(id, intentDigest, operation);
        } catch (BusinessException denied) {
            if (denied.getCode() != 449) throw denied;
            // The dispatch transaction has rolled back. Human confirmation creation runs in
            // a fresh transaction and still shares its commit with the recorded tool result.
            return finish(id, intentDigest, () -> confirmation.apply(denied));
        }
    }

    private String finish(String id, String intentDigest, Supplier<String> operation) {
        return transaction.execute(status -> {
            String result = Objects.requireNonNull(operation.get());
            recordResult(id, intentDigest, result);
            return result;
        });
    }

    private void recordResult(String id, String intentDigest, String result) {
        if (jdbc.update("UPDATE ai_resource_tool_call SET state='SUCCEEDED',result_text=? WHERE invocation_id=? AND intent_digest=? AND state='STARTED'",
                result, id, intentDigest) != 1) {
            throw new BusinessException(409, "Tool invocation state changed");
        }
    }

    private record Entry(String digest, String state, String result) { }
}
