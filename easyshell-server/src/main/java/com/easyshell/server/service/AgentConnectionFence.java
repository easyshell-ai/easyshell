package com.easyshell.server.service;

import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;

/** All connection operations take identity DB lock BEFORE the local connection latch.
 * Retirement shares that identity lock, so it cannot commit in the check/send window.
 * Fixed stripes avoid a permanent per-agent lock map and preserve lock identity. */
@Service
public class AgentConnectionFence {
    private final HostIdentityService identities;
    private final TransactionTemplate transaction;
    private final TransactionTemplate receiptTransaction;
    private final ReentrantLock[] latches = new ReentrantLock[256];
    private final ThreadLocal<DeferredActions> deferred = new ThreadLocal<>();

    private record DeferredActions(boolean receipt, List<Runnable> committed, List<Runnable> released) {}

    public AgentConnectionFence(HostIdentityService identities, PlatformTransactionManager manager) {
        this.identities = identities;
        transaction = new TransactionTemplate(manager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        receiptTransaction = new TransactionTemplate(manager);
        receiptTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        // The job snapshot trigger must not take shared locks on the task row that
        // a receipt is about to update. Identity, job and attempt reads still lock explicitly.
        receiptTransaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        for (int i = 0; i < latches.length; i++) latches[i] = new ReentrantLock();
    }

    public <T> T withIdentity(String agentId, Function<HostIdentityService.Identity, T> action) {
        return withIdentity(agentId, action, transaction);
    }

    public <T> T withReceiptIdentity(String agentId, Function<HostIdentityService.Identity, T> action) {
        return withIdentity(agentId, action, receiptTransaction);
    }

    private <T> T withIdentity(String agentId, Function<HostIdentityService.Identity, T> action,
                               TransactionTemplate template) {
        if (agentId == null || agentId.isBlank() || agentId.length() > 64) {
            throw new IllegalArgumentException("Invalid agent identity");
        }
        if (deferred.get() != null) throw new IllegalStateException("Nested connection fence is forbidden");
        var actions = new DeferredActions(template == receiptTransaction, new ArrayList<>(), new ArrayList<>());
        deferred.set(actions);
        try {
            return template.execute(tx -> {
                var identity = identities.lock(agentId);
                ReentrantLock latch = latches[(agentId.hashCode() & Integer.MAX_VALUE) % latches.length];
                latch.lock();
                try {
                    return action.apply(identity);
                } finally {
                    latch.unlock();
                }
            });
        } finally {
            deferred.remove();
            // The transaction manager has returned the JDBC connection. Synchronous close
            // callbacks can enter a new fence, and ledger work can borrow its own connection.
            try {
                actions.committed().forEach(Runnable::run);
            } finally {
                actions.released().forEach(Runnable::run);
            }
        }
    }

    /** Run only when the fenced transaction commits and its connection has been returned. */
    public void afterCommitAndRelease(Runnable callback) {
        var actions = deferred.get();
        if (actions == null) throw new IllegalStateException("Connection fence is not held");
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                // A different afterCommit callback may fail after the database has committed.
                if (status == STATUS_COMMITTED) actions.committed().add(callback);
            }
        });
    }

    public void afterRelease(Runnable callback) {
        var actions = deferred.get();
        if (actions == null) callback.run();
        else actions.released().add(callback);
    }

    public boolean heldByCurrentThread() { return deferred.get() != null; }

    boolean receiptHeldByCurrentThread() {
        var actions = deferred.get();
        return actions != null && actions.receipt();
    }
}
