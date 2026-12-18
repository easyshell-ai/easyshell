package com.easyshell.server.controller;

import com.easyshell.server.common.result.R;
import com.easyshell.server.model.dto.ClusterAgentRequest;
import com.easyshell.server.model.dto.ClusterRequest;
import com.easyshell.server.model.vo.ClusterDetailVO;
import com.easyshell.server.model.vo.ClusterVO;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.AgentConnectionProbe;
import com.easyshell.server.service.ClusterCatalog;
import com.easyshell.server.service.ClusterService;
import com.easyshell.server.service.HostAclService;
import com.easyshell.server.service.classification.RuleRepository;
import com.easyshell.server.repository.ClusterAgentRepository;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.model.entity.ClusterAgent;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.CurrentUser;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

@RestController
@RequestMapping("/api/v1/cluster")
@RequiredArgsConstructor
public class ClusterController {

    private final ClusterService clusterService;
    private final AuditLogService auditLogService;
    private final HostAclService hostAclService;
    private final ClusterAgentRepository clusterAgentRepository;
    private final RuleRepository rules;
    private final AgentConnectionProbe connections;
    private final ClusterCatalog catalog;

    @PostMapping
    public R<ClusterVO> create(@Valid @RequestBody ClusterRequest request, @CurrentUser ActiveUser actor,
                               HttpServletRequest httpRequest) {
        Long userId = actor.id();
        ClusterVO cluster = clusterService.create(request, userId);
        auditLogService.log(userId, actor.username(), "CREATE_CLUSTER", "cluster",
                String.valueOf(cluster.getId()), request.getName(), httpRequest.getRemoteAddr(), "success");
        return R.ok(cluster);
    }

    @PutMapping("/{id}")
    public R<ClusterVO> update(@PathVariable Long id, @Valid @RequestBody ClusterRequest request,
                               @CurrentUser ActiveUser actor, HttpServletRequest httpRequest) {
        Long userId = actor.id();
        List<Agent> visible = visibleAgents(id, userId);
        ClusterVO cluster = clusterService.update(id, request);
        ClusterCatalog.summarize(cluster, visible, connections);
        cluster.setRuleSummary(rules.summaries(List.of(id)).get(id));
        auditLogService.log(userId, actor.username(), "UPDATE_CLUSTER", "cluster",
                String.valueOf(id), request.getName(), httpRequest.getRemoteAddr(), "success");
        return R.ok(cluster);
    }

    @DeleteMapping("/{id}")
    public R<Void> delete(@PathVariable Long id, @CurrentUser ActiveUser actor, HttpServletRequest httpRequest) {
        Long userId = actor.id();
        // Retired/missing hosts must not prevent cleanup. The service locks and checks the parent.
        clusterService.delete(id);
        auditLogService.log(userId, actor.username(), "DELETE_CLUSTER", "cluster",
                String.valueOf(id), null, httpRequest.getRemoteAddr(), "success");
        return R.ok();
    }

    @GetMapping("/list")
    public R<List<ClusterVO>> list(@CurrentUser ActiveUser actor) {
        List<ClusterVO> clusters = catalog.list(actor.id());
        applyRuleSummaries(clusters);
        return R.ok(clusters);
    }

    @GetMapping("/chat-targets")
    public R<List<ClusterCatalog.ChatTarget>> chatTargets(@CurrentUser ActiveUser actor) {
        return R.ok(catalog.chatTargets(actor.id()));
    }

    /** Clusters that currently contain this host, for the host-detail edit entry. */
    @GetMapping("/by-agent/{agentId}")
    public R<List<ClusterVO>> byAgent(@PathVariable String agentId, @CurrentUser ActiveUser actor) {
        List<ClusterVO> clusters = catalog.byAgent(actor.id(), agentId);
        applyRuleSummaries(clusters);
        return R.ok(clusters);
    }

    private void applyRuleSummaries(List<ClusterVO> clusters) {
        if (clusters.isEmpty()) return;
        var summaries = rules.summaries(clusters.stream().map(ClusterVO::getId).toList());
        clusters.forEach(cluster -> cluster.setRuleSummary(summaries.get(cluster.getId())));
    }

    @GetMapping("/{id}")
    public R<ClusterDetailVO> detail(@PathVariable Long id, @CurrentUser ActiveUser actor) {
        Long userId = actor.id();
        ClusterDetailVO detail = clusterService.getDetail(id);
        List<Agent> visible = visibleAgents(id, userId, detail);
        visible.forEach(agent -> agent.setConnected(connections.isConnected(agent.getId())));
        detail.setAgents(visible);
        if (detail.getMemberFieldValues() != null) {
            Set<String> visibleIds = visible.stream().map(Agent::getId).collect(Collectors.toSet());
            detail.setMemberFieldValues(detail.getMemberFieldValues().entrySet().stream()
                    .filter(entry -> visibleIds.contains(entry.getKey()))
                    .collect(Collectors.toMap(java.util.Map.Entry::getKey, java.util.Map.Entry::getValue,
                            (left, right) -> left, java.util.LinkedHashMap::new)));
        }
        detail.setRuleSummary(rules.summaries(List.of(id)).get(id));
        return R.ok(detail);
    }

    @PostMapping("/{id}/agents")
    public R<Void> addAgents(@PathVariable Long id, @Valid @RequestBody ClusterAgentRequest request,
                             @CurrentUser ActiveUser actor, HttpServletRequest httpRequest) {
        Long userId = actor.id();
        if (request.getAgentIds() == null || request.getAgentIds().isEmpty()) {
            throw new BusinessException(400, "Agent IDs required");
        }
        requireView(userId, request.getAgentIds());
        if (request.getExpectedGenerations() != null) {
            clusterService.addAgents(id, request.getAgentIds(), request.getFieldValues(), request.getExpectedGenerations());
        } else if (request.getFieldValues() == null || request.getFieldValues().isEmpty()) {
            clusterService.addAgents(id, request.getAgentIds());
        } else {
            clusterService.addAgents(id, request.getAgentIds(), request.getFieldValues());
        }
        auditLogService.log(userId, actor.username(), "ADD_CLUSTER_AGENTS", "cluster",
                String.valueOf(id), String.join(",", request.getAgentIds()), httpRequest.getRemoteAddr(), "success");
        return R.ok();
    }

    @PutMapping("/{id}/agents/field-values")
    public R<Void> updateAgentFieldValues(@PathVariable Long id, @Valid @RequestBody ClusterAgentRequest request,
                                          @CurrentUser ActiveUser actor, HttpServletRequest httpRequest) {
        Long userId = actor.id();
        if (request.getAgentIds() == null || request.getAgentIds().isEmpty()) {
            throw new BusinessException(400, "Agent IDs required");
        }
        if (request.getFieldValues() == null || request.getFieldValues().isEmpty()) {
            throw new BusinessException(400, "Field values required");
        }
        requireView(userId, request.getAgentIds());
        clusterService.updateAgentFieldValues(id, request.getAgentIds(), request.getFieldValues());
        auditLogService.log(userId, actor.username(), "UPDATE_CLUSTER_AGENT_FIELDS", "cluster",
                String.valueOf(id), String.join(",", request.getAgentIds()), httpRequest.getRemoteAddr(), "success");
        return R.ok();
    }

    @PostMapping("/{id}/agents/batch-remove")
    public R<Void> removeAgents(@PathVariable Long id, @Valid @RequestBody ClusterAgentRequest request,
                                @CurrentUser ActiveUser actor, HttpServletRequest httpRequest) {
        Long userId = actor.id();
        if (request.getAgentIds() == null || request.getAgentIds().isEmpty()) {
            throw new BusinessException(400, "Agent IDs required");
        }
        clusterService.removeAgents(id, request.getAgentIds());
        auditLogService.log(userId, actor.username(), "REMOVE_CLUSTER_AGENTS", "cluster",
                String.valueOf(id), String.join(",", request.getAgentIds()), httpRequest.getRemoteAddr(), "success");
        return R.ok();
    }

    @DeleteMapping("/{id}/agents/{agentId}")
    public R<Void> removeAgent(@PathVariable Long id, @PathVariable String agentId,
                               @CurrentUser ActiveUser actor, HttpServletRequest httpRequest) {
        Long userId = actor.id();
        // Removing a relation requires a live account and cluster, not a live host.
        clusterService.removeAgent(id, agentId);
        auditLogService.log(userId, actor.username(), "REMOVE_CLUSTER_AGENT", "cluster",
                String.valueOf(id), agentId, httpRequest.getRemoteAddr(), "success");
        return R.ok();
    }

    private void requireView(long userId, List<String> agentIds) {
        var visible = hostAclService.requireActiveAgentIds(userId);
        if (agentIds.stream().anyMatch(id -> id == null || id.isBlank() || !visible.contains(id))) {
            throw BusinessException.coded(403, "HOST_ACCESS_DENIED");
        }
    }

    private List<Agent> visibleAgents(Long clusterId, Long userId) {
        return visibleAgents(clusterId, userId, clusterService.getDetail(clusterId));
    }

    private List<Agent> visibleAgents(Long clusterId, Long userId, ClusterDetailVO detail) {
        List<ClusterAgent> members = clusterAgentRepository.findByClusterId(clusterId);
        List<Agent> agents = detail.getAgents();
        if (members == null || agents == null || members.stream().anyMatch(m -> m == null || m.getAgentId() == null)
                || agents.stream().anyMatch(a -> a == null || a.getId() == null)) {
            throw new BusinessException(503, "Cluster members unavailable");
        }
        Set<String> memberIds = members.stream().map(ClusterAgent::getAgentId).collect(Collectors.toSet());
        Set<String> agentIds = agents.stream().map(Agent::getId).collect(Collectors.toSet());
        if (memberIds.size() != members.size() || agentIds.size() != agents.size() || !memberIds.equals(agentIds)) {
            throw new BusinessException(503, "Cluster members unavailable");
        }
        var visible = hostAclService.requireActiveAgentIds(userId);
        return agents.stream().filter(a -> visible.contains(a.getId())).toList();
    }
}
