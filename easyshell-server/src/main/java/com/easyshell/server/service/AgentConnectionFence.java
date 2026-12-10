package com.easyshell.server.service;

import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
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
    private final ReentrantLock[] latches = new ReentrantLock[256];
    private final ThreadLocal<DeferredActions> deferred = new ThreadLocal<>();

    private record DeferredActions(List<Runnable> committed, List<Runnable> released) {}

    public AgentConnectionFence(HostIdentityService identities, PlatformTransactionManager manager) {
        this.identities = identities;
        transaction = new TransactionTemplate(manager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        for (int i = 0; i < latches.length; i++) latches[i] = new ReentrantLock();
    }

    public <T> T withIdentity(String agentId, Function<HostIdentityService.Identity, T> action) {
        if (agentId == null || agentId.isBlank() || agentId.length() > 64) {
            throw new IllegalArgumentException("Invalid agent identity");
        }
        if (deferred.get() != null) throw new IllegalStateException("Nested connection fence is forbidden");
        var actions = new DeferredActions(new ArrayList<>(), new ArrayList<>());
        deferred.set(actions);
        boolean committed = false;
        try {
            T result = transaction.execute(tx -> {
                var identity = identities.lock(agentId);
                ReentrantLock latch = latches[(agentId.hashCode() & Integer.MAX_VALUE) % latches.length];
                latch.lock();
                try {
                    T value = action.apply(identity);
                    if (tx.isRollbackOnly()) actions.committed().clear();
                    return value;
                } finally {
                    latch.unlock();
                }
            });
            committed = true;
            return result;
        } finally {
            deferred.remove();
            // The transaction manager has returned the JDBC connection. Synchronous close
            // callbacks can enter a new fence, and ledger work can borrow its own connection.
            try {
                if (committed) actions.committed().forEach(Runnable::run);
            } finally {
                actions.released().forEach(Runnable::run);
            }
        }
    }

    /** Run only when the fenced transaction commits and its connection has been returned. */
    public void afterCommitAndRelease(Runnable callback) {
        var actions = deferred.get();
        if (actions == null) throw new IllegalStateException("Connection fence is not held");
        actions.committed().add(callback);
    }

    public void afterRelease(Runnable callback) {
        var actions = deferred.get();
        if (actions == null) callback.run();
        else actions.released().add(callback);
    }

    public boolean heldByCurrentThread() { return deferred.get() != null; }
}
