package com.easyshell.server.model.vo;

import com.easyshell.server.model.entity.Workflow;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * Workflow details (§6.1, GET /{id}). Return the initial editor state in one request to avoid races between three reads.
 *
 * <p>The editor needs metadata (name, state, ownership), the version history,
 * and the draft's graph and optimistic-lock token. Loading the draft begins the
 * state synchronization in design §4.3. Fetching the versions and draft separately
 * could expose an intermediate state during refresh after publication.
 * {@code draft} is null when no draft exists, for example before the first edit
 * after publication (G-14).</p>
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class WorkflowDetailVO {

    private Workflow workflow;

    /** Version summaries in descending version order, without definitionJson. */
    private List<WorkflowVersionVO> versions;

    /** Current draft summary and definition, or null if there is no draft. */
    private WorkflowVersionDetailVO draft;
}
