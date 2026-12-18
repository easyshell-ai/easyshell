package com.easyshell.server.ai.assistant;

import com.easyshell.server.ai.knowledge.KnowledgeSearchService;
import com.easyshell.server.ai.knowledge.SessionMaterials;
import com.easyshell.server.ai.knowledge.external.ExternalKnowledge;
import com.easyshell.server.ai.orchestrator.ChatResourceSelection;
import com.easyshell.server.ai.orchestrator.OrchestratorRequest;
import com.easyshell.server.ai.service.ProjectKnowledgeService;
import com.easyshell.server.common.exception.BusinessException;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Keep session-bound lookups out of the site-wide knowledge source registry. */
@Component
public record TurnKnowledge(KnowledgeSearchService shared, ProjectKnowledgeService projects, SessionMaterials materials,
                            ExternalKnowledge external) {
    static boolean allowsMaterials(OrchestratorRequest request) {
        return request.isSiteInteractive() && request.isEnableTools() && !request.isReviewOnly()
                && request.getIncidentRef() == null && request.getConnectorId() == null
                && request.getSelectedSkill() == null && request.getSelectedMcpId() == null
                && request.getSelectedKnowledgeBaseId() == null
                && (request.getRun() == null || !request.getRun().isDelegated())
                && !ChatResourceSelection.parse(request.getUserMessage()).selected();
    }

    Map<String, Object> search(OrchestratorRequest request, String query, String baseId, int limit,
                               boolean sessionMaterials) {
        if (sessionMaterials) {
            if (baseId != null || !allowsMaterials(request)) throw mismatch();
            return materials.search(request.getUserId(), request.getSessionId(), query, limit);
        }
        if (request.getConnectorId() == null) return shared.retrieve(request.getUserId(), query, baseId, limit, null);
        if (baseId != null || request.getRun() == null) throw mismatch();
        // Only the proven human submission supplies outbound terms. The connector caches one receipt per turn.
        var result = new LinkedHashMap<>(external.lookup(request));
        if (result.get("items") instanceof List<?> items) result.put("items", items.stream().limit(limit).toList());
        request.getRun().materialAnswer().bindExternal(result, request.getConnectorId());
        return result;
    }

    Map<String, Object> read(OrchestratorRequest request, String ref, String baseId, String direction,
                             String cursor, String connectorId) {
        if (ref != null && ref.startsWith("project:")) {
            if (baseId != null || !allowsMaterials(request)) throw mismatch();
            return materials.read(request.getUserId(), request.getSessionId(), ref, direction, cursor);
        }
        if (ref != null && ref.startsWith("external:")) {
            if (connectorId == null || request.getRun() == null
                    || !request.getRun().materialAnswer().hasExternalRef(ref)) throw mismatch();
        } else if (connectorId != null) {
            throw mismatch();
        }
        return shared.read(request.getUserId(), ref, baseId, direction, cursor, connectorId);
    }

    boolean permitsReuse(OrchestratorRequest request, String ref) {
        if (ref.startsWith("project:")) {
            return allowsMaterials(request) && materials.permitsReuse(request.getUserId(), request.getSessionId(), ref);
        }
        if (ref.startsWith("external:") && (request.getConnectorId() == null || request.getRun() == null
                || !request.getRun().materialAnswer().hasExternalRef(ref))) return false;
        return shared.permitsReuse(request.getUserId(), ref, request.getSelectedKnowledgeBaseId(), request.getConnectorId());
    }

    private static BusinessException mismatch() {
        return new BusinessException(403, "KNOWLEDGE_SELECTION_MISMATCH");
    }
}
