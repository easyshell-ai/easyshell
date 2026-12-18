package com.easyshell.server.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.service.classification.RuleRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;

@Service
@RequiredArgsConstructor
public class ClusterInventoryMutationService {
    private final ClusterService clusters;
    private final ClusterMembershipService membership;
    private final HostAclService acl;
    private final JdbcTemplate jdbc;
    private final RuleRepository rules;
    private final ObjectMapper json;

    public record DeletePreview(long clusterId, String name, boolean rule, int visibleMemberCount, int customFieldCount,
                                String confirmation) { }

    public enum MembershipOperation { ADD, REMOVE }

    public record MembershipChange(MembershipOperation operation, long membershipRevision,
                                   Map<String, Long> generations, Map<String, Object> fieldValues) { }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public DeletePreview previewDelete(long clusterId, ActiveUser actor) {
        return readDeletePreview(clusterId, actor);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void delete(long clusterId, String confirmation, ActiveUser actor) {
        var current = readDeletePreview(clusterId, actor);
        requireLockedActor(actor.id());
        if (!current.confirmation().equals(confirmation)) {
            throw new BusinessException(409, "CLUSTER_DELETE_CHANGED", "The reviewed cluster changed");
        }
        clusters.delete(clusterId);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void changeMembership(long clusterId, MembershipChange change, ActiveUser actor) {
        if (change == null || change.operation() == null || change.membershipRevision() <= 0
                || change.generations() == null || change.generations().isEmpty() || change.generations().size() > 500
                || change.generations().entrySet().stream().anyMatch(entry -> entry.getKey().isBlank()
                        || entry.getValue() == null || entry.getValue() <= 0)) {
            throw new BusinessException(400, "Invalid reviewed membership request");
        }
        boolean removing = change.operation() == MembershipOperation.REMOVE;
        if (removing && change.fieldValues() != null && !change.fieldValues().isEmpty()) {
            throw new BusinessException(400, "Removal cannot change custom field values");
        }
        membership.verifyReviewedChange(clusterId, change.membershipRevision(), change.generations(), removing,
                () -> requireLockedActor(actor.id()));
        if (!acl.requireActiveAgentIds(actor.id()).containsAll(change.generations().keySet())) {
            throw new BusinessException(403, "Host access denied");
        }
        var ids = change.generations().keySet().stream().sorted().toList();
        if (removing) clusters.removeAgents(clusterId, ids);
        else clusters.addAgents(clusterId, ids, change.fieldValues(), change.generations());
    }

    private DeletePreview readDeletePreview(long clusterId, ActiveUser actor) {
        var snapshot = membership.snapshot(clusterId).orElseThrow(() -> new BusinessException(404, "Cluster not found"));
        var detail = clusters.getDetail(clusterId);
        var active = acl.requireActiveAgentIds(actor.id());
        var visible = membership.lockVisibleGenerations(detail.getAgents().stream().map(agent -> agent.getId())
                .filter(active::contains).toList());
        var current = rules.findCurrent(clusterId);
        var fields = detail.getCustomFields() == null ? java.util.List.of() : detail.getCustomFields();
        var evidence = new Object[] { actor.id(), clusterId, snapshot.revision(), detail.getName(),
                detail.getDescription(), fields, current == null ? null : current.ruleVersion(),
                current == null ? null : current.status(), current == null ? null : current.pauseEpoch(), visible };
        return new DeletePreview(clusterId, detail.getName(), current != null, visible.size(), fields.size(), digest(evidence));
    }

    private void requireLockedActor(Long actorId) {
        if (!jdbc.queryForList("SELECT status FROM sys_user WHERE id=? FOR UPDATE", Integer.class, actorId)
                .equals(java.util.List.of(1))) {
            throw new BusinessException(403, "Active user account required");
        }
    }

    private String digest(Object value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json.writeValueAsBytes(value)));
        } catch (JsonProcessingException | NoSuchAlgorithmException failed) {
            throw new IllegalStateException("Unable to verify reviewed cluster state", failed);
        }
    }

}
