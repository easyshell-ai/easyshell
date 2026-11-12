package com.easyshell.server.security;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class LiteUserAccessTest {
    @Test
    void currentStatusDefinesUserAccessWithoutLegacyRole() {
        var repository = mock(UserRepository.class);
        var access = new LiteUserAccess(repository);
        var user = new User();
        user.setId(2L); user.setStatus(1); user.setRole(null);
        when(repository.findById(2L)).thenReturn(Optional.of(user));
        assertSame(user, access.requireActive(2L));
        user.setStatus(0);
        assertEquals(401, assertThrows(BusinessException.class, () -> access.requireActive(2L)).getCode());
    }

    @Test
    void agentAndAnonymousPrincipalsCannotBecomeGlobalUsers() {
        var repository = mock(UserRepository.class);
        var access = new LiteUserAccess(repository);
        var agent = new UsernamePasswordAuthenticationToken("agent-id", null, java.util.List.of());
        assertThrows(BusinessException.class, () -> access.requireActive(agent));
        assertThrows(BusinessException.class, () -> access.requireActive((Long) null));
        verifyNoInteractions(repository);
    }
}
