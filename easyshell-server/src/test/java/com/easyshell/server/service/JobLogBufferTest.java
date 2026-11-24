package com.easyshell.server.service;

import com.easyshell.server.repository.JobRepository;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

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
        buffer.flush("job");
        verify(jobs).appendOutputAtomically(eq("job"), eq("one\ntwo"), eq("\n"), eq(262144));
        buffer.flush("job");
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
        buffer.flush("job");
        buffer.flush("job");

        ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
        verify(jobs, times(2)).appendOutputAtomically(eq("job"), text.capture(), eq("\n"), eq(262144));
        assertThat(text.getAllValues()).containsExactly("one\ntwo", "one\ntwo");
    }

    @Test
    void failedBatchIsWrittenBeforeLinesAppendedWhileItWasRetried() {
        var jobs = mock(JobRepository.class);
        List<String> written = new ArrayList<>();
        when(jobs.appendOutputAtomically(eq("job"), anyString(), eq("\n"), eq(262144)))
                .thenThrow(new RuntimeException("temporary"))
                .thenAnswer(invocation -> {
                    written.add(invocation.getArgument(1, String.class));
                    return 1;
                });
        var buffer = new JobLogBuffer(jobs, true, 262144);
        buffer.append("job", "old-1");
        buffer.flush("job");
        buffer.append("job", "new-1");
        buffer.flush("job");

        assertThat(written).containsExactly("old-1\nnew-1");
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
    void oversizeAppendInsideActiveTransactionDefersFlushUntilAfterCommit() {
        var jobs = mock(JobRepository.class);
        var buffer = new JobLogBuffer(jobs, true, 262144);
        org.springframework.transaction.support.TransactionSynchronizationManager.initSynchronization();
        org.springframework.transaction.support.TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            String bigLine = "x".repeat(70 * 1024);
            buffer.append("job", bigLine);
            // Must NOT flush synchronously while outer transaction is active (prevents job FOR UPDATE self-deadlock).
            verifyNoInteractions(jobs);
            for (var sync : org.springframework.transaction.support.TransactionSynchronizationManager.getSynchronizations()) {
                sync.afterCommit();
            }
            verify(jobs).appendOutputAtomically(eq("job"), eq(bigLine), eq("\n"), eq(262144));
        } finally {
            org.springframework.transaction.support.TransactionSynchronizationManager.setActualTransactionActive(false);
            org.springframework.transaction.support.TransactionSynchronizationManager.clearSynchronization();
        }
    }
}
