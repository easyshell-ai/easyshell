package com.easyshell.server.service;

import com.easyshell.server.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

import java.util.OptionalLong;

/** Compatibility adapter: lite users share hosts; real host generations still fence execution. */
@Service
@RequiredArgsConstructor
public class HostAclService {
    public enum Permission { VIEW, EXECUTE, TERMINAL }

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

    public boolean allowed(Long userId, String agentId, Permission permission) {
        return authorizedGeneration(userId, agentId, permission).isPresent();
    }

    public OptionalLong authorizedGeneration(Long userId, String agentId, Permission permission) {
        if (userId == null || userId <= 0 || agentId == null || agentId.isBlank() || permission == null)
            return OptionalLong.empty();
        try {
            var user = users.findById(userId).orElse(null);
            if (user == null || !Integer.valueOf(1).equals(user.getStatus())) return OptionalLong.empty();
            return identities.activeGeneration(agentId);
        } catch (DataAccessException unavailable) {
            return OptionalLong.empty();
        }
    }

    public boolean allowedForGeneration(Long userId, String agentId, long expectedGeneration, Permission permission) {
        var generation = authorizedGeneration(userId, agentId, permission);
        return generation.isPresent() && generation.getAsLong() == expectedGeneration;
    }
}
