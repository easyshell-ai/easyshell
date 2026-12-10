package com.easyshell.server.service;

import com.easyshell.server.common.exception.BusinessException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TaskDispatchQueueTest {
    private final TaskDispatchQueue queue = new TaskDispatchQueue(new TaskTrafficBudget(30), 3, 1);

    @AfterEach
    void closeQueue() {
        queue.shutdown();
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void rejectsWholeSubmissionAndReturnsSlotsOnRollback() {
        var neverRun = new CountDownLatch(1);
        var first = reserve(2, List.of(new TaskDispatchQueue.Dispatch("rolled-back", 30, () -> {
            neverRun.countDown();
            return false;
        }, () -> {})));
        TransactionSynchronizationManager.initSynchronization();
        assertThatThrownBy(() -> queue.reserve(2)).isInstanceOf(BusinessException.class);
        TransactionSynchronizationManager.clearSynchronization();
        assertThat(queue.ownsPending("rolled-back")).isTrue();

        first.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
        assertThat(queue.ownsPending("rolled-back")).isFalse();
        assertThat(neverRun.getCount()).isEqualTo(1);
        reserve(3, List.of()).afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
    }

    @Test
    void committedReceiptCannotReleaseWindowWhileSendWorkerIsStillInsideFence() throws InterruptedException {
        var firstStarted = new CountDownLatch(1);
        var finishSend = new CountDownLatch(1);
        var secondStarted = new CountDownLatch(1);
        var first = new TaskDispatchQueue.Dispatch("first", 30, () -> {
            firstStarted.countDown();
            try {
                assertThat(finishSend.await(5, TimeUnit.SECONDS)).isTrue();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            return true;
        }, () -> {});
        var second = new TaskDispatchQueue.Dispatch("second", 30, () -> {
            secondStarted.countDown();
            return false;
        }, () -> {});
        reserve(1, List.of(first)).afterCompletion(TransactionSynchronization.STATUS_COMMITTED);
        try {
            assertThat(firstStarted.await(3, TimeUnit.SECONDS)).isTrue();
            reserve(1, List.of(second)).afterCompletion(TransactionSynchronization.STATUS_COMMITTED);
            queue.receiptCommitted("first");
            queue.receiptCommitted("first");
            assertThat(secondStarted.await(150, TimeUnit.MILLISECONDS)).isFalse();
        } finally {
            finishSend.countDown();
        }
        assertThat(secondStarted.await(3, TimeUnit.SECONDS)).isTrue();
    }

    private TaskDispatchQueue.Reservation reserve(int count, List<TaskDispatchQueue.Dispatch> jobs) {
        TransactionSynchronizationManager.initSynchronization();
        try {
            var reservation = queue.reserve(count);
            reservation.stage(jobs);
            return reservation;
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }
}
