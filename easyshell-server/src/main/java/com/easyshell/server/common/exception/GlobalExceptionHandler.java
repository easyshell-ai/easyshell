package com.easyshell.server.common.exception;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.easyshell.server.common.exception.WorkflowRiskBlockedException;
import com.easyshell.server.common.exception.WorkflowValidationFailedException;
import com.easyshell.server.common.exception.WorkflowVersionConflictException;
import com.easyshell.server.common.result.R;
import com.easyshell.server.model.vo.WorkflowRiskBlockedVO;
import com.easyshell.server.model.vo.WorkflowValidateResultVO;
import com.easyshell.server.model.vo.WorkflowVersionConflictVO;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authorization.AuthorizationDeniedException;
import org.springframework.web.servlet.resource.NoResourceFoundException;
import org.springframework.validation.BindException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    /** Existing services prefix stable codes before a human-readable detail; expose the code separately. */
    private static final Pattern LEADING_ERROR_CODE = Pattern.compile("^([A-Z][A-Z0-9_]{2,})(?::|\\b)");

    /**
     * Business failures carry the HTTP status they should surface with. Returning HTTP 200
     * with code=401 in the body hides brute force and authorization failures from any
     * monitoring that looks at status codes; the body still carries the full envelope so the
     * frontend can show the message.
     */
    @ExceptionHandler(BusinessException.class)
    public ResponseEntity<R<Void>> handleBusinessException(BusinessException e) {
        log.warn("Business exception: {}", e.getMessage());
        String errorCode = e.getErrorCode() != null ? e.getErrorCode() : deriveErrorCode(e.getMessage());
        R<Void> body = R.fail(e.getCode(), e.getMessage(), errorCode);
        HttpStatus status = resolveStatus(e.getCode());
        // Pre-stream failures are JSON errors even when the caller accepts SSE only.
        // Without an explicit type, MVC tries to negotiate the error envelope as SSE.
        return ResponseEntity.status(status)
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON).body(body);
    }

    @ExceptionHandler(AuthorizationDeniedException.class)
    public ResponseEntity<R<Void>> handleAuthorizationDenied(AuthorizationDeniedException e) {
        log.warn("Authorization denied: {}", e.getMessage());
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(R.fail(403, "Access denied", "ACCESS_DENIED"));
    }

    /**
     * Return HTTP 409 with the available draft conflict actions (§6.1).
     * Exclude definition content so another user's draft is not disclosed.
     */
    @ExceptionHandler(WorkflowVersionConflictException.class)
    public ResponseEntity<R<WorkflowVersionConflictVO>> handleVersionConflict(
            WorkflowVersionConflictException e) {
        log.warn("Workflow draft version conflict: {}", e.getMessage());
        R<WorkflowVersionConflictVO> body = R.of(409,
                "VERSION_CONFLICT: " + e.getConflict().getMessage(), e.getConflict());
        body.setErrorCode("VERSION_CONFLICT");
        return ResponseEntity.status(HttpStatus.CONFLICT).body(body);
    }

    /**
     * Publish validation failed: HTTP 422 with issues[] (§6.1 and §6.2, WORKFLOW_VALIDATION_FAILED).
     */
    @ExceptionHandler(WorkflowValidationFailedException.class)
    public ResponseEntity<R<WorkflowValidateResultVO>> handleValidationFailed(
            WorkflowValidationFailedException e) {
        log.warn("Workflow validation failed: {}", e.getMessage());
        R<WorkflowValidateResultVO> body = R.of(422, e.getMessage(), e.getResult());
        body.setErrorCode("WORKFLOW_VALIDATION_FAILED");
        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY).body(body);
    }

    /**
     * Return the risk level and matched patterns without the original command text.
     * Use HTTP 200 with envelope code 449, matching TaskController.
     */
    @ExceptionHandler(WorkflowRiskBlockedException.class)
    public ResponseEntity<R<WorkflowRiskBlockedVO>> handleRiskBlocked(WorkflowRiskBlockedException e) {
        log.warn("Workflow risk gate blocked: {}", e.getMessage());
        R<WorkflowRiskBlockedVO> body = R.of(449, e.getMessage(), e.getBlocked());
        body.setErrorCode("WORKFLOW_RISK_BLOCKED");
        return ResponseEntity.ok(body);
    }

    /** Active jobs block destructive host actions/deletion unless the caller sets force. */
    @ExceptionHandler(ActiveTasksException.class)
    public ResponseEntity<R<java.util.Map<String, Object>>> handleActiveTasks(ActiveTasksException e) {
        log.warn("Host lifecycle operation blocked: {}", e.getMessage());
        R<java.util.Map<String, Object>> body = R.of(e.getCode(), e.getMessage(),
                java.util.Map.of("count", e.getCount()));
        body.setErrorCode(e.getErrorCode());
        return ResponseEntity.status(HttpStatus.CONFLICT).body(body);
    }

    private static String deriveErrorCode(String message) {
        if (message == null) return null;
        Matcher matcher = LEADING_ERROR_CODE.matcher(message.trim());
        return matcher.find() ? matcher.group(1) : null;
    }

    private static HttpStatus resolveStatus(int code) {
        if (code >= 400 && code <= 599) {
            try {
                return HttpStatus.valueOf(code);
            } catch (IllegalArgumentException ignored) {
                // fall through
            }
        }
        return HttpStatus.OK;
    }

    /** Unknown path or endpoint: 404, not an internal error. */
    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<R<Void>> handleNoResource(NoResourceFoundException e) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(R.fail(404, "Not found", "NOT_FOUND"));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public R<Void> handleValidationException(MethodArgumentNotValidException e) {
        String message = e.getBindingResult().getFieldErrors().stream()
                .map(error -> error.getField() + ": " + error.getDefaultMessage())
                .reduce((a, b) -> a + "; " + b)
                .orElse("Validation failed");
        return R.fail(400, message);
    }

    @ExceptionHandler(BindException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public R<Void> handleBindException(BindException e) {
        String message = e.getFieldErrors().stream()
                .map(error -> error.getField() + ": " + error.getDefaultMessage())
                .reduce((a, b) -> a + "; " + b)
                .orElse("Bind failed");
        return R.fail(400, message);
    }

    /** Missing or malformed query parameters are caller errors, never internal failures. */
    @ExceptionHandler(MissingServletRequestParameterException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public R<Void> handleMissingParameter(MissingServletRequestParameterException e) {
        return R.fail(400, "Missing required parameter: " + e.getParameterName());
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public R<Void> handleParameterType(MethodArgumentTypeMismatchException e) {
        return R.fail(400, "Invalid parameter: " + e.getName());
    }

    @ExceptionHandler(org.springframework.http.converter.HttpMessageNotReadableException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public R<Void> handleMalformedBody() {
        return R.fail(400, "Invalid request body");
    }

    @ExceptionHandler(Exception.class)
    @ResponseStatus(HttpStatus.INTERNAL_SERVER_ERROR)
    public R<Void> handleException(Exception e) {
        log.error("Unexpected exception", e);
        return R.fail("Internal server error");
    }
}
