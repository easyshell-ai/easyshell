package com.easyshell.server.common.exception;

import org.junit.jupiter.api.Test;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import static org.assertj.core.api.Assertions.assertThat;

class GlobalExceptionHandlerTest {
    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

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
