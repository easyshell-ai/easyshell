package com.easyshell.server.workflow.model;

import java.util.List;
import java.util.Map;

/**
 * Workflow type system (§2.7): string, number, boolean, and JSON in M1.
 *
 * <p>Do not silently truncate or convert. Validate host lists before execution
 * and include nodeKey, attempt, and runId on errors. There are two explicit
 * conversions: a condition may compare a number to a numeric string as numbers;
 * template rendering converts numbers and booleans to strings. Null renders as
 * an empty string with a warning; L1 then rejects that string with PARAM_UNSAFE.</p>
 */
public enum ValueType {

    STRING("string"),
    NUMBER("number"),
    BOOLEAN("boolean"),
    JSON("json");

    private final String code;

    ValueType(String code) {
        this.code = code;
    }

    public String code() {
        return code;
    }

    /** Convert VariableSpec.type to an enum. Unknown types return null and become an ERROR at publication. */
    public static ValueType fromSpec(String code) {
        if (code == null) {
            return null;
        }
        return switch (code) {
            case "string" -> STRING;
            case "number" -> NUMBER;
            case "boolean" -> BOOLEAN;
            case "json" -> JSON;
            default -> null;
        };
    }

    /**
     * Check whether a value belongs to this type.
     *
     * @return null if valid, otherwise a description of the actual value for the error message
     */
    public String validate(Object value) {
        return switch (this) {
            case STRING -> value instanceof String ? null : "expected string, actual " + describe(value);
            case NUMBER -> asDouble(value) != null ? null : "expected number, actual " + describe(value);
            case BOOLEAN -> value instanceof Boolean ? null : "expected boolean, actual " + describe(value);
            case JSON -> (value instanceof Map<?, ?> || value instanceof List<?>) || (value instanceof String s && looksLikeJson(s))
                    ? null
                    : "expected json, actual " + describe(value);
        };
    }

    /** Normalize an input to Double, Boolean, String, or parsed JSON as appropriate. Return null for invalid input. */
    public Object normalize(Object value) {
        return switch (this) {
            case STRING -> value instanceof String s ? s : null;
            case NUMBER -> asDouble(value);
            case BOOLEAN -> value instanceof Boolean b ? b : null;
            case JSON -> {
                if (value instanceof Map<?, ?> || value instanceof List<?>) {
                    yield value;
                }
                if (value instanceof String s && looksLikeJson(s)) {
                    try {
                        yield new com.fasterxml.jackson.databind.ObjectMapper().readTree(s);
                    } catch (Exception e) {
                        yield null;
                    }
                }
                yield null;
            }
        };
    }

    private static boolean looksLikeJson(String s) {
        String t = s.trim();
        return (t.startsWith("{") && t.endsWith("}")) || (t.startsWith("[") && t.endsWith("]"));
    }

    /** Human-readable value description for errors. Never interpret the value as a command or expression. */
    public static String describe(Object value) {
        if (value == null) {
            return "null";
        }
        if (value instanceof String s) {
            return "string (\"" + (s.length() > 64 ? s.substring(0, 64) + "..." : s) + "\")";
        }
        if (value instanceof Boolean b) {
            return "boolean (" + b + ")";
        }
        if (value instanceof Number n) {
            return "number (" + n + ")";
        }
        if (value instanceof Map<?, ?>) {
            return "json(object)";
        }
        if (value instanceof List<?>) {
            return "json(array)";
        }
        return value.getClass().getSimpleName();
    }

    /**
     * Try to read a double. Explicit conversion 1 allows numeric strings in numeric
     * comparisons. NaN and infinity are invalid (§2.7).
     */
    public static Double asDouble(Object value) {
        if (value instanceof Number n) {
            double d = n.doubleValue();
            return Double.isFinite(d) ? d : null;
        }
        if (value instanceof String s) {
            String t = s.trim();
            if (t.isEmpty()) {
                return null;
            }
            try {
                double d = Double.parseDouble(t);
                return Double.isFinite(d) ? d : null;
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }

    /**
     * Convert a value to a template string (explicit conversion 2).
     *
     * @param warnings optional warning collector; rendering null as an empty string adds a warning
     */
    public static String renderToString(Object value, List<String> warnings) {
        if (value == null) {
            if (warnings != null) {
                warnings.add("变量值为 null，已渲染为空串（该空串随后会被值策略拒绝）");
            }
            return "";
        }
        if (value instanceof String s) {
            return s;
        }
        if (value instanceof Boolean b) {
            return b.toString();
        }
        if (value instanceof Number n) {
            if (n instanceof Double d) {
                if (Double.isFinite(d) && d == Math.floor(d) && Math.abs(d) < 1e15) {
                    return String.valueOf(d.longValue());
                }
                return d.toString();
            }
            if (n instanceof Float f) {
                double d = f.doubleValue();
                if (d == Math.floor(d) && Math.abs(d) < 1e15) {
                    return String.valueOf((long) d);
                }
                return Float.toString(f);
            }
            return n.toString();
        }
        // Serialize JSON values compactly so downstream nodes can read them with JsonPath as needed.
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(value);
        } catch (Exception e) {
            return String.valueOf(value);
        }
    }
}
