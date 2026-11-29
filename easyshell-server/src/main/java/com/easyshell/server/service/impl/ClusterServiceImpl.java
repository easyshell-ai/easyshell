package com.easyshell.server.service.impl;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.ClusterRequest;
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
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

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

    @Autowired
    public ClusterServiceImpl(ClusterRepository clusterRepository, ClusterAgentRepository clusterAgentRepository,
                              AgentRepository agentRepository, ClusterMembershipService membershipService,
                              ClusterCustomFieldService customFields) {
        this.clusterRepository = clusterRepository;
        this.clusterAgentRepository = clusterAgentRepository;
        this.agentRepository = agentRepository;
        this.membershipService = membershipService;
        this.customFields = customFields;
    }

    /** Focused tests and legacy construction; the production constructor supplies the field service. */
    public ClusterServiceImpl(ClusterRepository clusterRepository, ClusterAgentRepository clusterAgentRepository,
                              AgentRepository agentRepository, ClusterMembershipService membershipService) {
        this(clusterRepository, clusterAgentRepository, agentRepository, membershipService, null);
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
        cluster = clusterRepository.save(cluster);
        if (customFields != null) customFields.reconcile(cluster.getId(), request.getCustomFields());

        return toVO(cluster, 0);
    }

    @Override
    @Transactional
    public ClusterVO update(Long id, ClusterRequest request) {
        lockCluster(id);
        Cluster cluster = clusterRepository.findById(id)
                .orElseThrow(() -> new BusinessException(404, "Cluster not found"));

        if (!cluster.getName().equals(request.getName()) && clusterRepository.existsByName(request.getName())) {
            throw new BusinessException(400, "Cluster name already exists: " + request.getName());
        }

        cluster.setName(request.getName());
        cluster.setDescription(request.getDescription());
        cluster = clusterRepository.save(cluster);
        if (customFields != null) customFields.reconcile(id, request.getCustomFields());

        int agentCount = (int) clusterAgentRepository.countByClusterId(id);
        return toVO(cluster, agentCount);
    }

    @Override
    @Transactional
    public void delete(Long id) {
        lockCluster(id);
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
                .createdBy(cluster.getCreatedBy())
                .createdAt(cluster.getCreatedAt())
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
        if (customFields == null) {
            membershipService.addAgents(clusterId, agentIds);
            return;
        }
        // Lock the parent before reading field definitions or membership so a concurrent
        // definition change cannot split the validation and the insert across revisions.
        membershipService.requireParent(clusterId);
        Map<Long, Object> normalized = customFields.validateValues(clusterId, fieldValues);
        Set<String> before = clusterAgentRepository.findByClusterId(clusterId).stream()
                .map(com.easyshell.server.model.entity.ClusterAgent::getAgentId)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        membershipService.addAgents(clusterId, agentIds);
        if (normalized.isEmpty()) return;
        Set<String> after = clusterAgentRepository.findByClusterId(clusterId).stream()
                .map(com.easyshell.server.model.entity.ClusterAgent::getAgentId)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        List<String> added = agentIds.stream().distinct()
                .filter(id -> !before.contains(id) && after.contains(id))
                .toList();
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

    private ClusterVO toVO(Cluster cluster, int agentCount) {
        return ClusterVO.builder()
                .id(cluster.getId())
                .name(cluster.getName())
                .description(cluster.getDescription())
                .agentCount(agentCount)
                .createdBy(cluster.getCreatedBy())
                .createdAt(cluster.getCreatedAt())
                .customFields(customFields == null ? List.of() : customFields.listFields(cluster.getId()))
                .build();
    }
}
