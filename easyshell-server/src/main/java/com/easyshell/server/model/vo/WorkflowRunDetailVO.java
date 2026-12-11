package com.easyshell.server.model.vo;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * Run details (§6.1, GET /runs/{runId}): the run and all node runs.
 *
 * <p>{@link WorkflowRunVO} and {@link WorkflowNodeRunVO} keep stored JSON text and
 * internal entity fields out of the response. {@code WorkflowApiPresenter}
 * assembles both so individual endpoints do not duplicate parsing.</p>
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class WorkflowRunDetailVO {

    private WorkflowRunVO run;

    private List<WorkflowNodeRunVO> nodeRuns;
}
