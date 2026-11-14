package com.easyshell.server.ai.team.execution;

import com.easyshell.server.ai.team.entity.TeamTypes.*;
import java.time.Instant;
import java.util.List;

/** Deliberate read allowlist: no scope, model input/configuration, raw errors or credentials. */
public final class TeamExecutionViews {
    private TeamExecutionViews() {}
    public record Work(String id, String sessionId, String topicId, ExecutionState state,
                       ExecutionOutcome outcome, String revision, String activeRunId,
                       String callsAdmitted, String reservedTokens, String consumedTokens,
                       Instant createdAt, Instant deadlineAt, boolean root, boolean usageOverReservation,
                       com.easyshell.server.ai.team.model.TeamBudgetMode budgetMode) {
        public Work(String id, String sessionId, String topicId, ExecutionState state, ExecutionOutcome outcome,
                    String revision, String activeRunId, String callsAdmitted, String reservedTokens,
                    String consumedTokens, Instant createdAt, Instant deadlineAt, boolean root, boolean usageOverReservation) {
            this(id, sessionId, topicId, state, outcome, revision, activeRunId, callsAdmitted,
                    reservedTokens, consumedTokens, createdAt, deadlineAt, root, usageOverReservation,
                    com.easyshell.server.ai.team.model.TeamBudgetMode.STRICT);
        }
        public Work(String id, String sessionId, String topicId, ExecutionState state, ExecutionOutcome outcome,
                    String revision, String activeRunId, String callsAdmitted, String reservedTokens,
                    String consumedTokens, Instant createdAt, Instant deadlineAt) {
            this(id, sessionId, topicId, state, outcome, revision, activeRunId, callsAdmitted,
                    reservedTokens, consumedTokens, createdAt, deadlineAt, true, false);
        }
    }
    public record Run(String id, String workItemId, String attempt, ExecutionState state,
                      ExecutionOutcome outcome, String revision, Instant startedAt, Instant finishedAt) {}
    public record Call(String id, String runId, String workItemId, CallKind kind, CallStatus status,
                       String revision, UsageStatus usageStatus, SettlementState settlementState,
                       String reservedTokens, String settledTokens, String usageRevision,
                       Instant startedAt, Instant finishedAt) {}
    public record Page<T>(List<T> items, String nextCursor, boolean hasMore) {
        public Page { items = List.copyOf(items); }
    }
}
