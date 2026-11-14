package com.easyshell.server.ai.team.runtime;

import com.easyshell.server.ai.team.execution.TeamExecutionTypes.WorkRef;
import com.easyshell.server.ai.team.model.TeamModelAdapter;
import java.util.List;
import com.easyshell.server.ai.team.execution.TeamConsultationPorts.ExpertInput;
import com.easyshell.server.ai.team.execution.TeamConsultationPorts.SummaryInput;
import com.easyshell.server.ai.team.entity.TeamTypes.MissingReason;

/** Execution owner supplies locked ledger validation, not client/model-authored authority. */
public interface ConsultationCaptureAuthority {
    /** Validate frozen CONSULTATION_V1 session, current USER source/cutoff and root admission. */
    PlanningSource planning(WorkRef root, long sourceMessageId);
    /** Validate depth=1, own admitted Q and fixed expert identity; never query another expert reply. */
    ExpertSource expert(ExpertInput command);
    /** Require both fixed child/Q slots and terminal ledger facts; preserve real replies with unknown usage. */
    SummarySource summary(SummaryInput command);

    record Source(long sourceMessageId, long messageCutoffSeq, String coordinatorParticipantId,
                  String coordinatorIdentityId) {}
    record PlanningSource(Source source, List<TeamModelAdapter.Turn> frozenHistory, long availableRootTokens) {
        public PlanningSource { frozenHistory = List.copyOf(frozenHistory); }
    }
    enum Expert { OPERATIONS, SECURITY }
    record ExpertSource(WorkRef root, Source source, Expert expert, String participantId, String identityId,
                        String admittedQuestion, long availableRootTokens) {}
    enum TerminalOutcome { SUCCEEDED, FAILED, UNKNOWN, CANCELLED }
    record Reply(String messageId, String runId, String callId, String answer) {}
    record Slot(Expert expert, WorkRef child, String participantId, String identityId, String question, String consultationCallId,
                TerminalOutcome outcome, Reply reply, MissingReason missingReason) {}
    record SummarySource(Source source, Slot operations, Slot security, long availableRootTokens) {}
}
