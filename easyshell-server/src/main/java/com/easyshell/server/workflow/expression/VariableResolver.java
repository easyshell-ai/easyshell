package com.easyshell.server.workflow.expression;

import java.util.Optional;

/**
 * Single variable lookup interface for expressions and templates.
 *
 * <p>Implementations such as {@code VariableStore} enforce scope for
 * {@code run.input.*}, {@code run.workflowName|id|startedBy|triggerType},
 * {@code nodes.<key>.output.<path>}, {@code nodes.<key>.status|durationMs|attempt},
 * and {@code <outputVar>.<path>} (an alias for nodes.<key>.output, MF-11).</p>
 *
 * <p>Return {@link Optional#empty()} for a missing value. The evaluator decides
 * whether to report {@code REFERENCE_NOT_FOUND} or treat it as null. Do not silently
 * turn a missing value into an empty string.</p>
 */
public interface VariableResolver {

    Optional<Object> resolve(String path);
}
