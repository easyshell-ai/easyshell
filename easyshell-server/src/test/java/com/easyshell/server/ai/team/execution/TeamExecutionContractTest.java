package com.easyshell.server.ai.team.execution;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static com.easyshell.server.ai.team.entity.TeamTypes.*;
import static com.easyshell.server.ai.team.execution.TeamExecutionCommands.*;
import static com.easyshell.server.ai.team.execution.TeamExecutionTypes.*;
import static org.junit.jupiter.api.Assertions.*;

class TeamExecutionContractTest {
    private final Instant now = Instant.parse("2026-11-14T00:00:00Z");
    private final WorkRef work = new WorkRef("session", "topic", "work");
    private final RunRef run = new RunRef(work, "run");
    private final Lease lease = new Lease(run, "worker", 1, 0, now.plusSeconds(30));

    @Test
    void outcomeExistsOnlyForFinishedWork() {
        assertThrows(IllegalArgumentException.class,
                () -> new WorkView(work, ExecutionState.RUNNING, ExecutionOutcome.COMPLETED, 0, "run", List.of()));
        assertThrows(IllegalArgumentException.class,
                () -> new WorkView(work, ExecutionState.FINISHED, null, 0, "run", List.of()));
        assertEquals(ExecutionOutcome.UNKNOWN,
                new WorkView(work, ExecutionState.FINISHED, ExecutionOutcome.UNKNOWN, 1, "run", List.of("call")).outcome());
    }

    @Test
    void permitCannotCrossSessionOrRunAndOnlyExposesModel() {
        NoResourceScope scope = new NoResourceScope("snapshot", 1, "digest", now, "session", new Initiator("user", "127.0.0.1"));
        ModelPermit permit = new ModelPermit(new CallRef(run, "call"), new Speaker("seat", "identity"),
                scope, lease, 0, new Reservation("reservation", 100), "model", "input", "digest", 50, now.plusSeconds(20));
        assertEquals(CallKind.MODEL, permit.kind());
        assertThrows(IllegalArgumentException.class, () -> new ModelPermit(new CallRef(run, "call"),
                permit.speaker(), new NoResourceScope("snapshot2", 1, "digest", now, "other-session", scope.initiator()),
                lease, 0, permit.reservation(), "model", "input", "digest", 50, now.plusSeconds(20)));
        assertThrows(IllegalArgumentException.class, () -> new CommitResult(new CallRef(new RunRef(work, "other-run"), "call"),
                lease, 0, new Uncertain("RESPONSE_LOST")));
    }

    @Test
    void finiteBudgetsAndPositiveLeaseAreRequired() {
        assertThrows(IllegalArgumentException.class, () -> new BudgetLimits(0, 100, now));
        assertThrows(IllegalArgumentException.class, () -> new BudgetLimits(1, -1, now));
        assertThrows(IllegalArgumentException.class, () -> new Claim(work, 0, "worker", Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> new AdmitCall(lease, "model", "input", "digest", 10, 11));
        assertThrows(ArithmeticException.class, () -> new Usage(Long.MAX_VALUE, 1, true));
    }

    @Test
    void successfulAnswerCanHaveUnknownUsageWithoutFabricatingZero() {
        ModelResult answer = new AnswerUnknownUsage("complete answer");
        assertInstanceOf(AnswerUnknownUsage.class, answer);
        assertFalse(answer instanceof Uncertain);
        assertThrows(IllegalArgumentException.class, () -> new Answer("answer", new Usage(0, 0, false)));
        assertThrows(IllegalArgumentException.class, () -> new ReconcileUsage(new CallRef(run, "call"), 1, 0,
                new Usage(0, 0, false)));
        assertEquals(1000, new ReconcileUsage(new CallRef(run, "call"), 1, 0,
                new Usage(1000, 20, true)).usage().inputTokens());
    }

    @Test
    void notSentFailureDoesNotFabricateProviderUsage() {
        ModelResult result = new NotSentFailure("MODEL_FACTORY_UNAVAILABLE");
        assertInstanceOf(NotSentFailure.class, result);
        assertFalse(result instanceof KnownFailure);
        assertFalse(result instanceof Uncertain);
        assertThrows(IllegalArgumentException.class, () -> new NotSentFailure(" "));
    }

    @Test
    void phasePermitRequiresHistoricalSourceForExpertAndSummary() {
        var scope = new NoResourceScope("snapshot", 1, "digest", now, "session", new Initiator("user", "127.0.0.1"));
        for (ModelPhase phase : List.of(ModelPhase.EXPERT, ModelPhase.SUMMARY)) {
            assertThrows(IllegalArgumentException.class, () -> new ModelPermit(new CallRef(run, "call"), new Speaker("seat", "identity"),
                    scope, lease, 0, new Reservation("reservation", 100), "model", "input", "digest", 50,
                    now.plusSeconds(20), phase, null, null, 1));
            var permit = new ModelPermit(new CallRef(run, "call"), new Speaker("seat", "identity"), scope, lease, 0,
                    new Reservation("reservation", 100), "model", "input", "digest", 50, now.plusSeconds(20),
                    phase, "planning-call", "decision-digest", 2);
            assertEquals(phase, permit.phase()); assertEquals(2, permit.rootCancellationGeneration());
        }
    }

    @Test
    void expiryCannotMasqueradeAsAuthenticatedCancellation() {
        assertThrows(IllegalArgumentException.class, () -> new ExpireOrCancel(work, 0,
                StopReason.CANCEL_REQUESTED, new ExpiryScan("worker")));
        assertThrows(IllegalArgumentException.class, () -> new ExpireOrCancel(work, 0,
                StopReason.LEASE_EXPIRED, new UserCancellation(new Initiator("user", "127.0.0.1"))));
    }
}
