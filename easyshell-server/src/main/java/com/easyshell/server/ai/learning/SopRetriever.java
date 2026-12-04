package com.easyshell.server.ai.learning;

import com.easyshell.server.ai.config.AgenticConfigService;
import com.easyshell.server.ai.model.entity.AiSopTemplate;
import com.easyshell.server.ai.orchestrator.ExecutionPlan;
import com.easyshell.server.ai.repository.AiSopTemplateRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

import java.util.*;

@Slf4j
@Service
@RequiredArgsConstructor
public class SopRetriever {

    private final AiSopTemplateRepository sopTemplateRepository;
    private final AgenticConfigService configService;

    @Autowired(required = false)
    @Lazy
    private VectorStore vectorStore;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    public Optional<AiSopTemplate> findMatchingSop(String userMessage, Long userId) {
        // Legacy SOP vectors are no longer a runtime source. A reviewed Skill or Knowledge
        // entry is selected through its own authorization and retrieval path.
        return Optional.empty();
    }

    public ExecutionPlan sopToPlan(AiSopTemplate sop) {
        try {
            JsonNode root = MAPPER.readTree(sop.getStepsJson());
            JsonNode stepsNode = root.get("steps");
            if (stepsNode == null || !stepsNode.isArray() || stepsNode.isEmpty()) return null;

            List<ExecutionPlan.PlanStep> planSteps = new ArrayList<>();
            for (JsonNode stepNode : stepsNode) {
                int index = stepNode.has("index") ? stepNode.get("index").asInt() : planSteps.size();
                String description = stepNode.has("description") ? stepNode.get("description").asText() : "";
                String agent = stepNode.has("agent") ? stepNode.get("agent").asText() : "execute";

                List<String> tools = new ArrayList<>();
                if (stepNode.has("tools") && stepNode.get("tools").isArray()) {
                    for (JsonNode t : stepNode.get("tools")) {
                        tools.add(t.asText());
                    }
                }

                planSteps.add(ExecutionPlan.PlanStep.builder()
                        .index(index)
                        .description(description)
                        .agent(agent)
                        .tools(tools)
                        .status("pending")
                        .build());
            }

            String risk = root.has("estimated_risk") ? root.get("estimated_risk").asText() : "LOW";

            return ExecutionPlan.builder()
                    .summary("[SOP] " + sop.getTitle())
                    .steps(planSteps)
                    .requiresConfirmation(true)
                    .estimatedRisk(risk)
                    .build();
        } catch (Exception e) {
            com.easyshell.server.ai.memory.AiBackgroundTasks.logFailure("sop-plan", null, e);
            return null;
        }
    }
}
