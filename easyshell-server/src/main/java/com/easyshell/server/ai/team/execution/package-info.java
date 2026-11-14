/**
 * P3b B1 internal MODEL-only execution contract. No Spring bean or production activation here.
 *
 * <p>Vocabulary is owned by {@code ai.team.entity.TeamTypes}; TOOL/CONSULTATION enum values
 * do not grant admission. Only new global team sessions are eligible, behind a default-off
 * centrally owned feature policy. No bound runner/global orchestrator execution fallback.
 *
 * <p>Transcript integration is owned by the shared TeamTranscriptAppender, whose API is frozen
 * by main: Target(sessionId, topicId), MessageAppend(Target, MessageBody(UserText/AgentResult),
 * MessageProvenance(UserSubmission(receptionId)/AgentRun(workItemId, runId, callId,
 * admissionFence, expectedCallRevision, leaseOwnerId)), List&lt;Address(participantId)&gt;, replyToId),
 * AppendResult(messageId, messageSeq, EventReceipt). The API lives in ai.team.service.
 * TeamExecutionLifecycleEvents bridges WorkItemChanged/RunChanged/CallChanged through this
 * same appender. Do not create competing writers.
 *
 * <p>Caller locks session -> topic -> root work -> run/call -> reception, then calls appender
 * inside that same transaction. Appender is MANDATORY, takes no reverse upstream locks and
 * performs no remote work. Sender is resolved from ledger. Validate RUNNING under locks, persist
 * Call SUCCEEDED/settlement and flush while Work/Run remain RUNNING, append unique call message
 * using the unchanged expected Call revision, then finish Work/Run and bump Call revision, all
 * in one transaction. Any append failure rolls back the whole transition.
 *
 * <p>Successful unknown usage: SUCCEEDED, usageStatus UNKNOWN, RESERVED, settledModelCalls=1,
 * settledTokens=0, settlementRevision=1 and non-null usage JSON. Root model reservation becomes
 * consumed exactly once; token reservation stays. Later trusted usage CAS settles tokens only,
 * increments revisions, never appends or invokes a model. Remote UNKNOWN has zero settled calls
 * and settlementRevision=0. Actual usage debt is recorded without clipping, with exact arithmetic.
 * NOT_SENT is trusted adapter proof, never an exception inference: FAILED/SETTLED, one consumed
 * admission quota, zero settled tokens, positive settlementRevision and token reservation released.
 * consumedModelCalls counts admission quota, not provider requests or billable calls. No answer
 * is appended and no automatic retry is admitted for this failure.
 *
 * <p>Verification pending schema/appender implementation: real MySQL competing claims, stale
 * lease/fence/revision writes, crash before/after provider send, UNKNOWN reservation retention,
 * exactly one settlement/message, cancellation race, root budgets across attempts and default-off
 * rejection with zero model effects. Constructor tests establish only value-contract invariants.
 */
package com.easyshell.server.ai.team.execution;
