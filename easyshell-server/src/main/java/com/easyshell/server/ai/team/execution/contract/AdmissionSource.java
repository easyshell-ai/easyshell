package com.easyshell.server.ai.team.execution.contract;

import com.easyshell.server.ai.team.execution.TeamExecutionTypes.*;
import java.util.Objects;

/** Trusted USER/reception evidence verified under the caller's session/topic/resource locks. */
public record AdmissionSource(WorkRef root, String receptionOperationId, long sourceMessageId,
                              long sourceMessageSeq, Initiator initiator) {
    public AdmissionSource {
        Objects.requireNonNull(root); Objects.requireNonNull(initiator);
        if (receptionOperationId == null || receptionOperationId.isBlank() || sourceMessageId <= 0 || sourceMessageSeq <= 0)
            throw new IllegalArgumentException("INVALID_ADMISSION_SOURCE");
    }
}
