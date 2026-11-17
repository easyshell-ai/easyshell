package com.easyshell.server.ai.service;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;

class ApprovalWaiterTest {
    @Test void earlyDecisionIsNotLostBeforeTheToolRegisters() {
        var waiter = new ApprovalWaiter();
        waiter.complete("pending-1", new ApprovalWaiter.Outcome(ApprovalWaiter.Status.APPROVED, "task-1"));
        assertThat(waiter.await("pending-1", Duration.ofMillis(50)))
                .isEqualTo(new ApprovalWaiter.Outcome(ApprovalWaiter.Status.APPROVED, "task-1"));
    }

    @Test void waiterReceivesDecisionFromAnotherThread() throws Exception {
        var waiter = new ApprovalWaiter();
        var result = CompletableFuture.supplyAsync(() -> waiter.await("pending-2", Duration.ofSeconds(2)));
        Thread.sleep(50);
        waiter.complete("pending-2", new ApprovalWaiter.Outcome(ApprovalWaiter.Status.REJECTED, null));
        assertThat(result.get()).isEqualTo(new ApprovalWaiter.Outcome(ApprovalWaiter.Status.REJECTED, null));
    }

    @Test void timeoutIsExplicitAndNotApproval() {
        var waiter = new ApprovalWaiter();
        assertThat(waiter.await("pending-3", Duration.ofMillis(20)).status())
                .isEqualTo(ApprovalWaiter.Status.TIMEOUT);
        assertThat(waiter.pendingCount()).isZero();
    }
}
