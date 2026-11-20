package com.easyshell.server.ai.tool.scope;

import com.easyshell.server.ai.resource.ResourceScope;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.ai.service.ApprovalWaiter;
import com.easyshell.server.model.dto.DispatchProvenance;
import com.easyshell.server.model.dto.DispatchSource;
import com.easyshell.server.model.dto.TaskCreateRequest;
import com.easyshell.server.model.vo.TaskDetailVO;
import com.easyshell.server.repository.TaskTargetSnapshotRepository;
import com.easyshell.server.service.DispatchProvenanceCodec;
import com.easyshell.server.service.TaskService;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.DeserializationFeature;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/** Server-context-only operations. TaskService owns provenance qualification and the sole risk gate. */
@Component
public final class ScopedOperationToolFactory implements ScopedOperationCallbacks {
    private static final Map<String, Set<String>> ARGUMENTS = Map.of(
            "executeScript", Set.of("scriptContent", "agentIds", "description", "timeoutSeconds"),
            "getTaskStatus", Set.of("taskId"), "getTaskOutput", Set.of("taskId"));
    private final ScopedToolAccess access;
    private final TaskService tasks;
    private final TaskTargetSnapshotRepository snapshots;
    private final ScopedOperationCallStore calls;
    private final ObjectMapper mapper;
    private final ScopedToolOutput output;
    private final DispatchProvenanceCodec provenance = new DispatchProvenanceCodec();
    private ApprovalWaiter approvalWaiter;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setApprovalWaiter(ApprovalWaiter approvalWaiter) { this.approvalWaiter = approvalWaiter; }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.easyshell.server.ai.service.AiChatContinuationService continuations;

    public ScopedOperationToolFactory(ScopedToolAccess access, TaskService tasks,
            TaskTargetSnapshotRepository snapshots, ScopedOperationCallStore calls,
            ObjectMapper mapper, SensitiveDataFilter filter) {
        this.access = access;
        this.tasks = tasks;
        this.snapshots = snapshots;
        this.calls = calls;
        this.mapper = mapper.copy().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        this.output = new ScopedToolOutput(mapper, filter);
    }

    @Override
    public ToolCallback[] callbacks(AiToolContext context) {
        access.requireBoundReadable(context);
        if (ResourceScopes.selectedHosts(context.scope()).isEmpty()) return new ToolCallback[0];
        return Arrays.stream(com.easyshell.server.ai.context.PlanToolPolicy.register(context.executionMode(),
                com.easyshell.server.ai.context.PlanToolPolicy.Origin.SCOPED_OPERATIONS,
                ToolCallbacks.from(new Bound(context)))).map(callback -> new ToolCallback() {
            @Override public ToolDefinition getToolDefinition() { return callback.getToolDefinition(); }
            @Override public ToolMetadata getToolMetadata() { return callback.getToolMetadata(); }
            @Override public String call(String input) {
                ServerToolInvocation.currentId();
                access.requireBoundReadable(context);
                validateArguments(callback.getToolDefinition().name(), input);
                String result = callback.call(input);
                access.requireBoundReadable(context);
                return result;
            }
        }).toArray(ToolCallback[]::new);
    }

    private void validateArguments(String name, String input) {
        try {
            var args = mapper.readTree(input);
            if (args == null || !args.isObject()) throw new IllegalArgumentException();
            var fields = args.fieldNames();
            while (fields.hasNext()) if (!ARGUMENTS.get(name).contains(fields.next())) throw new IllegalArgumentException();
            if (name.equals("executeScript")) {
                if (!args.path("scriptContent").isTextual() || args.path("scriptContent").textValue().isBlank()
                        || !args.path("agentIds").isArray() || args.path("agentIds").isEmpty()) throw new IllegalArgumentException();
                for (var host : args.path("agentIds")) if (!host.isTextual() || host.textValue().isBlank()) throw new IllegalArgumentException();
                if (args.hasNonNull("description") && !args.get("description").isTextual()) throw new IllegalArgumentException();
                if (args.hasNonNull("timeoutSeconds") && (!args.get("timeoutSeconds").isIntegralNumber()
                        || !args.get("timeoutSeconds").canConvertToInt()
                        || args.get("timeoutSeconds").intValue() < 1 || args.get("timeoutSeconds").intValue() > 3600)) throw new IllegalArgumentException();
            } else if (!args.path("taskId").isTextual() || args.path("taskId").textValue().isBlank()) throw new IllegalArgumentException();
        } catch (Exception invalid) {
            throw new BusinessException(400, "Invalid scoped tool arguments");
        }
    }

    /** No confirmation/approval operation is exposed to the model. */
    public final class Bound {
        private final AiToolContext context;
        private Bound(AiToolContext context) { this.context = context; }

        @Tool(description = "Execute a shell script only on explicit host IDs in the bound resource. Risky scripts wait for human confirmation in the platform. UNKNOWN must never be resubmitted.")
        public String executeScript(@ToolParam(description = "Shell script") String scriptContent,
                @ToolParam(description = "Exact host IDs from the bound inventory") List<String> agentIds,
                @ToolParam(description = "Task description", required = false) String description,
                 @ToolParam(description = "Timeout seconds, 1 to 3600", required = false) Integer timeoutSeconds) {
            if (context.executionMode() != com.easyshell.server.ai.context.ChatExecutionMode.BUILD) {
                throw new BusinessException(403, "PLAN mode does not permit dispatch");
            }
            String id = ServerToolInvocation.currentId();
            access.requireBoundReadable(context);
            if (agentIds == null || agentIds.isEmpty() || new HashSet<>(agentIds).size() != agentIds.size()) {
                throw new BusinessException(400, "Explicit unique hosts required");
            }
            agentIds.forEach(host -> ResourceScopes.requireHost(context.scope(), host));
            var source = DispatchSource.chatSession(context.sessionId(), context.sourceIp());
            // Existing provenance type binds actor/session/scope into the durable intent fingerprint.
            var request = new TaskCreateRequest();
            request.setName("[AI] " + (description == null ? "Resource operation" : description));
            request.setScriptContent(scriptContent);
            request.setAgentIds(agentIds.stream().sorted().toList());
            request.setTimeoutSeconds(timeoutSeconds == null ? 60 : timeoutSeconds);
            String digest = digest(context, request);
            try {
                String result = calls.execute(id, digest, () -> dispatch(request, source), denied -> {
                    access.requireBoundReadable(context);
                    var pending = context.scope() instanceof AiToolContext.Hosts
                            ? tasks.submitForConfirmationSelected(request, context.userId(), "ai_auto",
                                context.sourceIp(), source, ResourceScopes.parentProofs(context.scope()))
                            : tasks.submitForConfirmation(request, context.userId(), "ai_auto",
                                context.sourceIp(), source, ResourceScopes.parentProof(context.scope()));
                    return output.encode(Map.of("status", "WAITING_CONFIRMATION", "confirmationTaskId",
                            Objects.requireNonNull(pending.getId())));
                });
                return continuations != null && continuations.suspendEnabled() ? result : awaitConfirmation(result);
            } catch (BusinessException failed) {
                if (com.easyshell.server.service.DispatchProvenanceService.SCOPE_CHANGED.equals(failed.getMessage())) {
                    return output.encode(Map.of("status", "SCOPE_CHANGED",
                            "message", "当前会话绑定的资源成员已变化，执行范围已失效。请新建会话并重新选择目标主机；不要重试当前操作。"));
                }
                throw failed;
            }
        }

        private String dispatch(TaskCreateRequest request, DispatchSource source) {
            access.requireBoundReadable(context);
            var task = context.scope() instanceof AiToolContext.Hosts
                    ? tasks.createAndDispatchSelected(request, context.userId(), source, ResourceScopes.parentProofs(context.scope()))
                    : tasks.createAndDispatch(request, context.userId(), source, ResourceScopes.parentProof(context.scope()));
            return output.encode(Map.of("status", "DISPATCHED", "taskId", Objects.requireNonNull(task.getId())));
        }

        @Tool(description = "Read task status for a task from this resource session and fixed host generations.")
        public String getTaskStatus(String taskId) {
            return read(taskId, false);
        }

        @Tool(description = "Read masked job output for a task from this resource session and fixed host generations.")
        public String getTaskOutput(String taskId) {
            return read(taskId, true);
        }

        /** Block the same AI run until the human decides, then return the real task output. */
        private String awaitConfirmation(String result) {
            if (approvalWaiter == null) return result;
            try {
                var parsed = mapper.readTree(result);
                if (!"WAITING_CONFIRMATION".equals(parsed.path("status").asText())) return result;
                String pendingTaskId = parsed.path("confirmationTaskId").asText(null);
                if (pendingTaskId == null || pendingTaskId.isBlank()) return result;
                var run = com.easyshell.server.ai.orchestrator.OrchestrationRun.current();
                ApprovalWaiter.Outcome outcome = null;
                long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(300);
                while (System.nanoTime() < deadline) {
                    if (run != null && run.isCancelled())
                        return output.encode(Map.of("status", "CANCELLED", "confirmationTaskId", pendingTaskId));
                    var next = approvalWaiter.await(pendingTaskId, java.time.Duration.ofSeconds(1));
                    if (next.status() != ApprovalWaiter.Status.TIMEOUT) { outcome = next; break; }
                }
                if (outcome == null) outcome = new ApprovalWaiter.Outcome(ApprovalWaiter.Status.TIMEOUT, null);
                if (outcome.status() == ApprovalWaiter.Status.APPROVED && outcome.taskId() != null) {
                    for (int attempt = 0; attempt < 60; attempt++) {
                        TaskDetailVO detail = tasks.getTaskDetail(outcome.taskId());
                        Integer status = detail == null || detail.getTask() == null ? null : detail.getTask().getStatus();
                        if (status != null && status != 0 && status != 1) return read(outcome.taskId(), true);
                        try { Thread.sleep(1000); }
                        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); break; }
                    }
                    return output.encode(Map.of("status", "APPROVED_PENDING", "taskId", outcome.taskId()));
                }
                if (outcome.status() == ApprovalWaiter.Status.REJECTED)
                    return output.encode(Map.of("status", "REJECTED", "confirmationTaskId", pendingTaskId));
                // The confirmation stays valid for its own 15-minute window. The chat run must not
                // pretend it expired just because the synchronous wait ended.
                var confirmation = tasks.confirmationSummary(pendingTaskId);
                return output.encode(Map.of("status", "WAITING_DETACHED", "retryable", false,
                        "confirmationTaskId", pendingTaskId,
                        "expiresAt", confirmation == null || confirmation.expiresAt() == null
                                ? "" : confirmation.expiresAt().toString(),
                        "message", "等待已脱离本次运行；确认记录仍有效，可在聊天确认卡或任务中心处理。"));
            } catch (RuntimeException | java.io.IOException failure) {
                return result;
            }
        }

        private String read(String taskId, boolean includeOutput) {
            ServerToolInvocation.currentId();
            return access.readBound(context, () -> {
                var snapshot = snapshots.findComplete(taskId).orElseThrow(ScopedOperationToolFactory::outsideTask);
                if (snapshot.targets().isEmpty() || snapshot.targets().stream().anyMatch(target -> ResourceScopes.selectedHosts(context.scope()).stream()
                        .noneMatch(host -> host.hostId().equals(target.agentId()) && host.generation() == target.generation()))) throw outsideTask();
                TaskDetailVO detail = tasks.getTaskDetail(taskId);
                if (detail == null || detail.getTask() == null || !taskId.equals(detail.getTask().getId())) throw outsideTask();
                DispatchProvenance saved;
                try { saved = provenance.decode(detail.getTask().getProvenanceJson()); }
                catch (RuntimeException invalid) { throw outsideTask(); }
                if (!saved.resourceBound() || !context.sessionId().equals(saved.sessionId())
                        || saved.source().type() != DispatchSource.Type.CHAT_SESSION
                        || !ResourceScopes.parentProofs(context.scope()).equals(saved.resourceProofs())
                        || !context.userId().equals(saved.actorUserId())) throw outsideTask();
                var jobs = detail.getJobs() == null ? List.<com.easyshell.server.model.entity.Job>of() : detail.getJobs();
                var views = new ArrayList<Map<String, Object>>();
                for (var job : jobs) {
                    if (!taskId.equals(job.getTaskId()) || job.getTargetGeneration() == null
                            || snapshot.targets().stream().noneMatch(target -> target.agentId().equals(job.getAgentId())
                            && target.generation() == job.getTargetGeneration())) throw outsideTask();
                    var view = new LinkedHashMap<String, Object>();
                    view.put("hostId", job.getAgentId()); view.put("status", job.getStatus()); view.put("exitCode", job.getExitCode());
                    if (includeOutput) view.put("output", job.getOutput());
                    views.add(view);
                }
                var result = new LinkedHashMap<String, Object>();
                result.put("taskId", taskId); result.put("status", detail.getTask().getStatus()); result.put("jobs", views);
                return output.encode(result);
            });
        }
    }

    private String digest(AiToolContext context, TaskCreateRequest request) {
        try {
            // Bind the complete allowed selection, even when this request uses a smaller subset.
            // Never trim the parent proof passed to TaskService to represent this constraint.
            String selectionDigest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(mapper.writeValueAsBytes(ResourceScopes.selectedHosts(context.scope()))));
            String identity = mapper.writeValueAsString(List.of(context.userId(), context.sessionId(),
                    context.scope().getClass().getSimpleName(), ResourceScopes.parentProofs(context.scope())));
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest((identity + "selection.v1:" + selectionDigest + mapper.writeValueAsString(request))
                            .getBytes(StandardCharsets.UTF_8)));
        } catch (Exception invalid) { throw new BusinessException(409, "Tool intent unavailable"); }
    }

    private static BusinessException outsideTask() { return new BusinessException(403, "Task outside resource session scope"); }
}
