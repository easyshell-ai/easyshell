package com.easyshell.server.ai.team.worker;

import com.easyshell.server.ai.team.entity.TeamTypes.ModelPhase;
import com.easyshell.server.ai.team.execution.*;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.List;
import static com.easyshell.server.ai.team.execution.TeamConsultationContract.*;
import static com.easyshell.server.ai.team.execution.TeamConsultationPorts.*;
import static com.easyshell.server.ai.team.execution.TeamExecutionCommands.*;
import static com.easyshell.server.ai.team.execution.TeamExecutionTypes.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class TeamWorkerStageDispatchTest {
    private final TeamExecutionService execution = mock(TeamExecutionService.class);
    private final TeamConsultationService consultation = mock(TeamConsultationService.class);
    private final TeamExpertCommitContext experts = mock(TeamExpertCommitContext.class);
    private final TeamWorkerStageDispatch dispatch = new TeamWorkerStageDispatch(execution, consultation, experts);
    private final WorkRef work = new WorkRef("s", "t", "w");
    private final Instant now = Instant.parse("2030-01-01T00:00:00Z");
    private final Lease lease = new Lease(new RunRef(work, "run"), "worker", 1, 7, now.plusSeconds(30));

    @Test void singleUsesOnlyExistingExecution() {
        var permit = permit(ModelPhase.SINGLE);
        var answer = new AnswerUnknownUsage("answer");
        dispatch.commit(permit, lease, answer);
        verify(execution).commitResult(new CommitResult(permit.call(), lease, 3, answer));
        verifyNoInteractions(consultation, experts);
    }
    @Test void rawInvalidPlanningIsSentToStateWithoutWorkerParsing() {
        var permit = permit(ModelPhase.PLANNING);
        var raw = new AnswerUnknownUsage("not JSON");
        dispatch.commit(permit, lease, raw);
        verify(consultation).commitCoordinatorOutcome(new CommitCoordinatorOutcome(permit.call(), lease, 3, 7,
                new StageSource(ModelPhase.PLANNING, "input", null, null), raw));
        verifyNoInteractions(execution, experts);
    }
    @Test void summaryUsesSummaryAuthorityAndExpertUsesOriginalRootAdmission() {
        var summary = permit(ModelPhase.SUMMARY);
        var answer = new AnswerUnknownUsage("answer");
        dispatch.commit(summary, lease, answer);
        verify(consultation).commitSummaryResult(new CommitResult(summary.call(), lease, 3, answer));
        var expert = permit(ModelPhase.EXPERT);
        var root = new WorkRef("s", "t", "root");
        var original = new RootAdmissionRef(new RunRef(root, "planning-run"), 4, 9);
        when(experts.load(expert)).thenReturn(new TeamExpertCommitContext.Evidence(root, ExpertSlot.RESOURCE, "q", original));
        dispatch.commit(expert, lease, answer);
        verify(consultation).commitExpertResult(new CommitExpertResult(root, 9, ExpertSlot.RESOURCE, "q",
                new StageSource(ModelPhase.EXPERT, "input", "c0", "decision"),
                new CommitResult(expert.call(), lease, 3, answer), original));
        verifyNoInteractions(execution);
    }
    @Test void boundedAdvanceContinuesAfterStaleRoot() {
        var candidates = mock(TeamRootAdvanceCandidates.class);
        var first = new AdvanceRoot(work, 1, 9, "decision");
        var second = new AdvanceRoot(new WorkRef("s", "t", "other"), 2, 9, "decision2");
        when(candidates.readyRoots(2)).thenReturn(List.of(first, second));
        when(consultation.advanceRoot(first)).thenThrow(new IllegalStateException("race"));
        dispatch.advanceRoots(candidates, 2);
        verify(consultation).advanceRoot(second);
        when(candidates.readyRoots(1)).thenReturn(List.of(first, second));
        assertThrows(IllegalStateException.class, () -> dispatch.advanceRoots(candidates, 1));
    }
    private ModelPermit permit(ModelPhase phase) {
        return new ModelPermit(new CallRef(lease.run(), "call"), new Speaker("p", "i"),
                new NoResourceScope("scope", 1, "digest", now, "s", new Initiator("1", "127.0.0.1")),
                lease, 3, new Reservation("reservation", 100), "config", "input", "digest", 50, now.plusSeconds(30),
                phase, phase == ModelPhase.EXPERT || phase == ModelPhase.SUMMARY ? "c0" : null,
                phase == ModelPhase.EXPERT || phase == ModelPhase.SUMMARY ? "decision" : null, 9);
    }
}
