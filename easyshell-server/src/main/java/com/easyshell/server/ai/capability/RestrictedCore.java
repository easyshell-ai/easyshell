package com.easyshell.server.ai.capability;

import com.easyshell.server.ai.agent.DelegateTaskTool;
import com.easyshell.server.ai.attachment.SessionFileTools;
import com.easyshell.server.ai.context.PlanToolPolicy.Origin;
import com.easyshell.server.ai.tool.*;
import com.easyshell.server.ai.tool.scope.ScopedClusterReadTool;
import com.easyshell.server.ai.tool.scope.ScopedHostReadTool;
import com.easyshell.server.ai.tool.scope.ScopedOperationToolFactory;

/** Definitions for restricted sessions. No execution context exists at reservation time. */
public final class RestrictedCore {
    private RestrictedCore() {}

    public static void describeMissing(CapabilityRegistry catalog) {
        catalog.describeMissing(Origin.SCOPED_READ, ScopedHostReadTool.class, "listHosts");
        catalog.describeMissing(Origin.SCOPED_READ, ScopedClusterReadTool.class, "listClusters");
        catalog.describeMissing(Origin.SCOPED_OPERATIONS, ScopedOperationToolFactory.Bound.class, "executeScript", "getTaskDetail");
        catalog.describeMissing(Origin.WEB_FETCH, WebFetchTool.class, "fetchUrl");
        catalog.describeMissing(Origin.WEB_SEARCH, WebSearchTool.class, "webSearch");
    }

    public static void describePending(CapabilityRegistry catalog) {
        describeMissing(catalog);
        catalog.describeMissing(Origin.TRUSTED_DELEGATION, DelegateTaskTool.class, "delegateTask");
        catalog.describeMissing(Origin.USER_QUESTION, AskUserTool.class, "askUser");
        catalog.describeMissing(Origin.FILES, SessionFileTools.Bound.class, "findFiles", "readFile");
        catalog.describeMissing(Origin.KNOWLEDGE, KnowledgeBaseTool.class, "searchKnowledge");
        catalog.describeMissing(Origin.LOCAL_KNOWLEDGE, KnowledgeBaseTool.LocalBlocks.class, "readKnowledgeBlock");
        catalog.describeGroup(Origin.PROJECT_KNOWLEDGE, ProjectKnowledgeTool.class);
        catalog.describeGroup(Origin.SESSION_TODO, SessionTodoTool.class);
        catalog.describeGroup(Origin.TIME, DateTimeTool.class);
        catalog.describeGroup(Origin.CALCULATOR, CalculatorTool.class);
        catalog.describeGroup(Origin.TEXT, TextProcessTool.class);
        catalog.describeGroup(Origin.DATA, DataFormatTool.class);
        catalog.describeGroup(Origin.ENCODING, EncodingTool.class);
        catalog.groupOperations();
    }
}
