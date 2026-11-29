package com.easyshell.server.ai.tool;

import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.exception.WorkflowVersionConflictException;
import com.easyshell.server.model.dto.WorkflowCreateRequest;
import com.easyshell.server.workflow.service.WorkflowDraftApplicationService;
import com.easyshell.server.workflow.service.WorkflowDraftApplicationService.Result;
import com.easyshell.server.workflow.service.WorkflowDraftApplicationService.Status;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/** Unbound bean is a factory only: legacy ToolCallbacks.from(bean) must not expose model tools. */
@Component
public final class WorkflowDraftTool {
    private static final Set<String> NAMES = Set.of("createWorkflowDraft", "readWorkflow",
            "validateWorkflowDefinition", "saveWorkflowDraft");
    /**
     * Spring AI 2 parses tool arguments with Jackson 3, which cannot construct a Jackson 2
     * {@link JsonNode}. Tool-facing methods therefore accept generic maps and convert here.
     */
    private static final ObjectMapper JSON = new ObjectMapper();
    private final WorkflowDraftApplicationService application;

    public WorkflowDraftTool(WorkflowDraftApplicationService application) {
        this.application = application;
    }

    /** Only trusted global single-chat wiring may supply this context; no ThreadLocal or HTTP binding. */
    public Bound forContext(AiToolContext context) {
        application.requireGlobalContext(context);
        return new Bound(application, context);
    }

    public ToolCallback[] callbacks(AiToolContext context) {
        ToolCallback[] callbacks = ToolCallbacks.from(forContext(context));
        Set<String> actual = Arrays.stream(callbacks).map(c -> c.getToolDefinition().name())
                .collect(Collectors.toSet());
        if (callbacks.length != NAMES.size() || !actual.equals(NAMES)) {
            throw new IllegalStateException("Unreviewed workflow draft tool registration");
        }
        return Arrays.stream(callbacks).map(TrustedCallback::new).toArray(ToolCallback[]::new);
    }

    /** Registration provenance only; callers must still inspect the actual execution result. */
    public static boolean isTrustedCallback(ToolCallback callback) {
        return callback instanceof TrustedCallback trusted
                && NAMES.contains(trusted.getToolDefinition().name());
    }

    /** Only this factory can wrap its reviewed, context-bound callbacks. */
    public static final class TrustedCallback implements ToolCallback {
        private final ToolCallback delegate;

        private TrustedCallback(ToolCallback delegate) {
            this.delegate = delegate;
        }

        @Override
        public ToolDefinition getToolDefinition() {
            return delegate.getToolDefinition();
        }

        @Override
        public ToolMetadata getToolMetadata() {
            return delegate.getToolMetadata();
        }

        @Override
        public String call(String toolInput) {
            return delegate.call(toolInput);
        }

        @Override
        public String call(String toolInput, ToolContext toolContext) {
            return delegate.call(toolInput, toolContext);
        }
    }

    public static final class Bound {
        private final WorkflowDraftApplicationService application;
        private final AiToolContext context;

        private Bound(WorkflowDraftApplicationService application, AiToolContext context) {
            this.application = application;
            this.context = context;
        }

        @Tool(name = "createWorkflowDraft", resultConverter = Jackson2ToolResultConverter.class,
                description = "Create a persistent workflow draft only; never publish or execute. Not idempotent: never automatically retry this callback, even after a timeout. / 创建持久草稿，不发布、不执行；禁止自动重试。")
        public Result createWorkflowDraftTool(WorkflowCreateRequest metadata, Map<String, Object> definition,
                @ToolParam(required = false) String changelog) {
            return createWorkflowDraft(metadata, tree(definition), changelog);
        }

        public Result createWorkflowDraft(WorkflowCreateRequest metadata, JsonNode definition,
                String changelog) {
            return call(() -> application.create(context, metadata, definition, changelog));
        }

        @Tool(resultConverter = Jackson2ToolResultConverter.class,
                description = "Read a persisted workflow or one of its versions. / 读取持久工作流或其指定版本。")
        public Result readWorkflow(Long workflowId, @ToolParam(required = false) Long versionId) {
            return call(() -> application.read(context, workflowId, versionId));
        }

        @Tool(name = "validateWorkflowDefinition", resultConverter = Jackson2ToolResultConverter.class,
                description = "Validate a workflow definition without executing nodes; valid=false is a validation result. / 校验定义，不执行节点。")
        public Result validateWorkflowDefinitionTool(Map<String, Object> definition) {
            return validateWorkflowDefinition(tree(definition));
        }

        public Result validateWorkflowDefinition(JsonNode definition) {
            return call(() -> application.validate(context, definition));
        }

        @Tool(name = "saveWorkflowDraft", resultConverter = Jackson2ToolResultConverter.class,
                description = "Save draft with exact server revision tokens. Conflict requires reread and user review; never overwrite, copy or automatically retry. / 使用服务端令牌保存草稿；冲突后重读并由用户核对，禁止覆盖或自动重试。")
        public Result saveWorkflowDraftTool(Long workflowId, Map<String, Object> definition,
                @ToolParam(required = false) String changelog, Boolean expectedAbsent,
                @ToolParam(required = false) Long draftId, Integer baseVersion,
                @ToolParam(required = false) String definitionSha256) {
            return saveWorkflowDraft(workflowId, tree(definition), changelog,
                    expectedAbsent, draftId, baseVersion, definitionSha256);
        }

        public Result saveWorkflowDraft(Long workflowId, JsonNode definition,
                String changelog, Boolean expectedAbsent,
                Long draftId, Integer baseVersion, String definitionSha256) {
            return call(() -> application.save(context, workflowId, definition, changelog,
                    expectedAbsent, draftId, baseVersion, definitionSha256));
        }

        private static JsonNode tree(Map<String, Object> value) {
            return value == null ? null : JSON.valueToTree(value);
        }

        private Result call(Supplier<Result> action) {
            // A callback result must not advertise success before an ambient transaction commits.
            if (TransactionSynchronizationManager.isActualTransactionActive()) {
                return failure(Status.FAILED, "WORKFLOW_CALLBACK_TRANSACTION_UNAVAILABLE");
            }
            try {
                return action.get();
            } catch (WorkflowVersionConflictException conflict) {
                return failure(Status.CONFLICT, "WORKFLOW_VERSION_CONFLICT");
            } catch (BusinessException failure) {
                return switch (failure.getCode()) {
                    case 400, 422 -> failure(Status.INVALID, "WORKFLOW_PARAM_INVALID");
                    case 401, 403 -> failure(Status.FORBIDDEN, "WORKFLOW_ACCESS_DENIED");
                    case 404 -> failure(Status.NOT_FOUND, "WORKFLOW_RESOURCE_NOT_FOUND");
                    case 409 -> failure(Status.CONFLICT, "WORKFLOW_CONTEXT_OR_VERSION_CONFLICT");
                    default -> failure(Status.FAILED, "WORKFLOW_DRAFT_FAILED");
                };
            } catch (RuntimeException failure) {
                return failure(Status.FAILED, "WORKFLOW_DRAFT_FAILED");
            }
        }

        private static Result failure(Status status, String code) {
            return new Result(status, code, null, null);
        }
    }
}
