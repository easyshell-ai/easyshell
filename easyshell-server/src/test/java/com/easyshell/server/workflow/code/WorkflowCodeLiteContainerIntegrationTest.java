package com.easyshell.server.workflow.code;

import com.easyshell.server.workflow.properties.WorkflowCodeWorkerProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

/** Opt-in real Lite container proof. No application server, database or host tasks are started. */
@EnabledIfEnvironmentVariable(named = "EASYSHELL_CODE_LITE_CONTAINER_PROOF", matches = "true")
class WorkflowCodeLiteContainerIntegrationTest {
    private WorkflowCodeWorkerClient client() {
        var properties = new WorkflowCodeWorkerProperties();
        properties.setEnabled(true);
        properties.setBackend("lite");
        properties.setEndpoint(System.getenv("EASYSHELL_CODE_LITE_PROOF_ENDPOINT"));
        properties.setApiKeyFile(System.getenv("EASYSHELL_CODE_LITE_PROOF_KEY_FILE"));
        return new WorkflowCodeWorkerClient(properties, "", "");
    }

    @ParameterizedTest
    @ValueSource(strings = {"javascript", "python"})
    @Timeout(60)
    void realRuntimeReturnsStructuredUnicodeOutput(String language) {
        String source = language.equals("javascript")
                ? "function main(input) { return {n: input.n * 2, message: input.message}; }"
                : "def main(input):\n    return {'n': input['n'] * 2, 'message': input['message']}\n";
        try (var client = client()) {
            var result = client.execute(language, source, Map.of("n", 2, "message", "并发沙箱😀"), 5000);
            assertTrue(result.succeeded(), result.errorCode());
            assertEquals(Map.of("n", 4, "message", "并发沙箱😀"), result.output());
        }
    }

    @Test
    @Timeout(90)
    void bothLanguagesExecuteConcurrentlyWithIndependentInputs() throws Exception {
        try (var client = client()) {
            var pool = Executors.newFixedThreadPool(2);
            try {
                var js = pool.submit(() -> client.execute("javascript",
                        "function main(input) { return {value: input.value}; }", Map.of("value", "js-only"), 5000));
                var python = pool.submit(() -> client.execute("python",
                        "def main(input):\n    return {'value': input['value']}\n", Map.of("value", "python-only"), 5000));
                var a = js.get(60, TimeUnit.SECONDS);
                var b = python.get(60, TimeUnit.SECONDS);
                assertTrue(a.succeeded(), a.errorCode());
                assertTrue(b.succeeded(), b.errorCode());
                assertNotEquals(a.requestId(), b.requestId());
                assertEquals(Map.of("value", "js-only"), a.output());
                assertEquals(Map.of("value", "python-only"), b.output());
            } finally { pool.shutdownNow(); }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"javascript", "python"})
    @Timeout(60)
    void realInfiniteLoopTimesOutAndNextTaskRuns(String language) {
        String loop = language.equals("javascript") ? "function main(input) { while (true) {} }"
                : "def main(input):\n    while True:\n        pass\n";
        try (var client = client()) {
            assertEquals("TIMEOUT", client.execute(language, loop, Map.of(), 1000).errorCode());
            assertTrue(client.execute("javascript", "function main(input) { return {ok:true}; }", Map.of(), 5000).succeeded());
        }
    }

    @Test
    @Timeout(60)
    void cancellationRequiresRealCleanupReceipt() throws Exception {
        try (var client = client()) {
            var cancelled = new AtomicBoolean();
            var pool = Executors.newSingleThreadExecutor();
            try {
                var execution = pool.submit(() -> client.execute("python",
                        "def main(input):\n    while True:\n        pass\n", Map.of(), 5000, cancelled::get));
                // Allow the real POST to reach the isolated runtime before cancellation.
                Thread.sleep(1500);
                cancelled.set(true);
                assertEquals("CODE_CANCELLED_CONFIRMED", execution.get(20, TimeUnit.SECONDS).errorCode());
                assertTrue(client.execute("javascript", "function main(input) { return {ok:true}; }", Map.of(), 5000).succeeded());
            } finally { pool.shutdownNow(); }
        }
    }
}
