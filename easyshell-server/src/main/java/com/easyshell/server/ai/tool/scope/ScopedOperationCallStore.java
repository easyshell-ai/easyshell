package com.easyshell.server.ai.tool.scope;

import com.easyshell.server.common.exception.BusinessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Objects;
import java.util.function.Supplier;
import java.util.function.Function;

/** Durable at-most-once admission. STARTED after interruption is UNKNOWN, never a retry permit. */
@Service
public class ScopedOperationCallStore {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;

    public ScopedOperationCallStore(JdbcTemplate jdbc, PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(transactions);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public String execute(String id, String intentDigest, Supplier<String> operation,
                          Function<BusinessException, String> confirmation) {
        if (id == null || id.isBlank() || id.length() > 128) {
            throw new BusinessException(409, "Trusted tool invocation required");
        }
        try {
            transaction.executeWithoutResult(status -> jdbc.update(
                    "INSERT INTO ai_resource_tool_call(invocation_id,intent_digest,state) VALUES(?,?,'STARTED')",
                    id, intentDigest));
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
            if (jdbc.update("UPDATE ai_resource_tool_call SET state='SUCCEEDED',result_text=? WHERE invocation_id=? AND intent_digest=? AND state='STARTED'",
                    result, id, intentDigest) != 1) {
                throw new BusinessException(409, "Tool invocation state changed");
            }
            return result;
        });
    }

    private record Entry(String digest, String state, String result) { }
}
