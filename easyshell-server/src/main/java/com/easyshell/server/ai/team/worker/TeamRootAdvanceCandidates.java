package com.easyshell.server.ai.team.worker;

import com.easyshell.server.ai.team.execution.TeamConsultationContract.AdvanceRoot;
import java.util.List;

/** Proposed read-only DB port, not a permission or an in-memory completion callback.
 * Return at most limit (1..100) stable ordered WAITING_CHILDREN roots with durable two-slot evidence,
 * root revision/generation and initial decision digest. Never mutate/claim or send a model request.
 * advanceRoot rechecks readiness/idempotency/cancellation in its own fresh transaction.
 * Runtime/state owner supplies implementation after mappings freeze; no bean/default is provided.
 */
public interface TeamRootAdvanceCandidates {
    List<AdvanceRoot> readyRoots(int limit);
}
