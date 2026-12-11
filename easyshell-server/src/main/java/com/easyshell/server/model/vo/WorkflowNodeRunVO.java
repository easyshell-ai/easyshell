package com.easyshell.server.model.vo;

import lombok.Builder;
import lombok.Data;

import java.time.LocalDateTime;
import java.util.Map;

/**
 * Node run response (§6.1, an entry in {@code nodeRuns[]} from GET /runs/{runId}).
 *
 * <p>As in {@link WorkflowRunVO}, decode the stored {@code inputJson} and
 * {@code outputJson} columns. The monitor needs parameters, output, duration,
 * and the associated task (design §3.13, demo 8). Keep audit hashes, raw parameter
 * names, artifact IDs, agent versions, and cancellation delivery status internal.</p>
 */
@Data
@Builder
public class WorkflowNodeRunVO {

    private String id;

    private String runId;

    private String nodeKey;

    /** start / script-exec / transform / condition / ai-analyze / llm / classifier / code / approval / notify / wait / end */
    private String nodeType;

    /** Start at one and increment for each retry. */
    private Integer attempt;

    private String status;

    /** Application-level reference to task.id for navigation from the monitor. */
    private String taskId;

    /** Rendered parameter map decoded from input_json, without the full rendered script (MF-13). */
    private Map<String, Object> input;

    /** Node output decoded from output_json: full content up to 8192 bytes, or a preview object. */
    private Map<String, Object> output;

    private String errorMessage;

    private String warningMessage;

    private LocalDateTime createdAt;

    private LocalDateTime startedAt;

    private LocalDateTime finishedAt;

    private Long durationMs;
}
