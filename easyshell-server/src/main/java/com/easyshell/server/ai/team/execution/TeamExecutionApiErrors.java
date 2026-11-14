package com.easyshell.server.ai.team.execution;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.result.R;
import com.easyshell.server.ai.team.service.TeamFailure;
import org.springframework.core.annotation.Order;
import org.springframework.http.*;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

/** Fixed team protocol errors; higher priority than the application's catch-all advice. */
@Order(-100)
@RestControllerAdvice(assignableTypes = TeamExecutionController.class)
public class TeamExecutionApiErrors {
    public record Error(String reason, boolean retryable) {}
    public record ErrorData(Error error) {}

    @ExceptionHandler(BusinessException.class)
    public ResponseEntity<R<ErrorData>> business(BusinessException failure) {
        int status = failure.getCode() >= 400 && failure.getCode() <= 599 ? failure.getCode() : 500;
        String reason = failure instanceof TeamFailure && failure.getMessage() != null
                && failure.getMessage().matches("[A-Z][A-Z0-9_]{0,95}") ? failure.getMessage()
                : status == 401 ? "AUTH_REQUIRED" : status == 403 ? "ACTOR_INELIGIBLE" : "REQUEST_FAILED";
        return error(status, reason);
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class,
            MissingServletRequestParameterException.class})
    public ResponseEntity<R<ErrorData>> invalid(Exception ignored) { return error(400, "INVALID_REQUEST"); }

    private ResponseEntity<R<ErrorData>> error(int status, String reason) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore())
                .body(R.of(status, reason, new ErrorData(new Error(reason, false))));
    }
}
