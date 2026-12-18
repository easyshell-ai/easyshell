package com.easyshell.server.ai.tool;

import com.easyshell.server.model.vo.ClusterDetailVO;
import com.easyshell.server.model.vo.ClusterVO;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.service.ClusterService;
import com.easyshell.server.service.ClusterCatalog;
import com.easyshell.server.service.HostAclService;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.classification.RuleRepository;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.orchestrator.PlatformOperationConfirmationManager;
import com.easyshell.server.common.exception.BusinessException;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.List;

@Component
public class ClusterManageTool {

    private final ClusterService clusterService;
    private final HostAclService hostAclService;
    private final AuditLogService auditLogService;
    private final PlatformOperationConfirmationManager confirmations;
    private final Long currentUserId;
    @Autowired private com.easyshell.server.security.LiteUserAccess users;
    @Autowired private RuleRepository rules;
    @Autowired private ClusterCatalog catalog;

    @Autowired
    public ClusterManageTool(ClusterService clusterService, HostAclService hostAclService,
                             com.easyshell.server.security.LiteUserAccess users) {
        this(clusterService, hostAclService, (AuditLogService) null, (PlatformOperationConfirmationManager) null, null);
        this.users = users;
    }

    public ClusterManageTool(ClusterService clusterService, HostAclService hostAclService) {
        this(clusterService, hostAclService, (AuditLogService) null, (PlatformOperationConfirmationManager) null, null);
    }

    public ClusterManageTool(ClusterService clusterService, HostAclService hostAclService, AuditLogService auditLogService,
                             PlatformOperationConfirmationManager confirmations) {
        this(clusterService, hostAclService, auditLogService, confirmations, null);
    }

    private ClusterManageTool(ClusterService clusterService, HostAclService hostAclService, AuditLogService auditLogService,
                              PlatformOperationConfirmationManager confirmations, Long userId) {
        this.clusterService = clusterService;
        this.hostAclService = hostAclService;
        this.auditLogService = auditLogService;
        this.confirmations = confirmations;
        this.currentUserId = userId;
    }

    public ClusterManageTool forUser(Long userId, String sourceIp) {
        var bound = new ClusterManageTool(clusterService, hostAclService, auditLogService, confirmations, userId);
        bound.users = users;
        bound.rules = rules;
        bound.catalog = catalog;
        return bound;
    }

    private List<Agent> visibleAgents(List<Agent> agents) {
        if (agents == null) throw new IllegalStateException("Missing cluster members");
        var visible = hostAclService.requireActiveAgentIds(currentUserId);
        return agents.stream().filter(a -> visible.contains(a.getId())).toList();
    }

    @Tool(description = "查询所有集群列表，包括集群名称、描述、包含的主机数量和自定义字段定义")
    public String listClusters() {
        if (currentUserId == null || currentUserId <= 0) return "错误：无法确定当前用户身份，已拒绝查询。";
        try {
            users.requireActive(currentUserId);
            List<ClusterVO> clusters = catalog.list(currentUserId);
            if (clusters.isEmpty()) {
                return "当前没有任何集群";
            }

            StringBuilder sb = new StringBuilder("集群列表:\n");
            for (ClusterVO c : clusters) {
                sb.append(String.format("- [ID:%d] %s | 主机数: %d | 描述: %s\n",
                        c.getId(),
                        c.getName(),
                        c.getAgentCount(),
                        c.getDescription() != null ? c.getDescription() : "无"));
                if (c.getCustomFields() != null && !c.getCustomFields().isEmpty()) {
                    sb.append("  自定义字段: ").append(formatDefinitions(c.getCustomFields())).append("\n");
                }
            }
            return sb.toString();
        } catch (Exception e) {
            return "查询集群列表失败";
        }
    }

    @Tool(description = "查询指定集群的详细信息，包括集群自定义字段定义、所有主机及其自定义字段值")
    public String getClusterDetail(@ToolParam(description = "集群 ID") Long id) {
        if (currentUserId == null || currentUserId <= 0) return "错误：无法确定当前用户身份，已拒绝查询。";
        try {
            users.requireActive(currentUserId);
            ClusterDetailVO detail = clusterService.getDetail(id);
            List<Agent> agents = visibleAgents(detail.getAgents());
            StringBuilder sb = new StringBuilder();
            sb.append(String.format("集群: %s\nID: %d\n描述: %s\n",
                    detail.getName(), detail.getId(),
                    detail.getDescription() != null ? detail.getDescription() : "无"));
            if (detail.getCustomFields() != null && !detail.getCustomFields().isEmpty()) {
                sb.append("自定义字段: ").append(formatDefinitions(detail.getCustomFields())).append("\n");
            }
            sb.append("\n");

            if (!agents.isEmpty()) {
                sb.append("包含主机:\n");
                var values = detail.getMemberFieldValues() == null ? java.util.Map.<String, java.util.Map<String,Object>>of()
                        : detail.getMemberFieldValues();
                for (var agent : agents) {
                    sb.append(String.format("  - %s (%s) ID: %s | 状态: %s\n",
                            agent.getHostname(), agent.getIp(), agent.getId(),
                            agent.getStatus() == 1 ? "在线" : "离线"));
                    var memberValues = values.get(agent.getId());
                    if (detail.getCustomFields() != null && !detail.getCustomFields().isEmpty()) {
                        sb.append("    自定义字段: ");
                        if (memberValues == null || memberValues.isEmpty()) {
                            sb.append("未填写");
                        } else {
                            sb.append(detail.getCustomFields().stream()
                                    .map(field -> field.getLabel() + "=" + formatValue(memberValues.get(String.valueOf(field.getId()))))
                                    .collect(java.util.stream.Collectors.joining("; ")));
                        }
                        sb.append("\n");
                    }
                }
            } else {
                sb.append("集群内暂无主机\n");
            }
            return sb.toString();
        } catch (Exception e) {
            return "查询集群详情失败";
        }
    }

    @Tool(description = "请求将指定主机加入指定集群。先生成平台操作确认卡，当前用户确认后才会执行。")
    public String requestAddClusterMembers(@ToolParam(description = "集群 ID") Long clusterId,
                                           @ToolParam(description = "要加入的主机 Agent ID 列表") List<String> agentIds) {
        if (!active()) return "错误：需要有效账号，操作已拒绝。";
        String blocked = platformOperationBlockedReason();
        if (blocked != null) return blocked;
        try {
            if (agentIds == null || agentIds.isEmpty() || agentIds.stream().anyMatch(id -> id == null || id.isBlank()))
                throw new BusinessException(400, "Agent IDs required");
            List<String> ids = agentIds.stream().distinct().sorted().toList();
            var cluster = clusterService.getDetail(clusterId);
            var existing = cluster.getAgents().stream().map(Agent::getId).collect(java.util.stream.Collectors.toSet());
            var hosts = ids.stream().filter(id -> !existing.contains(id)).map(id -> {
                if (!hostAclService.canAccess(currentUserId, id)) throw new BusinessException(404, "Host unavailable");
                return id;
            }).toList();
            if (hosts.isEmpty()) return "这些主机已在集群中，无需变更。";
            var intent = new java.util.LinkedHashMap<String, Object>();
            intent.put("action", "ADD_CLUSTER_MEMBERS"); intent.put("clusterId", clusterId); intent.put("clusterName", cluster.getName());
            intent.put("agentIds", hosts); intent.put("existingAgentIds", ids.stream().filter(existing::contains).toList());
            return requestConfirmation(intent, "加入集群", "将主机加入集群会改变集群成员关系，可能影响按集群寻址的巡检和任务。请核对目标后确认。");
        } catch (Exception error) { return "无法准备集群成员变更：" + safe(error); }
    }

    @Tool(description = "请求将指定主机从指定集群移除。先生成平台操作确认卡，当前用户确认后才会执行。")
    public String requestRemoveClusterMember(@ToolParam(description = "集群 ID") Long clusterId,
                                             @ToolParam(description = "要移除的主机 Agent ID") String agentId) {
        if (!active()) return "错误：需要有效账号，操作已拒绝。";
        String blocked = platformOperationBlockedReason();
        if (blocked != null) return blocked;
        if (agentId == null || agentId.isBlank()) return "错误：请指定要移除的主机。";
        try {
            var cluster = clusterService.getDetail(clusterId);
            Agent member = cluster.getAgents().stream().filter(a -> agentId.equals(a.getId())).findFirst()
                    .orElseThrow(() -> new BusinessException(404, "Host is not a cluster member"));
            var intent = new java.util.LinkedHashMap<String, Object>();
            intent.put("action", "REMOVE_CLUSTER_MEMBER"); intent.put("clusterId", clusterId); intent.put("clusterName", cluster.getName());
            intent.put("agentId", agentId); intent.put("hostname", member.getHostname());
            return requestConfirmation(intent, "从集群移除主机", "移除主机会改变集群成员关系，可能影响按集群寻址的巡检和任务。请核对目标后确认。");
        } catch (Exception error) { return "无法准备集群成员变更：" + safe(error); }
    }

    @Tool(description = "请求创建集群。先生成平台操作确认卡，当前用户确认后才会执行。")
    public String requestCreateCluster(@ToolParam(description = "集群名称") String name,
                                       @ToolParam(description = "集群描述", required = false) String description) {
        if (!active()) return "错误：需要有效账号，操作已拒绝。";
        String blocked = platformOperationBlockedReason();
        if (blocked != null) return blocked;
        if (name == null || name.isBlank()) return "错误：集群名称不能为空。";
        try {
            String trimmed = name.trim();
            if (clusterService.existsByName(trimmed))
                return "集群名称已存在，请更换名称。";
            var intent = new java.util.LinkedHashMap<String, Object>();
            intent.put("action", "CREATE_CLUSTER"); intent.put("name", trimmed);
            intent.put("description", description == null ? "" : description.trim());
            return requestConfirmation(intent, "创建集群", "将创建一个新的集群。请核对名称和描述后确认。");
        } catch (Exception error) { return "无法准备创建集群：" + safe(error); }
    }

    @Tool(description = "请求修改集群名称或描述。先生成平台操作确认卡，当前用户确认后才会执行。")
    public String requestUpdateCluster(@ToolParam(description = "集群 ID") Long clusterId,
                                       @ToolParam(description = "新的集群名称") String name,
                                       @ToolParam(description = "新的集群描述", required = false) String description) {
        if (!active()) return "错误：需要有效账号，操作已拒绝。";
        String blocked = platformOperationBlockedReason();
        if (blocked != null) return blocked;
        if (name == null || name.isBlank()) return "错误：集群名称不能为空。";
        try {
            var cluster = clusterService.getDetail(clusterId);
            var intent = new java.util.LinkedHashMap<String, Object>();
            intent.put("action", "UPDATE_CLUSTER"); intent.put("clusterId", clusterId);
            intent.put("currentName", cluster.getName());
            intent.put("currentDescription", cluster.getDescription() == null ? "" : cluster.getDescription());
            intent.put("name", name.trim()); intent.put("description", description == null ? "" : description.trim());
            return requestConfirmation(intent, "修改集群", "将修改集群名称或描述。请核对变更内容后确认。");
        } catch (Exception error) { return "无法准备修改集群：" + safe(error); }
    }

    @Tool(description = "请求删除集群。会同时移除集群成员关系，先生成平台操作确认卡，当前用户确认后才会执行。")
    public String requestDeleteCluster(@ToolParam(description = "集群 ID") Long clusterId) {
        if (!active()) return "错误：需要有效账号，操作已拒绝。";
        String blocked = platformOperationBlockedReason();
        if (blocked != null) return blocked;
        try {
            if (rules != null && rules.findCurrent(clusterId) != null) {
                return "This is a rule cluster. Use requestDeleteRuleCluster or the manual cluster controls.";
            }
            var cluster = clusterService.getDetail(clusterId);
            var intent = new java.util.LinkedHashMap<String, Object>();
            intent.put("action", "DELETE_CLUSTER"); intent.put("clusterId", clusterId); intent.put("clusterName", cluster.getName());
            intent.put("memberIds", cluster.getAgents().stream().map(Agent::getId).sorted().toList());
            return requestConfirmation(intent, "删除集群",
                    "将永久删除集群及其成员关系，不会卸载主机。该操作不可撤销，请确认目标集群。");
        } catch (Exception error) { return "无法准备删除集群：" + safe(error); }
    }

    private String formatDefinitions(java.util.List<com.easyshell.server.model.vo.ClusterCustomFieldVO> fields) {
        return fields.stream().map(field -> {
            String options = field.getOptions() == null || field.getOptions().isEmpty()
                    ? "" : "[" + String.join(",", field.getOptions()) + "]";
            return field.getLabel() + "(" + field.getType() + options + (field.isRequired() ? ",必填" : "") + ")";
        }).collect(java.util.stream.Collectors.joining("; "));
    }

    private String formatValue(Object value) {
        if (value == null) return "未填写";
        if (value instanceof java.util.Collection<?> collection) {
            return collection.stream().map(String::valueOf).collect(java.util.stream.Collectors.joining(","));
        }
        return String.valueOf(value);
    }

    private boolean active() {
        if (currentUserId == null || currentUserId <= 0) return false;
        try { users.requireActive(currentUserId); return true; } catch (RuntimeException ignored) { return false; }
    }

    /** Reads are allowed in PLAN; only an active BUILD run may request a platform mutation. */
    private String platformOperationBlockedReason() {
        OrchestrationRun run = OrchestrationRun.current();
        if (run == null) return "错误：平台操作只能在有效 AI 对话中发起。";
        if (run.executionMode() == com.easyshell.server.ai.context.ChatExecutionMode.PLAN)
            return "错误：Plan 模式只允许查询和准备，不能变更集群。";
        if (run.sessionId() == null || run.sessionId().isBlank()) return "错误：当前对话身份不可用，操作已拒绝。";
        if (!run.hasEventEmitter()) return "错误：当前对话无法显示确认卡，操作未执行。";
        if (confirmations == null) return "错误：平台操作确认不可用。";
        return null;
    }

    private String requestConfirmation(java.util.Map<String, Object> intent, String title, String risk) throws Exception {
        String blocked = platformOperationBlockedReason();
        if (blocked != null) return blocked;
        OrchestrationRun run = OrchestrationRun.current();
        var pending = confirmations.register(run.sessionId(), currentUserId, intent);
        var boundIntent = new java.util.LinkedHashMap<String, Object>(intent);
        boundIntent.put("operationId", pending.id());
        var cancelHook = run.onCancel(() -> confirmations.cancel(pending.id()));
        try {
            run.registerPlatformConfirmation(pending.id(), boundIntent);
        } catch (RuntimeException refused) {
            confirmations.cancel(pending.id());
            try { cancelHook.close(); } catch (Exception ignored) { }
            return "错误：当前对话已结束，平台操作未执行。";
        }
        var data = new java.util.LinkedHashMap<String, Object>(intent);
        data.put("operationId", pending.id()); data.put("title", title); data.put("risk", risk);
        data.put("target", switch (String.valueOf(intent.get("action"))) {
            case "CREATE_CLUSTER" -> String.valueOf(intent.get("name"));
            case "UPDATE_CLUSTER" -> intent.get("currentName") + " → " + intent.get("name");
            default -> String.valueOf(intent.get("clusterName"));
        });
        if (!run.emit(com.easyshell.server.ai.orchestrator.AgentEvent.platformOperationConfirmation(data))) {
            confirmations.cancel(pending.id());
            run.removePlatformConfirmation(pending.id());
            try { cancelHook.close(); } catch (Exception ignored) { }
            return "错误：无法显示平台操作确认卡，操作未执行。";
        }
        try {
            Boolean accepted = pending.decision().get();
            var exact = run.consumePlatformConfirmation(pending.id());
            if (!Boolean.TRUE.equals(accepted) || exact == null) return "平台操作已取消或确认已失效，不会执行。";
            if (run.isCancelled()) return "对话已取消，平台操作未执行。";
            return apply(exact);
        } catch (InterruptedException interrupted) {
            run.removePlatformConfirmation(pending.id());
            Thread.currentThread().interrupt(); return "平台操作等待确认已中断，不会执行。";
        } catch (java.util.concurrent.ExecutionException failed) {
            run.removePlatformConfirmation(pending.id());
            return failed.getCause() instanceof java.util.concurrent.TimeoutException
                    ? "平台操作确认已超时，不会执行。" : "平台操作确认失败，不会执行。";
        } finally {
            try { cancelHook.close(); } catch (Exception ignored) { }
        }
    }

    private String apply(java.util.Map<String, Object> intent) {
        if (!active()) throw new BusinessException(403, "Active user required");
        String action = String.valueOf(intent.get("action"));
        if ("CREATE_CLUSTER".equals(action)) {
            var request = new com.easyshell.server.model.dto.ClusterRequest();
            request.setName(String.valueOf(intent.get("name")));
            request.setDescription(String.valueOf(intent.get("description")));
            var created = clusterService.create(request, currentUserId);
            if (auditLogService != null) auditLogService.logSync(currentUserId, "AI", "AI_PLATFORM_CREATE_CLUSTER",
                    "cluster", String.valueOf(created.getId()), created.getName(), null, "success");
            return "已创建集群「" + created.getName() + "」(ID: " + created.getId() + ")。";
        }
        if ("UPDATE_CLUSTER".equals(action)) {
            Long id = ((Number) intent.get("clusterId")).longValue();
            var current = clusterService.getDetail(id);
            String currentDescription = current.getDescription() == null ? "" : current.getDescription();
            if (!current.getName().equals(intent.get("currentName"))
                    || !currentDescription.equals(intent.get("currentDescription")))
                throw new BusinessException(409, "Cluster changed after confirmation");
            var request = new com.easyshell.server.model.dto.ClusterRequest();
            request.setName(String.valueOf(intent.get("name")));
            request.setDescription(String.valueOf(intent.get("description")));
            var updated = clusterService.update(id, request);
            if (auditLogService != null) auditLogService.logSync(currentUserId, "AI", "AI_PLATFORM_UPDATE_CLUSTER",
                    "cluster", String.valueOf(id), updated.getName(), null, "success");
            return "已更新集群「" + updated.getName() + "」。";
        }
        if ("DELETE_CLUSTER".equals(action)) {
            Long id = ((Number) intent.get("clusterId")).longValue();
            var current = clusterService.getDetail(id);
            if (!current.getName().equals(intent.get("clusterName")))
                throw new BusinessException(409, "Cluster changed after confirmation");
            var currentMembers = current.getAgents().stream().map(Agent::getId).sorted().toList();
            if (!currentMembers.equals(intent.get("memberIds")))
                throw new BusinessException(409, "Cluster membership changed after confirmation");
            clusterService.deleteManual(id);
            if (auditLogService != null) auditLogService.logSync(currentUserId, "AI", "AI_PLATFORM_DELETE_CLUSTER",
                    "cluster", String.valueOf(id), current.getName(), null, "success");
            return "已删除集群「" + current.getName() + "」。";
        }
        if (!"ADD_CLUSTER_MEMBERS".equals(action) && !"REMOVE_CLUSTER_MEMBER".equals(action))
            throw new BusinessException(400, "Unsupported platform operation");
        Long clusterId = ((Number) intent.get("clusterId")).longValue();
        var current = clusterService.getDetail(clusterId);
        if (!current.getName().equals(intent.get("clusterName"))) throw new BusinessException(409, "Cluster changed after confirmation");
        if ("ADD_CLUSTER_MEMBERS".equals(action)) {
            @SuppressWarnings("unchecked") List<String> ids = (List<String>) intent.get("agentIds");
            var currentIds = current.getAgents().stream().map(Agent::getId).collect(java.util.stream.Collectors.toSet());
            if (!ids.stream().filter(currentIds::contains).toList().equals(intent.get("existingAgentIds")))
                throw new BusinessException(409, "Cluster membership changed after confirmation");
            for (String id : ids) if (!hostAclService.canAccess(currentUserId, id))
                throw new BusinessException(404, "Host unavailable");
            clusterService.addAgents(clusterId, ids);
            if (auditLogService != null) auditLogService.logSync(currentUserId, "AI", "AI_PLATFORM_ADD_CLUSTER_MEMBERS", "cluster", String.valueOf(clusterId), String.join(",", ids), null, "success");
            return "已将 " + ids.size() + " 台主机加入集群「" + intent.get("clusterName") + "」。";
        }
        if (!"REMOVE_CLUSTER_MEMBER".equals(action)) throw new BusinessException(400, "Unsupported platform operation");
        String agentId = String.valueOf(intent.get("agentId"));
        if (current.getAgents().stream().noneMatch(agent -> agentId.equals(agent.getId())))
            throw new BusinessException(409, "Cluster membership changed after confirmation");
        clusterService.removeAgent(clusterId, agentId);
        if (auditLogService != null) auditLogService.logSync(currentUserId, "AI", "AI_PLATFORM_REMOVE_CLUSTER_MEMBER", "cluster", String.valueOf(clusterId), agentId, null, "success");
        return "已将主机「" + intent.get("hostname") + "」从集群「" + intent.get("clusterName") + "」移除。";
    }

    private String safe(Exception error) {
        if (!(error instanceof BusinessException)) return "请先核对集群和主机信息。";
        String message = String.valueOf(error.getMessage());
        if (message.startsWith("Cluster name already exists")) return "集群名称已存在，请更换名称。";
        if (message.startsWith("Cluster not found")) return "集群不存在。";
        return switch (message) {
            case "Agent IDs required" -> "请指定要加入的主机。";
            case "Host unavailable" -> "主机不存在或无权访问。";
            case "Host is not a cluster member" -> "该主机不在目标集群中。";
            case "Cluster changed after confirmation" -> "集群在确认后发生变化，请重新发起。";
            case "Cluster membership changed after confirmation" -> "集群成员在确认后发生变化，请重新发起。";
            default -> "请先核对集群和主机信息。";
        };
    }
}
