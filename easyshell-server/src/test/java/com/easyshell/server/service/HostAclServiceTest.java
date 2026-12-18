package com.easyshell.server.service;

import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;

import java.util.Optional;
import java.util.OptionalLong;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Final lite adapter contract: no ACL tables, roles or migration-completion dependency. */
class HostAclServiceTest {
    private final HostIdentityService identities = mock(HostIdentityService.class);
    private final UserRepository users = mock(UserRepository.class);
    private final HostAclService service = new HostAclService(identities, users);

    @Test void generationBatchRequiresTheActiveAccountAndEveryRequestedGeneration() {
        var target = Map.of("host", 4L, "peer", 3L);
        var user = new User();
        user.setStatus(0);
        when(users.findById(1L)).thenReturn(Optional.of(user));
        assertThrows(com.easyshell.server.common.exception.BusinessException.class,
                () -> service.matchesGenerations(1, target));
        verifyNoInteractions(identities);
        user.setStatus(1);
        when(identities.activeGenerations(target.keySet())).thenReturn(Map.of("host", 4L))
                .thenReturn(Map.of("host", 4L, "peer", 5L)).thenReturn(target);
        assertFalse(service.matchesGenerations(1, target));
        assertFalse(service.matchesGenerations(1, target));
        assertTrue(service.matchesGenerations(1, target));
    }

    @Test void everyActiveAccountSharesHostCapabilitiesButGenerationStillFences() {
        when(identities.activeGeneration("host")).thenReturn(OptionalLong.of(4));
        for (String role : new String[]{"viewer", "operator", "admin", "super_admin", "", null}) {
            var user = new User(); user.setId(1L); user.setStatus(1); user.setRole(role);
            when(users.findById(1L)).thenReturn(Optional.of(user));
            assertTrue(service.canAccess(1L, "host"));
            assertTrue(service.isActiveGeneration(1L, "host", 4));
            assertFalse(service.isActiveGeneration(1L, "host", 3));
        }
    }

    @Test void unavailableAccountsAndRetiredOrUnknownHostsFailClosed() {
        assertFalse(service.canAccess(1L, "host"));
        var user = new User(); user.setStatus(0);
        when(users.findById(1L)).thenReturn(Optional.of(user));
        assertFalse(service.canAccess(1L, "host"));
        verifyNoInteractions(identities);
        user.setStatus(1);
        when(identities.activeGeneration("host")).thenReturn(OptionalLong.empty());
        assertFalse(service.canAccess(1L, "host"));
        when(identities.activeGeneration("host")).thenThrow(new DataAccessResourceFailureException("unavailable"));
        assertFalse(service.canAccess(1L, "host"));
    }

    @Test void invalidInputsAreRejectedWithoutDatabaseReads() {
        assertFalse(service.canAccess(null, "host"));
        assertFalse(service.canAccess(0L, "host"));
        assertFalse(service.canAccess(1L, " "));
        verifyNoInteractions(users, identities);
    }
}
