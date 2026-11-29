package com.easyshell.codeworker;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class ExecutionFailureClassificationTest {
    @Test void initializationAndLinkageFailuresNeverBecomeInvalidRequestOrLeakMessages() {
        for (Throwable failure : new Throwable[] {
                new IllegalArgumentException("synthetic-private-option"),
                new IllegalStateException("synthetic-private-resource-path"),
                new SecurityException("synthetic-private-io"),
                new UnsatisfiedLinkError("synthetic-private-library")}) {
            byte[] result = ExecutionCore.executionBoundary(() -> {
                if (failure instanceof Exception exception) throw exception;
                throw (LinkageError) failure;
            });
            assertEquals("{\"status\":\"failed\",\"error\":\"EXECUTION_FAILED\"}",
                    new String(result, StandardCharsets.UTF_8));
            assertFalse(new String(result, StandardCharsets.UTF_8).contains("synthetic-private"));
        }
    }

}
