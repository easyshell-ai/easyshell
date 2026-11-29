package com.easyshell.server.ai.memory;

import org.junit.jupiter.api.Test;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import static org.assertj.core.api.Assertions.assertThat;

class AiBackgroundTasksTest {
    @Test
    void providerFailureLogsStatusWithoutBodyEndpointOrMessage() {
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(AiBackgroundTasks.class);
        var appender = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            var provider = org.springframework.web.client.HttpClientErrorException.create(
                    org.springframework.http.HttpStatus.TOO_MANY_REQUESTS,
                    "private-endpoint-and-message", org.springframework.http.HttpHeaders.EMPTY,
                    "private-provider-body".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                    java.nio.charset.StandardCharsets.UTF_8);
            AiBackgroundTasks.logFailure("summary", "s1", new RuntimeException("private-wrapper", provider));
            assertThat(appender.list).hasSize(1);
            assertThat(appender.list.get(0).getFormattedMessage()).contains("httpStatus=429", "stage=summary")
                    .doesNotContain("private-");
            assertThat(appender.list.get(0).getThrowableProxy()).isNull();
        } finally { logger.detachAppender(appender); appender.stop(); }
    }

    @Test
    void summaryAndSopShareBoundedLaneAndSaturationNeverRunsOnSubmitter() throws Exception {
        try (Lane lane = new Lane()) {
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            CountDownLatch queuedDone = new CountDownLatch(1);
            AtomicReference<Thread> worker = new AtomicReference<>();
            AtomicBoolean rejectedRan = new AtomicBoolean();
            Thread submitter = Thread.currentThread();
            try {
                assertThat(lane.tasks.submit("summary", "s1", () -> {
                    worker.set(Thread.currentThread());
                    entered.countDown();
                    try { release.await(5, TimeUnit.SECONDS); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                })).isTrue();
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(worker.get()).isNotEqualTo(submitter);
                assertThat(lane.tasks.submit("summary", "s1", () -> rejectedRan.set(true))).isFalse();
                assertThat(lane.tasks.submit("sop-extract", "s2", queuedDone::countDown)).isTrue();
                assertThat(lane.tasks.submit("summary", "s3", () -> rejectedRan.set(true))).isFalse();
                assertThat(rejectedRan).isFalse();
                release.countDown();
                assertThat(queuedDone.await(5, TimeUnit.SECONDS)).isTrue();
            } finally { release.countDown(); }
        }
    }

    @Test
    void shutdownRejectsWithoutThrowingOrRunningInline() {
        AiBackgroundTasks tasks = new AiBackgroundTasks(1, 1);
        tasks.close();
        AtomicBoolean ran = new AtomicBoolean();
        assertThat(tasks.submit("summary", "s1", () -> ran.set(true))).isFalse();
        assertThat(ran).isFalse();
    }

    private static class Lane implements AutoCloseable {
        final AiBackgroundTasks tasks = new AiBackgroundTasks(1, 1);
        public void close() { tasks.close(); }
    }
}
