package com.easyshell.server.workflow.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Data;

/**
 * Workflow edge in definition_json's edges array.
 *
 * <p>For an upstream condition with a true or false {@code sourceHandle}, gate
 * on the matching boolean {@code output.result} (see WorkflowEngine). Without
 * a handle, use the legacy {@code condition} expression, which defaults to true.
 * A retained expression is ignored when an explicit condition handle is present.</p>
 */
@Data
@JsonIgnoreProperties(ignoreUnknown = false)
public class WorkflowEdge {

    private String id;

    /** from is the upstream nodeKey. */
    private String from;

    /** to is the downstream nodeKey. */
    private String to;

    /**
     * Upstream output handle: {@code true} or {@code false} on condition nodes and
     * usually an optional {@code out} elsewhere. Stored in definition_json without
     * a schema migration.
     */
    private String sourceHandle;

    /** Expression (§2.5). Null or empty allows traversal; an explicit sourceHandle takes precedence. */
    private String condition;

    /** Policy for upstream failure on this edge. Overrides the node's onFailure and definition.defaultOnUpstreamFailure. */
    private String onUpstreamFailure;
}
