package com.easyshell.server.workflow.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Data;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Workflow definition decoded from workflow_version.definition_json. See design §4.1 for the schema.
 */
@Data
@JsonIgnoreProperties(ignoreUnknown = false)
public class WorkflowDefinition {

    private Integer schemaVersion;

    /** abort, skip, or partial, with skip as the default (§2.8). */
    private String defaultOnUpstreamFailure;

    /** Run-level behavior on denied approval: abort (default) or continue (§3.8, case 3). */
    private String onRejection;

    /** Trigger input declarations: name -> VariableSpec. */
    private Map<String, VariableSpec> variables = new LinkedHashMap<>();

    private List<WorkflowNode> nodes = new ArrayList<>();

    private List<WorkflowEdge> edges = new ArrayList<>();

    // ------------------------------------------------------------------
    // Graph queries
    // ------------------------------------------------------------------

    public WorkflowNode nodeByKey(String key) {
        if (key == null) {
            return null;
        }
        return nodes.stream().filter(n -> key.equals(n.getKey())).findFirst().orElse(null);
    }

    public List<WorkflowEdge> inEdges(String nodeKey) {
        List<WorkflowEdge> result = new ArrayList<>();
        for (WorkflowEdge edge : edges) {
            if (nodeKey.equals(edge.getTo())) {
                result.add(edge);
            }
        }
        return result;
    }

    public List<WorkflowEdge> outEdges(String nodeKey) {
        List<WorkflowEdge> result = new ArrayList<>();
        for (WorkflowEdge edge : edges) {
            if (nodeKey.equals(edge.getFrom())) {
                result.add(edge);
            }
        }
        return result;
    }

    public boolean hasNode(String key) {
        return nodeByKey(key) != null;
    }

    /** Run-level default for upstream failure (skip when omitted, §2.8). */
    public String defaultOnUpstreamFailureOrSkip() {
        return defaultOnUpstreamFailure == null || defaultOnUpstreamFailure.isBlank()
                ? FailurePolicy.SKIP.code() : defaultOnUpstreamFailure;
    }

    /** Run-level behavior on denied approval (abort when omitted, §3.8). */
    public String onRejectionOrAbort() {
        return onRejection == null || onRejection.isBlank() ? "abort" : onRejection;
    }
}
