package com.easyshell.server.ai.team.worker;

import com.easyshell.server.ai.team.execution.TeamConsultationContract.ExpertSlot;
import com.easyshell.server.ai.team.execution.TeamConsultationPorts.RootAdmissionRef;
import com.easyshell.server.ai.team.execution.TeamExecutionTypes.ModelPermit;
import com.easyshell.server.ai.team.execution.TeamExecutionTypes.WorkRef;
import java.util.Objects;

/** Runtime/state supplies read-only historical Q/C0 evidence; never infer original fence from current lease. */
public interface TeamExpertCommitContext {
    Evidence load(ModelPermit permit);
    record Evidence(WorkRef root, ExpertSlot slot, String consultationCallId, RootAdmissionRef rootAdmission) {
        public Evidence {
            Objects.requireNonNull(root); Objects.requireNonNull(slot); Objects.requireNonNull(rootAdmission);
            if (consultationCallId == null || consultationCallId.isBlank()) throw new IllegalArgumentException();
        }
    }
}
