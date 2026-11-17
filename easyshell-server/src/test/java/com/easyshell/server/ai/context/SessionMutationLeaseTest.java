package com.easyshell.server.ai.context;

import com.easyshell.server.common.exception.BusinessException;
import org.junit.jupiter.api.Test;
import java.util.concurrent.CompletableFuture;
import static org.junit.jupiter.api.Assertions.*;

class SessionMutationLeaseTest {
    @Test void reservationCoversPrepareToSubscriptionGapUntilFinalized() {
        var leases = new SessionMutationLease();
        var finalized = new CompletableFuture<Void>();
        var token = leases.reserveUntilFinalized("session", finalized);
        assertThrows(BusinessException.class, () -> leases.acquire("session"));
        finalized.completeExceptionally(new IllegalStateException("startup rejected"));
        assertFalse(leases.isHeld("session"));
        token.close();
    }
    @Test void ownershipSurvivesThreadHopsAndRejectsConcurrentMutation() {
        var leases = new SessionMutationLease();
        var run = leases.acquire("session");
        assertThrows(BusinessException.class, () -> leases.acquire("session"));
        try (var unrelated = leases.acquire("other")) { assertTrue(leases.isHeld("other")); }
        CompletableFuture.runAsync(run::close).join();
        var next = leases.acquire("session");
        run.close(); // An old finalizer cannot release the next run's ownership.
        assertTrue(leases.isHeld("session"));
        next.close();
        assertFalse(leases.isHeld("session"));
    }
}
