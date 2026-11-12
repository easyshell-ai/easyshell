package com.easyshell.server.security;

import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.UserRefreshGenerationRepository;
import com.easyshell.server.repository.UserRepository;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class UserSessionAccessTest {
    private final UserRepository users = mock(UserRepository.class);
    private final UserRefreshGenerationRepository generations = mock(UserRefreshGenerationRepository.class);
    private final UserSessionAccess access = new UserSessionAccess(new LiteUserAccess(users), generations);

    private Map<String, Object> attributes() {
        return new HashMap<>(Map.of(UserSessionAccess.ATTR_USER_ID, 7L,
                UserSessionAccess.ATTR_USERNAME, "alice",
                UserSessionAccess.ATTR_SESSION_GENERATION, 3L,
                UserSessionAccess.ATTR_SESSION_EXPIRES_AT, Instant.now().plusSeconds(60)));
    }

    @Test
    void liveSessionTracksRevocationAccountStatusDeletionAndStorageFailure() {
        User user = new User();
        user.setId(7L);
        user.setUsername("alice");
        user.setStatus(1);
        user.setRole(null);
        when(users.findById(7L)).thenReturn(Optional.of(user));
        when(generations.read(7L)).thenReturn(3L);
        Map<String, Object> attrs = attributes();
        assertThat(access.isCurrent(attrs)).isTrue();
        when(generations.read(7L)).thenReturn(4L);
        assertThat(access.isCurrent(attrs)).isFalse();
        when(generations.read(7L)).thenReturn(3L);
        user.setStatus(0);
        assertThat(access.isCurrent(attrs)).isFalse();
        user.setStatus(1);
        user.setUsername("renamed");
        assertThat(access.isCurrent(attrs)).isFalse();
        when(users.findById(7L)).thenReturn(Optional.empty());
        assertThat(access.isCurrent(attrs)).isFalse();
        when(generations.read(7L)).thenThrow(new IllegalStateException("missing generation"));
        assertThat(access.isCurrent(attrs)).isFalse();
    }

    @Test
    void incompleteExpiredAndMalformedBindingsFailBeforeDatabaseAccess() {
        assertThat(access.isCurrent(null)).isFalse();
        assertThat(access.isCurrent(Map.of())).isFalse();
        for (String key : attributes().keySet()) {
            Map<String, Object> attrs = attributes();
            attrs.remove(key);
            assertThat(access.isCurrent(attrs)).isFalse();
        }
        Map<String, Object> attrs = attributes();
        attrs.put(UserSessionAccess.ATTR_SESSION_EXPIRES_AT, Instant.now().minusSeconds(1));
        assertThat(access.isCurrent(attrs)).isFalse();
        attrs = attributes();
        attrs.put(UserSessionAccess.ATTR_USER_ID, "7");
        assertThat(access.isCurrent(attrs)).isFalse();
        verifyNoInteractions(users, generations);
    }
}
