package com.easyshell.server.ai.team.worker;

import com.easyshell.server.ai.team.execution.TeamExecutionTypes.Lease;
import com.easyshell.server.ai.team.execution.TeamExecutionTypes.WorkRef;
import com.easyshell.server.ai.team.execution.TeamExecutionTypes.StopReason;
import java.util.List;
import java.util.Objects;

/** Read-only DB projections. Hints confer no permission; execution service rechecks every mutation. */
public interface TeamWorkerCandidates {
    /** Stable createdAt/id order, hard limit, QUEUED new global team roots only. Never reclaim RUNNING. */
    List<Queued> queued(int limit);

    /** Stable expiry/id order and hard limit; server clock and authoritative state decide eligibility. */
    List<Expired> expired(int limit);

    /** CURRENT only for the same live owner/fence and executable work; stopped includes user cancellation.
     * This read cannot authorize cancellation or renewal. Query failure must never imply CURRENT.
     */
    Observation observe(Lease lease);

    enum Observation { CURRENT, STOPPED }
    record Queued(WorkRef work, long revision, boolean consultation) {
        public Queued(WorkRef work, long revision) { this(work, revision, false); }
        public Queued { Objects.requireNonNull(work); if (revision < 0) throw new IllegalArgumentException(); }
    }
    record Expired(WorkRef work, long revision, StopReason reason) {
        public Expired {
            Objects.requireNonNull(work); Objects.requireNonNull(reason);
            if (revision < 0 || reason == StopReason.CANCEL_REQUESTED) throw new IllegalArgumentException();
        }
    }
}
