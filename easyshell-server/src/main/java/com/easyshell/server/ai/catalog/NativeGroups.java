package com.easyshell.server.ai.catalog;

import com.easyshell.server.ai.action.FormalInvestigation;
import com.easyshell.server.ai.context.PlanToolPolicy;
import com.easyshell.server.ai.context.PlanToolPolicy.Origin;
import com.easyshell.server.ai.extension.McpChatTools;
import com.easyshell.server.ai.knowledge.external.ExternalKnowledge;
import com.easyshell.server.ai.ops.ChatOpsPlan;
import com.easyshell.server.ai.tool.AuditQueryTool;
import com.easyshell.server.ai.tool.ClusterManageTool;
import com.easyshell.server.ai.tool.HostListTool;
import com.easyshell.server.ai.tool.HostSecurityFindingTool;
import com.easyshell.server.ai.tool.KnowledgeBaseTool;
import com.easyshell.server.ai.tool.MonitoringTool;
import com.easyshell.server.ai.tool.ScheduledTaskTool;
import com.easyshell.server.ai.tool.ScriptExecuteTool;
import com.easyshell.server.ai.tool.TaskManageTool;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Business labels for native sources, never a second list of callback names. */
@Component
class NativeGroups {
    enum Topic {
        SITE(SharedReadRegistration.class, null),
        HOSTS(HostListTool.class, Origin.HOSTS),
        CLUSTERS(ClusterManageTool.class, Origin.CLUSTERS),
        MONITORING(MonitoringTool.class, Origin.MONITORING),
        OPS_PLAN(ChatOpsPlan.class, null),
        SECURITY(HostSecurityFindingTool.class, Origin.SECURITY_READ),
        TASKS(TaskManageTool.class, Origin.TASKS),
        INSPECTIONS(ScheduledTaskTool.class, Origin.SCHEDULES),
        AUDIT(AuditQueryTool.class, Origin.AUDIT),
        KNOWLEDGE(KnowledgeBaseTool.class, Origin.KNOWLEDGE),
        SHELL(ScriptExecuteTool.class, null),
        INVESTIGATION(FormalInvestigation.class, null),
        EXTERNAL(ExternalKnowledge.class, null),
        MCP(McpChatTools.class, null);

        final Class<?> source;
        final Origin readOrigin;

        Topic(Class<?> source, Origin readOrigin) {
            this.source = source;
            this.readOrigin = readOrigin;
        }

        Set<String> readNames() {
            if (readOrigin == null) return Set.of();
            if (this == SECURITY) return HostSecurityFindingTool.ordinaryReadNames();
            return Stream.concat(Stream.of(source), Arrays.stream(source.getDeclaredClasses()))
                    .flatMap(type -> Arrays.stream(type.getDeclaredMethods()))
                    .filter(method -> method.isAnnotationPresent(Tool.class))
                    .map(method -> {
                        String name = method.getAnnotation(Tool.class).name();
                        return name.isBlank() ? method.getName() : name;
                    })
                    .filter(name -> PlanToolPolicy.isRead(readOrigin, name))
                    .collect(Collectors.toUnmodifiableSet());
        }
    }

    record Registration(Topic topic, Set<String> names) {}

    private final List<Registration> registrations;

    NativeGroups(ListableBeanFactory beans) {
        registrations = Arrays.stream(Topic.values())
                .filter(topic -> beans.getBeanNamesForType(topic.source, false, false).length > 0)
                .map(topic -> new Registration(topic, topic.readNames()))
                .filter(entry -> entry.topic().readOrigin == null || !entry.names().isEmpty())
                .toList();
    }

    List<Registration> registrations() {
        return registrations;
    }
}
