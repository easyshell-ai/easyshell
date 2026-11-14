package com.easyshell.server.ai.team.controller;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.result.R;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.core.annotation.Order;
import java.util.Map;

/** Team-only fixed protocol errors: never reflect malformed bodies, headers or exception detail. */
@Order(-100)
@RestControllerAdvice(assignableTypes = TeamController.class)
public class TeamApiErrors {
    @ExceptionHandler(BusinessException.class)
    public ResponseEntity<R<Map<String, Object>>> business(BusinessException failure) {
        int status = failure.getCode() >= 400 && failure.getCode() <= 599 ? failure.getCode() : 500;
        String reason = failure instanceof com.easyshell.server.ai.team.service.TeamFailure
                && failure.getMessage() != null && failure.getMessage().matches("[A-Z][A-Z0-9_]{0,95}")
                ? failure.getMessage() : status == 401 ? "AUTH_REQUIRED" : status == 403 ? "ACTOR_INELIGIBLE" : "REQUEST_FAILED";
        return error(status, reason);
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MissingRequestHeaderException.class,
            MethodArgumentTypeMismatchException.class})
    public ResponseEntity<R<Map<String, Object>>> invalid(Exception ignored) { return error(400, "INVALID_REQUEST"); }

    @ExceptionHandler(org.springframework.web.HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<R<Map<String, Object>>> unsupportedMedia(Exception ignored) {
        return error(415, "UNSUPPORTED_MEDIA_TYPE");
    }

    private ResponseEntity<R<Map<String, Object>>> error(int status, String reason) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore())
                .body(R.of(status, reason, Map.of("error", Map.of("reason", reason, "retryable", false))));
    }
}
