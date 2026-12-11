package com.easyshell.server.service;

import com.easyshell.server.repository.JobRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class JobLogBufferTest {
    @Test
    void flushJoinsBufferedLinesIntoOneAtomicAppend() {
        var jobs = mock(JobRepository.class);
        var buffer = new JobLogBuffer(jobs, true, 262144);
        buffer.append("job", "one");
        buffer.append("job", "two");
        buffer.flushAll();
        verify(jobs).appendOutputAtomically(eq("job"), eq("one\ntwo"), eq("\n"), eq(262144));
        buffer.flushAll();
        verifyNoMoreInteractions(jobs);
    }

    @Test
    void concurrentAppendAndFlushDoNotLoseLines() throws Exception {
        var jobs = mock(JobRepository.class);
        List<String> written = java.util.Collections.synchronizedList(new ArrayList<>());
        when(jobs.appendOutputAtomically(anyString(), anyString(), anyString(), anyInt()))
                .thenAnswer(invocation -> {
                    written.add(invocation.getArgument(1, String.class));
                    return 1;
                });
        var buffer = new JobLogBuffer(jobs, true, 262144);
        int writers = 8;
        int perWriter = 500;
        var start = new CountDownLatch(1);
        var done = new CountDownLatch(writers);
        ExecutorService pool = Executors.newFixedThreadPool(writers + 1);
        AtomicBoolean flushing = new AtomicBoolean(true);
        pool.submit(() -> {
            try {
                start.await();
                while (flushing.get()) buffer.flushAll();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        });
        for (int writer = 0; writer < writers; writer++) {
            int id = writer;
            pool.submit(() -> {
                try {
                    start.await();
                    for (int i = 0; i < perWriter; i++) buffer.append("job", "w" + id + "-" + i);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        assertThat(done.await(30, TimeUnit.SECONDS)).isTrue();
        flushing.set(false);
        pool.shutdown();
        assertThat(pool.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
        buffer.flushAll();

        List<String> lines = new ArrayList<>();
        for (String batch : written) java.util.Collections.addAll(lines, batch.split("\n"));
        assertThat(lines).hasSize(writers * perWriter).doesNotHaveDuplicates();
        for (int writer = 0; writer < writers; writer++) {
            int expected = 0;
            for (String line : lines) {
                if (!line.startsWith("w" + writer + "-")) continue;
                int value = Integer.parseInt(line.substring(line.indexOf('-') + 1));
                assertThat(value).as("writer %d order", writer).isEqualTo(expected++);
            }
            assertThat(expected).isEqualTo(perWriter);
        }
    }

    @Test
    void flushFailureKeepsTheBatchForTheNextFlush() {
        var jobs = mock(JobRepository.class);
        when(jobs.appendOutputAtomically(eq("job"), anyString(), eq("\n"), eq(262144)))
                .thenThrow(new RuntimeException("temporary"))
                .thenReturn(1);
        var buffer = new JobLogBuffer(jobs, true, 262144);
        buffer.append("job", "one");
        buffer.append("job", "two");
        buffer.flushAll();
        buffer.flushAll();

        ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
        verify(jobs, times(2)).appendOutputAtomically(eq("job"), text.capture(), eq("\n"), eq(262144));
        assertThat(text.getAllValues()).containsExactly("one\ntwo", "one\ntwo");
    }

    @Test
    void failedBatchIsWrittenBeforeLinesAppendedWhileItWasRetried() {
        var jobs = mock(JobRepository.class);
        var buffer = new JobLogBuffer(jobs, true, 262144);
        List<String> written = new ArrayList<>();
        when(jobs.appendOutputAtomically(eq("job"), anyString(), eq("\n"), eq(262144)))
                .thenAnswer(invocation -> {
                    buffer.append("job", "new-1");
                    throw new RuntimeException("temporary");
                })
                .thenAnswer(invocation -> {
                    written.add(invocation.getArgument(1, String.class));
                    return 1;
                });
        buffer.append("job", "old-1");
        buffer.flushAll();
        buffer.flushAll();

        assertThat(written).containsExactly("old-1\nnew-1");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void flushBudgetPreventsASecondBatchFromOvertakingTheFirst(boolean failFirst) throws Exception {
        var jobs = mock(JobRepository.class);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var written = java.util.Collections.synchronizedList(new ArrayList<String>());
        when(jobs.appendOutputAtomically(eq("job"), anyString(), eq("\n"), eq(262144))).thenAnswer(call -> {
            String batch = call.getArgument(1);
            if ("first".equals(batch)) {
                entered.countDown();
                assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
                if (failFirst) throw new IllegalStateException("first write did not commit");
            }
            written.add(batch);
            return 1;
        });
        var buffer = new JobLogBuffer(jobs, true, 262144);
        ReflectionTestUtils.setField(buffer, "taskTrafficBudget", new TaskTrafficBudget(30));
        var writer = Executors.newSingleThreadExecutor();
        try {
            buffer.append("job", "first");
            var first = writer.submit(buffer::flushAll);
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            buffer.append("job", "second");
            buffer.flushAll();
            assertThat(written).isEmpty();
            release.countDown();
            first.get(5, TimeUnit.SECONDS);
            buffer.flushAll();
            assertThat(written).containsExactlyElementsOf(failFirst ? List.of("first\nsecond") : List.of("first", "second"));
        } finally {
            release.countDown();
            writer.shutdownNow();
        }
    }

    @Test
    void disabledBufferDoesNotWrite() {
        var jobs = mock(JobRepository.class);
        var buffer = new JobLogBuffer(jobs, false, 262144);
        buffer.append("job", "one");
        buffer.flushAll();
        verifyNoInteractions(jobs);
    }

    @Test
    void flushUsesRequiresNewTransactionWhenTransactionManagerIsConfigured() {
        var jobs = mock(JobRepository.class);
        var txManager = mock(org.springframework.transaction.PlatformTransactionManager.class);
        var txStatus = mock(org.springframework.transaction.TransactionStatus.class);
        when(txManager.getTransaction(any())).thenReturn(txStatus);

        var buffer = new JobLogBuffer(jobs, true, 262144);
        buffer.setTransactionManager(txManager);
        buffer.append("job", "line-1");
        buffer.flushAll();

        ArgumentCaptor<org.springframework.transaction.TransactionDefinition> def =
                ArgumentCaptor.forClass(org.springframework.transaction.TransactionDefinition.class);
        verify(txManager).getTransaction(def.capture());
        assertThat(def.getValue().getPropagationBehavior())
                .isEqualTo(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        verify(jobs).appendOutputAtomically(eq("job"), eq("line-1"), eq("\n"), eq(262144));
        verify(txManager).commit(txStatus);
    }

    @Test
    void oversizeAppendInsideActiveTransactionEnqueuesOnlyAfterCommitAndWritesOnlyOnScheduledFlush() {
        var jobs = mock(JobRepository.class);
        var buffer = new JobLogBuffer(jobs, true, 262144);
        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);
        String bigLine = "x".repeat(70 * 1024);
        try {
            buffer.append("job", bigLine);
            buffer.flushAll();
            verifyNoInteractions(jobs);
            for (var sync : TransactionSynchronizationManager.getSynchronizations()) {
                sync.afterCommit();
            }
            verifyNoInteractions(jobs);
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(false);
            TransactionSynchronizationManager.clearSynchronization();
        }
        buffer.flushAll();
        verify(jobs).appendOutputAtomically(eq("job"), eq(bigLine), eq("\n"), eq(262144));
    }

    @Test
    void anAppendInARolledBackTransactionNeverReachesTheFlushLane() {
        var jobs = mock(JobRepository.class);
        var buffer = new JobLogBuffer(jobs, true, 262144);
        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            buffer.append("job", "uncommitted");
            for (var sync : TransactionSynchronizationManager.getSynchronizations()) {
                sync.afterCompletion(org.springframework.transaction.support.TransactionSynchronization.STATUS_ROLLED_BACK);
            }
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(false);
            TransactionSynchronizationManager.clearSynchronization();
        }

        buffer.flushAll();
        verifyNoInteractions(jobs);
    }

    @Test
    void ifFlushAdmissionIsBusyTheBoundedTailStaysQueuedWithATruncationNotice() {
        var jobs = mock(JobRepository.class);
        var buffer = new JobLogBuffer(jobs, true, 64);
        var budget = mock(TaskTrafficBudget.class);
        ReflectionTestUtils.setField(buffer, "taskTrafficBudget", budget);

        buffer.append("job", "a".repeat(80));
        buffer.append("job", "last");
        buffer.flushAll();
        verifyNoInteractions(jobs);

        doAnswer(invocation -> {
            invocation.getArgument(0, Runnable.class).run();
            return null;
        }).when(budget).flushLogs(any());
        buffer.flushAll();

        ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
        verify(jobs).appendOutputAtomically(eq("job"), text.capture(), eq("\n"), eq(64));
        assertThat(text.getValue()).hasSize(64)
                .startsWith("[SYSTEM] Output exceeded limit\n")
                .endsWith("\nlast");
    }

    @Test
    void aTerminalRowRejectionDiscardsTheStaleBatchInsteadOfRetryingIt() {
        var jobs = mock(JobRepository.class);
        when(jobs.appendOutputAtomically(eq("job"), eq("pending"), eq("\n"), eq(262144))).thenReturn(0);
        var buffer = new JobLogBuffer(jobs, true, 262144);
        buffer.append("job", "pending");
        buffer.flushAll();
        buffer.flushAll();

        verify(jobs).appendOutputAtomically("job", "pending", "\n", 262144);
    }

    @Test
    void jobSlotsStayReservedWhileDrainedAndAreReusableAfterFlush() {
        var jobs = mock(JobRepository.class);
        var buffer = new JobLogBuffer(jobs, true, 262144);
        var meters = new SimpleMeterRegistry();
        var firstFlushed = new java.util.concurrent.atomic.AtomicReference<String>();
        try {
            buffer.setMetrics(meters);
            for (int i = 0; i < 128; i++) buffer.append("job-" + i, "initial");
            buffer.append("overflow", "omitted before flush");
            when(jobs.appendOutputAtomically(anyString(), anyString(), eq("\n"), eq(262144)))
                    .thenAnswer(invocation -> {
                        String jobId = invocation.getArgument(0);
                        if (!firstFlushed.compareAndSet(null, jobId)) return 1;
                        buffer.append("overflow", "omitted during flush");
                        buffer.append(jobId, "accepted during flush");
                        throw new RuntimeException("temporary");
                    });

            buffer.flushAll();
            buffer.append("overflow", "accepted after flush");
            buffer.flushAll();

            var text = ArgumentCaptor.forClass(String.class);
            verify(jobs, times(2)).appendOutputAtomically(eq(firstFlushed.get()), text.capture(), eq("\n"), eq(262144));
            assertThat(text.getAllValues()).containsExactly("initial", "initial\naccepted during flush");
            verify(jobs).appendOutputAtomically(eq("overflow"), eq("accepted after flush"), eq("\n"), eq(262144));
            verify(jobs, times(1)).appendOutputAtomically(eq("overflow"), anyString(), eq("\n"), eq(262144));
            assertThat(meters.get("easyshell.task.logs.buffer.dropped").functionCounter().count()).isEqualTo(2);
        } finally {
            meters.close();
        }
    }
}
