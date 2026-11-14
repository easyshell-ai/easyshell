package com.easyshell.server.ai.team.execution;

import static com.easyshell.server.ai.team.execution.TeamExecutionTypes.*;

/**
 * Resource-lane implementation must join the current transaction, current-read/lock authoritative
 * binding, identity, membership and capture refs. Called after session/topic locks and BEFORE root
 * locks. No provider/network work, runtime dependency or lasting bearer authority. Missing/stale
 * proof fails closed. History, cancellation/expiry and late accounting do not require this port.
 */
public interface ResourceScopeVerifier {
    Proof lockAndVerify(BoundReadScope frozenScope, Purpose purpose);
    enum Purpose { WORK_ADMISSION, CLAIM, MODEL_ADMISSION, RESULT_COMMIT }
    /** Exact frozen metadata is verified; no fresh expanded target set is returned. */
    record Proof(BoundReadScope verifiedScope) {
        public Proof { java.util.Objects.requireNonNull(verifiedScope); }
    }
}
