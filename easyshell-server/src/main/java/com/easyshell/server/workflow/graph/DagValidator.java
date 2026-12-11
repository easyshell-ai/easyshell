package com.easyshell.server.workflow.graph;

import com.easyshell.server.workflow.expression.ExpressionEvaluator;
import com.easyshell.server.workflow.expression.ExpressionImportGuard;
import com.easyshell.server.workflow.model.FailurePolicy;
import com.easyshell.server.workflow.model.NodeType;
import com.easyshell.server.workflow.model.ValueType;
import com.easyshell.server.workflow.model.VariableSpec;
import com.easyshell.server.workflow.model.WorkflowDefinition;
import com.easyshell.server.workflow.model.WorkflowEdge;
import com.easyshell.server.workflow.model.WorkflowNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Validate the workflow graph before publication.
 *
 * <p>Kahn's topological sort follows {@code ai/orchestrator/DagExecutor.hasCycle}.
 * Unlike the old implementation, this version deduplicates adjacency before counting
 * indegrees, so duplicate dependencies cannot produce a false cycle (SF-1).
 * Three-color DFS then reports the nodes on a detected cycle.</p>
 *
 * <p>Validation covers cycles, missing entry or exit nodes, duplicate IDs, unknown
 * node types, invalid edge endpoints, self-connections, duplicate edges, incompatible
 * handles, invalid or conflicting nodeKey and outputVar values, multiple writers,
 * invalid expressions or non-ancestor references, and unknown variable types.
 * Isolated nodes are warnings; the other violations are errors.</p>
 *
 * <p>When adding a node type, review {@link NodeType}, {@link #validateEdgeContracts},
 * {@link #validateStartAndEnd}, {@link #templateFields}, and {@link #validateExpressions}
 * for its graph and expression contracts. Also update {@link #validateNodeTypeConfigs},
 * the corresponding {@code NodeExecutor}, and frontend types and contract tests.
 * A type that changes only node-local behavior needs only these last updates.</p>
 */
@Slf4j
@Component
public class DagValidator {

    /** Format for nodeKey and outputVar (§2.2). */
    public static final Pattern NODE_KEY = Pattern.compile("^[a-z][a-z0-9_]{0,63}$");

    /** Template ${path} references for static ancestor validation. This does not affect ExpressionEvaluator rendering. */
    private static final Pattern TEMPLATE_REF = Pattern.compile("\\$\\{([^{}]*)}");

    /** An AI input without ${...} is treated as a single path. */
    private static final Pattern PURE_PATH = Pattern.compile(
            "^[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)+$");

    /** Maximum wait duration in seconds, so one wait node cannot occupy an engine thread indefinitely. */
    private static final int MAX_WAIT_SECONDS = 3600;

    /** Names for classifier classes and code inputs (Workflow 2.1). */
    private static final Pattern CLASS_NAME = Pattern.compile("^[a-z][a-z0-9_]{0,63}$");
    private static final Pattern CODE_INPUT_NAME = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]{0,63}$");
    private static final int MAX_CLASSES = 10;
    private static final int MAX_CODE_CHARS = 20_000;
    private static final int MAX_CODE_TIMEOUT_SEC = 5;
    private static final int LLM_MIN_INPUT_CHARS = 1000;
    private static final int LLM_MAX_INPUT_CHARS = 32000;

    private final ExpressionEvaluator expressionEvaluator;

    public DagValidator(ExpressionEvaluator expressionEvaluator) {
        this.expressionEvaluator = expressionEvaluator;
    }

    // ==================================================================
    // Cycle detection using Kahn's algorithm and three-color DFS.
    // ==================================================================

    /**
     * Check for cycles without mutating the graph; repeated calls are safe.
     *
     * <p>Unlike {@code DagExecutor.hasCycle}, count indegrees from deduplicated edges
     * so repeated dependencies do not report a false cycle. Ignore references to
     * missing nodes here; the structural validator reports them separately.</p>
     */
    public boolean hasCycle(WorkflowDefinition def) {
        return !findCyclePath(def).isEmpty();
    }

    /**
     * Return the nodes on one cycle, or an empty list for an acyclic graph.
     * Use the path to identify the affected nodes in an error.
     */
    public List<String> findCyclePath(WorkflowDefinition def) {
        if (def == null || def.getNodes().isEmpty()) {
            return List.of();
        }
        Map<String, Set<String>> adj = adjacency(def);
        Map<String, Integer> color = new HashMap<>();   // DFS colors: 0 = white, 1 = gray, 2 = black.
        for (WorkflowNode node : def.getNodes()) {
            color.put(node.getKey(), 0);
        }
        List<String> path = new ArrayList<>();
        for (WorkflowNode node : def.getNodes()) {
            if (color.get(node.getKey()) == 0 && dfsCycle(node.getKey(), adj, color, path)) {
                return path;
            }
        }
        return List.of();
    }

    private boolean dfsCycle(String current, Map<String, Set<String>> adj,
                             Map<String, Integer> color, List<String> path) {
        color.put(current, 1);
        path.add(current);
        for (String next : adj.getOrDefault(current, Set.of())) {
            if (!color.containsKey(next)) {
                continue;   // Structural validation reports missing endpoints. Do not treat them as cycles.
            }
            if (color.get(next) == 1) {
                // The cycle starts at the first occurrence of next in the current path.
                int from = path.indexOf(next);
                path.subList(0, from).clear();
                return true;
            }
            if (color.get(next) == 0 && dfsCycle(next, adj, color, path)) {
                return true;
            }
        }
        color.put(current, 2);
        path.remove(path.size() - 1);
        return false;
    }

    /** Deduplicated adjacency map from each source to its set of targets. */
    private Map<String, Set<String>> adjacency(WorkflowDefinition def) {
        Map<String, Set<String>> adj = new HashMap<>();
        for (WorkflowNode node : def.getNodes()) {
            adj.putIfAbsent(node.getKey(), new LinkedHashSet<>());
        }
        for (WorkflowEdge edge : def.getEdges()) {
            if (edge.getFrom() == null || edge.getTo() == null) {
                continue;
            }
            adj.computeIfAbsent(edge.getFrom(), k -> new LinkedHashSet<>()).add(edge.getTo());
        }
        return adj;
    }

    // ==================================================================
    // Full structural validation
    // ==================================================================

    public List<ValidationIssue> validate(WorkflowDefinition def) {
        ValidationIssue.Sink sink = new ValidationIssue.Sink();
        validate(def, sink);
        return sink.issues();
    }

    public void validate(WorkflowDefinition def, ValidationIssue.Sink sink) {
        if (def == null) {
            sink.error("DEFINITION_EMPTY", "工作流定义为空", null);
            return;
        }
        if (def.getNodes() == null || def.getNodes().isEmpty()) {
            sink.error("GRAPH_EMPTY", "工作流没有任何节点", null);
            return;
        }

        // Each phase collects its own issues. Append them to the caller's sink in phase order.
        // Later phases reuse aliases and outEdges populated by the preceding phase.
        Map<String, String> aliases = new HashMap<>();
        Map<String, List<WorkflowEdge>> outEdges = new HashMap<>();
        aggregate(sink, validateNodeKeys(def));
        aggregate(sink, validateOutputVars(def, aliases));
        aggregate(sink, validateEdges(def, outEdges));
        aggregate(sink, validateEdgeContracts(def, outEdges));
        aggregate(sink, validateStartAndEnd(def, outEdges));
        aggregate(sink, validateGraphTopology(def, outEdges));
        aggregate(sink, validateVariables(def));
        aggregate(sink, validateExpressions(def, ancestorMap(def), aliases));
        aggregate(sink, validateNodeTypeConfigs(def));
    }

    private static void aggregate(ValidationIssue.Sink sink, List<ValidationIssue> issues) {
        issues.forEach(sink::add);
    }

    /** 1. Check duplicate keys, key format, and unknown node types. */
    private List<ValidationIssue> validateNodeKeys(WorkflowDefinition def) {
        ValidationIssue.Sink sink = new ValidationIssue.Sink();
        Set<String> keys = new HashSet<>();
        Set<String> duplicateKeys = new LinkedHashSet<>();
        for (WorkflowNode node : def.getNodes()) {
            if (node.getKey() == null || !NODE_KEY.matcher(node.getKey()).matches()) {
                sink.error("NODE_KEY_MALFORMED",
                        "nodeKey '" + node.getKey() + "' 不合规：必须匹配 ^[a-z][a-z0-9_]{0,63}$", node.getKey());
                continue;
            }
            if (!keys.add(node.getKey())) {
                duplicateKeys.add(node.getKey());
            }
            if (node.nodeType() == null) {
                sink.error("NODE_TYPE_UNKNOWN",
                        "节点 '" + node.getKey() + "' 类型未知: " + node.getType(), node.getKey());
            }
        }
        for (String key : duplicateKeys) {
            sink.error("NODE_KEY_DUPLICATE", "nodeKey 重复: " + key, key);
        }
        return sink.issues();
    }

    /** 2. Check outputVar format, conflicts with node keys, and multiple writers. Pass the writer map to expression validation for alias resolution. */
    private List<ValidationIssue> validateOutputVars(WorkflowDefinition def, Map<String, String> aliases) {
        ValidationIssue.Sink sink = new ValidationIssue.Sink();
        // 2. Check outputVar format, conflicts with node keys, and multiple writers.
        Map<String, String> outputVarWriters = aliases;
        for (WorkflowNode node : def.getNodes()) {
            String outputVar = node.getOutputVar();
            if (outputVar == null || outputVar.isBlank()) {
                continue;
            }
            if (!NODE_KEY.matcher(outputVar).matches()) {
                sink.error("OUTPUT_VAR_MALFORMED",
                        "outputVar '" + outputVar + "' 不合规：必须匹配 ^[a-z][a-z0-9_]{0,63}$", node.getKey());
            }
            if (outputVar.equals(node.getKey())) {
                sink.error("NODE_KEY_OUTPUT_VAR_CONFLICT",
                        "nodeKey 与 outputVar 不得相同: " + outputVar, node.getKey());
            }
            for (WorkflowNode other : def.getNodes()) {
                if (!other.getKey().equals(node.getKey()) && outputVar.equals(other.getKey())) {
                    sink.error("NODE_KEY_OUTPUT_VAR_CONFLICT",
                            "outputVar '" + outputVar + "' 与节点 '" + other.getKey() + "' 的 nodeKey 冲突", node.getKey());
                }
            }
            String previous = outputVarWriters.put(outputVar, node.getKey());
            if (previous != null) {
                sink.error("OUTPUT_VAR_MULTI_WRITER",
                        "outputVar '" + outputVar + "' 有多个写者: " + previous + " 与 " + node.getKey()
                                + "（M1 限制单写者，fan-in 合并在 M2）", node.getKey());
            }
        }
        return sink.issues();
    }

    /** 3. Check edge endpoints, self-connections, duplicates, and handle compatibility. */
    private List<ValidationIssue> validateEdges(WorkflowDefinition def,
                                                Map<String, List<WorkflowEdge>> outEdges) {
        ValidationIssue.Sink sink = new ValidationIssue.Sink();
        Set<String> edgeIds = new HashSet<>();
        Set<String> edgePairs = new HashSet<>();
        for (WorkflowEdge edge : def.getEdges()) {
            if (edge.getId() != null && !edgeIds.add(edge.getId())) {
                sink.error("EDGE_ID_DUPLICATE", "连线 id 重复: " + edge.getId(), null);
            }
            if (edge.getFrom() == null || !def.hasNode(edge.getFrom())) {
                sink.error("EDGE_ENDPOINT_MISSING",
                        "连线 '" + edge.getId() + "' 的起点不存在: " + edge.getFrom(), null);
                continue;
            }
            if (edge.getTo() == null || !def.hasNode(edge.getTo())) {
                sink.error("EDGE_ENDPOINT_MISSING",
                        "连线 '" + edge.getId() + "' 的终点不存在: " + edge.getTo(), null);
                continue;
            }
            if (edge.getFrom().equals(edge.getTo())) {
                sink.error("EDGE_SELF_LOOP", "连线不允许自连: " + edge.getFrom(), edge.getFrom());
                continue;
            }
            if (!edgePairs.add(edge.getFrom() + "->" + edge.getTo())) {
                sink.error("EDGE_DUPLICATE",
                        "重复连线: " + edge.getFrom() + " -> " + edge.getTo(), edge.getTo());
                continue;
            }
            outEdges.computeIfAbsent(edge.getFrom(), k -> new ArrayList<>()).add(edge);
        }
        return sink.issues();
    }

    /** 3. Validate outgoing handles: true/false for conditions, dynamic handles for classifiers, none for end nodes, one for other nodes. */
    private List<ValidationIssue> validateEdgeContracts(WorkflowDefinition def,
                                                        Map<String, List<WorkflowEdge>> outEdges) {
        ValidationIssue.Sink sink = new ValidationIssue.Sink();
        for (WorkflowNode node : def.getNodes()) {
            List<WorkflowEdge> outs = outEdges.getOrDefault(node.getKey(), List.of());
            NodeType type = node.nodeType();
            if (type == null) {
                continue;
            }
            if (type == NodeType.CONDITION) {
                if (outs.size() > 2) {
                    sink.error("EDGE_TYPE_INCOMPATIBLE",
                            "condition 节点最多 2 条出边（true/false handle），实际 " + outs.size(), node.getKey());
                }
                int trueHandles = 0;
                int falseHandles = 0;
                for (WorkflowEdge out : outs) {
                    String handle = out.getSourceHandle();
                    if (handle == null || handle.isBlank()) {
                        continue;
                    }
                    if ("true".equals(handle)) {
                        trueHandles++;
                    } else if ("false".equals(handle)) {
                        falseHandles++;
                    } else {
                        sink.error("EDGE_TYPE_INCOMPATIBLE",
                                "condition 出边 sourceHandle 只能是 true / false，实际 '" + handle
                                        + "'（边 " + out.getFrom() + " -> " + out.getTo() + "）", node.getKey());
                    }
                }
                if (trueHandles > 1) {
                    sink.error("EDGE_TYPE_INCOMPATIBLE",
                            "condition 节点 true handle 最多一条出边，实际 " + trueHandles, node.getKey());
                }
                if (falseHandles > 1) {
                    sink.error("EDGE_TYPE_INCOMPATIBLE",
                            "condition 节点 false handle 最多一条出边，实际 " + falseHandles, node.getKey());
                }
                long withCondition = outs.stream()
                        .filter(e -> e.getCondition() != null && !e.getCondition().isBlank()).count();
                boolean allHandlesPresent = outs.stream()
                        .allMatch(e -> e.getSourceHandle() != null && !e.getSourceHandle().isBlank());
                // The legacy contract allows a condition on only one outgoing edge. Definitions that use sourceHandle
                // for every outgoing edge may keep their old condition fields without triggering that check; the handle controls routing.
                if (withCondition > 1 && !allHandlesPresent) {
                    sink.error("EDGE_TYPE_INCOMPATIBLE",
                            "condition 节点只允许一条出边带 condition（旧定义 true handle 语义），实际 "
                                    + withCondition + "；新定义请改用 sourceHandle=true/false", node.getKey());
                }
            } else if (type == NodeType.CLASSIFIER) {
                validateClassifierHandles(node, outs, sink);
            } else if (type == NodeType.END) {
                if (!outs.isEmpty()) {
                    sink.error("GRAPH_END_INVALID",
                            "end 节点不允许有出边，实际 " + outs.size() + " 条", node.getKey());
                }
            } else if (outs.size() > 1) {
                sink.error("EDGE_TYPE_INCOMPATIBLE",
                        type.code() + " 节点是 1 入 1 出，不允许 " + outs.size() + " 条出边", node.getKey());
            }
        }
        return sink.issues();
    }

    /** 3b. Validate start and end topology (Workflow 2.0 §2.1 and Workflow 2.1 classifier handles). */
    private List<ValidationIssue> validateStartAndEnd(WorkflowDefinition def,
                                                      Map<String, List<WorkflowEdge>> outEdges) {
        ValidationIssue.Sink sink = new ValidationIssue.Sink();
        List<WorkflowNode> startNodes = def.getNodes().stream()
                .filter(n -> n.nodeType() == NodeType.START).toList();
        List<WorkflowNode> endNodes = def.getNodes().stream()
                .filter(n -> n.nodeType() == NodeType.END).toList();
        if (startNodes.size() > 1) {
            sink.error("GRAPH_START_INVALID",
                    "工作流最多 1 个 start 节点，实际 " + startNodes.size(), startNodes.get(0).getKey());
        }
        for (WorkflowNode start : startNodes) {
            if (!def.inEdges(start.getKey()).isEmpty()) {
                sink.error("GRAPH_START_INVALID",
                        "start 节点不允许有入边，实际 " + def.inEdges(start.getKey()).size() + " 条",
                        start.getKey());
            }
        }
        if (endNodes.size() > 1) {
            sink.error("GRAPH_END_INVALID",
                    "工作流最多 1 个 end 节点，实际 " + endNodes.size(), endNodes.get(0).getKey());
        }
        for (WorkflowNode end : endNodes) {
            if (def.getNodes().size() > 1 && def.inEdges(end.getKey()).isEmpty()) {
                sink.error("GRAPH_END_INVALID",
                        "end 节点必须有入边（定义里还有其他节点）", end.getKey());
            }
        }
        // Other sink nodes are warnings when an end node exists. A migration hint must not block publishing a legacy workflow without end nodes.
        if (!endNodes.isEmpty()) {
            for (WorkflowNode node : def.getNodes()) {
                if (node.nodeType() == NodeType.END) {
                    continue;
                }
                if (outEdges.getOrDefault(node.getKey(), List.of()).isEmpty()) {
                    sink.warning("GRAPH_SINK_NOT_END",
                            "节点 '" + node.getKey() + "' 是汇点但不是 end 节点；运行输出可能不完整",
                            node.getKey());
                }
            }
        }
        return sink.issues();
    }

    /** 4. Check cycles, entries, exits, and isolated nodes. */
    private List<ValidationIssue> validateGraphTopology(WorkflowDefinition def,
                                                        Map<String, List<WorkflowEdge>> outEdges) {
        ValidationIssue.Sink sink = new ValidationIssue.Sink();
        // Report cycles first, but check entry and exit nodes independently; a cyclic graph can still have an entry.
        // Report all structural issues in one pass instead of skipping the topology checks when a cycle exists.
        List<String> cycle = findCyclePath(def);
        if (!cycle.isEmpty()) {
            sink.error("GRAPH_CYCLE", "工作流图存在环: " + String.join(" -> ", cycle), cycle.get(0));
        }
        Map<String, Integer> inDegree = inDegrees(def);
        boolean hasEntry = def.getNodes().stream().anyMatch(n -> inDegree.getOrDefault(n.getKey(), 0) == 0);
        if (!hasEntry) {
            sink.error("GRAPH_NO_ENTRY", "没有入口节点（所有节点都有入边）", null);
        }
        boolean hasExit = def.getNodes().stream()
                .anyMatch(n -> outEdges.getOrDefault(n.getKey(), List.of()).isEmpty());
        if (!hasExit) {
            sink.error("GRAPH_NO_EXIT", "没有出口节点（所有节点都有出边）", null);
        }
        for (WorkflowNode node : def.getNodes()) {
            boolean isolated = outEdges.getOrDefault(node.getKey(), List.of()).isEmpty()
                    && def.inEdges(node.getKey()).isEmpty();
            if (isolated && def.getNodes().size() > 1) {
                sink.warning("NODE_ISOLATED", "孤立节点（无入边也无出边）: " + node.getKey(), node.getKey());
            }
        }
        return sink.issues();
    }

    /** 5. Validate variable specifications. */
    private List<ValidationIssue> validateVariables(WorkflowDefinition def) {
        ValidationIssue.Sink sink = new ValidationIssue.Sink();
        if (def.getVariables() != null) {
            for (Map.Entry<String, VariableSpec> entry : def.getVariables().entrySet()) {
                VariableSpec spec = entry.getValue();
                ValueType variableType = spec == null ? null : ValueType.fromSpec(spec.getType());
                if (variableType == null) {
                    sink.error("VARIABLE_TYPE_UNKNOWN",
                            "变量 '" + entry.getKey() + "' 类型未知: " + (spec == null ? null : spec.getType()), null);
                    continue;
                }
                if (spec.getOptions() != null && !spec.getOptions().isEmpty()
                        && variableType != ValueType.STRING) {
                    sink.error("VARIABLE_OPTIONS_INVALID",
                            "变量 '" + entry.getKey() + "' 声明了 options，但类型是 "
                                    + variableType.code() + "（options 仅支持 string）", null);
                }
            }
        }
        return sink.issues();
    }

    /** 6. Check expression syntax, disallowed tokens, and non-ancestor references, including transform/end templates and AI inputs. */
    private List<ValidationIssue> validateExpressions(WorkflowDefinition def,
                                                      Map<String, Set<String>> ancestors,
                                                      Map<String, String> aliases) {
        ValidationIssue.Sink sink = new ValidationIssue.Sink();
        for (WorkflowNode node : def.getNodes()) {
            List<String> expressions = new ArrayList<>();
            if (node.nodeType() == NodeType.CONDITION) {
                expressions.add(node.configString("expression"));
            }
            for (WorkflowEdge edge : def.getEdges()) {
                if (node.getKey().equals(edge.getFrom()) && edge.getCondition() != null
                        && !edge.getCondition().isBlank()) {
                    expressions.add(edge.getCondition());
                }
            }
            for (String expression : expressions) {
                if (expression == null) {
                    continue;
                }
                List<String> errors = expressionEvaluator.staticAnalyze(expression);
                for (String error : errors) {
                    sink.error("EXPRESSION_SYNTAX", error + "（节点 " + node.getKey() + "）", node.getKey());
                }
                if (!errors.isEmpty()) {
                    continue;
                }
                Set<String> allowed = ancestors.getOrDefault(node.getKey(), Set.of());
                for (String referenced : expressionEvaluator.referencedNodeKeys(expression, aliases)) {
                    if (!allowed.contains(referenced)) {
                        sink.error("EXPRESSION_REFERENCE_NOT_ANCESTOR",
                                "表达式引用了非祖先节点 '" + referenced + "' 的输出（节点 " + node.getKey()
                                        + "）：节点只能读其拓扑前驱的输出", node.getKey());
                    }
                }
            }

            // For template fields and plain AI input paths, validate ancestry without tokenizing the expression.
            Set<String> allowed = ancestors.getOrDefault(node.getKey(), Set.of());
            for (String template : templateFields(node)) {
                for (String referenced : templateReferencedNodeKeys(template, aliases)) {
                    if (!allowed.contains(referenced)) {
                        sink.error("EXPRESSION_REFERENCE_NOT_ANCESTOR",
                                "模板引用了非祖先节点 '" + referenced + "' 的输出（节点 " + node.getKey()
                                        + "）：节点只能读其拓扑前驱的输出", node.getKey());
                    }
                }
            }
            if (node.nodeType() == NodeType.SCRIPT_EXEC && hasAiAncestor(def, node.getKey())) {
                List<Object> raw = node.configList("rawParams");
                if (raw != null && !raw.isEmpty()) {
                    sink.error("AI_OUTPUT_RAW_FORBIDDEN", "AI/LLM/classifier 祖先下禁止使用 rawParams", node.getKey());
                }
                if (dominatingApprovals(def, node.getKey()).isEmpty()) {
                    sink.error("AI_APPROVAL_REQUIRED", "AI/LLM/classifier 祖先下的脚本必须由 approval 支配", node.getKey());
                }
            }
            // Warn about unknown failure policies at publish time. At runtime, use the strict ABORT policy.
            for (String policy : new String[]{node.getOnFailure()}) {
                if (policy != null && !policy.isBlank() && FailurePolicy.fromCode(policy) == null) {
                    sink.warning("FAILURE_POLICY_UNKNOWN",
                            "onFailure '" + policy + "' 无法识别，运行期按 abort 处理", node.getKey());
                }
            }
        }
        return sink.issues();
    }

    /** 7. Run node-specific validators for items such as script placeholders, wait duration, and approval configuration. */
    private List<ValidationIssue> validateNodeTypeConfigs(WorkflowDefinition def) {
        ValidationIssue.Sink sink = new ValidationIssue.Sink();
        for (WorkflowNode node : def.getNodes()) {
            if ((node.nodeType() == NodeType.LLM || node.nodeType() == NodeType.AI_ANALYZE)
                    && "json_schema_v1".equals(node.configString("outputMode"))) {
                if (!"abort".equals(node.getOnFailure())) {
                    sink.error("STRICT_AI_FAILURE_POLICY", "严格 AI 节点必须设置 onFailure=abort", node.getKey());
                }
                if (node.getRetryMax() != null && node.getRetryMax() != 0) {
                    sink.error("STRICT_AI_RETRY", "严格 AI 节点必须设置 retryMax=0", node.getKey());
                }
            }
            if (node.nodeType() == NodeType.WAIT) {
                int duration = node.configInt("durationSec", 0);
                if (duration < 1 || duration > MAX_WAIT_SECONDS) {
                    sink.error("NODE_CONFIG_INVALID",
                            "wait 节点 durationSec 必须在 1.." + MAX_WAIT_SECONDS + " 之间，实际 " + duration,
                            node.getKey());
                }
            } else if (node.nodeType() == NodeType.CLASSIFIER) {
                validateClassifierConfig(node, sink);
            } else if (node.nodeType() == NodeType.CODE) {
                validateCodeConfig(node, sink);
            } else if (node.nodeType() == NodeType.LLM) {
                validateLlmConfig(node, sink);
            }
        }
        return sink.issues();
    }

    /** Classifiers require an input and one to ten valid, unique class names. Step 3 validates their dynamic handles. */
    private void validateClassifierConfig(WorkflowNode node, ValidationIssue.Sink sink) {
        String input = node.configString("input");
        if (input == null || input.isBlank()) {
            sink.error("NODE_CONFIG_INVALID", "classifier 节点缺少 input", node.getKey());
        }
        List<Object> rows = node.configList("classes");
        int size = rows == null ? 0 : rows.size();
        if (size < 1 || size > MAX_CLASSES) {
            sink.error("NODE_CONFIG_INVALID",
                    "classifier 节点 classes 数量必须在 1.." + MAX_CLASSES + " 之间，实际 " + size,
                    node.getKey());
        }
        if (rows == null) {
            return;
        }
        Set<String> seen = new LinkedHashSet<>();
        for (Object row : rows) {
            if (!(row instanceof Map<?, ?> map)) {
                sink.error("NODE_CONFIG_INVALID",
                        "classifier 节点 classes 的每一项必须是 {name, description} 对象", node.getKey());
                continue;
            }
            Object rawName = map.get("name");
            if (!(rawName instanceof String name) || !CLASS_NAME.matcher(name).matches()) {
                sink.error("NODE_CONFIG_INVALID",
                        "classifier 类别名 '" + rawName + "' 不合规：必须匹配 ^[a-z][a-z0-9_]{0,63}$",
                        node.getKey());
                continue;
            }
            if ("default".equals(name)) {
                sink.error("NODE_CONFIG_INVALID",
                        "classifier 类别名 default 是保留 handle，请改用其他名称", node.getKey());
                continue;
            }
            if (!seen.add(name)) {
                sink.error("NODE_CONFIG_INVALID", "classifier 类别名重复: " + name, node.getKey());
            }
        }
    }

    /** Validate the code language and length, input names and template types, and timeout. */
    private void validateCodeConfig(WorkflowNode node, ValidationIssue.Sink sink) {
        String language = node.configString("language");
        if (!"javascript".equals(language) && !"python".equals(language)) {
            sink.error("NODE_CONFIG_INVALID",
                    "code 节点 language 只能是 javascript / python，实际 '" + language + "'", node.getKey());
        }
        String code = node.configString("code");
        if (code == null || code.isBlank()) {
            sink.error("NODE_CONFIG_INVALID", "code 节点缺少 code", node.getKey());
        } else if (code.length() > MAX_CODE_CHARS) {
            sink.error("NODE_CONFIG_INVALID",
                    "code 节点代码长度必须 <= " + MAX_CODE_CHARS + " 字符，实际 " + code.length(),
                    node.getKey());
        }
        Object rawInputs = node.getConfig() == null ? null : node.getConfig().get("inputs");
        if (rawInputs != null) {
            if (!(rawInputs instanceof Map<?, ?> inputs)) {
                sink.error("NODE_CONFIG_INVALID", "code 节点 inputs 必须是对象", node.getKey());
            } else {
                for (Map.Entry<?, ?> entry : inputs.entrySet()) {
                    String inputName = String.valueOf(entry.getKey());
                    if (!CODE_INPUT_NAME.matcher(inputName).matches()) {
                        sink.error("NODE_CONFIG_INVALID",
                                "code 节点输入名 '" + inputName + "' 不合规：必须匹配 ^[A-Za-z_][A-Za-z0-9_]{0,63}$",
                                node.getKey());
                    }
                    if (!(entry.getValue() instanceof String)) {
                        sink.error("NODE_CONFIG_INVALID",
                                "code 节点输入 '" + inputName + "' 的值必须是模板字符串", node.getKey());
                    }
                }
            }
        }
        Object rawTimeout = node.getConfig() == null ? null : node.getConfig().get("timeoutSec");
        if (rawTimeout != null) {
            Integer timeout = null;
            if (rawTimeout instanceof Number number) {
                timeout = number.intValue();
            } else if (rawTimeout instanceof String text) {
                try {
                    timeout = Integer.parseInt(text.trim());
                } catch (NumberFormatException ignored) {
                    timeout = null;
                }
            }
            if (timeout == null || timeout < 1 || timeout > MAX_CODE_TIMEOUT_SEC) {
                sink.error("NODE_CONFIG_INVALID",
                        "code 节点 timeoutSec 必须在 1.." + MAX_CODE_TIMEOUT_SEC + " 之间，实际 "
                                + rawTimeout, node.getKey());
            }
        }
    }

    /** Require userPrompt and validate outputMode, temperature, and maxInputChars. Report an invalid schema as a warning. */
    private void validateLlmConfig(WorkflowNode node, ValidationIssue.Sink sink) {
        String userPrompt = node.configString("userPrompt");
        if (userPrompt == null || userPrompt.isBlank()) {
            sink.error("NODE_CONFIG_INVALID", "llm 节点缺少 userPrompt", node.getKey());
        }
        String outputMode = node.configString("outputMode", "text");
        if (!"text".equals(outputMode) && !"json".equals(outputMode) && !"json_schema_v1".equals(outputMode)) {
            sink.error("NODE_CONFIG_INVALID",
                    "llm 节点 outputMode 只能是 text / json / json_schema_v1，实际 '" + outputMode + "'", node.getKey());
        }
        Object rawTemperature = node.getConfig() == null ? null : node.getConfig().get("temperature");
        if (rawTemperature != null) {
            Double temperature = node.configDouble("temperature");
            if (temperature == null || !Double.isFinite(temperature)
                    || temperature < 0.0 || temperature > 2.0) {
                sink.error("NODE_CONFIG_INVALID",
                        "llm 节点 temperature 必须在 0..2 之间，实际 " + rawTemperature, node.getKey());
            }
        }
        Object rawMaxInput = node.getConfig() == null ? null : node.getConfig().get("maxInputChars");
        if (rawMaxInput != null) {
            int maxInputChars = node.configInt("maxInputChars", -1);
            if (maxInputChars < LLM_MIN_INPUT_CHARS || maxInputChars > LLM_MAX_INPUT_CHARS) {
                sink.error("NODE_CONFIG_INVALID",
                        "llm 节点 maxInputChars 必须在 " + LLM_MIN_INPUT_CHARS + ".."
                                + LLM_MAX_INPUT_CHARS + " 之间，实际 " + rawMaxInput, node.getKey());
            }
        }
        Object rawSchema = node.getConfig() == null ? null : node.getConfig().get("jsonSchema");
        // Strict schemas are validated by the LLM executor, including object-valued schemas.
        if (rawSchema != null && !"json_schema_v1".equals(outputMode)) {
            if (!(rawSchema instanceof String schema)) {
                sink.warning("NODE_CONFIG_INVALID",
                        "llm 节点 jsonSchema 不是字符串，已忽略（jsonSchema 仅作为提示词约束）",
                        node.getKey());
            } else if (!schema.isBlank()) {
                try {
                    new com.fasterxml.jackson.databind.ObjectMapper().readTree(schema);
                } catch (Exception e) {
                    sink.warning("NODE_CONFIG_INVALID",
                            "llm 节点 jsonSchema 不是合法 JSON，仅作为文本提示，不会在服务端校验",
                            node.getKey());
                }
            }
        }
    }

    /**
     * Each configured classifier class and default allows at most one outgoing edge.
     * The sourceHandle must equal a configured class or default. Step 7 reports invalid class definitions.
     */
    private void validateClassifierHandles(WorkflowNode node, List<WorkflowEdge> outs,
                                           ValidationIssue.Sink sink) {
        Set<String> classes = configuredClassNames(node);
        Map<String, Integer> counts = new HashMap<>();
        for (WorkflowEdge out : outs) {
            String handle = out.getSourceHandle();
            if (handle == null || handle.isBlank()) {
                sink.error("EDGE_TYPE_INCOMPATIBLE",
                        "classifier 出边必须指定 sourceHandle（类别名或 default），边 "
                                + out.getFrom() + " -> " + out.getTo(), node.getKey());
                continue;
            }
            if (!"default".equals(handle) && !classes.contains(handle)) {
                sink.error("EDGE_TYPE_INCOMPATIBLE",
                        "classifier 出边 sourceHandle '" + handle + "' 不是已配置的类别名或 default"
                                + "（边 " + out.getFrom() + " -> " + out.getTo() + "）", node.getKey());
            }
            int count = counts.merge(handle, 1, Integer::sum);
            if (count > 1) {
                sink.error("EDGE_TYPE_INCOMPATIBLE",
                        "classifier handle '" + handle + "' 最多一条出边，实际 " + count, node.getKey());
            }
        }
    }

    /** Collect valid, unique class names without emitting issues. Step 7 validates the configuration. */
    private Set<String> configuredClassNames(WorkflowNode node) {
        Set<String> names = new LinkedHashSet<>();
        List<Object> rows = node.configList("classes");
        if (rows == null) {
            return names;
        }
        for (Object row : rows) {
            if (row instanceof Map<?, ?> map && map.get("name") instanceof String name
                    && CLASS_NAME.matcher(name).matches()) {
                names.add(name);
            }
        }
        return names;
    }

    /** Check ${path} references in all templated configuration fields, not only transform and end. */
    private List<String> templateFields(WorkflowNode node) {
        if (node.nodeType() == null) {
            return List.of();
        }
        List<String> result = new ArrayList<>();
        switch (node.nodeType()) {
            case SCRIPT_EXEC -> addMapValues(node, "parameters", result);
            case TRANSFORM -> addMappingValues(node, "mappings", result);
            case END -> addMappingValues(node, "outputs", result);
            case AI_ANALYZE -> addString(node, "input", result);
            case LLM -> {
                addString(node, "userPrompt", result);
                addString(node, "systemPrompt", result);
            }
            case CLASSIFIER -> addString(node, "input", result);
            case CODE -> addMapValues(node, "inputs", result);
            case NOTIFY -> {
                addString(node, "messageTemplate", result);
                addMapValues(node, "parameters", result);
            }
            case APPROVAL -> {
                addString(node, "title", result);
                addString(node, "detailTemplate", result);
                addMapValues(node, "parameters", result);
            }
            default -> {
            }
        }
        return result;
    }

    private void addString(WorkflowNode node, String configKey, List<String> result) {
        Object value = node.getConfig() == null ? null : node.getConfig().get(configKey);
        if (value instanceof String text) {
            result.add(text);
        }
    }

    private void addMapValues(WorkflowNode node, String configKey, List<String> result) {
        Map<String, Object> map = node.configMap(configKey);
        if (map == null) {
            return;
        }
        for (Object value : map.values()) {
            if (value instanceof String text) {
                result.add(text);
            }
        }
    }

    private void addMappingValues(WorkflowNode node, String configKey, List<String> result) {
        List<Object> rows = node.configList(configKey);
        if (rows == null) {
            return;
        }
        for (Object row : rows) {
            if (row instanceof Map<?, ?> map && map.get("value") instanceof String value) {
                result.add(value);
            }
        }
    }

    public boolean hasAiAncestor(WorkflowDefinition def, String key) {
        Set<String> ancestors = ancestorMap(def).getOrDefault(key, Set.of());
        return def.getNodes().stream().anyMatch(n -> ancestors.contains(n.getKey())
                && (n.nodeType() == NodeType.AI_ANALYZE || n.nodeType() == NodeType.LLM
                || n.nodeType() == NodeType.CLASSIFIER));
    }

    /** All paths from every graph entry to the script must pass the same approval. */
    public Set<String> dominatingApprovals(WorkflowDefinition def, String key) {
        Set<String> keys = new HashSet<>();
        for (WorkflowNode node : def.getNodes()) {
            if (node.getKey() == null || !keys.add(node.getKey())) return Set.of();
        }
        if (!keys.contains(key)) return Set.of();
        for (WorkflowEdge edge : def.getEdges()) {
            if (!keys.contains(edge.getFrom()) || !keys.contains(edge.getTo())) return Set.of();
        }
        if (hasCycle(def)) return Set.of();
        Map<String, Set<String>> adj = adjacency(def);
        Set<String> entries = new HashSet<>(keys);
        for (WorkflowEdge edge : def.getEdges()) entries.remove(edge.getTo());
        Set<String> result = new LinkedHashSet<>();
        for (WorkflowNode node : def.getNodes()) {
            if (node.nodeType() != NodeType.APPROVAL) continue;
            Set<String> visited = new HashSet<>();
            Deque<String> queue = new ArrayDeque<>(entries);
            while (!queue.isEmpty()) {
                String current = queue.remove();
                if (current.equals(node.getKey()) || !visited.add(current)) continue;
                queue.addAll(adj.getOrDefault(current, Set.of()));
            }
            if (!visited.contains(key)) result.add(node.getKey());
        }
        return result;
    }

    /**
     * Extract referenced node keys from a template:
     * <ul>
     *   <li>{@code ${nodes.check.output.x}} refers to check.</li>
     *   <li>{@code ${alias.x}} refers to the node that writes alias.</li>
     *   <li>An AI input without placeholders is interpreted as one path.</li>
     * </ul>
     * Unknown aliases and paths outside the nodes namespace do not produce node references.
     * The runtime resolver fails closed for invalid references.
     */
    private Set<String> templateReferencedNodeKeys(String text, Map<String, String> aliases) {
        Set<String> keys = new LinkedHashSet<>();
        if (text == null || text.isBlank()) {
            return keys;
        }
        String trimmed = text.trim();
        if (!trimmed.contains("${")) {
            if (PURE_PATH.matcher(trimmed).matches()) {
                collectNodeKey(trimmed, aliases, keys);
            }
            return keys;
        }
        java.util.regex.Matcher matcher = TEMPLATE_REF.matcher(trimmed);
        while (matcher.find()) {
            collectNodeKey(matcher.group(1).trim(), aliases, keys);
        }
        return keys;
    }

    private void collectNodeKey(String rawPath, Map<String, String> aliases, Set<String> keys) {
        String normalized = ExpressionEvaluator.normalizePath(rawPath);
        String[] segments = normalized.split("\\.");
        if (segments.length >= 2 && "nodes".equals(segments[0])) {
            keys.add(segments[1]);
            return;
        }
        if (segments.length >= 1) {
            String writer = aliases.get(segments[0]);
            if (writer != null) {
                keys.add(writer);
            }
        }
    }

    /** Compute each node's indegree, counting duplicate edges once. */
    private Map<String, Integer> inDegrees(WorkflowDefinition def) {
        Map<String, Integer> inDegree = new HashMap<>();
        for (WorkflowNode node : def.getNodes()) {
            inDegree.putIfAbsent(node.getKey(), 0);
        }
        Set<String> seen = new HashSet<>();
        for (WorkflowEdge edge : def.getEdges()) {
            if (edge.getFrom() == null || edge.getTo() == null) {
                continue;
            }
            if (seen.add(edge.getFrom() + "->" + edge.getTo())) {
                inDegree.merge(edge.getTo(), 1, Integer::sum);
            }
        }
        return inDegree;
    }

    /**
     * Compute each node's transitive ancestors, excluding the node itself.
     * Publication requires every referenced node to be an ancestor. Runtime approval checks also use this relation.
     */
    public Map<String, Set<String>> ancestorMap(WorkflowDefinition def) {
        Map<String, Set<String>> result = new HashMap<>();
        if (def == null) {
            return result;
        }
        Map<String, List<String>> directPredecessors = new HashMap<>();
        for (WorkflowNode node : def.getNodes()) {
            directPredecessors.put(node.getKey(), new ArrayList<>());
        }
        Set<String> seen = new HashSet<>();
        for (WorkflowEdge edge : def.getEdges()) {
            if (edge.getFrom() == null || edge.getTo() == null) {
                continue;
            }
            if (seen.add(edge.getFrom() + "->" + edge.getTo())) {
                directPredecessors.computeIfAbsent(edge.getTo(), k -> new ArrayList<>()).add(edge.getFrom());
            }
        }
        for (WorkflowNode node : def.getNodes()) {
            result.put(node.getKey(), collectAncestors(node.getKey(), directPredecessors, new HashSet<>()));
        }
        return result;
    }

    private Set<String> collectAncestors(String key, Map<String, List<String>> directPredecessors,
                                         Set<String> visited) {
        Set<String> ancestors = new LinkedHashSet<>();
        Deque<String> stack = new ArrayDeque<>(directPredecessors.getOrDefault(key, List.of()));
        while (!stack.isEmpty()) {
            String current = stack.pop();
            if (!visited.add(current)) {
                continue;
            }
            ancestors.add(current);
            stack.addAll(directPredecessors.getOrDefault(current, List.of()));
        }
        return ancestors;
    }

    /** Check whether ancestorKey is in nodeKey's topological ancestor set. */
    public boolean isAncestor(WorkflowDefinition def, String ancestorKey, String nodeKey) {
        return ancestorMap(def).getOrDefault(nodeKey, Set.of()).contains(ancestorKey);
    }
}
