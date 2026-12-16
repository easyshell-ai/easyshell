package com.easyshell.server.ai.assistant;

import com.easyshell.server.ai.config.AgenticConfigService;
import com.easyshell.server.ai.orchestrator.OrchestratorRequest;
import com.easyshell.server.ai.orchestrator.TokenEstimator;
import com.easyshell.server.ai.service.ChatModelFactory;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** Automatic recall consumes only spare input space. Explicit reads use the tool budget. */
@Component
@RequiredArgsConstructor
class ReferenceBudget {
    private final ChatModelFactory models;
    private final AgenticConfigService config;
    private final TokenEstimator estimator;

    int available(OrchestratorRequest request, String facts) {
        int window = models.getContextWindowSize(request.getProvider());
        double reserve = config.getDouble("ai.context.response-reserve-ratio", 0.3);
        if (!(reserve >= 0 && reserve < 1)) reserve = 0.3;
        long free = (long) (window * (1 - reserve)) - estimator.estimate(facts)
                - estimator.estimate(request.getKnowledgeContext()) - estimator.estimate(request.getUserMessage());
        if (request.getHistory() != null) {
            for (var message : request.getHistory()) free -= estimator.estimateMessage(message);
        }
        return (int) Math.max(0, Math.min(free / 10, 1500));
    }

    boolean fits(String value, int available) {
        return estimator.estimate(value) <= available;
    }
}
