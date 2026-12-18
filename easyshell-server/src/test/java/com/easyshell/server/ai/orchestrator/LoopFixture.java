package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.agent.AgentDefinition;
import com.easyshell.server.ai.capability.CapabilityRegistry;
import com.easyshell.server.ai.capability.TurnToolContext;
import com.easyshell.server.ai.context.PlanToolPolicy.Origin;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.tool.ToolCallback;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/** Runs the production loop with a fixed fixture registry or an admitted child identity. */
final class LoopFixture {
    private LoopFixture() {}

    static List<AgentEvent> run(OrchestratorEngine engine, OrchestratorRequest request, ChatModel model,
                                String prompt, ToolCallback... callbacks) {
        var registry = new CapabilityRegistry(request.getExecutionMode(), CapabilityRegistry.ScopeKind.TURN);
        registry.register(Origin.WORKFLOW, callbacks);
        var tools = new TurnToolContext(registry, false, null);
        return request.getRun().events(Runnable::run, sink -> engine.executeAgenticLoop(model, tools,
                new ArrayList<>(List.of(new UserMessage(prompt))), request, sink, null))
                .collectList().block(Duration.ofSeconds(8));
    }

    static List<AgentEvent> child(OrchestratorEngine engine, AgentDefinition agent, String prompt,
                                  AiToolContext context, OrchestrationRun run) {
        run.bindSession(context.sessionId(), null);
        return run.events(Runnable::run, sink -> engine.executeAsSubAgent(agent, prompt, run, context, sink))
                .collectList().block(Duration.ofSeconds(8));
    }
}
