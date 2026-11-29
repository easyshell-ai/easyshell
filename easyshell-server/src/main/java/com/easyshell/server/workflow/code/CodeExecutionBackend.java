package com.easyshell.server.workflow.code;

import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/** Deployment-selected isolated execution boundary; never executes code in the server JVM. */
public interface CodeExecutionBackend extends AutoCloseable {
    boolean isAvailable();

    default ExecutionResult execute(String language, String source,
            Map<String, Object> input, int timeoutMs) {
        return execute(language, source, input, timeoutMs, () -> false);
    }

    ExecutionResult execute(String language, String source,
            Map<String, Object> input, int timeoutMs, BooleanSupplier cancelled);

    @Override void close();

    /** Public immutable result contract, constructible by any isolated backend implementation. */
    class ExecutionResult {
        private final UUID requestId;
        private final String status;
        private final Object output;
        private final String errorCode;
        private final int httpStatus;

        public ExecutionResult(UUID requestId, String status, Object output, String errorCode, int httpStatus) {
            this.requestId = requestId;
            this.status = status;
            this.output = output;
            this.errorCode = errorCode;
            this.httpStatus = httpStatus;
        }

        public UUID requestId() { return requestId; }
        public String status() { return status; }
        public Object output() { return output; }
        public String errorCode() { return errorCode; }
        public int httpStatus() { return httpStatus; }
        public boolean succeeded() { return "succeeded".equals(status); }
    }
}
