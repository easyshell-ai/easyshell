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

    @Test void everyPossibleSendFailureStaysUncertainEvenWithUsageEvidence() {
        for (var status : ModelResult.Status.values()) {
            if (status == ModelResult.Status.SUCCESS) continue;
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
}
