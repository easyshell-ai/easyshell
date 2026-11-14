package com.easyshell.server.ai.team.worker;

import com.easyshell.server.ai.team.execution.TeamExecutionTypes.ModelPermit;
import com.easyshell.server.ai.team.execution.TeamExecutionTypes.Usage;
import com.easyshell.server.ai.team.model.ModelResult;
import org.junit.jupiter.api.Test;

import static com.easyshell.server.ai.team.execution.TeamExecutionCommands.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

class DefaultTeamWorkerResultMapperTest {
    private final DefaultTeamWorkerResultMapper mapper = new DefaultTeamWorkerResultMapper();
    private final ModelPermit permit = mock(ModelPermit.class);

    @Test void successWithReportedUsagePreservesExactCounts() {
        var result = new ModelResult("answer", ModelResult.Status.SUCCESS,
                new ModelResult.Usage(true, 21, 8, 29), true);
        assertEquals(new Answer("answer", new Usage(21, 8, true)), mapper.map(permit, result));
    }

    @Test void successWithUnknownUsageIsStillDefinitiveAnswer() {
        var result = new ModelResult("answer", ModelResult.Status.SUCCESS, ModelResult.Usage.UNKNOWN, true);
        assertEquals(new AnswerUnknownUsage("answer"), mapper.map(permit, result));
    }

    @Test void blankSuccessWithReportedUsageIsKnownFailureAndPreservesExactCounts() {
        for (var text : new String[]{"", " ", "\t\r\n"}) {
            for (boolean mayHaveBeenSent : new boolean[]{false, true}) {
                var result = new ModelResult(text, ModelResult.Status.SUCCESS,
                        new ModelResult.Usage(true, 21, 8, 29), mayHaveBeenSent);
                assertEquals(new KnownFailure("MODEL_EMPTY_RESPONSE", new Usage(21, 8, true)),
                        mapper.map(permit, result));
            }
        }
    }

    @Test void blankSuccessWithUnknownUsageUsesExplicitSendEvidence() {
        for (var text : new String[]{"", " ", "\t\r\n"}) {
            var sent = new ModelResult(text, ModelResult.Status.SUCCESS, ModelResult.Usage.UNKNOWN, true);
            var notSent = new ModelResult(text, ModelResult.Status.SUCCESS, ModelResult.Usage.UNKNOWN, false);
            assertEquals(new Uncertain("MODEL_EMPTY_RESPONSE"), mapper.map(permit, sent));
            assertEquals(new NotSentFailure("MODEL_EMPTY_RESPONSE"), mapper.map(permit, notSent));
        }
    }

    @Test void legacyBlankSuccessWithReportedUsagePreservesKnownOutcome() {
        var result = new ModelResult("", ModelResult.Status.SUCCESS,
                new ModelResult.Usage(true, 21, 8, 29));
        assertFalse(result.requestMayHaveBeenSent());
        assertEquals(new KnownFailure("MODEL_EMPTY_RESPONSE", new Usage(21, 8, true)),
                mapper.map(permit, result));
    }

    @Test void possiblySentTruncatedWithReportedUsageIsKnownFailureAndPreservesExactCounts() {
        var result = new ModelResult("", ModelResult.Status.TRUNCATED,
                new ModelResult.Usage(true, 21, 8, 29), true);
        assertEquals(new KnownFailure("MODEL_TRUNCATED", new Usage(21, 8, true)),
                mapper.map(permit, result));
    }

    @Test void explicitlyNotSentTruncatedDoesNotSettleContradictoryReportedUsage() {
        var result = new ModelResult("", ModelResult.Status.TRUNCATED,
                new ModelResult.Usage(true, 21, 8, 29), false);
        assertEquals(new NotSentFailure("MODEL_TRUNCATED"), mapper.map(permit, result));
    }

    @Test void truncatedWithUnknownUsageUsesExplicitSendEvidence() {
        var sent = new ModelResult("", ModelResult.Status.TRUNCATED, ModelResult.Usage.UNKNOWN, true);
        var notSent = ModelResult.empty(ModelResult.Status.TRUNCATED);
        assertEquals(new Uncertain("MODEL_TRUNCATED"), mapper.map(permit, sent));
        assertEquals(new NotSentFailure("MODEL_TRUNCATED"), mapper.map(permit, notSent));
    }

    @Test void otherPossibleSendFailuresStayUncertainEvenWithUsageEvidence() {
        for (var status : ModelResult.Status.values()) {
            if (status == ModelResult.Status.SUCCESS || status == ModelResult.Status.TRUNCATED) continue;
            for (var usage : new ModelResult.Usage[]{ModelResult.Usage.UNKNOWN,
                    new ModelResult.Usage(true, 21, 8, 29)}) {
                var result = new ModelResult("", status, usage, true);
                assertEquals(new Uncertain("MODEL_" + status.name()), mapper.map(permit, result));
            }
        }
    }

    @Test void provenPreSendFailureDoesNotInventProviderReportedZeroes() {
        for (var status : ModelResult.Status.values()) {
            if (status == ModelResult.Status.SUCCESS) continue;
            var result = ModelResult.empty(status);
            assertFalse(result.requestMayHaveBeenSent());
            assertEquals(new NotSentFailure("MODEL_" + status.name()), mapper.map(permit, result));
        }
    }

    @Test void nonSuccessPreSendFailuresDoNotBecomeKnownOutcomesFromUsageAlone() {
        for (var status : ModelResult.Status.values()) {
            if (status == ModelResult.Status.SUCCESS) continue;
            var result = new ModelResult("", status, new ModelResult.Usage(true, 21, 8, 29), false);
            assertEquals(new NotSentFailure("MODEL_" + status.name()), mapper.map(permit, result));
        }
    }
}
