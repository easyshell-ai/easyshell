package com.easyshell.server.security;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;

/** Lite accounts share business capabilities; authentication and account status still apply. */
@Component
@RequiredArgsConstructor
public class LiteUserAccess {
    private final UserRepository users;

    public User requireActive(Long userId) {
        if (userId == null || userId <= 0) {
            throw new BusinessException(401, "Authentication required");
        }
        return users.findById(userId)
                .filter(user -> Integer.valueOf(1).equals(user.getStatus()))
                .orElseThrow(() -> new BusinessException(403, "Active user account required"));
    }

    public User requireActive(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated()
                || !(authentication.getPrincipal() instanceof Long userId)) {
            throw new BusinessException(401, "User authentication required");
        }
        return requireActive(userId);
    }
}
