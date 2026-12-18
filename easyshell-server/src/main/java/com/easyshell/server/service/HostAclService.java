package com.easyshell.server.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.OptionalLong;

/**
 * Lite host access boundary: every active account can reach every active host. There are no
 * per-user view/execute/terminal grants; the target Linux account (the Agent account) owns the
 * real filesystem and process permissions. Host generations still fence stale dispatches.
 */
@Service
@RequiredArgsConstructor
public class HostAclService {

    private final HostIdentityService identities;
    private final UserRepository users;

    public java.util.Set<String> activeAgentIds(Long userId) {
        if (userId == null || userId <= 0) return java.util.Set.of();
        try {
            var user = users.findById(userId).orElse(null);
            if (user == null || !Integer.valueOf(1).equals(user.getStatus())) return java.util.Set.of();
            return identities.activeAgentIds();
        } catch (DataAccessException unavailable) {
            return java.util.Set.of();
        }
    }

    /** Mutation planning must distinguish an unavailable ACL lookup from an empty fleet. */
    public java.util.Set<String> requireActiveAgentIds(long userId) {
        requireActiveUser(userId);
        return identities.activeAgentIds();
    }

    public Map<String, Long> inventory(long userId, Integer status) {
        requireActiveUser(userId);
        return identities.liveInventory(status);
    }

    /** Capture the complete explicit selection. Empty grants no hosts; never substitute fleet inventory. */
    public Map<String, Long> requireActiveGenerations(long userId, Collection<String> ids) {
        if (ids == null) throw BusinessException.coded(400, "HOST_SELECTION_INVALID");
        var requested = new LinkedHashSet<String>();
        for (String id : ids) {
            if (id == null || id.isBlank() || !requested.add(id)) {
                throw BusinessException.coded(400, "HOST_SELECTION_INVALID");
            }
        }
        try {
            requireActiveUser(userId);
            if (requested.isEmpty()) return Map.of();
            var current = identities.activeGenerations(requested);
            if (requested.equals(current.keySet())) return current;
        } catch (DataAccessException unavailable) {
            // Unavailable identity or account data cannot authorize even a partial selection.
        }
        throw BusinessException.coded(403, "HOST_SELECTION_UNAVAILABLE");
    }

    /** Read-side proof for one complete set of generation-bound targets. */
    public boolean matchesGenerations(long userId, Map<String, Long> expected) {
        requireActiveUser(userId);
        return !expected.isEmpty() && expected.equals(identities.activeGenerations(expected.keySet()));
    }

    private void requireActiveUser(long userId) {
        if (userId <= 0 || users.findById(userId).filter(user -> Integer.valueOf(1).equals(user.getStatus())).isEmpty()) {
            throw new BusinessException(403, "Active user account required");
        }
    }

    /** Active account and an active host generation, with no capability distinction. */
    public OptionalLong activeGeneration(Long userId, String agentId) {
        if (userId == null || userId <= 0 || agentId == null || agentId.isBlank()) {
            return OptionalLong.empty();
        }
        try {
            var user = users.findById(userId).orElse(null);
            if (user == null || !Integer.valueOf(1).equals(user.getStatus())) {
                return OptionalLong.empty();
            }
            return identities.activeGeneration(agentId);
        } catch (DataAccessException unavailable) {
            return OptionalLong.empty();
        }
    }

    public boolean canAccess(Long userId, String agentId) {
        return activeGeneration(userId, agentId).isPresent();
    }

    /** Fence a previously observed host generation; capability is the active account. */
    public boolean isActiveGeneration(Long userId, String agentId, long expectedGeneration) {
        var generation = activeGeneration(userId, agentId);
        return generation.isPresent() && generation.getAsLong() == expectedGeneration;
    }
}
