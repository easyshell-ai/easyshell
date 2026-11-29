package com.easyshell.server.workflow.service;

import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.WorkflowCreateRequest;
import com.easyshell.server.model.dto.WorkflowDraftSaveRequest;
import com.easyshell.server.model.entity.WorkflowVersion;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.workflow.controller.WorkflowAccess;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Validator;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;

/** Draft-only application boundary. Context is supplied by trusted server wiring, never model arguments. */
@Service
public class WorkflowDraftApplicationService {
    private final WorkflowDefinitionService definitions;
    private final WorkflowAccess access;
    private final LiteUserAccess users;
    private final AiSessionAccess sessions;
    private final Validator validator;
    private final ObjectMapper mapper;
    private final SensitiveDataFilter filter;
    private final TransactionTemplate transactions;

    public WorkflowDraftApplicationService(WorkflowDefinitionService definitions, WorkflowAccess access,
            LiteUserAccess users, AiSessionAccess sessions, Validator validator, ObjectMapper mapper,
            SensitiveDataFilter filter, PlatformTransactionManager transactionManager) {
        this.definitions = definitions;
        this.access = access;
        this.users = users;
        this.sessions = sessions;
        this.validator = validator;
        this.mapper = mapper;
        this.filter = filter;
        this.transactions = new TransactionTemplate(transactionManager); // REQUIRED, including saveDraft's transaction
    }

    public enum Status { SUCCEEDED, INVALID, CONFLICT, NOT_FOUND, FORBIDDEN, FAILED }
    public record ResourceRef(String type, String id, String versionId) { }
    public record Result(Status status, String code, ResourceRef resourceRef, JsonNode data) { }
    public record GlobalActor(Authentication authentication, com.easyshell.server.security.ActiveUser user) { }

    public GlobalActor requireGlobalContext(AiToolContext context) {
        if (context == null || !(context.scope() instanceof AiToolContext.Global)) {
            throw new BusinessException(403, "WORKFLOW_GLOBAL_DIRECT_CHAT_REQUIRED");
        }
        var user = users.requireActive(context.userId());
        // Re-reads persisted binding, DIRECT/team/archive state and active account on every invocation.
        sessions.requireRunnable(context.sessionId(), context.userId());
        Authentication auth = new UsernamePasswordAuthenticationToken(user.getId(), user.getUsername(), List.of());
        return new GlobalActor(auth, new com.easyshell.server.security.ActiveUser(user.getId(), user.getUsername()));
    }

    public Result create(AiToolContext context, WorkflowCreateRequest metadata, JsonNode definition,
                         String changelog) {
        return transactions.execute(tx -> {
            GlobalActor actor = requireGlobalContext(context);
            Authentication auth = actor.authentication();
            if (metadata == null || !validator.validate(metadata).isEmpty()) throw invalid();
            requireChangelog(changelog);
            var workflow = definitions.create(metadata, context.userId(), auth, context.sourceIp());
            WorkflowDraftSaveRequest request = new WorkflowDraftSaveRequest();
            request.setDefinition(definition);
            request.setChangelog(changelog);
            request.setExpectedAbsent(true);
            request.setBaseVersion(0);
            request.setOnConflict("reject");
            WorkflowVersion draft = definitions.saveDraft(workflow.getId(), request, context.userId(), auth,
                    context.sourceIp());
            return success("WORKFLOW_DRAFT_CREATED", workflow.getId(), draft);
        });
    }

    public Result read(AiToolContext context, Long workflowId, Long versionId) {
        GlobalActor actor = requireGlobalContext(context);
        requireId(workflowId);
        access.requireWorkflowOwner(workflowId, actor.user());
        if (versionId != null) requireId(versionId);
        Object data = versionId == null ? definitions.detail(workflowId)
                : definitions.versionDefinition(workflowId, versionId);
        return new Result(Status.SUCCEEDED, "WORKFLOW_READ", new ResourceRef("workflow",
                workflowId.toString(), versionId == null ? null : versionId.toString()), safe(data));
    }

    public Result validate(AiToolContext context, JsonNode definition) {
        requireGlobalContext(context);
        return new Result(Status.SUCCEEDED, "WORKFLOW_VALIDATED", null, safe(definitions.validate(definition)));
    }

    public Result save(AiToolContext context, Long workflowId, JsonNode definition, String changelog,
                       Boolean expectedAbsent, Long draftId, Integer baseVersion, String definitionSha256) {
        return transactions.execute(tx -> {
            GlobalActor actor = requireGlobalContext(context);
            Authentication auth = actor.authentication();
            requireId(workflowId);
            access.requireWorkflowOwner(workflowId, actor.user());
            requireChangelog(changelog);
            if (baseVersion == null || baseVersion < 0 || expectedAbsent == null) throw invalid();
            if (expectedAbsent) {
                if (baseVersion != 0 || draftId != null || definitionSha256 != null) throw invalid();
            } else if (draftId == null || draftId <= 0 || definitionSha256 == null
                    || !definitionSha256.matches("[0-9a-f]{64}")) {
                throw invalid();
            }
            WorkflowDraftSaveRequest request = new WorkflowDraftSaveRequest();
            request.setDefinition(definition);
            request.setChangelog(changelog);
            request.setExpectedAbsent(expectedAbsent);
            request.setDraftId(draftId);
            request.setBaseVersion(baseVersion);
            request.setDefinitionSha256(definitionSha256);
            request.setOnConflict("reject");
            WorkflowVersion draft = definitions.saveDraft(workflowId, request, context.userId(), auth,
                    context.sourceIp());
            return success("WORKFLOW_DRAFT_SAVED", workflowId, draft);
        });
    }

    private Result success(String code, Long workflowId, WorkflowVersion draft) {
        var data = mapper.valueToTree(definitions.detailOf(draft));
        ((com.fasterxml.jackson.databind.node.ObjectNode) data).put("draftId", draft.getId());
        return new Result(Status.SUCCEEDED, code,
                new ResourceRef("workflow", workflowId.toString(), draft.getId().toString()),
                safe(data));
    }

    private JsonNode safe(Object data) {
        try {
            return mapper.readTree(filter.filter(mapper.writeValueAsString(data)));
        } catch (Exception failure) {
            throw new IllegalStateException("Unable to encode workflow draft result");
        }
    }

    private static void requireId(Long id) {
        if (id == null || id <= 0) throw invalid();
    }

    private static void requireChangelog(String changelog) {
        if (changelog != null && changelog.length() > 512) throw invalid();
    }

    private static BusinessException invalid() {
        return new BusinessException(400, "WORKFLOW_PARAM_INVALID");
    }
}
