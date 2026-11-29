package com.easyshell.server.security;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.UserRefreshGenerationRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Map;

/** Shared live user-session validation for HTTP authentication and WebSocket activity. */
@Component
@RequiredArgsConstructor
public class UserSessionAccess {
    public static final String ATTR_USER_ID = "WS_USER_ID";
    public static final String ATTR_USERNAME = "WS_USERNAME";
    public static final String ATTR_SESSION_GENERATION = "WS_SESSION_GENERATION";
    public static final String ATTR_SESSION_EXPIRES_AT = "WS_SESSION_EXPIRES_AT";

    private final LiteUserAccess users;
    private final UserRefreshGenerationRepository generations;

    @Transactional
    public User requireCurrent(Long userId, Long generation) {
        if (userId == null || userId <= 0 || generation == null || generation < 0
                || generations.read(userId) != generation) {
            throw new BusinessException(401, "User session is no longer valid");
        }
        return users.requireActive(userId);
    }

    /** Missing attributes, expired sessions and unavailable account storage all fail closed. */
    @Transactional
    public boolean isCurrent(Map<String, Object> attributes) {
        if (attributes == null
                || !(attributes.get(ATTR_USER_ID) instanceof Long userId)
                || !(attributes.get(ATTR_USERNAME) instanceof String username) || username.isBlank()
                || !(attributes.get(ATTR_SESSION_GENERATION) instanceof Long generation)
                || !(attributes.get(ATTR_SESSION_EXPIRES_AT) instanceof Instant expiresAt)
                || !expiresAt.isAfter(Instant.now())) {
            return false;
        }
        try {
            // The public isCurrent entry point owns the transaction. This internal call
            // intentionally shares it; it does not depend on self-invocation proxying.
            return username.equals(requireCurrent(userId, generation).getUsername());
        } catch (RuntimeException unavailable) {
            return false;
        }
    }
}
