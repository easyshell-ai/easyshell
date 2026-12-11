package com.easyshell.server.workflow.engine;

import com.easyshell.server.workflow.expression.ExpressionEvaluator;
import com.easyshell.server.workflow.expression.VariableResolver;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Workflow variable store for scalar data and the interim artifact-reference representation.
 *
 * <p>Channel boundaries (§2.1 and §2.10):</p>
 * <ul>
 *   <li>A node's complete JSON output is available in memory and in
 *       {@code workflow_node_run.output_json} up to 262144 UTF-8 bytes. Oversized
 *       output fails explicitly. Downstream nodes and recovery use complete output,
 *       never the bounded {@code workflow_run.variables_json} display snapshot.</li>
 *   <li>M1 represents artifact references with the preview, {@code output_json},
 *       and {@code output_sha256}. It does not create a separate artifact table or
 *       store handles. {@code artifact_ids} remains empty until M2 (X15).</li>
 *   <li>M1 has no write-only secret channel (X13). The agent payload carries only
 *       the script and cannot securely carry a separate secret value.</li>
 * </ul>
 *
 * <p>Publication allows at most one writer for each outputVar (§2.8). As a
 * fallback, a later write to the same key replaces the previous one and records a
 * warning; M2 merge policies (last-write-wins, array-append, and join) are not implemented.</p>
 *
 * <p>{@code run.input.*} and {@code run.*} metadata are read-only. Only
 * descendants may read a node's output. Publication validates the ancestor relation,
 * and {@code NodeContext} exposes only ancestor outputs at runtime.
 * The old global {@code vars.*} namespace was removed.</p>
 */
public class VariableStore implements VariableResolver {

    // A pre-created public handle stays stable while the complete recovered state is
    // published in one volatile write. Candidate stores are never themselves handles.
    private volatile VariableStore initializedState;

    boolean isInitialized() {
        return initializedState != null;
    }

    void publishInitialized(VariableStore candidate) {
        if (candidate == this || candidate.initializedState != null) {
            throw new IllegalArgumentException("invalid initialization candidate");
        }
        initializedState = candidate;
    }

    /** Inline scalar threshold in UTF-8 bytes (§2.10). */
    public static final long INLINE_THRESHOLD = 8192L;

    /** Maximum UTF-8 JSON size for complete persisted node output. Reject larger output. */
    public static final long MAX_VALUE = 262144L;

    /** Maximum size of the complete variables_json snapshot. */
    public static final long SNAPSHOT_LIMIT = 524288L;

    /** A preview keeps the first 6 KB and last 2 KB. */
    private static final int PREVIEW_HEAD = 6144;
    private static final int PREVIEW_TAIL = 2048;

    /** End-node run output limit in UTF-8 bytes. Store a valid object and mark it truncated if it exceeds the limit. */
    public static final int RUN_OUTPUT_MAX_BYTES = 65536;

    private final Map<String, Object> scalars = new ConcurrentHashMap<>();
    private final Map<String, StoredOutput> nodeOutputs = new ConcurrentHashMap<>();
    private final Map<String, String> outputVarWriters = new ConcurrentHashMap<>();
    private final Map<String, String> nodeStatuses = new ConcurrentHashMap<>();
    private final Map<String, Long> nodeDurations = new ConcurrentHashMap<>();
    private final Map<String, Integer> nodeAttempts = new ConcurrentHashMap<>();
    private final Map<String, Object> runMetadata = new ConcurrentHashMap<>();
    private final List<String> warnings;
    private final Object warningLock;

    /**
     * Complete End-node output for {@code workflow_run.output_json}. This separate
     * channel prevents the 8192-byte preview limit for ordinary nodes from cutting a larger End output into invalid JSON.
     */
    private final java.util.concurrent.atomic.AtomicReference<Object> runOutput =
            new java.util.concurrent.atomic.AtomicReference<>();

    public VariableStore() {
        this.warnings = new ArrayList<>();
        this.warningLock = new Object();
    }

    /** Stored representation of node output. */
    public record StoredOutput(String nodeKey, String json, Object value, boolean truncated,
                               long sizeBytes, String sha256, String previewSha256) {
    }

    /** End-of-wave snapshot */
    public record Snapshot(String json, boolean truncated) {
    }

    // ==================================================================
    // Write
    // ==================================================================

    public void putInput(String name, Object value) {
        VariableStore state = initializedState;
        if (state != null) { state.putInput(name, value); return; }
        if (value != null) {
            scalars.put("run.input." + name, value);
        }
    }

    public void putRunMetadata(String key, Object value) {
        VariableStore state = initializedState;
        if (state != null) { state.putRunMetadata(key, value); return; }
        if (key != null && value != null) {
            runMetadata.put(key, value);
        }
    }

    /**
     * Set End-node output specifically for workflow_run.output_json.
     *
     * <p>Unlike the 8 KB preview recorded by {@link #putNodeOutput}, this keeps the
     * complete object. Above {@link #RUN_OUTPUT_MAX_BYTES}, store a valid replacement
     * object and warn so API clients can still parse it as an object.</p>
     */
    public void setRunOutput(Object value) {
        VariableStore state = initializedState;
        if (state != null) { state.setRunOutput(value); return; }
        if (value == null) {
            return;
        }
        String json = toJson(value);
        long sizeBytes = serializedBytes(value);
        if (sizeBytes > RUN_OUTPUT_MAX_BYTES) {
            Map<String, Object> capped = new LinkedHashMap<>();
            capped.put("_truncated", true);
            capped.put("message", "运行输出超过 " + RUN_OUTPUT_MAX_BYTES + " 字节上限，已截断");
            // Budget the serialized wrapper, including escaping and multibyte code points.
            int low = 0;
            int high = Math.min(json.codePointCount(0, json.length()), RUN_OUTPUT_MAX_BYTES);
            while (low < high) {
                int mid = low + (high - low + 1) / 2;
                capped.put("preview", json.substring(0, json.offsetByCodePoints(0, mid)));
                if (serializedBytes(capped) <= RUN_OUTPUT_MAX_BYTES) low = mid;
                else high = mid - 1;
            }
            capped.put("preview", json.substring(0, json.offsetByCodePoints(0, low)));
            addWarning("运行输出超过 " + RUN_OUTPUT_MAX_BYTES + " 字节，已截断 preview");
            runOutput.set(capped);
            return;
        }
        runOutput.set(value);
    }

    public Object runOutput() {
        VariableStore state = initializedState;
        if (state != null) return state.runOutput();
        return runOutput.get();
    }

    /** Record node output through the scalar/reference channel, including truncation and its fingerprint. */
    public StoredOutput putNodeOutput(String nodeKey, String outputVar, Object value) {
        VariableStore state = initializedState;
        if (state != null) return state.putNodeOutput(nodeKey, outputVar, value);
        String json = toJson(value);
        // Bound the exact UTF-8 JSON persisted in the existing MEDIUMTEXT column.
        long sizeBytes = json.getBytes(StandardCharsets.UTF_8).length;
        if (sizeBytes > MAX_VALUE) {
            throw new NodeFailedException("NODE_OUTPUT_TOO_LARGE", "节点完整输出超过 262144 UTF-8 字节上限");
        }
        boolean truncated = false;
        String storedJson = json;
        Object storedValue = value;
        StoredOutput output = new StoredOutput(nodeKey, storedJson, storedValue, truncated, sizeBytes,
                sha256(json.getBytes(StandardCharsets.UTF_8)),
                truncated ? sha256(storedJson.getBytes(StandardCharsets.UTF_8)) : null);
        nodeOutputs.put(nodeKey, output);
        // ConcurrentHashMap rejects null values. Null output is equivalent to absent output, including when the upstream node failed (§2.2).
        // Skip the write so readers see an empty value and can fail closed.
        if (storedValue != null) {
            scalars.put("nodes." + nodeKey + ".output", storedValue);
        }
        if (outputVar != null && !outputVar.isBlank()) {
            String previous = outputVarWriters.put(outputVar, nodeKey);
            if (previous != null && !previous.equals(nodeKey)) {
                addWarning("outputVar '" + outputVar + "' 出现并发写者（" + previous + " / " + nodeKey
                        + "），M1 取后写者；fan-in 合并策略在 M2");
            }
            if (storedValue != null) {
                scalars.put(outputVar, storedValue);
            }
        }
        return output;
    }

    public void putNodeStatus(String nodeKey, String status, Long durationMs, Integer attempt) {
        VariableStore state = initializedState;
        if (state != null) { state.putNodeStatus(nodeKey, status, durationMs, attempt); return; }
        if (status != null) {
            nodeStatuses.put(nodeKey, status);
        }
        if (durationMs != null) {
            nodeDurations.put(nodeKey, durationMs);
        }
        if (attempt != null) {
            nodeAttempts.put(nodeKey, attempt);
        }
    }

    public StoredOutput nodeOutput(String nodeKey) {
        VariableStore state = initializedState;
        if (state != null) return state.nodeOutput(nodeKey);
        return nodeOutputs.get(nodeKey);
    }

    // ==================================================================
    // Reads through VariableResolver
    // ==================================================================

    @Override
    public Optional<Object> resolve(String path) {
        VariableStore state = initializedState;
        if (state != null) return state.resolve(path);
        if (path == null || path.isBlank()) {
            return Optional.empty();
        }
        String normalized = ExpressionEvaluator.normalizePath(path);
        String[] segments = normalized.split("\\.");
        if (segments.length == 0) {
            return Optional.empty();
        }
        // run.input.<name>
        if ("run".equals(segments[0])) {
            if (segments.length >= 3 && "input".equals(segments[1])) {
                String inputPath = normalized.substring("run.input.".length());
                int dot = inputPath.indexOf('.');
                int bracket = inputPath.indexOf('[');
                int boundary = dot < 0 ? bracket : bracket < 0 ? dot : Math.min(dot, bracket);
                if (boundary < 0) return Optional.ofNullable(scalars.get("run.input." + inputPath));
                Object value = scalars.get("run.input." + inputPath.substring(0, boundary));
                if (value == null) return Optional.empty();
                String remainder = inputPath.substring(boundary);
                return Optional.ofNullable(ExpressionEvaluator.readJsonPath(toJson(value), "$" + remainder));
            }
            if (segments.length == 2) {
                return Optional.ofNullable(runMetadata.get("run." + segments[1]));
            }
            return Optional.empty();
        }
        // nodes.<key>.output[.<path>] / nodes.<key>.status|durationMs|attempt
        if ("nodes".equals(segments[0]) && segments.length >= 3) {
            String nodeKey = segments[1];
            String field = segments[2];
            if ("output".equals(field)) {
                StoredOutput output = nodeOutputs.get(nodeKey);
                if (output == null) {
                    return Optional.empty();
                }
                if (segments.length == 3) {
                    return Optional.ofNullable(output.value());
                }
                String rest = String.join(".", List.of(segments).subList(3, segments.length));
                return Optional.ofNullable(ExpressionEvaluator.readJsonPath(output.json(), rest));
            }
            if ("status".equals(field) && segments.length == 3) {
                return Optional.ofNullable(nodeStatuses.get(nodeKey));
            }
            if ("durationMs".equals(field) && segments.length == 3) {
                return Optional.ofNullable(nodeDurations.get(nodeKey));
            }
            if ("attempt".equals(field) && segments.length == 3) {
                return Optional.ofNullable(nodeAttempts.get(nodeKey));
            }
            return Optional.empty();
        }
        // An outputVar alias always refers to the same value as nodes.<key>.output (MF-11).
        if (segments.length >= 1) {
            String alias = segments[0];
            String nodeKey = outputVarWriters.get(alias);
            if (nodeKey != null) {
                StoredOutput output = nodeOutputs.get(nodeKey);
                if (output == null) {
                    return Optional.empty();
                }
                if (segments.length == 1) {
                    return Optional.ofNullable(output.value());
                }
                String rest = String.join(".", List.of(segments).subList(1, segments.length));
                return Optional.ofNullable(ExpressionEvaluator.readJsonPath(output.json(), rest));
            }
        }
        return Optional.empty();
    }

    /** Snapshot isolation in {@link #createSnapshot} lets a node read only outputs from its topological predecessors. */
    // ==================================================================
    // Snapshot
    // ==================================================================

    /**
     * Take an immutable snapshot before executing a node (§2.2). It contains only
     * ancestor outputs, excluding the node's own output, peers in the same wave, and unrelated nodes.
     */
    public VariableStore createSnapshot(java.util.Set<String> ancestorKeys) {
        VariableStore state = initializedState;
        if (state != null) return state.createSnapshot(ancestorKeys);
        VariableStore snapshot = new VariableStore();
        this.scalars.forEach((key, value) -> {
            if (key.startsWith("run.input.") || key.startsWith("nodes.")) {
                String nodeKey = key.startsWith("nodes.") ? key.substring(6).split("\\.")[0] : null;
                if (nodeKey == null || ancestorKeys.contains(nodeKey)) {
                    snapshot.scalars.put(key, value);
                }
            } else {
                // Copy an outputVar alias only if its writer is an ancestor.
                String writer = outputVarWriters.get(key);
                if (writer == null || ancestorKeys.contains(writer)) {
                    snapshot.scalars.put(key, value);
                }
            }
        });
        this.nodeOutputs.forEach((key, value) -> {
            if (ancestorKeys.contains(key)) {
                snapshot.nodeOutputs.put(key, value);
            }
        });
        this.outputVarWriters.forEach((alias, writer) -> {
            if (ancestorKeys.contains(writer)) {
                snapshot.outputVarWriters.put(alias, writer);
            }
        });
        this.nodeStatuses.forEach(snapshot.nodeStatuses::put);
        this.nodeDurations.forEach(snapshot.nodeDurations::put);
        this.nodeAttempts.forEach(snapshot.nodeAttempts::put);
        snapshot.runMetadata.putAll(this.runMetadata);
        return snapshot;
    }

    /** Call only after a successful attempt's terminal transaction commits. Do not serialize the preview again. */
    synchronized void mergeAttempt(VariableStore attempt, String nodeKey) {
        VariableStore state = initializedState;
        if (state != null) { state.mergeAttempt(attempt, nodeKey); return; }
        StoredOutput output = attempt.nodeOutputs.get(nodeKey);
        if (output != null) {
            nodeOutputs.put(nodeKey, output);
            if (output.value() != null) {
                scalars.put("nodes." + nodeKey + ".output", output.value());
            }
            attempt.outputVarWriters.forEach((alias, writer) -> {
                if (nodeKey.equals(writer)) {
                    String previous = outputVarWriters.put(alias, writer);
                    if (previous != null && !previous.equals(writer)) {
                        addWarning("outputVar '" + alias + "' 出现并发写者（" + previous + " / " + writer
                                + "），M1 取后写者；fan-in 合并策略在 M2");
                    }
                    if (output.value() != null) {
                        scalars.put(alias, output.value());
                    }
                }
            });
        }
        if (attempt.runOutput() != null) {
            runOutput.set(attempt.runOutput());
        }
    }

    /** Full end-of-wave snapshot persisted in workflow_run.variables_json. */
    public Snapshot snapshot() {
        VariableStore state = initializedState;
        if (state != null) return state.snapshot();
        Map<String, Object> all = new LinkedHashMap<>();
        all.putAll(runMetadata);
        scalars.forEach((key, value) -> all.put(key, value));
        String json = toJson(all);
        if (json.getBytes(StandardCharsets.UTF_8).length > SNAPSHOT_LIMIT) {
            // Treat truncated values as absent and retain the 20 most recently written scalars (G-10).
            Map<String, Object> trimmed = new LinkedHashMap<>();
            trimmed.putAll(runMetadata);
            List<Map.Entry<String, Object>> entries = new ArrayList<>(scalars.entrySet());
            int from = Math.max(0, entries.size() - 20);
            for (Map.Entry<String, Object> entry : entries.subList(from, entries.size())) {
                trimmed.put(entry.getKey(), entry.getValue());
            }
            addWarning("变量快照超过 " + SNAPSHOT_LIMIT + "B，已截断为最近 20 个标量");
            return new Snapshot(toJson(trimmed), true);
        }
        return new Snapshot(json, false);
    }

    // ==================================================================
    // warning
    // ==================================================================

    public void addWarning(String warning) {
        VariableStore state = initializedState;
        if (state != null) { state.addWarning(warning); return; }
        synchronized (warningLock) {
            if (warnings.size() < 32) {
                warnings.add(warning);
            }
        }
    }

    /** Read and clear warnings so they can be merged into node_run.warning_message when the node finishes. */
    public List<String> drainWarnings() {
        VariableStore state = initializedState;
        if (state != null) return state.drainWarnings();
        synchronized (warningLock) {
            List<String> copy = new ArrayList<>(warnings);
            warnings.clear();
            return copy;
        }
    }

    // ==================================================================
    // Internal helpers
    // ==================================================================

    private String buildPreview(String json) {
        if (json.length() <= PREVIEW_HEAD + PREVIEW_TAIL) {
            return json;
        }
        return json.substring(0, PREVIEW_HEAD) + json.substring(json.length() - PREVIEW_TAIL);
    }

    private String toJson(Object value) {
        try {
            return new ObjectMapper().writeValueAsString(value == null ? Map.of() : value);
        } catch (Exception e) {
            return String.valueOf(value);
        }
    }

    /** Match the byte-generator escaping used by the HTTP JSON output, including surrogate pairs. */
    private int serializedBytes(Object value) {
        try {
            return new ObjectMapper().writeValueAsBytes(value).length;
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            throw new NodeFailedException("NODE_OUTPUT_INVALID", "运行输出无法序列化");
        }
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            return null;
        }
    }
}
