package com.easyshell.server.ai.tool;

import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.orchestrator.PlatformOperationGate;
import com.easyshell.server.ai.orchestrator.ToolOutcome.Status;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.tool.scope.ServerToolInvocation;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.ClusterRequest;
import com.easyshell.server.model.vo.ClusterVO;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.ClusterCatalog;
import com.easyshell.server.service.ClusterService;
import com.easyshell.server.service.ClusterService.ManualAction;
import com.easyshell.server.service.ClusterService.ManualTarget;
import com.easyshell.server.service.HostAclService;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Pattern;

@Component
public class ClusterManageTool {

    private static final Pattern UNSAFE_TEXT = Pattern.compile("[\\p{Cc}\\p{Cf}\\p{Cs}\\p{Zl}\\p{Zp}]|\\*{3}");
    private static final long MAX_SAFE_INTEGER = 9_007_199_254_740_991L;

    private final ClusterService clusterService;
    private final HostAclService hostAclService;
    private final AuditLogService auditLogService;
    private final PlatformOperationGate gate;
    private final LiteUserAccess users;
    private final UserRepository accounts;
    private final SensitiveDataFilter filter;
    private final ClusterCatalog catalog;
    private final TransactionTemplate transactions;
    private final Long currentUserId;

    @Autowired
    public ClusterManageTool(ClusterService clusterService, HostAclService hostAclService, LiteUserAccess users,
                             UserRepository accounts, SensitiveDataFilter filter, ClusterCatalog catalog,
                             PlatformOperationGate gate, AuditLogService auditLogService, PlatformTransactionManager manager) {
        this.clusterService = clusterService;
        this.hostAclService = hostAclService;
        this.users = users;
        this.accounts = accounts;
        this.filter = filter;
        this.catalog = catalog;
        this.auditLogService = auditLogService;
        this.gate = gate;
        this.transactions = new TransactionTemplate(manager);
        this.transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.currentUserId = null;
    }

    private ClusterManageTool(ClusterManageTool root, Long userId) {
        this.clusterService = root.clusterService;
        this.hostAclService = root.hostAclService;
        this.users = root.users;
        this.accounts = root.accounts;
        this.filter = root.filter;
        this.catalog = root.catalog;
        this.auditLogService = root.auditLogService;
        this.gate = root.gate;
        this.transactions = root.transactions;
        this.currentUserId = userId;
    }

    public ClusterManageTool forUser(Long userId, String sourceIp) {
        return new ClusterManageTool(this, userId);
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
            var detail = catalog.chatDetail(currentUserId, id);
            StringBuilder sb = new StringBuilder();
            sb.append(String.format("集群: %s\nID: %d\n描述: %s\n",
                    detail.name(), detail.id(),
                    detail.description() != null ? detail.description() : "无"));
            if (!detail.fields().isEmpty()) {
                sb.append("自定义字段: ").append(formatDefinitions(detail.fields())).append("\n");
            }
            sb.append("\n");

            if (!detail.members().isEmpty()) {
                sb.append("包含主机:\n");
                for (var agent : detail.members()) {
                    sb.append("  - ").append(agent.hostname()).append(" (").append(agent.ip()).append(") ID: ")
                            .append(agent.id()).append(" | 状态: ").append(agent.status() == 1 ? "在线" : "离线").append('\n');
                    if (!detail.fields().isEmpty()) {
                        sb.append("    自定义字段: ");
                        if (agent.values().isEmpty()) {
                            sb.append("未填写");
                        } else {
                            sb.append(detail.fields().stream()
                                    .map(field -> field.getLabel() + "=" + formatValue(agent.values().get(field.getId())))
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
        return mutation("requestAddClusterMembers", () -> {
            if (agentIds == null || agentIds.isEmpty() || agentIds.size() > ClusterService.MAX_REVIEW_HOSTS)
                return reject("HOST_SELECTION_INVALID");
            agentIds.forEach(this::requireHostId);
            List<String> ids = agentIds.stream().distinct().sorted().toList();
            var generations = freezeGenerations(ids);
            var target = target(clusterId, ManualAction.ADD, ids);
            var additions = target.changedIds();
            if (additions.isEmpty()) return reject("CLUSTER_MEMBERS_UNCHANGED");
            var intent = Map.<String, Object>of("action", "ADD_CLUSTER_MEMBERS", "clusterId", clusterId,
                    "clusterName", target.name(), "membershipRevision", target.revision(), "agentIds", additions,
                    "existingAgentIds", ids.stream().filter(target.members()::contains).toList(), "generations", generations);
            return confirm(intent, target.name(), target, generations, () -> {
                audit("AI_PLATFORM_ADD_CLUSTER_MEMBERS", clusterId, String.join(",", additions));
                return new Change("CLUSTER_MEMBERS_ADDED", "已将 " + additions.size() + " 台主机加入集群「" + target.name() + "」。");
            });
        });
    }

    @Tool(description = "请求将指定主机从指定集群移除。先生成平台操作确认卡，当前用户确认后才会执行。")
    public String requestRemoveClusterMember(@ToolParam(description = "集群 ID") Long clusterId,
                                             @ToolParam(description = "要移除的主机 Agent ID") String agentId) {
        return mutation("requestRemoveClusterMember", () -> {
            requireHostId(agentId);
            var generations = freezeGenerations(List.of(agentId));
            var target = target(clusterId, ManualAction.REMOVE, List.of(agentId));
            String hostname = target.hostname();
            requireDisplayable(hostname, 128);
            var intent = Map.<String, Object>of("action", "REMOVE_CLUSTER_MEMBER", "clusterId", clusterId,
                    "clusterName", target.name(), "membershipRevision", target.revision(), "agentId", agentId,
                    "hostname", hostname, "generation", generations.get(agentId),
                    "fieldCount", target.impact().fieldCount(), "valueCount", target.impact().valueCount());
            return confirm(intent, target.name(), target, generations, () -> {
                audit("AI_PLATFORM_REMOVE_CLUSTER_MEMBER", clusterId, agentId);
                return new Change("CLUSTER_MEMBER_REMOVED", "已将主机「" + hostname + "」从集群「" + target.name() + "」移除。");
            });
        });
    }

    @Tool(description = "请求创建集群。先生成平台操作确认卡，当前用户确认后才会执行。")
    public String requestCreateCluster(@ToolParam(description = "集群名称") String name,
                                       @ToolParam(description = "集群描述", required = false) String description) {
        return mutation("requestCreateCluster", () -> {
            var request = metadata(name, description);
            if (clusterService.existsByName(request.getName())) return reject("CLUSTER_NAME_EXISTS");
            var intent = Map.<String, Object>of("action", "CREATE_CLUSTER", "name", request.getName(),
                    "description", request.getDescription());
            return confirm(intent, request.getName(), null, Map.of(), () -> {
                var created = clusterService.create(request, currentUserId);
                if (created == null || created.getId() == null || created.getId() <= 0
                        || !currentUserId.equals(created.getCreatedBy()) || !matches(created, request))
                    throw new IllegalStateException("Invalid cluster creation receipt");
                audit("AI_PLATFORM_CREATE_CLUSTER", created.getId(), created.getName());
                return new Change("CLUSTER_CREATED", "已创建集群「" + created.getName() + "」(ID: " + created.getId() + ")。");
            });
        });
    }

    @Tool(description = "请求修改集群名称或描述。先生成平台操作确认卡，当前用户确认后才会执行。")
    public String requestUpdateCluster(@ToolParam(description = "集群 ID") Long clusterId,
                                       @ToolParam(description = "新的集群名称") String name,
                                       @ToolParam(description = "新的集群描述", required = false) String description) {
        return mutation("requestUpdateCluster", () -> {
            var request = metadata(name, description);
            var target = target(clusterId, ManualAction.UPDATE, List.of());
            var intent = Map.<String, Object>of("action", "UPDATE_CLUSTER", "clusterId", clusterId,
                    "currentName", target.name(),
                    "name", request.getName(), "description", request.getDescription());
            return confirm(intent, target.name() + " → " + request.getName(), target, Map.of(), () -> {
                var updated = clusterService.update(clusterId, request);
                if (updated == null || !clusterId.equals(updated.getId()) || !matches(updated, request))
                    throw new IllegalStateException("Invalid cluster update receipt");
                audit("AI_PLATFORM_UPDATE_CLUSTER", clusterId, updated.getName());
                return new Change("CLUSTER_UPDATED", "已更新集群「" + updated.getName() + "」。");
            });
        });
    }

    @Tool(description = "请求删除集群。会同时移除集群成员关系，先生成平台操作确认卡，当前用户确认后才会执行。")
    public String requestDeleteCluster(@ToolParam(description = "集群 ID") Long clusterId) {
        return mutation("requestDeleteCluster", () -> {
            var target = target(clusterId, ManualAction.DELETE, List.of());
            var ids = target.members().stream().sorted().toList();
            ids.forEach(this::requireHostId);
            var generations = freezeGenerations(ids);
            var intent = Map.<String, Object>of("action", "DELETE_CLUSTER", "clusterId", clusterId,
                    "clusterName", target.name(), "membershipRevision", target.revision(), "memberIds", ids,
                    "generations", generations, "fieldCount", target.impact().fieldCount(), "valueCount", target.impact().valueCount());
            return confirm(intent, target.name(), target, generations, () -> {
                clusterService.deleteManual(clusterId);
                audit("AI_PLATFORM_DELETE_CLUSTER", clusterId, target.name());
                return new Change("CLUSTER_DELETED", "已删除集群「" + target.name() + "」。");
            });
        });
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

    private ClusterRequest metadata(String name, String description) {
        requireDisplayable(name, 128);
        if (description != null && !description.isEmpty()) requireDisplayable(description, 512);
        var request = new ClusterRequest();
        request.setName(name.trim());
        request.setDescription(description == null ? "" : description.trim());
        return request;
    }

    private ManualTarget target(Long id, ManualAction action, List<String> selection) {
        if (id == null || id <= 0 || id > MAX_SAFE_INTEGER) throw BusinessException.coded(400, "CLUSTER_TARGET_INVALID");
        var target = clusterService.reviewManualTarget(id, action, selection);
        if (target.id() != id || target.action() != action || !target.selection().equals(selection)
                || target.revision() <= 0 || target.revision() > MAX_SAFE_INTEGER
                || target.members().size() > ClusterService.MAX_REVIEW_HOSTS)
            throw BusinessException.coded(400, "CLUSTER_TARGET_INVALID");
        requireDisplayable(target.name(), 128);
        return target;
    }

    private void requireHostId(String id) {
        requireDisplayable(id, 64);
        if (!id.equals(id.strip()) || id.indexOf(',') >= 0) throw BusinessException.coded(400, "HOST_SELECTION_INVALID");
    }

    private void requireDisplayable(String value, int maximum) {
        if (value == null || value.length() > maximum || value.isBlank() || UNSAFE_TEXT.matcher(value).find())
            throw BusinessException.coded(400, "CLUSTER_METADATA_INVALID");
        var evidence = filter.evidence(value);
        if (!evidence.retained() || !value.equals(evidence.text())) throw BusinessException.coded(400, "CLUSTER_METADATA_INVALID");
    }

    private Map<String, Long> freezeGenerations(List<String> ids) {
        var hosts = Map.copyOf(hostAclService.requireActiveGenerations(currentUserId, ids));
        if (!hosts.keySet().equals(Set.copyOf(ids)) || hosts.values().stream().anyMatch(value -> value <= 0 || value > MAX_SAFE_INTEGER))
            throw BusinessException.coded(403, "HOST_SELECTION_UNAVAILABLE");
        return hosts;
    }

    private record Change(String code, String response) {}

    private static boolean matches(ClusterVO saved, ClusterRequest request) {
        return request.getName().equals(saved.getName()) && request.getDescription().equals(saved.getDescription());
    }

    private static String reject(String code) {
        ServerToolInvocation.report(Status.REJECTED, code);
        return code;
    }

    private String mutation(String tool, Supplier<String> prepare) {
        try {
            var run = OrchestrationRun.current();
            String blocked = gate.blockedReason(run);
            if (blocked != null) return blocked;
            var invocation = ServerToolInvocation.current();
            if (invocation != null && !tool.equals(invocation.toolName())) return reject("CLUSTER_OPERATION_DENIED");
            if (currentUserId == null || currentUserId <= 0 || run.executionMode() != ChatExecutionMode.BUILD
                    || run.isCancelled()) return reject("CLUSTER_OPERATION_DENIED");
            users.requireActive(currentUserId);
            return prepare.get();
        } catch (BusinessException error) {
            String code = error.getErrorCode();
            return reject(code != null && Set.of("CLUSTER_OPERATION_DENIED", "CLUSTER_CANDIDATE_CHANGED",
                    "CLUSTER_METADATA_INVALID", "CLUSTER_TARGET_INVALID", "HOST_SELECTION_UNAVAILABLE",
                    "HOST_SELECTION_INVALID").contains(code) ? code : "CLUSTER_OPERATION_FAILED");
        } catch (RuntimeException error) {
            return reject("CLUSTER_OPERATION_FAILED");
        }
    }

    private String confirm(Map<String, Object> intent, String displayTarget, ManualTarget target,
                           Map<String, Long> generations, Supplier<Change> write) {
        requireDisplayable(displayTarget, 128 + 3 + 128);
        // IDs also appear as structured keys in generation maps, where redaction has additional rules.
        if (!intent.equals(filter.filterJson(intent))) throw BusinessException.coded(400, "CLUSTER_METADATA_INVALID");
        var run = OrchestrationRun.current();
        String session = run.sessionId();
        return gate.request(run, currentUserId, intent, displayTarget, Map.of(), () -> {
            class Boundary implements Runnable {
                boolean entered;
                public void run() {
                    if (!generations.isEmpty() && !generations.equals(freezeGenerations(generations.keySet().stream().sorted().toList())))
                        throw BusinessException.coded(409, "CLUSTER_CANDIDATE_CHANGED");
                    if (run.executionMode() != ChatExecutionMode.BUILD || !session.equals(run.sessionId())
                            || !run.hasEventEmitter() || run.isCancelled()) throw BusinessException.coded(403, "CLUSTER_OPERATION_DENIED");
                    entered = true;
                }
            }
            var boundary = new Boundary();
            try {
                Change change = transactions.execute(status -> {
                    if (target != null && (target.action() == ManualAction.ADD || target.action() == ManualAction.REMOVE)) {
                        clusterService.changeReviewedMembership(target, generations, this::lockActor, boundary);
                        if (!boundary.entered) throw new IllegalStateException("Missing membership check");
                    } else {
                        if (target == null) lockActor();
                        else clusterService.lockReviewedTarget(target, generations, this::lockActor);
                        boundary.run();
                    }
                    Change result = write.get();
                    return status.isNewTransaction() && !status.isRollbackOnly() ? result : null;
                });
                if (change == null) return "CLUSTER_OPERATION_UNCERTAIN";
                ServerToolInvocation.report(Status.SUCCEEDED, change.code());
                return change.response();
            } catch (RuntimeException error) {
                if (!boundary.entered) throw error;
                ServerToolInvocation.report(Status.UNKNOWN, "CLUSTER_OPERATION_UNCERTAIN");
                return "CLUSTER_OPERATION_FAILED";
            }
        });
    }

    private void lockActor() {
        accounts.findByIdForUpdate(currentUserId).filter(user -> Integer.valueOf(1).equals(user.getStatus()))
                .orElseThrow(() -> BusinessException.coded(403, "CLUSTER_OPERATION_DENIED"));
    }

    private void audit(String action, Long clusterId, String detail) {
        auditLogService.logSync(currentUserId, "AI", action, "cluster", clusterId.toString(), detail, null, "success");
    }
}
