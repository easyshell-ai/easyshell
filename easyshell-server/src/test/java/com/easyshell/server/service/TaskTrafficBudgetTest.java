package com.easyshell.server.service;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

class TaskTrafficBudgetTest {
    @Test
    void smallPoolQueuesForegroundTrafficAndDefersLogFlushBeforeJdbc() throws Exception {
        var budget = new TaskTrafficBudget(4);
        var waiting = new CountDownLatch(1);
        var entered = new CountDownLatch(1);
        var flushed = new AtomicBoolean();
        var worker = Executors.newSingleThreadExecutor();
        try {
            try (var result = budget.admitResult()) {
                worker.submit(() -> {
                    waiting.countDown();
                    return budget.log(() -> {
                        entered.countDown();
                        return null;
                    });
                });
                assertThat(waiting.await(3, TimeUnit.SECONDS)).isTrue();
                budget.flushLogs(() -> flushed.set(true));
                assertThat(flushed).isFalse();
                assertThat(entered.await(150, TimeUnit.MILLISECONDS)).isFalse();
            }
            assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
            worker.shutdown();
            assertThat(worker.awaitTermination(3, TimeUnit.SECONDS)).isTrue();
        } finally {
            worker.shutdownNow();
        }
        budget.flushLogs(() -> flushed.set(true));
        assertThat(flushed).isTrue();
    }
}
