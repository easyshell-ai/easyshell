package com.easyshell.server.ai.team.execution;

import java.util.Optional;

import static com.easyshell.server.ai.team.execution.TeamExecutionCommands.*;
import static com.easyshell.server.ai.team.execution.TeamExecutionTypes.*;

/**
 * B1 frozen worker-facing application boundary. No implementation/bean or feature activation yet.
 * All operations use short transactions; no model, network or waiting on a provider inside them.
 * Lock order: session -> topic -> root work -> run/call -> reception/message/event.
 * Each admission rechecks default-off enablement, new unbound team, effective initiator,
 * OPEN topic, active professional coordinator, immutable scope and finite root budget from DB.
 * This contract exposes neither TOOL nor CONSULT nor automatic retry admission.
 */
public interface TeamExecutionService {
    /**
     * Joins the platform USER append transaction; source message/reception must match initiator.
     * Constructs explicit NoResourceScope on server; clamps requested limits to deployment limits.
     * Returns existing work for the same source, never a second work or a second reception.
     * Does not create a provider request. APPLIED result must include the admitted work ID.
     */
    WorkView admitWork(AdmitWork command);

    /** Internal bound root admission only; old entrance remains global-only. No bound MODEL execution. */
    com.easyshell.server.ai.team.execution.contract.AdmittedRoot admitWork(
            AdmitWork command, com.easyshell.server.ai.team.service.TeamAdmissionContext context);

    /**
     * CAS QUEUED work, create its sole active Run and increment fence atomically.
     * Empty on lost revision/state/claim race. Expired RUNNING calls go through expiry convergence,
     * not this method: lease expiry never authorizes resending a model call.
     */
    Optional<Lease> claim(Claim command);

    /** Same owner/fence, unexpired lease and current revision only; returns new revision/expiry. */
    Lease renew(Renew command);

    /**
     * Reserve root tokens and increment cumulative calls with CAS; allocate fresh call/reservation IDs.
     * Commit MODEL RUNNING plus immutable request reference/digest BEFORE returning a permit.
     * No overlapping unresolved MODEL Call in B1. Attempt/timeout/cancel never resets counters.
     * Model worker invokes the provider once, outside transaction, without callbacks/tools.
     */
    ModelPermit admitCall(AdmitCall command);

    /**
     * Recheck current owner/fence/lease, call revision/state and admission eligibility.
     * Atomically settle once, append final AGENT_RUN answer through TeamTranscriptAppender,
     * and finish Call/Run/Work. Repeated or stale results cannot append or settle again.
     * Appender AgentRun provenance includes work/run/call, admissionFence and expectedCallRevision;
     * appender derives sender from locked ledger, never from worker-supplied Speaker.
     * Appender joins this transaction MANDATORY; no independent message/event writer is permitted.
     * Uncertain leaves reservation RESERVED and records UNKNOWN plus unresolved call reference.
     * NotSentFailure requires trusted adapter proof, consumes one admission quota and releases
     * tokens with usageStatus NOT_SENT; no provider-reported usage or Agent answer is fabricated.
     * Definitive usage beyond reservation is recorded honestly and blocks further admissions.
     */
    WorkView commitResult(CommitResult command);

    /**
     * Settle a SUCCEEDED answer's retained token reservation using trusted provider usage.
     * CAS call/usage revisions and RESERVED -> SETTLED; no model invocation, message append,
     * run restart or second model-call consumption. Actual over-reservation usage is not clipped.
     */
    WorkView reconcileUsage(ReconcileUsage command);

    /**
     * CAS state and increment fence. Unsent queued work can CANCEL/FAIL without provider usage.
     * Already RUNNING without durable outcome becomes UNKNOWN, retains reservation/unresolved refs.
     * FINISHED is not overwritten; local cancel never claims upstream provider termination.
     * User cancellation reauthenticates effective USER; expiry uses server time, not caller time.
     */
    WorkView expireOrCancel(ExpireOrCancel command);
}
