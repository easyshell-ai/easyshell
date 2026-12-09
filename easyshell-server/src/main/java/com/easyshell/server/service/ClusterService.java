package com.easyshell.server.service;

import com.easyshell.server.model.dto.ClusterRequest;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.model.vo.ClusterDetailVO;
import com.easyshell.server.model.vo.ClusterVO;

import java.util.List;
import java.util.Map;

public interface ClusterService {

    ClusterVO create(ClusterRequest request, Long userId);

    ClusterVO update(Long id, ClusterRequest request);

    void delete(Long id);

    /** The generic AI cluster tool may only delete manual clusters. */
    void deleteManual(Long id);

    List<ClusterVO> findAll();

    boolean existsByName(String name);

    ClusterDetailVO getDetail(Long id);

    void addAgents(Long clusterId, List<String> agentIds);

    /** Batch add with one custom-field value set applied to every newly added host. */
    void addAgents(Long clusterId, List<String> agentIds, Map<String, Object> fieldValues);

    void addAgents(Long clusterId, List<String> agentIds, Map<String, Object> fieldValues,
                   Map<String, Long> expectedGenerations);

    void removeAgent(Long clusterId, String agentId);

    /** Batch remove in one transaction; revisions advance for actual removals. */
    void removeAgents(Long clusterId, List<String> agentIds);

    /** Update selected custom-field values for existing members without touching other fields. */
    void updateAgentFieldValues(Long clusterId, List<String> agentIds, Map<String, Object> fieldValues);

    List<Agent> getClusterAgents(Long clusterId);

    List<String> getAgentIdsByClusterIds(List<Long> clusterIds);
}
