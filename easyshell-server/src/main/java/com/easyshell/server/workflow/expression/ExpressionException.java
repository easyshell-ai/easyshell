package com.easyshell.server.workflow.expression;

import lombok.Getter;

/**
 * Expression evaluation failure. Callers fail closed when a condition cannot be evaluated.
 *
 * <p>{@link ExpressionEvaluator#evaluate} raises this exception rather than coercing
 * invalid input. The caller marks the edge as unavailable and retains the relevant warning.</p>
 */
@Getter
public class ExpressionException extends RuntimeException {

    /** Syntax error, including excessive length or depth and disallowed tokens. */
    public static final String SYNTAX = "EXPRESSION_SYNTAX_ERROR";

    /** Referenced variable does not exist. Failed upstream nodes provide no variable (§2.2, item 1). */
    public static final String REFERENCE_NOT_FOUND = "EXPRESSION_REFERENCE_NOT_FOUND";

    /** Type mismatch with no supported explicit conversion. */
    public static final String TYPE_MISMATCH = "EXPRESSION_TYPE_MISMATCH";

    /** Resource limit exceeded (expression length or AST depth). */
    public static final String LIMIT = "EXPRESSION_LIMIT_EXCEEDED";

    /** Disallowed token, for example Runtime, ProcessBuilder, now(), or random() (defense in depth). */
    public static final String FORBIDDEN = "EXPRESSION_FORBIDDEN_TOKEN";

    private final String code;

    public ExpressionException(String code, String message) {
        super(message);
        this.code = code;
    }

    public ExpressionException(String code, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
    }
}
