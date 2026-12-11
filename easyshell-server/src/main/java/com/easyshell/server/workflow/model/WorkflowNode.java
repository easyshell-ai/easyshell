package com.easyshell.server.workflow.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Data;

import java.util.Map;

/**
 * A node in the definition_json nodes array. See design §4.1 for the frozen schema.
 *
 * <p>The server schema is authoritative and rejects unknown fields
 * ({@code ignoreUnknown = false}); the frontend types support editing.</p>
 */
@Data
@JsonIgnoreProperties(ignoreUnknown = false)
public class WorkflowNode {

    /** Stable graph ID matching ^[a-z][a-z0-9_]{0,63}$. */
    private String key;

    /** start / script-exec / transform / condition / ai-analyze / llm / classifier / code / approval / notify / wait / end */
    private String type;

    private String name;

    private Map<String, Object> position;

    /** Node-type-specific configuration; see §11.2 for each schema. */
    private Map<String, Object> config;

    /** Retry count, excluding the initial attempt. Defaults to zero. */
    private Integer retryMax;

    /** Base retry interval in seconds (default five). Backoff is interval * 2^(attempt-1), capped at 300 seconds with ±20% jitter. */
    private Integer retryIntervalSec;

    /** Node timeout in seconds. Null uses engine.default-node-timeout-sec. */
    private Integer timeoutSec;

    /** Policy for this node's own failure: abort by default, skip, partial, or compensate (M2). */
    private String onFailure;

    /** Alias for nodes.<key>.output. Publication fails if it conflicts with a nodeKey. */
    private String outputVar;

    /** Unsafe-value policy: reject by default, raw, or truncate (§2.4.5). */
    private String onUnsafeValue;

    /** Risk policy: block by default, allow_medium, or strict (§6.5.3). */
    private String riskPolicy;

    // ------------------------------------------------------------------
    // Convenience readers are not bean properties and do not enter the JSON.
    // ------------------------------------------------------------------

    public NodeType nodeType() {
        return NodeType.fromCode(type);
    }

    public int retryMaxOrDefault(int fallback) {
        return retryMax != null ? Math.max(0, retryMax) : fallback;
    }

    public int retryIntervalSecOrDefault(int fallback) {
        return retryIntervalSec != null && retryIntervalSec > 0 ? retryIntervalSec : fallback;
    }

    public int timeoutSecOrDefault(int fallback) {
        return timeoutSec != null && timeoutSec > 0 ? timeoutSec : fallback;
    }

    public String configString(String key) {
        return configString(key, null);
    }

    /** Read config as a string. Use ValueType's rendering rules for numbers and booleans, and preserve null. */
    public String configString(String key, String fallback) {
        Object value = config == null ? null : config.get(key);
        if (value == null) {
            return fallback;
        }
        if (value instanceof String s) {
            return s;
        }
        return ValueType.renderToString(value, null);
    }

    public int configInt(String key, int fallback) {
        Object value = config == null ? null : config.get(key);
        if (value instanceof Number n) {
            return n.intValue();
        }
        if (value instanceof String s) {
            try {
                return Integer.parseInt(s.trim());
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }
        return fallback;
    }

    /** Read a double from config. Missing or invalid input returns null so callers can distinguish it from zero. */
    public Double configDouble(String key) {
        Object value = config == null ? null : config.get(key);
        if (value instanceof Number n) {
            return n.doubleValue();
        }
        if (value instanceof String s) {
            try {
                return Double.parseDouble(s.trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    public boolean configBoolean(String key, boolean fallback) {
        Object value = config == null ? null : config.get(key);
        if (value instanceof Boolean b) {
            return b;
        }
        if (value instanceof String s) {
            return Boolean.parseBoolean(s.trim());
        }
        return fallback;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> configMap(String key) {
        Object value = config == null ? null : config.get(key);
        return value instanceof Map<?, ?> m ? (Map<String, Object>) m : null;
    }

    @SuppressWarnings("unchecked")
    public java.util.List<Object> configList(String key) {
        Object value = config == null ? null : config.get(key);
        return value instanceof java.util.List<?> l ? (java.util.List<Object>) l : null;
    }
}
