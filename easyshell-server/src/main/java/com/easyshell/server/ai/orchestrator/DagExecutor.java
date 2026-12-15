package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.agent.AgentDefinition;
import com.easyshell.server.ai.config.AgenticConfigService;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.MessageSource;
import org.springframework.context.annotation.Lazy;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.stereotype.Component;
import reactor.core.publisher.FluxSink;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

@Slf4j
@Component
public class DagExecutor {
    private com.easyshell.server.ai.agent.AgentExecutionResolver agentExecutionResolver;

    @org.springframework.beans.factory.annotation.Autowired
    public void setAgentExecutionResolver(com.easyshell.server.ai.agent.AgentExecutionResolver resolver) {
        this.agentExecutionResolver = resolver;
    }

    private final OrchestratorEngine orchestratorEngine;
    private final ConditionEvaluator conditionEvaluator;
    private final PlanConfirmationManager planConfirmationManager;
    private final AgenticConfigService agenticConfigService;
    private final MessageSource messageSource;
    private final ExecutorService dagExecutor;

    public DagExecutor(
            @Lazy OrchestratorEngine orchestratorEngine,
            ConditionEvaluator conditionEvaluator,
            PlanConfirmationManager planConfirmationManager,
            AgenticConfigService agenticConfigService,
            MessageSource messageSource) {
        this.orchestratorEngine = orchestratorEngine;
        this.conditionEvaluator = conditionEvaluator;
        this.planConfirmationManager = planConfirmationManager;
        this.agenticConfigService = agenticConfigService;
        this.messageSource = messageSource;

        int maxConcurrent = agenticConfigService.getInt("ai.dag.max-concurrent-steps", 5);
        this.dagExecutor = Executors.newFixedThreadPool(maxConcurrent, r -> {
            Thread t = new Thread(r, "dag-executor");
            t.setDaemon(true);
            return t;
        });
    }

    @PreDestroy
    void shutdown() {
        dagExecutor.shutdownNow();
    }

    public void executeDag(ExecutionPlan plan, OrchestratorRequest request,
                           FluxSink<AgentEvent> sink, AtomicBoolean cancelled) {
        List<ExecutionPlan.PlanStep> steps = plan.getSteps();

        // Kahn's algorithm: cycle detection via topological sort
        if (hasCycle(steps)) {
            sink.next(AgentEvent.error(i18n("ai.dag.cycle-detected")));
            return;
        }

        Map<Integer, ConditionEvaluator.StepState> stateMap = new ConcurrentHashMap<>();
        Map<String, String> variables = new ConcurrentHashMap<>();
        Map<Integer, String> stepStatusMap = new ConcurrentHashMap<>();
        Map<Integer, Integer> gotoCounts = new ConcurrentHashMap<>();
        for (ExecutionPlan.PlanStep step : steps) {
            stepStatusMap.put(step.getIndex(), "pending");
        }

        int defaultTimeout = agenticConfigService.getInt("ai.dag.step-timeout-sec", 300);

        while (!request.getRun().isCancelled()) {
            List<ExecutionPlan.PlanStep> readySteps = findReadySteps(steps, stepStatusMap, stateMap);
            if (readySteps.isEmpty()) {
                break;
            }

            List<CompletableFuture<Void>> futures = new ArrayList<>();
            for (ExecutionPlan.PlanStep step : readySteps) {
                if (!request.getRun().accept(() -> {
                    stepStatusMap.put(step.getIndex(), "running");
                    step.setStatus("running");
                })) break;

                // Install before submission: cancellation may discard the queued callback entirely.
                request.getRun().onCancel(() -> {
                    if ("running".equals(step.getStatus())) {
                        step.setStatus("cancelled");
                        stepStatusMap.put(step.getIndex(), "cancelled");
                    }
                });
                futures.add(request.getRun().submit(dagExecutor, () ->
                        executeDagStep(step, request, sink, cancelled, stateMap,
                                variables, stepStatusMap, gotoCounts, defaultTimeout)));
            }

            try {
                CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();
            } catch (Exception e) {
                log.error("DAG execution error: {}", e.getMessage());
            }

            boolean shouldAbort = stepStatusMap.values().stream()
                    .anyMatch("aborted"::equals);
            if (shouldAbort) {
                sink.next(AgentEvent.thinking(i18n("ai.dag.abort"), "system"));
                break;
            }
        }
    }

    private void executeDagStep(ExecutionPlan.PlanStep step, OrchestratorRequest request,
                                FluxSink<AgentEvent> sink, AtomicBoolean cancelled,
                                Map<Integer, ConditionEvaluator.StepState> stateMap,
                                Map<String, String> variables, Map<Integer, String> stepStatusMap,
                                Map<Integer, Integer> gotoCounts, int defaultTimeout) {
        if (request.getRun().isCancelled()) return;
        if (step.getCondition() != null && !step.getCondition().isBlank()) {
            boolean condMet = conditionEvaluator.evaluate(step.getCondition(), stateMap);
            sink.next(AgentEvent.stepConditionEval(step.getIndex(), step.getCondition(), condMet));
            if (!condMet) {
                acceptStatus(request, step, "skipped", stepStatusMap, stateMap);
                return;
            }
        }

        // Checkpoint: wait for human approval before proceeding
        if (step.isCheckpoint()) {
            int checkpointTimeout = agenticConfigService.getInt("ai.dag.checkpoint-timeout-sec", 600);
            try {
                CompletableFuture<Boolean> approval =
                        planConfirmationManager.waitForStepCheckpoint(
                                request.getSessionId(), step.getIndex(), request.getUserId(), checkpointTimeout);
                Boolean approved;
                try (AutoCloseable registration = request.getRun().onCancel(() -> approval.cancel(false))) {
                    if (request.getRun().isCancelled()) return;
                    sink.next(AgentEvent.stepCheckpoint(step.getIndex(), step.getDescription()));
                    approved = approval.get(checkpointTimeout, TimeUnit.SECONDS);
                }
                if (request.getRun().isCancelled()) return;
                if (approved == null || !approved) {
                    acceptStatus(request, step, "skipped", stepStatusMap, stateMap);
                    sink.next(AgentEvent.thinking(i18n("ai.dag.checkpoint.rejected"), "system"));
                    return;
                }
            } catch (TimeoutException e) {
                acceptStatus(request, step, "skipped", stepStatusMap, stateMap);
                sink.next(AgentEvent.thinking(i18n("ai.dag.checkpoint.timeout"), "system"));
                return;
            } catch (Exception e) {
                if (request.getRun().isCancelled()) return;
                log.error("Checkpoint wait error for step {}: {}", step.getIndex(), e.getMessage());
                acceptStatus(request, step, "failed", stepStatusMap, stateMap);
                return;
            }
        }

        String substitutedDescription = substituteVariables(step.getDescription(), step.getInputVars(), variables);
        if (request.getRun().isCancelled()) return;
        // Enrich with host context and tool hints via shared utility
        if (!request.getRun().accept(() -> step.setDescription(substitutedDescription))) return;
        String taskDescription = SubAgentPromptBuilder.buildSubAgentPrompt(step, request);

        sink.next(AgentEvent.stepStart(step.getIndex(), taskDescription,
                step.getAgent() != null ? step.getAgent() : "execute"));

        Optional<AgentDefinition> agentOpt = Optional.empty();
        if (agentExecutionResolver != null) {
            agentOpt = Optional.ofNullable(agentExecutionResolver.planAgent(
                    step.getAgent() == null ? "execute" : step.getAgent(), request.getPlanModelOverride()));
            if (agentOpt.isEmpty() && !agentExecutionResolver.allowsLegacyDefinitions()) {
                acceptStatus(request, step, "failed", stepStatusMap, stateMap);
                sink.next(AgentEvent.error("Plan step uses an unsupported agent type"));
                return;
            }
        }
        if (agentOpt.isEmpty()) {
            acceptStatus(request, step, "failed", stepStatusMap, stateMap);
            sink.next(AgentEvent.error("Workspace agent slot resolver unavailable"));
            return;
        }

        AgentDefinition agentDef = agentOpt.get();
        int timeout = step.getTimeoutSec() != null ? step.getTimeoutSec() : defaultTimeout;

        AtomicBoolean finished = new AtomicBoolean();
        CompletableFuture<Void> deadline = new CompletableFuture<>();
        deadline.orTimeout(timeout, TimeUnit.SECONDS).exceptionally(error -> {
            if (finished.compareAndSet(false, true)) {
                // Opaque tools cannot be rolled back. Stop this response rather than retry or route around it.
                request.getRun().accept(() -> {
                    step.setStatus("timed_out");
                    step.setError("Step timed out after " + timeout + "s");
                    stepStatusMap.put(step.getIndex(), "timed_out");
                });
                request.getRun().fail();
                request.getRun().cancel();
            }
            return null;
        });
        try {
            String delegated = request.getRun().call(() -> orchestratorEngine.delegateSubAgent(
                    agentDef, taskDescription, step.getDescription(), request));
            String result = delegated == null ? "" : delegated;
            if (!finished.compareAndSet(false, true) || request.getRun().isCancelled()) return;
            deadline.complete(null);

            if (!request.getRun().accept(() -> {
                step.setResult(result);
                step.setStatus("completed");
                stepStatusMap.put(step.getIndex(), "completed");
                if (step.getOutputVar() != null && !step.getOutputVar().isBlank()) {
                    variables.put(step.getOutputVar(), result);
                }
                stateMap.put(step.getIndex(), new ConditionEvaluator.StepState("completed", result, result));
                request.getRun().append("\n\n### Step " + step.getIndex() + ": " + step.getDescription() + "\n" + result);
            })) return;
            sink.next(AgentEvent.stepComplete(step.getIndex(), agentDef.getName()));

        } catch (Exception e) {
            if (request.getRun().isCancelled()) return;
            log.error("Step {} execution failed: {}", step.getIndex(), e.getMessage());
            request.getRun().accept(() -> {
                step.setStatus("failed");
                step.setError(e.getMessage());
                handleStepFailure(step, stepStatusMap, stateMap, gotoCounts, sink);
            });
        } finally {
            finished.set(true);
            deadline.complete(null);
        }
    }

    private void acceptStatus(OrchestratorRequest request, ExecutionPlan.PlanStep step, String status,
                              Map<Integer, String> statuses, Map<Integer, ConditionEvaluator.StepState> states) {
        request.getRun().accept(() -> {
            step.setStatus(status);
            statuses.put(step.getIndex(), status);
            states.put(step.getIndex(), new ConditionEvaluator.StepState(status, null, null));
        });
    }

    private void handleStepFailure(ExecutionPlan.PlanStep step,
                                   Map<Integer, String> stepStatusMap,
                                   Map<Integer, ConditionEvaluator.StepState> stateMap,
                                   Map<Integer, Integer> gotoCounts,
                                   FluxSink<AgentEvent> sink) {
        String strategy = step.getOnFailure() != null ? step.getOnFailure() : "abort";
        stateMap.put(step.getIndex(), new ConditionEvaluator.StepState("failed", null, null));

        if ("skip".equals(strategy)) {
            stepStatusMap.put(step.getIndex(), "failed");
            sink.next(AgentEvent.thinking(
                    i18n("ai.step.failed", step.getIndex(), step.getError()), "system"));
        } else if (strategy.startsWith("goto:")) {
            stepStatusMap.put(step.getIndex(), "failed");
            try {
                int gotoIndex = Integer.parseInt(strategy.substring(5));
                int attempts = gotoCounts.merge(gotoIndex, 1, Integer::sum);
                if (attempts > 3) {
                    log.warn("DAG goto limit reached: step={} target={} attempts={}",
                            step.getIndex(), gotoIndex, attempts);
                    step.setStatus("aborted");
                    stepStatusMap.put(step.getIndex(), "aborted");
                    sink.next(AgentEvent.thinking(i18n("ai.dag.abort"), "system"));
                    return;
                }
                stepStatusMap.put(gotoIndex, "pending");
            } catch (NumberFormatException e) {
                log.warn("Invalid goto target in onFailure: {}", strategy);
            }
            sink.next(AgentEvent.thinking(
                    i18n("ai.step.failed", step.getIndex(), step.getError()), "system"));
        } else {
            // abort (default)
            stepStatusMap.put(step.getIndex(), "aborted");
            sink.next(AgentEvent.thinking(
                    i18n("ai.step.failed", step.getIndex(), step.getError()), "system"));
        }
    }

    private List<ExecutionPlan.PlanStep> findReadySteps(
            List<ExecutionPlan.PlanStep> steps,
            Map<Integer, String> stepStatusMap,
            Map<Integer, ConditionEvaluator.StepState> stateMap) {
        List<ExecutionPlan.PlanStep> ready = new ArrayList<>();
        for (ExecutionPlan.PlanStep step : steps) {
            String status = stepStatusMap.get(step.getIndex());
            if (!"pending".equals(status)) continue;

            boolean depsReady = true;
            if (step.getDependsOn() != null) {
                for (Integer dep : step.getDependsOn()) {
                    String depStatus = stepStatusMap.get(dep);
                    if (depStatus == null || "pending".equals(depStatus) || "running".equals(depStatus)) {
                        depsReady = false;
                        break;
                    }
                }
            }
            if (depsReady) {
                ready.add(step);
            }
        }
        return ready;
    }

    /**
     * Kahn's algorithm: returns true if graph has a cycle.
     */
    boolean hasCycle(List<ExecutionPlan.PlanStep> steps) {
        Map<Integer, Set<Integer>> adj = new HashMap<>();
        Map<Integer, Integer> inDegree = new HashMap<>();

        for (ExecutionPlan.PlanStep step : steps) {
            int idx = step.getIndex();
            adj.putIfAbsent(idx, new HashSet<>());
            inDegree.putIfAbsent(idx, 0);
            if (step.getDependsOn() != null) {
                for (Integer dep : step.getDependsOn()) {
                    adj.computeIfAbsent(dep, k -> new HashSet<>()).add(idx);
                    inDegree.merge(idx, 1, Integer::sum);
                }
            }
        }

        Queue<Integer> queue = new LinkedList<>();
        for (var entry : inDegree.entrySet()) {
            if (entry.getValue() == 0) queue.add(entry.getKey());
        }

        int visited = 0;
        while (!queue.isEmpty()) {
            int node = queue.poll();
            visited++;
            for (int neighbor : adj.getOrDefault(node, Set.of())) {
                int newDegree = inDegree.merge(neighbor, -1, Integer::sum);
                if (newDegree == 0) queue.add(neighbor);
            }
        }

        return visited != steps.size();
    }

    private String substituteVariables(String text, Map<String, String> inputVars,
                                       Map<String, String> variables) {
        if (text == null) return null;
        String result = text;

        if (inputVars != null) {
            for (Map.Entry<String, String> entry : inputVars.entrySet()) {
                String varRef = entry.getValue();
                if (varRef != null && varRef.startsWith("${") && varRef.endsWith("}")) {
                    String varName = varRef.substring(2, varRef.length() - 1);
                    String value = variables.getOrDefault(varName, varRef);
                    result = result.replace("${" + entry.getKey() + "}", value);
                }
            }
        }

        for (Map.Entry<String, String> entry : variables.entrySet()) {
            result = result.replace("${" + entry.getKey() + "}", entry.getValue());
        }

        return result;
    }

    private String i18n(String key, Object... args) {
        try {
            return messageSource.getMessage(key, args, LocaleContextHolder.getLocale());
        } catch (Exception e) {
            return key;
        }
    }
}
