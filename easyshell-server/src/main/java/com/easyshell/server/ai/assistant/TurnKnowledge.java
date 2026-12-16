package com.easyshell.server.ai.assistant;

import com.easyshell.server.ai.knowledge.KnowledgeSearchService;
import com.easyshell.server.ai.knowledge.SessionMaterials;
import com.easyshell.server.ai.knowledge.external.ExternalKnowledge;
import com.easyshell.server.ai.memory.PinExperienceTool;
import com.easyshell.server.ai.orchestrator.ChatResourceSelection;
import com.easyshell.server.ai.orchestrator.OrchestratorRequest;
import com.easyshell.server.ai.service.ProjectKnowledgeService;
import com.easyshell.server.common.exception.BusinessException;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.regex.Pattern;

/** Keep session-bound lookups out of the site-wide knowledge source registry. */
@Component
public record TurnKnowledge(KnowledgeSearchService shared, ProjectKnowledgeService projects, SessionMaterials materials,
                            ExternalKnowledge external) {
    private static final Pattern SESSION = Pattern.compile(
            "项目(?:资料|笔记|知识)|專案(?:資料|筆記|知識)|(?:会话|对话|本次聊天)(?:里|中)?(?:的|附加的)?资料"
                    + "|(?:會話|對話)(?:裡|中)?的?資料|(?:已添加|已选|当前|所附)的?(?:资料|来源)"
                    + "|\\b(?:project|session|conversation|chat) (?:materials?|notes?|sources?|notebook|knowledge)\\b"
                    + "|プロジェクト(?:資料|ノート)|프로젝트 (?:자료|노트)|материалы проекта|Projektnotizen"
                    + "|notes du projet|notas del proyecto|notas do projeto", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);

    static boolean asksForMaterials(OrchestratorRequest request) {
        if (!request.isSiteInteractive() || request.getConnectorId() != null || request.getSelectedKnowledgeBaseId() != null
                || request.isReviewOnly() || request.getIncidentRef() != null
                || request.getRun() != null && request.getRun().requiresParentLink()) return false;
        var selection = ChatResourceSelection.parse(request.getUserMessage());
        return !selection.selected() && sessionLookup(SiteQuestion.parse(selection.query(), null));
    }

    static boolean sessionLookup(SiteQuestion question) {
        return !question.history() && !question.explicitAction() && SESSION.matcher(question.text()).find()
                && !PinExperienceTool.requested(question.text());
    }

    Map<String, Object> search(OrchestratorRequest request, String query, String baseId, int limit) {
        if (asksForMaterials(request)) {
            if (baseId != null) throw new BusinessException(403, "KNOWLEDGE_SELECTION_MISMATCH");
            return materials.search(request.getUserId(), request.getSessionId(), query, limit);
        }
        return shared.retrieve(request.getUserId(), query, baseId, limit, null);
    }

    Map<String, Object> read(OrchestratorRequest request, String ref, String baseId, String direction,
                             String cursor, String connectorId) {
        boolean project = ref != null && ref.startsWith("project:");
        if (project != asksForMaterials(request)) throw new BusinessException(403, "KNOWLEDGE_SELECTION_MISMATCH");
        return project ? materials.read(request.getUserId(), request.getSessionId(), ref, direction, cursor)
                : shared.read(request.getUserId(), ref, baseId, direction, cursor, connectorId);
    }

    boolean permitsReuse(OrchestratorRequest request, String ref) {
        if (ref.startsWith("project:")) {
            return asksForMaterials(request) && materials.permitsReuse(request.getUserId(), request.getSessionId(), ref);
        }
        if (asksForMaterials(request)) return false;
        if (ref.startsWith("external:") && request.getConnectorId() == null) {
            return request.getSelectedKnowledgeBaseId() == null && request.isRetrievalOnly() && !request.isReviewOnly()
                    && external.permitsReuse(request.getUserId(), ref, null);
        }
        return shared.permitsReuse(request.getUserId(), ref, request.getSelectedKnowledgeBaseId(), request.getConnectorId());
    }
}
