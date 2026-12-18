package com.easyshell.server.service;

import com.easyshell.server.model.dto.ClusterRequest;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.model.vo.ClusterDetailVO;
import com.easyshell.server.model.vo.ClusterVO;

import java.util.List;
import java.util.Map;
import java.util.Set;

public interface ClusterService {

    ClusterVO create(ClusterRequest request, Long userId);

    ClusterVO update(Long id, ClusterRequest request);

    void delete(Long id);

    /** The generic AI cluster tool may only delete manual clusters. */
    void deleteManual(Long id);

    boolean existsByName(String name);

    ClusterDetailVO getDetail(Long id);

    int MAX_REVIEW_HOSTS = 500;
    enum ManualAction { ADD, REMOVE, UPDATE, DELETE }

    /** Only the counts are public confirmation data. */
    record FieldImpact(int fieldCount, int valueCount, @com.fasterxml.jackson.annotation.JsonIgnore String digest) {}

    /** Members are the selected intersection for edits and the complete roster for deletion. */
    record ManualTarget(long id, String name, String description, long revision, ManualAction action,
                        List<String> selection, Set<String> members, String hostname, FieldImpact impact) {
        public ManualTarget {
            selection = List.copyOf(selection);
            members = Set.copyOf(members);
        }

        public List<String> changedIds() {
            return switch (action) {
                case ADD -> selection.stream().filter(id -> !members.contains(id)).toList();
                case REMOVE -> selection;
                default -> throw new IllegalStateException("Expected a membership change");
            };
        }
    }

    ManualTarget reviewManualTarget(long id, ManualAction action, List<String> selection);

    /** The actor lock must follow all ledgers and precede any agent row lock. */
    void lockReviewedTarget(ManualTarget target, Map<String, Long> generations, Runnable lockActor);

    /** Verify and apply the exact membership delta under a single set of locks. */
    void changeReviewedMembership(ManualTarget target, Map<String, Long> generations, Runnable lockActor, Runnable beforeWrite);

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
