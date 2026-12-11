package com.easyshell.server.model.vo;

import lombok.Builder;
import lombok.Data;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * Run response (§6.1): POST /{id}/runs, GET /runs, and the {@code run} field in
 * GET /runs/{runId} and POST /runs/{runId}/cancel.
 *
 * <p>Decode the stored JSON into API objects and {@code currentNodes} into an array
 * so the editor can read the inputs and variables and join the node names. Keep
 * internal fields such as {@code ownerInstance}, {@code heartbeatAt},
 * {@code riskSnapshotJson}, and {@code idempotencyKey} out of the response.</p>
 *
 * <p>Pass {@code input} and {@code variables} through {@code SensitiveDataFilter}
 * before parsing (§6.7.3, outputs 1 and 2). Use the shared {@code ***} mask.</p>
 */
@Data
@Builder
public class WorkflowRunVO {

    private String id;

    private Long workflowId;

    private Long versionId;

    private Integer versionNo;

    /** manual / scheduled(M2) / replay(M3) */
    private String triggerType;

    private String status;

    /** Full trigger input snapshot decoded from input_json and redacted before being returned. */
    private Map<String, Object> input;

    /** Run output decoded from output_json. */
    private Map<String, Object> output;

    private String errorMessage;

    /** Full scalar-variable snapshot from the end-of-wave checkpoint, decoded from variables_json and redacted before being returned. */
    private Map<String, Object> variables;

    /** Whether the variable snapshot was truncated. Treat truncated variables as absent (G-10). */
    private Boolean variablesTruncated;

    /** Keys of nodes executing in the current wave, decoded from the snapshot column into an array. */
    private List<String> currentNodes;

    /** Cancellation request flag, propagated at the next checkpoint (B10). */
    private Boolean cancelRequested;

    private Long startedBy;

    private LocalDateTime createdAt;

    private LocalDateTime startedAt;

    private LocalDateTime finishedAt;

    private Long durationMs;
}
