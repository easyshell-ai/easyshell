package com.easyshell.server.ai.team.worker;

import com.easyshell.server.ai.team.execution.TeamConsultationContract.SystemExpiration;
import java.util.List;

/** Read-only bounded DB evidence, not authority. Root revision/generation are current projections;
 * LEASE_EXPIRED includes exact expired root/child Run, owner, fence, work revision and expiry.
 * DEADLINE_EXCEEDED includes WAITING_CHILDREN roots and has no lease. Stable expiry/id ordering,
 * limit 1..100, no user impersonation, writes or provider access. State rechecks clock and evidence.
 */
public interface TeamConsultationExpiryCandidates {
    List<SystemExpiration> expired(int limit);
}
