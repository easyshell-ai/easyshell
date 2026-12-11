package com.easyshell.server.workflow.node;

import com.easyshell.server.workflow.engine.NodeFailedException;
import com.easyshell.server.workflow.expression.ExpressionEvaluator;
import com.easyshell.server.workflow.expression.ExpressionException;
import com.easyshell.server.workflow.expression.VariableResolver;
import com.easyshell.server.workflow.graph.ValidationIssue;
import com.easyshell.server.workflow.model.WorkflowNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Shared parser for Transform's {@code config.mappings} and End's {@code config.outputs}.
 *
 * <p>A standalone {@code ${path}} preserves the resolved type, including arrays,
 * objects, numbers, and booleans (§2.5). Otherwise use
 * {@code expressionEvaluator.renderTemplate}. A missing reference raises
 * {@code ExpressionException} with REFERENCE_NOT_FOUND; executors wrap it as
 * {@link NodeFailedException} without changing its code.</p>
 */
final class MappingRows {

    /** Transform mapping names use lowercase identifiers so they are unambiguous in JSONPath and templates. */
    static final Pattern NAME_PATTERN = Pattern.compile("^[a-z][a-z0-9_]{0,63}$");

    private static final Pattern EXACT_TEMPLATE = Pattern.compile("^\\$\\{([^{}]+)}$");

    private MappingRows() {
    }

    record Row(String name, String value) {
    }

    /**
     * Validate configuration and return only structurally valid rows. Report problems in issues.
     *
     * @param namePattern required name format, or null to require only a nonblank name
     * @param minRows minimum row count (End allows zero)
     * @param maxRows maximum row count (at most 50)
     * @param valueNonBlank whether a value must be nonblank
     */
    static List<Row> validate(WorkflowNode node, String configKey, String label,
                              Pattern namePattern, int minRows, int maxRows, boolean valueNonBlank,
                              ValidationIssue.Sink issues) {
        Object raw = node.getConfig() == null ? null : node.getConfig().get(configKey);
        List<?> list;
        if (raw == null) {
            list = List.of();   // Default to an empty array. End allows no output mappings; Transform fails its minimum row count.
        } else if (raw instanceof List<?> value) {
            list = value;
        } else {
            issues.error("NODE_CONFIG_INVALID",
                    label + " 的 " + configKey + " 必须是数组", node.getKey());
            return List.of();
        }
        if (list.size() > maxRows) {
            issues.error("NODE_CONFIG_INVALID",
                    label + " 的 " + configKey + " 最多 " + maxRows + " 行，实际 " + list.size(),
                    node.getKey());
        }
        if (list.size() < minRows) {
            issues.error("NODE_CONFIG_INVALID",
                    label + " 的 " + configKey + " 至少 " + minRows + " 行，实际 " + list.size(),
                    node.getKey());
        }
        List<Row> rows = new ArrayList<>();
        Set<String> names = new LinkedHashSet<>();
        int index = 0;
        for (Object item : list) {
            index++;
            if (!(item instanceof Map<?, ?> map)) {
                issues.error("NODE_CONFIG_INVALID",
                        label + " 的 " + configKey + "[" + (index - 1) + "] 必须是对象 {name, value}",
                        node.getKey());
                continue;
            }
            Object rawName = map.get("name");
            Object rawValue = map.get("value");
            if (!(rawName instanceof String name) || name.isBlank()) {
                issues.error("NODE_CONFIG_INVALID",
                        label + " 的 " + configKey + "[" + (index - 1) + "].name 必须是非空字符串",
                        node.getKey());
                continue;
            }
            if (namePattern != null && !namePattern.matcher(name).matches()) {
                issues.error("NODE_CONFIG_INVALID",
                        label + " 的 " + configKey + "[" + (index - 1) + "].name '" + name
                                + "' 不合规：必须匹配 " + namePattern.pattern(),
                        node.getKey());
                continue;
            }
            if (!names.add(name)) {
                issues.error("NODE_CONFIG_INVALID",
                        label + " 的 " + configKey + " 存在重复 name: " + name, node.getKey());
                continue;
            }
            if (!(rawValue instanceof String value)) {
                issues.error("NODE_CONFIG_INVALID",
                        label + " 的 " + configKey + "[" + (index - 1) + "].value 必须是字符串",
                        node.getKey());
                continue;
            }
            if (valueNonBlank && value.isBlank()) {
                issues.error("NODE_CONFIG_INVALID",
                        label + " 的 " + configKey + "[" + (index - 1) + "].value 不能为空",
                        node.getKey());
                continue;
            }
            rows.add(new Row(name, value));
        }
        return rows;
    }

    /** Reuse the same validation at execution and reject any ERROR. */
    static List<Row> requireValid(WorkflowNode node, String configKey, String label,
                                  Pattern namePattern, int minRows, int maxRows, boolean valueNonBlank) {
        ValidationIssue.Sink sink = new ValidationIssue.Sink();
        List<Row> rows = validate(node, configKey, label, namePattern, minRows, maxRows,
                valueNonBlank, sink);
        if (sink.hasError()) {
            ValidationIssue first = sink.issues().stream()
                    .filter(i -> i.severity() == ValidationIssue.Severity.ERROR)
                    .findFirst().orElse(null);
            String message = first == null ? label + " 配置不合规" : first.message();
            throw new NodeFailedException("NODE_CONFIG_INVALID", message);
        }
        return rows;
    }

    /** Resolve all mappings. A missing reference raises {@link ExpressionException}. */
    static Map<String, Object> resolve(List<Row> rows, ExpressionEvaluator expressionEvaluator,
                                       VariableResolver resolver, Consumer<String> warnings) {
        Map<String, Object> output = new LinkedHashMap<>();
        for (Row row : rows) {
            output.put(row.name(), resolveValue(row.value(), expressionEvaluator, resolver, warnings));
        }
        return output;
    }

    /**
     * A single {@code ${path}} preserves its type. Interpolate all other values as templates.
     */
    static Object resolveValue(String template, ExpressionEvaluator expressionEvaluator,
                               VariableResolver resolver, Consumer<String> warnings) {
        if (template == null) {
            throw new ExpressionException(ExpressionException.REFERENCE_NOT_FOUND,
                    "映射值为 null");
        }
        Matcher exact = EXACT_TEMPLATE.matcher(template);
        if (exact.matches()) {
            String path = ExpressionEvaluator.normalizePath(exact.group(1).trim());
            Optional<Object> resolved = resolver.resolve(path);
            if (resolved.isEmpty()) {
                throw new ExpressionException(ExpressionException.REFERENCE_NOT_FOUND,
                        "引用的变量不存在: " + path);
            }
            return resolved.get();
        }
        // Preserve leading and trailing whitespace in other templates. The exact match uses the entire original string without trimming.
        return expressionEvaluator.renderTemplate(template, Map.of(), resolver, warnings);
    }
}
