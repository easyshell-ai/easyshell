package com.easyshell.server.common.exception;

import org.junit.jupiter.api.Test;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import static org.assertj.core.api.Assertions.assertThat;

class GlobalExceptionHandlerTest {
    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    @Test void businessFailuresExposeAStableErrorCode() {
        var response = handler.handleBusinessException(
                new BusinessException(409, "SCAN_ACTIVE_STOP_FIRST: another scan is running"));
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().getErrorCode()).isEqualTo("SCAN_ACTIVE_STOP_FIRST");

        var explicit = handler.handleBusinessException(
                new BusinessException(400, "MONITOR_NAME_INVALID", "Name is invalid"));
        assertThat(explicit.getBody()).isNotNull();
        assertThat(explicit.getBody().getErrorCode()).isEqualTo("MONITOR_NAME_INVALID");
    }

    @Test void activeTasksConflictExposesCount() {
        var response = handler.handleActiveTasks(new ActiveTasksException(3));
        assertThat(response.getStatusCode().value()).isEqualTo(409);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().getErrorCode()).isEqualTo("ACTIVE_TASKS");
        assertThat(response.getBody().getData()).containsEntry("count", 3L);
    }

    @Test void missingOrMalformedQueryParametersAreCallerErrors() {
        var missing = handler.handleMissingParameter(
                new MissingServletRequestParameterException("from", "Instant"));
        assertThat(missing.getCode()).isEqualTo(400);
        assertThat(missing.getMessage()).contains("from");

        var malformed = handler.handleParameterType(new MethodArgumentTypeMismatchException(
                "not-an-instant", java.time.Instant.class, "from", null, new IllegalArgumentException()));
        assertThat(malformed.getCode()).isEqualTo(400);
        assertThat(malformed.getMessage()).contains("from");
    }
}