package com.easyshell.server.workflow.node;

import com.easyshell.server.workflow.engine.NodeContext;
import com.easyshell.server.workflow.expression.ExpressionEvaluator;
import com.easyshell.server.workflow.expression.ExpressionException;
import com.easyshell.server.workflow.model.ValueType;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Template resolution for LLM, classifier, and code nodes. Match static reference detection in ai-analyze and DagValidator.
 *
 * <p>Resolve a plain path without {@code ${}} and stringify its value. Otherwise
 * use {@link ExpressionEvaluator#renderTemplate}. For code inputs, preserve the
 * original number, boolean, or JSON type when the entire string is {@code ${path}}.</p>
 */
final class NodeTemplateResolver {

    /** Keep aligned with DagValidator.PURE_PATH. */
    private static final Pattern PURE_PATH = Pattern.compile(
            "^[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)+$");

    private static final Pattern EXACT_TEMPLATE = Pattern.compile("^\\$\\{([^{}]+)}$");

    private NodeTemplateResolver() {
    }

    static String resolveText(String template, NodeContext ctx, ExpressionEvaluator evaluator) {
        String source = template == null ? "" : template;
        String trimmed = source.trim();
        if (!source.contains("${") && PURE_PATH.matcher(trimmed).matches()) {
            String path = ExpressionEvaluator.normalizePath(trimmed);
            Object value = ctx.resolver().resolve(path)
                    .orElseThrow(() -> new ExpressionException(ExpressionException.REFERENCE_NOT_FOUND,
                            "引用的变量不存在: " + path));
            List<String> warnings = new ArrayList<>();
            String rendered = ValueType.renderToString(value, warnings);
            warnings.forEach(ctx.variables()::addWarning);
            return rendered;
        }
        return evaluator.renderTemplate(source, Map.of(), ctx.resolver(), ctx.variables()::addWarning);
    }

    /**
     * For a code input consisting only of {@code ${path}}, preserve its type.
     * Render all other templates and literals as strings.
     */
    static Object resolveValue(String template, NodeContext ctx, ExpressionEvaluator evaluator) {
        String source = template == null ? "" : template;
        Matcher exact = EXACT_TEMPLATE.matcher(source.trim());
        if (exact.matches()) {
            String path = ExpressionEvaluator.normalizePath(exact.group(1).trim());
            return ctx.resolver().resolve(path)
                    .orElseThrow(() -> new ExpressionException(ExpressionException.REFERENCE_NOT_FOUND,
                            "引用的变量不存在: " + path));
        }
        return evaluator.renderTemplate(source, Map.of(), ctx.resolver(), ctx.variables()::addWarning);
    }
}
