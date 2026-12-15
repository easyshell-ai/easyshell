package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.agent.AgentDefinition;
import com.easyshell.server.ai.agent.AgentDefinitionRepository;
import com.easyshell.server.ai.agent.ReviewerAgent;
import com.easyshell.server.ai.config.AgenticConfigService;
import com.easyshell.server.ai.service.ChatModelFactory;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.MessageSource;
import org.springframework.context.annotation.Lazy;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.stereotype.Component;
import reactor.core.publisher.FluxSink;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

@Slf4j
@Component
public class PlanExecutor {

    private final OrchestratorEngine orchestratorEngine;
    private final ChatModelFactory chatModelFactory;
    private final AgentDefinitionRepository agentDefinitionRepository;
    private final AgenticConfigService agenticConfigService;
    private final MessageSource messageSource;
    private final ReviewerAgent reviewerAgent;
    private final DagExecutor dagExecutor;
    private final ExecutorService parallelExecutor;
    private com.easyshell.server.ai.agent.AgentExecutionResolver agentExecutionResolver;

    @org.springframework.beans.factory.annotation.Autowired
    public void setAgentExecutionResolver(com.easyshell.server.ai.agent.AgentExecutionResolver resolver) {
        this.agentExecutionResolver = resolver;
    }

    public PlanExecutor(
            @Lazy OrchestratorEngine orchestratorEngine,
            ChatModelFactory chatModelFactory,
            AgentDefinitionRepository agentDefinitionRepository,
            AgenticConfigService agenticConfigService,
            MessageSource messageSource,
            ReviewerAgent reviewerAgent,
            DagExecutor dagExecutor) {
        this.orchestratorEngine = orchestratorEngine;
        this.chatModelFactory = chatModelFactory;
        this.agentDefinitionRepository = agentDefinitionRepository;
        this.agenticConfigService = agenticConfigService;
        this.messageSource = messageSource;
        this.reviewerAgent = reviewerAgent;
        this.dagExecutor = dagExecutor;

        int maxParallel = agenticConfigService.getInt("ai.plan.max-parallel-tasks", 5);
        this.parallelExecutor = Executors.newFixedThreadPool(maxParallel, r -> {
            Thread t = new Thread(r, "plan-executor-parallel");
            t.setDaemon(true);
            return t;
        });
    }

    public void executePlan(ExecutionPlan plan, OrchestratorRequest request,
                            FluxSink<AgentEvent> sink, AtomicBoolean cancelled) {
        executePlan(plan, request, sink, cancelled, -1, null);
    }

    /** Continue a simple plan after a delegated child waited and finished. */
    public void executePlanFromStep(ExecutionPlan plan, OrchestratorRequest request,
                                    FluxSink<AgentEvent> sink, AtomicBoolean cancelled,
                                    int stepIndex, String childResult) {
        executePlan(plan, request, sink, cancelled, stepIndex, childResult);
    }

    private void executePlan(ExecutionPlan plan, OrchestratorRequest request,
                             FluxSink<AgentEvent> sink, AtomicBoolean cancelled,
                             int resumeStep, String childResult) {
        if (isDagPlan(plan)) {
            if (resumeStep >= 0) throw new IllegalStateException("DAG plans cannot resume a delegated child step");
            dagExecutor.executeDag(plan, request, sink, cancelled);
        } else {
            executeSimplePlan(plan, request, sink, cancelled, resumeStep, childResult);
        }
        if (request.getDelegationWait() != null || request.getRun().isCancelled()) return;
        // Aggregate all step results into responseContent for persistence
        StringBuilder aggregatedResponse = new StringBuilder();
        for (ExecutionPlan.PlanStep step : plan.getSteps()) {
            if (step.getResult() != null && !step.getResult().isEmpty()) {
                if (aggregatedResponse.length() > 0) {
                    aggregatedResponse.append("\n\n");
                }
                aggregatedResponse.append("### Step ").append(step.getIndex())
                        .append(": ").append(step.getDescription()).append("\n");
                aggregatedResponse.append(step.getResult());
            }
        }
        if (aggregatedResponse.length() > 0) {
            if (!request.getRun().accept(() -> {
                request.setResponseContent(aggregatedResponse.toString());
                request.getRun().response(aggregatedResponse.toString());
            })) return;
            log.debug("Aggregated {} chars of response content from plan steps", aggregatedResponse.length());
        }

        if (request.getRun().isCancelled()) return;
        if (agenticConfigService.getBoolean("ai.plan.summary-enabled", true)) {
            String summary = buildSummary(plan);
            sink.next(AgentEvent.planSummary(summary, plan));
        }

        boolean reviewEnabled = agenticConfigService.getBoolean("ai.review.enabled", true);
        boolean hasWriteOps = plan.getSteps().stream().anyMatch(s -> "execute".equals(s.getAgent()));
        boolean reviewAlways = agenticConfigService.getBoolean("ai.review.always", false);
        if (reviewEnabled && (hasWriteOps || reviewAlways)) {
            sink.next(AgentEvent.reviewStart());
            String lastUserMsg = request.getHistory() != null && !request.getHistory().isEmpty()
                    ? request.getHistory().get(request.getHistory().size() - 1).getText()
                    : null;
            String reviewResult = request.getRun().call(() -> reviewerAgent.review(plan, lastUserMsg,
                    request.getToolContext(), request.getPlanModelOverride()));
            if (request.getRun().isCancelled()) return;
            sink.next(AgentEvent.reviewComplete(reviewResult != null ? reviewResult : i18n("ai.review.complete")));
        }
    }

    private boolean isDagPlan(ExecutionPlan plan) {
        return plan.getSteps().stream().anyMatch(step ->
                (step.getDependsOn() != null && !step.getDependsOn().isEmpty())
                        || step.getCondition() != null
                        || step.isCheckpoint());
    }

    private void executeSimplePlan(ExecutionPlan plan, OrchestratorRequest request,
                                   FluxSink<AgentEvent> sink, AtomicBoolean cancelled,
                                   int resumeStep, String childResult) {
        String failureStrategy = agenticConfigService.get("ai.plan.failure-strategy", "ask_user");
        int maxRetries = agenticConfigService.getInt("ai.plan.max-step-retries", 2);

        List<ExecutionPlan.PlanStep> steps = plan.getSteps();
        Map<Integer, List<ExecutionPlan.PlanStep>> grouped = groupSteps(steps);
        List<Integer> sortedKeys = new ArrayList<>(grouped.keySet());
        Collections.sort(sortedKeys);

        boolean aborted = false;

        for (Integer groupKey : sortedKeys) {
            if (request.getRun().isCancelled() || aborted) break;

            List<ExecutionPlan.PlanStep> groupSteps = grouped.get(groupKey);

            if (groupKey == Integer.MIN_VALUE || groupSteps.size() == 1) {
                for (ExecutionPlan.PlanStep step : groupSteps) {
                    if (request.getRun().isCancelled() || aborted) break;
                    if (resumeStep >= 0 && step.getIndex() < resumeStep) continue;
                    if (resumeStep >= 0 && step.getIndex() == resumeStep) {
                        applyDelegatedResult(step, childResult);
                        sink.next(AgentEvent.stepComplete(step.getIndex(), step.getAgent()));
                        continue;
                    }
                    boolean success;
                    try {
                        success = executeStepWithRetry(step, request, sink, cancelled, maxRetries, failureStrategy);
                    } catch (DelegationWaitException wait) {
                        request.setDelegationWait(new OrchestratorRequest.DelegationWait(step.getIndex(),
                                wait.childSessionId(), wait.childRunId(), wait.childContinuationId()));
                        return;
                    }
                    if (!success) {
                        if ("abort".equals(failureStrategy) || "ask_user".equals(failureStrategy)) {
                            sink.next(AgentEvent.thinking(i18n("ai.plan.abort"), "system"));
                            aborted = true;
                        }
                    }
                }
            } else {
                if (resumeStep >= 0) {
                    groupSteps = groupSteps.stream()
                            .filter(step -> step.getIndex() > resumeStep)
                            .toList();
                    if (groupSteps.isEmpty()) continue;
                }
                aborted = !executeParallelGroup(groupKey, groupSteps, request, sink, cancelled, maxRetries, failureStrategy);
            }
        }
    }

    private Map<Integer, List<ExecutionPlan.PlanStep>> groupSteps(List<ExecutionPlan.PlanStep> steps) {
        Map<Integer, List<ExecutionPlan.PlanStep>> grouped = new LinkedHashMap<>();
        for (ExecutionPlan.PlanStep step : steps) {
            int key = step.getParallelGroup() != null ? step.getParallelGroup() : Integer.MIN_VALUE;
            if (key == Integer.MIN_VALUE) {
                grouped.computeIfAbsent(Integer.MIN_VALUE + step.getIndex(), k -> new ArrayList<>()).add(step);
            } else {
                grouped.computeIfAbsent(key, k -> new ArrayList<>()).add(step);
            }
        }
        return grouped;
    }

    private boolean executeParallelGroup(int group, List<ExecutionPlan.PlanStep> steps,
                                         OrchestratorRequest request, FluxSink<AgentEvent> sink,
                                         AtomicBoolean cancelled, int maxRetries, String failureStrategy) {
        sink.next(AgentEvent.parallelStart(group, steps.size()));
        AtomicInteger completed = new AtomicInteger(0);
        AtomicBoolean anyFailed = new AtomicBoolean(false);

        CompletableFuture<?>[] futures = steps.stream()
                .map(step -> request.getRun().submit(parallelExecutor, () -> {
                    boolean success = executeStepWithRetry(step, request, sink, cancelled, maxRetries, failureStrategy);
                    int done = completed.incrementAndGet();
                    sink.next(AgentEvent.parallelProgress(group, done, steps.size()));
                    if (!success) anyFailed.set(true);
                }))
                .toArray(CompletableFuture[]::new);

        try {
            CompletableFuture.allOf(futures).join();
        } catch (Exception e) {
            log.error("Parallel group {} execution error: {}", group, e.getMessage());
            anyFailed.set(true);
        }

        sink.next(AgentEvent.parallelComplete(group));

        if (anyFailed.get() && ("abort".equals(failureStrategy) || "ask_user".equals(failureStrategy))) {
            sink.next(AgentEvent.thinking(i18n("ai.plan.abort"), "system"));
            return false;
        }
        return true;
    }

    private boolean executeStepWithRetry(ExecutionPlan.PlanStep step, OrchestratorRequest request,
                                         FluxSink<AgentEvent> sink, AtomicBoolean cancelled, int maxRetries,
                                         String failureStrategy) {
        int allowedRetries = "skip".equals(failureStrategy) ? 0 : maxRetries;
        int attempts = 0;
        while (attempts <= allowedRetries) {
            if (request.getRun().isCancelled()) return false;

            if (attempts > 0) {
                sink.next(AgentEvent.stepRetry(step.getIndex(),
                        i18n("ai.step.retry", step.getIndex(), attempts, allowedRetries)));
            }

            boolean success = executeSingleStep(step, request, sink, cancelled);
            if (request.getRun().isCancelled()) return false;
            if (success) return true;

            attempts++;
            if (attempts > allowedRetries) {
                return false;
            }

            if (!request.getRun().accept(() -> {
                step.setStatus("pending");
                step.setError(null);
            })) return false;
        }
        return false;
    }

    private boolean executeSingleStep(ExecutionPlan.PlanStep step, OrchestratorRequest request,
                                      FluxSink<AgentEvent> sink, AtomicBoolean cancelled) {
        if (!request.getRun().accept(() -> step.setStatus("running"))) return false;
        sink.next(AgentEvent.stepStart(step.getIndex(), step.getDescription(),
                step.getAgent() != null ? step.getAgent() : "execute"));

        Optional<AgentDefinition> agentOpt = Optional.empty();
        if (agentExecutionResolver != null) {
            agentOpt = Optional.ofNullable(agentExecutionResolver.planAgent(
                    step.getAgent() == null ? "execute" : step.getAgent(), request.getPlanModelOverride()));
            if (agentOpt.isEmpty() && !agentExecutionResolver.allowsLegacyDefinitions()) {
                step.setStatus("failed");
                step.setError("Unsupported agent type; choose expert, operations, security");
                sink.next(AgentEvent.error("Plan step uses an unsupported agent type"));
                return false;
            }
        }
        if (agentOpt.isEmpty()) {
            if (!request.getRun().accept(() -> step.setStatus("failed"))) return false;
            step.setError("Workspace agent slot resolver unavailable");
            sink.next(AgentEvent.error("Workspace agent slot resolver unavailable"));
            return false;
        }

        AgentDefinition agentDef = agentOpt.get();
        try {
            // Build enriched prompt with host context and step tools
            String enrichedPrompt = SubAgentPromptBuilder.buildSubAgentPrompt(step, request);
            String result = request.getRun().call(() -> orchestratorEngine.delegateSubAgent(agentDef,
                    enrichedPrompt, step.getDescription(), request, step.getParallelGroup() == null));
            if (!request.getRun().accept(() -> {
                step.setResult(result);
                step.setStatus("completed");
                request.getRun().append("\n\n### Step " + step.getIndex() + ": " + step.getDescription() + "\n" + result);
            })) return false;
            sink.next(AgentEvent.stepComplete(step.getIndex(), agentDef.getName()));
            return true;
        } catch (DelegationWaitException wait) {
            throw wait;
        } catch (Exception e) {
            if (request.getRun().isCancelled()) return false;
            log.error("Step {} execution failed: {}", step.getIndex(), e.getMessage());
            if (!request.getRun().accept(() -> {
                step.setStatus("failed");
                step.setError(e.getMessage());
            })) return false;
            sink.next(AgentEvent.thinking(
                    i18n("ai.step.failed", step.getIndex(), e.getMessage()), "system"));
            return false;
        }
    }


    private void applyDelegatedResult(ExecutionPlan.PlanStep step, String childResult) {
        String content = childResult == null ? "" : childResult;
        try {
            var node = new com.fasterxml.jackson.databind.ObjectMapper().readTree(content);
            if (node.hasNonNull("content")) content = node.path("content").asText("");
        } catch (Exception ignored) {
            // The child result is usually its final text; keep it verbatim if not JSON.
        }
        String finalContent = content;
        step.setResult(finalContent);
        step.setStatus("completed");
    }

    private String buildSummary(ExecutionPlan plan) {
        long completed = plan.getSteps().stream().filter(s -> "completed".equals(s.getStatus())).count();
        long failed = plan.getSteps().stream().filter(s -> "failed".equals(s.getStatus())).count();
        long skipped = plan.getSteps().stream().filter(s -> "skipped".equals(s.getStatus())).count();
        return String.format("%d/%d steps completed, %d failed, %d skipped",
                completed, plan.getSteps().size(), failed, skipped);
    }

    private String i18n(String key, Object... args) {
        try {
            return messageSource.getMessage(key, args, LocaleContextHolder.getLocale());
        } catch (Exception e) {
            return key;
        }
    }
}
