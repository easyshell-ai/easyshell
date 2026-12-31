package com.easyshell.server.ai.tool.scope;

import com.easyshell.server.ai.resource.ResourceScope;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.orchestrator.TaskObservations;
import com.easyshell.server.ai.orchestrator.ToolOutcome;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.tool.TaskDetailWait;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.hostsecurity.service.HostSecurityDispatchEvidence;
import com.easyshell.server.model.dto.DispatchProvenance;
import com.easyshell.server.model.dto.DispatchSource;
import com.easyshell.server.model.dto.TaskCreateRequest;
import com.easyshell.server.model.vo.TaskDetailVO;
import com.easyshell.server.repository.TaskAccessQueryRepository;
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
            "getTaskStatus", Set.of("taskId"), "getTaskOutput", Set.of("taskId"), "getTaskDetail", Set.of("taskId"));
    private final ScopedToolAccess access;
    private final TaskService tasks;
    private final TaskAccessQueryRepository taskReads;
    private final TaskTargetSnapshotRepository snapshots;
    private final ScopedOperationCallStore calls;
    private final ObjectMapper mapper;
    private final ScopedToolOutput output;
    private final DispatchProvenanceCodec provenance = new DispatchProvenanceCodec();
    private HostSecurityDispatchEvidence investigationEvidence;

    @org.springframework.beans.factory.annotation.Autowired
    public void setInvestigationEvidence(HostSecurityDispatchEvidence investigationEvidence) {
        this.investigationEvidence = investigationEvidence;
    }

    public ScopedOperationToolFactory(ScopedToolAccess access, TaskService tasks, TaskAccessQueryRepository taskReads,
            TaskTargetSnapshotRepository snapshots, ScopedOperationCallStore calls,
            ObjectMapper mapper, SensitiveDataFilter filter) {
        this.access = access;
        this.tasks = tasks;
        this.taskReads = taskReads;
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

    @Override public ToolCallback[] catalog(AiToolContext context) {
        var allowed = callbacks(context);
        if (context.executionMode() != com.easyshell.server.ai.context.ChatExecutionMode.PLAN
                || ResourceScopes.selectedHosts(context.scope()).isEmpty()) return allowed;
        var definitions = Arrays.stream(ToolCallbacks.from(new Bound(context))).map(ToolCallback::getToolDefinition)
                .filter(definition -> definition.name().equals("executeScript"))
                .map(com.easyshell.server.ai.capability.CapabilityRegistry.RequiresBuild::new);
        return java.util.stream.Stream.concat(Arrays.stream(allowed), definitions).toArray(ToolCallback[]::new);
    }

    @Override public String completedResult(AiToolContext context, String taskId) {
        var bound = new Bound(context);
        var detail = bound.authorizedDetail(taskId);
        if (!context.userId().equals(detail.getTask().getCreatedBy()) || !TaskObservations.completed(detail.getTask())) return null;
        return bound.render(detail, true);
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
                 @ToolParam(description = "Timeout seconds, 1 to 3600 (default 600)", required = false) Integer timeoutSeconds) {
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
            request.setTimeoutSeconds(timeoutSeconds == null ? 600 : timeoutSeconds);
            String digest = digest(context, request);
            try {
                String result = calls.execute(id, digest, () -> dispatch(request, source), denied -> {
                    access.requireBoundReadable(context);
                    var binding = investigationBinding();
                    var pending = context.scope() instanceof AiToolContext.Hosts
                            ? tasks.submitForConfirmationSelected(request, context.userId(), "ai_auto",
                                context.sourceIp(), ResourceScopes.selection(context))
                            : tasks.submitForConfirmation(request, context.userId(), "ai_auto",
                                context.sourceIp(), source, ResourceScopes.parentProof(context.scope()));
                    String pendingId = Objects.requireNonNull(pending.getId());
                    if (binding != null) investigationEvidence.append(binding, id, pendingId, true);
                    return output.encode(Map.of("status", "WAITING_CONFIRMATION", "confirmationTaskId", pendingId));
                });
                return result;
            } catch (BusinessException failed) {
                if (com.easyshell.server.service.DispatchProvenanceService.SCOPE_CHANGED.equals(failed.getErrorCode())) {
                    return output.encode(Map.of("status", "SCOPE_CHANGED",
                            "message", "当前会话绑定的资源成员已变化，执行范围已失效。请新建会话并重新选择目标主机；不要重试当前操作。"));
                }
                throw failed;
            }
        }

        private String dispatch(TaskCreateRequest request, DispatchSource source) {
            access.requireBoundReadable(context);
            var binding = investigationBinding();
            var task = context.scope() instanceof AiToolContext.Hosts
                    ? tasks.createAndDispatchSelected(request, context.userId(), ResourceScopes.selection(context))
                    : tasks.createAndDispatch(request, context.userId(), source, ResourceScopes.parentProof(context.scope()));
            String taskId = Objects.requireNonNull(task.getId());
            if (binding != null) investigationEvidence.append(binding, ServerToolInvocation.currentId(), taskId, false);
            return output.encode(Map.of("status", "DISPATCHED", "taskId", taskId));
        }

        private HostSecurityDispatchEvidence.RunBinding investigationBinding() {
            var run = OrchestrationRun.current();
            return run == null || investigationEvidence == null ? null
                    : investigationEvidence.boundRun(run.runId(), context.sessionId(), context.userId());
        }

        @Tool(description = "Read task status for a task from this resource session and fixed host generations.")
        public String getTaskStatus(String taskId) {
            return render(detail(taskId), false);
        }

        @Tool(description = "Read masked job output for a task from this resource session and fixed host generations.")
        public String getTaskOutput(String taskId) {
            var detail = detail(taskId);
            return TaskObservations.observed(detail.getTask(), render(detail, true));
        }

        @Tool(description = "Read task status and masked job output only for this resource session and fixed host generations.")
        public String getTaskDetail(String taskId) {
            var detail = TaskDetailWait.read(() -> detail(taskId), () -> access.readBound(context,
                    () -> taskReads.running(context.userId(), taskId)));
            return TaskObservations.observed(detail.getTask(), render(detail, true));
        }

        private TaskDetailVO detail(String taskId) {
            ServerToolInvocation.currentId();
            try {
                return authorizedDetail(taskId);
            } catch (BusinessException denied) {
                if (denied.getCode() == 403) {
                    ServerToolInvocation.report(ToolOutcome.Status.REJECTED, "TASK_READ_FORBIDDEN");
                }
                throw denied;
            }
        }

        private TaskDetailVO authorizedDetail(String taskId) {
            return access.readBound(context, () -> {
                var snapshot = snapshots.findComplete(taskId).orElseThrow(ScopedOperationToolFactory::outsideTask);
                var selected = new HashSet<>(ResourceScopes.selectedHosts(context.scope()));
                var targets = new HashMap<String, Long>();
                if (snapshot.targets().isEmpty() || !taskId.equals(snapshot.taskId())) throw outsideTask();
                for (var target : snapshot.targets()) {
                    if (!selected.contains(new ResourceScope.HostTarget(target.agentId(), target.generation()))) throw outsideTask();
                    targets.put(target.agentId(), target.generation());
                }
                TaskDetailVO detail = taskReads.detail(context.userId(), taskId).orElseThrow(ScopedOperationToolFactory::outsideTask);
                if (detail.getTask() == null || !taskId.equals(detail.getTask().getId())) throw outsideTask();
                DispatchProvenance saved;
                try { saved = provenance.decode(detail.getTask().getProvenanceJson()); }
                catch (RuntimeException invalid) { throw outsideTask(); }
                if (!saved.resourceBound() || !context.sessionId().equals(saved.sessionId())
                        || saved.source().type() != DispatchSource.Type.CHAT_SESSION
                        || !Objects.equals(ResourceScopes.incident(context), saved.incident())
                        || !matchesTaskScope(saved)
                        || !context.userId().equals(saved.actorUserId())) throw outsideTask();
                var jobs = detail.getJobs() == null ? List.<com.easyshell.server.model.entity.Job>of() : detail.getJobs();
                for (var job : jobs) {
                    if (!taskId.equals(job.getTaskId()) || job.getTargetGeneration() == null
                            || !job.getTargetGeneration().equals(targets.get(job.getAgentId()))) throw outsideTask();
                }
                return detail;
            });
        }

        private boolean matchesTaskScope(DispatchProvenance saved) {
            var current = ResourceScopes.parentProofs(context.scope());
            if (saved.incident() == null) return current.equals(saved.resourceProofs());

            // Automated and interactive turns have different audit origins. Both proofs are
            // validated against their own request, but the incident's host binding must persist.
            if (!(context.scope() instanceof AiToolContext.Hosts) || current.size() != 1) return false;
            var original = saved.hostProofs().get(0);
            var host = current.get(0);
            return original.equals(new ResourceScope(host.resourceAgentId(), host.resourceType(), host.resourceId(),
                    host.resourceGeneration(), host.userId(), original.sourceIp(), host.hosts(), host.membershipRevision()));
        }

        private String render(TaskDetailVO detail, boolean includeOutput) {
            var views = new ArrayList<Map<String, Object>>();
            if (detail.getJobs() != null) for (var job : detail.getJobs()) {
                var view = new LinkedHashMap<String, Object>();
                view.put("jobId", job.getId()); view.put("hostId", job.getAgentId());
                view.put("status", job.getStatus()); view.put("exitCode", job.getExitCode());
                if (includeOutput) view.put("output", job.getOutput());
                views.add(view);
            }
            var result = new LinkedHashMap<String, Object>();
            result.put("taskId", detail.getTask().getId());
            result.put("status", detail.getTask().getStatus());
            result.put("jobs", views);
            return output.encode(result);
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
            var incident = ResourceScopes.incident(context);
            if (incident != null) identity += "incident.v1:" + mapper.writeValueAsString(incident);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest((identity + "selection.v1:" + selectionDigest + mapper.writeValueAsString(request))
                            .getBytes(StandardCharsets.UTF_8)));
        } catch (Exception invalid) { throw new BusinessException(409, "Tool intent unavailable"); }
    }

    private static BusinessException outsideTask() { return new BusinessException(403, "Task outside resource session scope"); }
}
