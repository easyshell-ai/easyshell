package com.easyshell.server.ai.tool;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

class TextProcessToolTest {
    private final TextProcessTool tool = new TextProcessTool();

    @Test
    void catastrophicBacktrackingReturnsWithinTimeoutAndLeavesNoWorker() {
        // JDK 21 optimizes `(a+)+$` over 30 'a's to a fast failure; use a pattern that
        // still exhibits catastrophic backtracking on this JVM while testing the same guard.
        String text = "a".repeat(30) + "!";
        String result = assertTimeoutPreemptively(Duration.ofSeconds(8),
                () -> tool.extractByRegex(text, "(.*a){20}b", 0));
        assertThat(result).contains("超时");
        var executor = (java.util.concurrent.ThreadPoolExecutor) org.springframework.test.util.ReflectionTestUtils
                .getField(TextProcessTool.class, "REGEX_EXECUTOR");
        org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(3)).untilAsserted(() ->
                assertThat(executor.getActiveCount()).isZero());
        assertThat(executor.getQueue()).isEmpty();
    }

    @Test
    void normalExtractionStillWorks() {
        assertThat(tool.extractByRegex("host=a host=b", "host=([a-z]+)", 1))
                .contains("a", "b");
    }
}
