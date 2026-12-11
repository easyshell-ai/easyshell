package com.easyshell.server.common.exception;

import com.easyshell.server.model.vo.WorkflowValidateResultVO;
import lombok.Getter;

/**
 * Publish validation failed because of an ERROR-level issue (§6.1, POST /{id}/publish).
 *
 * <p>HTTP 422 with structured {@code issues[]} for the frontend issues panel.
 * Include only severity, code, and human-readable message; exclude script text
 * and parameter values.</p>
 */
@Getter
public class WorkflowValidationFailedException extends RuntimeException {

    private final WorkflowValidateResultVO result;

    public WorkflowValidationFailedException(WorkflowValidateResultVO result) {
        super("WORKFLOW_VALIDATION_FAILED: 发布校验存在 "
                + result.getIssues().stream()
                .filter(i -> "ERROR".equals(i.getSeverity())).count() + " 个 ERROR");
        this.result = result;
    }
}
