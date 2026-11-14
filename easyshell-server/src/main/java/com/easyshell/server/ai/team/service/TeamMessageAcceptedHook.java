package com.easyshell.server.ai.team.service;

import java.util.List;

/** Internal runtime port. Implementation MUST use MANDATORY and never call a model/provider. */
public interface TeamMessageAcceptedHook {
    /** Compatibility source marker, permitted only for global admission. */
    String LEGACY_GLOBAL_SOURCE_IP = "team-message-hook";

    AcceptedWork admitAndFreeze(AcceptedMessage source);

    record AcceptedMessage(String sessionId, String topicId, String receptionOperationId,
                           String sourceMessageId, String messageCutoffSeq, long actualUserId,
                           String trustedSourceIp, TeamAdmissionContext context) {
        /** Existing B3 callers remain global-only; this marker is never a client address. */
        public AcceptedMessage(String sessionId, String topicId, String receptionOperationId,
                               String sourceMessageId, String messageCutoffSeq, long actualUserId) {
            this(sessionId, topicId, receptionOperationId, sourceMessageId, messageCutoffSeq,
                    actualUserId, LEGACY_GLOBAL_SOURCE_IP, new TeamAdmissionContext.Global());
        }

        public AcceptedMessage {
            if (context == null || trustedSourceIp == null || trustedSourceIp.isBlank()) {
                throw new IllegalArgumentException("INVALID_ADMISSION_CONTEXT");
            }
            if (context instanceof TeamAdmissionContext.Bound bound) {
                var scope = bound.preacquiredScope();
                if (actualUserId <= 0 || !Long.valueOf(actualUserId).equals(scope.userId())
                        || !trustedSourceIp.equals(scope.sourceIp())
                        || LEGACY_GLOBAL_SOURCE_IP.equals(trustedSourceIp)) {
                    throw new IllegalArgumentException("INVALID_BOUND_ADMISSION_CONTEXT");
                }
            }
        }
    }
    record AcceptedWork(List<String> workItemIds) {
        public AcceptedWork { workItemIds = List.copyOf(workItemIds); }
    }
}
