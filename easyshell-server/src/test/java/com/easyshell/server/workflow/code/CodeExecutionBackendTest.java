package com.easyshell.server.workflow.code;

import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

class CodeExecutionBackendTest {
    @Test void alternativeBackendConstructsResultsWithoutClientIdentityOrTransport() {
        UUID id = UUID.randomUUID();
        try (CodeExecutionBackend backend = new CodeExecutionBackend() {
            @Override public boolean isAvailable() { return true; }
            @Override public ExecutionResult execute(String language, String source, Map<String, Object> input,
                    int timeoutMs, BooleanSupplier cancelled) {
                return cancelled.getAsBoolean()
                        ? new ExecutionResult(id, "failed", null, "CODE_CANCELLED_CONFIRMED", 422)
                        : new ExecutionResult(id, "succeeded", input, null, 200);
            }
            @Override public void close() { }
        }) {
            var result = backend.execute("python", "def main(input): return input", Map.of("value", 42), 1000);
            assertTrue(result.succeeded());
            assertEquals(id, result.requestId());
            assertEquals("succeeded", result.status());
            assertEquals(Map.of("value", 42), result.output());
            assertNull(result.errorCode());
            assertEquals(200, result.httpStatus());
            var cancelled = backend.execute("python", "unused", Map.of(), 1000, () -> true);
            assertFalse(cancelled.succeeded());
            assertEquals("CODE_CANCELLED_CONFIRMED", cancelled.errorCode());
        }
    }
}
