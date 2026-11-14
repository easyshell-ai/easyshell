package com.easyshell.server.ai.team.execution.contract;

import com.easyshell.server.ai.team.execution.TeamExecutionTypes.WorkView;
import java.util.Objects;

/** Capture flows straight into planning input in the SAME transaction, never an in-memory queue. */
public record AdmittedRoot(WorkView work, InitialState initialState) {
    public AdmittedRoot { Objects.requireNonNull(work); Objects.requireNonNull(initialState); }
}
