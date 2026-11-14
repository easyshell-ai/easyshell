/**
 * Inert P3b B1 single-MODEL worker boundary. No beans, tick registrations, threads or activation.
 *
 * <p>Future main wiring must conditionally create both execution and independent maintenance schedules
 * only after centrally owned default-off policy allows execution. One execution lane, no local queue;
 * bounded DB admission/backlog policy belongs to state owner. Disabled means no scans or team threads.
 * Spring maintenance scheduling must remain runnable while an opaque model factory blocks execution.
 * No SSE trigger, TeamService enqueue hook, bound resources, tools, consultation or global runner here.
 *
 * <p>State owner supplies TeamWorkerCandidates: bounded read projections, never permissions, plus
 * authoritative STOPPED observation after user cancellation/archival/fence loss. User cancellation
 * must already have gone through authenticated execution service; ExpiryScan cannot authorize it.
 * Failed renew/observation closes local admission and requests cancellation; durable expiry converges
 * independently. Local slot is retained until actual call exit and run quiescence. No remote provider
 * termination is promised. UNKNOWN is never resent, and reservations remain state-owner controlled.
 *
 * <p>State/model owners supply TrustedRequestResolver and trusted accounting mapper. Resolver persists
 * immutable bounded inputs, checks the exact admitted permit, and must reject resolution until provider
 * output-token caps are enforced. Worker never constructs NoResourceScope, appends, writes repositories
 * or settles usage. DefaultTeamWorkerResultMapper uses the frozen Answer/AnswerUnknownUsage types:
 * a successful answer with unknown usage completes with its token reservation retained; usage
 * uncertainty alone is not an uncertain call outcome. Non-success after possible sending stays
 * conservative. Trusted adapter evidence of a pre-send failure maps to NotSentFailure without
 * fabricating providerReported zero usage; ledger owns settlement. Mapper is not a registered bean.
 *
 * <p>Evidence: mock-only BoundedTeamWorkerTest covers disabled zero effects, claim race, transaction
 * guard, bounded candidates, latest renewed lease, unresolved usage, independent cancel and actual-exit
 * slot ownership. Tests intentionally not executed during the no-Gradle skeleton handoff. Real MySQL
 * races, provider cap enforcement, conditional Spring wiring and full execution integration remain
 * delivery gates owned by main/state/model teams before activation.
 */
package com.easyshell.server.ai.team.worker;
