package com.easyshell.server.workflow.engine;

/**
 * Node execution failure with a stable code for {@code workflow_node_run.error_message} and audit.
 *
 * <p>Code families: {@code PARAM_*} for out-of-bounds values, invalid slots, or
 * missing parameters (§2.4.5); {@code SUBSTITUTION_REJECTED} and
 * {@code PARAM_RAW_UNSAFE} for L3; {@code RISK_BLOCKED} for L4;
 * {@code NODE_TIMEOUT}; {@code APPROVAL_*}; {@code EXPRESSION_*} from
 * {@code ExpressionException}; and {@code TYPE_MISMATCH} (§2.7).</p>
 */
public class NodeFailedException extends RuntimeException {

    private final String code;

    public NodeFailedException(String code, String message) {
        super(message);
        this.code = code;
    }

    public NodeFailedException(String code, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
    }

    public String getCode() {
        return code;
    }
}
