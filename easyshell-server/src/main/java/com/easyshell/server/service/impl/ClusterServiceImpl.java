package com.easyshell.server.service.impl;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.ClusterRequest;
import com.easyshell.server.model.dto.InventoryAppearance;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.model.entity.Cluster;
import com.easyshell.server.model.entity.ClusterAgent;
import com.easyshell.server.model.vo.ClusterDetailVO;
import com.easyshell.server.model.vo.ClusterVO;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.ClusterAgentRepository;
import com.easyshell.server.repository.ClusterRepository;
import com.easyshell.server.service.ClusterService;
import com.easyshell.server.service.ClusterMembershipService;
import com.easyshell.server.service.ClusterCustomFieldService;
import com.easyshell.server.service.classification.RuleModels.BatchStatus;
import com.easyshell.server.service.classification.RuleRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

@Slf4j
@Service
public class ClusterServiceImpl implements ClusterService {

    private final ClusterRepository clusterRepository;
    private final ClusterAgentRepository clusterAgentRepository;
    private final AgentRepository agentRepository;
    private final ClusterMembershipService membershipService;
    private final ClusterCustomFieldService customFields;
    private final RuleRepository rules;

    @Autowired
    public ClusterServiceImpl(ClusterRepository clusterRepository, ClusterAgentRepository clusterAgentRepository,
                              AgentRepository agentRepository, ClusterMembershipService membershipService,
                              ClusterCustomFieldService customFields, RuleRepository rules) {
        this.clusterRepository = clusterRepository;
        this.clusterAgentRepository = clusterAgentRepository;
        this.agentRepository = agentRepository;
        this.membershipService = membershipService;
        this.customFields = customFields;
        this.rules = rules;
    }

    /** Focused tests and legacy construction; the production constructor supplies the field service. */
    public ClusterServiceImpl(ClusterRepository clusterRepository, ClusterAgentRepository clusterAgentRepository,
                              AgentRepository agentRepository, ClusterMembershipService membershipService) {
        this(clusterRepository, clusterAgentRepository, agentRepository, membershipService, null, null);
    }

    @Override
    @Transactional
    public ClusterVO create(ClusterRequest request, Long userId) {
        if (clusterRepository.existsByName(request.getName())) {
            throw new BusinessException(400, "Cluster name already exists: " + request.getName());
        }

        Cluster cluster = new Cluster();
        cluster.setName(request.getName());
        cluster.setDescription(request.getDescription());
        cluster.setCreatedBy(userId);
        applyAppearance(cluster, request.getAppearance());
        cluster = clusterRepository.save(cluster);
        if (customFields != null) customFields.reconcile(cluster.getId(), request.getCustomFields());

        return toVO(cluster, 0);
    }

    @Override
    @Transactional
    public ClusterVO update(Long id, ClusterRequest request) {
        lockCluster(id);
        membershipService.requireManual(id);
        Cluster cluster = clusterRepository.findById(id)
                .orElseThrow(() -> new BusinessException(404, "Cluster not found"));

        if (!cluster.getName().equals(request.getName()) && clusterRepository.existsByName(request.getName())) {
            throw new BusinessException(400, "Cluster name already exists: " + request.getName());
        }

        cluster.setName(request.getName());
        cluster.setDescription(request.getDescription());
        applyAppearance(cluster, request.getAppearance());
        cluster = clusterRepository.save(cluster);
        if (customFields != null) customFields.reconcile(id, request.getCustomFields());

        int agentCount = (int) clusterAgentRepository.countByClusterId(id);
        return toVO(cluster, agentCount);
    }

    @Override
    @Transactional
    public void delete(Long id) {
        lockCluster(id);
        deleteLocked(id);
    }

    @Override
    @Transactional
    public void deleteManual(Long id) {
        lockCluster(id);
        membershipService.requireManual(id);
        deleteLocked(id);
    }

    private void deleteLocked(Long id) {
        if (rules != null) rules.finishOpenBatches(id, BatchStatus.CANCELLED, "CLUSTER_DELETED", Instant.now());
        if (customFields != null) customFields.deleteCluster(id);
        membershipService.deleteMembers(id);
        clusterRepository.deleteById(id);
    }

    @Override
    public List<ClusterVO> findAll() {
        java.util.Map<Long, Integer> counts = new java.util.HashMap<>();
        for (Object[] row : clusterAgentRepository.countAllByCluster()) {
            counts.put(((Number) row[0]).longValue(), ((Number) row[1]).intValue());
        }
        return clusterRepository.findAll().stream()
                .map(c -> toVO(c, counts.getOrDefault(c.getId(), 0)))
                .collect(Collectors.toList());
    }

    @Override
    public boolean existsByName(String name) {
        return name != null && clusterRepository.existsByName(name);
    }

    @Override
    public ClusterDetailVO getDetail(Long id) {
        Cluster cluster = clusterRepository.findById(id)
                .orElseThrow(() -> new BusinessException(404, "Cluster not found"));

        List<Agent> agents = getClusterAgents(id);

        return ClusterDetailVO.builder()
                .id(cluster.getId())
                .name(cluster.getName())
                .description(cluster.getDescription())
                .appearance(appearance(cluster))
                .createdBy(cluster.getCreatedBy())
                .createdAt(cluster.getCreatedAt())
                .membershipRevision(cluster.getMembershipRevision())
                .agents(agents)
                .customFields(customFields == null ? List.of() : customFields.listFields(id))
                .memberFieldValues(customFields == null ? Map.of() : customFields.valuesByAgent(id))
                .build();
    }

    @Override
    @Transactional
    public void addAgents(Long clusterId, List<String> agentIds) {
        addAgents(clusterId, agentIds, Map.of());
    }

    @Override
    @Transactional
    public void addAgents(Long clusterId, List<String> agentIds, Map<String, Object> fieldValues) {
        addAgents(clusterId, agentIds, fieldValues, null);
    }

    @Override
    @Transactional
    public void addAgents(Long clusterId, List<String> agentIds, Map<String, Object> fieldValues,
                          Map<String, Long> expectedGenerations) {
        if (customFields == null) {
            if (expectedGenerations == null) membershipService.addAgents(clusterId, agentIds);
            else membershipService.addAgents(clusterId, agentIds, expectedGenerations);
            return;
        }
        List<String> added = expectedGenerations == null ? membershipService.addAgents(clusterId, agentIds)
                : membershipService.addAgents(clusterId, agentIds, expectedGenerations);
        // The membership writer still holds the parent through field validation and commit.
        Map<Long, Object> normalized = customFields.validateValues(clusterId, fieldValues);
        customFields.saveValues(clusterId, added, normalized);
    }

    @Override
    @Transactional
    public void removeAgent(Long clusterId, String agentId) {
        membershipService.removeAgent(clusterId, agentId);
        if (customFields != null) customFields.deleteMember(clusterId, agentId);
    }

    @Override
    @Transactional
    public void removeAgents(Long clusterId, List<String> agentIds) {
        if (agentIds == null || agentIds.isEmpty()) return;
        for (String agentId : agentIds.stream().distinct().sorted().toList()) {
            removeAgent(clusterId, agentId);
        }
    }

    @Override
    @Transactional
    public void updateAgentFieldValues(Long clusterId, List<String> agentIds, Map<String, Object> fieldValues) {
        if (customFields == null || fieldValues == null || fieldValues.isEmpty()) return;
        membershipService.requireParent(clusterId);
        membershipService.requireManual(clusterId);
        Map<Long, Object> normalized = customFields.validateUpdateValues(clusterId, fieldValues);
        if (normalized.isEmpty()) return;
        Set<String> current = clusterAgentRepository.findByClusterId(clusterId).stream()
                .map(com.easyshell.server.model.entity.ClusterAgent::getAgentId)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        List<String> targets = agentIds.stream().distinct().sorted().toList();
        for (String target : targets) {
            if (!current.contains(target)) throw new BusinessException(409, "Host is not a cluster member");
        }
        customFields.saveValues(clusterId, targets, normalized);
    }

    @Override
    public List<Agent> getClusterAgents(Long clusterId) {
        List<ClusterAgent> cas = clusterAgentRepository.findByClusterId(clusterId);
        List<String> agentIds = cas.stream().map(ClusterAgent::getAgentId).collect(Collectors.toList());
        if (agentIds.isEmpty()) return List.of();
        return agentRepository.findAllById(agentIds);
    }

    @Override
    public List<String> getAgentIdsByClusterIds(List<Long> clusterIds) {
        List<String> agentIds = new ArrayList<>();
        for (Long clusterId : clusterIds) {
            clusterAgentRepository.findByClusterId(clusterId)
                    .forEach(ca -> agentIds.add(ca.getAgentId()));
        }
        return agentIds.stream().distinct().collect(Collectors.toList());
    }

    private void lockCluster(Long clusterId) {
        membershipService.requireParent(clusterId);
    }

    private static void applyAppearance(Cluster cluster, InventoryAppearance value) {
        if (value == null) return;
        value.validated();
        cluster.setAppearanceIcon(value.icon());
        cluster.setAppearanceColor(value.color());
    }

    private static InventoryAppearance appearance(Cluster cluster) {
        return InventoryAppearance.fromStored(cluster.getAppearanceIcon(), cluster.getAppearanceColor());
    }

    private ClusterVO toVO(Cluster cluster, int agentCount) {
        return ClusterVO.builder()
                .id(cluster.getId())
                .name(cluster.getName())
                .description(cluster.getDescription())
                .appearance(appearance(cluster))
                .agentCount(agentCount)
                .createdBy(cluster.getCreatedBy())
                .createdAt(cluster.getCreatedAt())
                .updatedAt(cluster.getUpdatedAt())
                .customFields(customFields == null ? List.of() : customFields.listFields(cluster.getId()))
                .build();
    }
}
