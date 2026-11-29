package com.easyshell.server.service;

import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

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
    private final ThreadLocal<java.util.List<Runnable>> deferred = new ThreadLocal<>();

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
        java.util.List<Runnable> afterRelease = new java.util.ArrayList<>();
        deferred.set(afterRelease);
        try { return transaction.execute(tx -> {
            var identity = identities.lock(agentId);
            ReentrantLock latch = latches[(agentId.hashCode() & Integer.MAX_VALUE) % latches.length];
            latch.lock();
            try { return action.apply(identity); }
            finally { latch.unlock(); }
        }); } finally {
            deferred.remove();
            // TransactionTemplate has committed/rolled back and released identity before close;
            // synchronous WebSocket close callbacks can safely enter a fresh identity transaction.
            afterRelease.forEach(Runnable::run);
        }
    }

    public void afterRelease(Runnable callback) {
        var callbacks = deferred.get();
        if (callbacks == null) callback.run();
        else callbacks.add(callback);
    }

    public boolean heldByCurrentThread() { return deferred.get() != null; }
}
