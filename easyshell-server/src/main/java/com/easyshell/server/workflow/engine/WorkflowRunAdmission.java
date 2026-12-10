package com.easyshell.server.workflow.engine;

import com.easyshell.server.repository.WorkflowRunRepository;
import com.easyshell.server.workflow.properties.WorkflowProperties;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.function.Supplier;

/** Serializes admissions across all server instances that share the workflow database. */
@Component
public class WorkflowRunAdmission {
    private final JdbcTemplate jdbc;
    private final WorkflowRunRepository runs;
    private final WorkflowProperties properties;
    private final TransactionTemplate transaction;

    public WorkflowRunAdmission(JdbcTemplate jdbc, WorkflowRunRepository runs, WorkflowProperties properties,
                                PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.runs = runs;
        this.properties = properties;
        transaction = new TransactionTemplate(transactionManager);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    public <T> T serialized(Supplier<T> action) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Workflow admission must own its transaction");
        }
        return transaction.execute(status -> {
            // First lock, before any run writes. A missing seed row fails the admission.
            jdbc.queryForObject("SELECT id FROM workflow_run_admission WHERE id = 1 FOR UPDATE", Integer.class);
            return action.get();
        });
    }

    public boolean hasCapacity() {
        return runs.countByStatusIn(List.of("running", "waiting")) < limit();
    }

    public int limit() {
        return Math.max(1, properties.getEngine().getMaxConcurrentRuns());
    }
}
