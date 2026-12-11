package com.easyshell.server.common.exception;

import com.easyshell.server.model.vo.WorkflowVersionConflictVO;
import lombok.Getter;

/**
 * Optimistic lock conflict while saving a draft (§6.1). The conditional base_version update affected no rows.
 *
 * <p>{@code GlobalExceptionHandler} returns HTTP 409 with three options: overwrite,
 * save a copy, or discard and reload. The user chooses explicitly; there is no automatic
 * three-way merge.</p>
 */
@Getter
public class WorkflowVersionConflictException extends RuntimeException {

    private final WorkflowVersionConflictVO conflict;

    public WorkflowVersionConflictException(WorkflowVersionConflictVO conflict) {
        super(conflict.getMessage());
        this.conflict = conflict;
    }
}
