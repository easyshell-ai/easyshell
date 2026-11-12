package com.easyshell.server.service;

import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;

import java.util.Optional;
import java.util.OptionalLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Final lite adapter contract: no ACL tables, roles or migration-completion dependency. */
class HostAclServiceTest {
    private final HostIdentityService identities = mock(HostIdentityService.class);
    private final UserRepository users = mock(UserRepository.class);
    private final HostAclService service = new HostAclService(identities, users);

    @Test void everyActiveAccountSharesHostCapabilitiesButGenerationStillFences() {
        when(identities.activeGeneration("host")).thenReturn(OptionalLong.of(4));
        for (String role : new String[]{"viewer", "operator", "admin", "super_admin", "", null}) {
            var user = new User(); user.setId(1L); user.setStatus(1); user.setRole(role);
            when(users.findById(1L)).thenReturn(Optional.of(user));
            for (var permission : HostAclService.Permission.values()) {
                assertTrue(service.allowed(1L, "host", permission));
                assertTrue(service.allowedForGeneration(1L, "host", 4, permission));
                assertFalse(service.allowedForGeneration(1L, "host", 3, permission));
            }
        }
    }

    @Test void unavailableAccountsAndRetiredOrUnknownHostsFailClosed() {
        assertFalse(service.allowed(1L, "host", HostAclService.Permission.VIEW));
        var user = new User(); user.setStatus(0);
        when(users.findById(1L)).thenReturn(Optional.of(user));
        assertFalse(service.allowed(1L, "host", HostAclService.Permission.VIEW));
        verifyNoInteractions(identities);
        user.setStatus(1);
        when(identities.activeGeneration("host")).thenReturn(OptionalLong.empty());
        assertFalse(service.allowed(1L, "host", HostAclService.Permission.VIEW));
        when(identities.activeGeneration("host")).thenThrow(new DataAccessResourceFailureException("unavailable"));
        assertFalse(service.allowed(1L, "host", HostAclService.Permission.EXECUTE));
    }

    @Test void invalidInputsAreRejectedWithoutDatabaseReads() {
        assertFalse(service.allowed(null, "host", HostAclService.Permission.VIEW));
        assertFalse(service.allowed(0L, "host", HostAclService.Permission.VIEW));
        assertFalse(service.allowed(1L, " ", HostAclService.Permission.VIEW));
        assertFalse(service.allowed(1L, "host", null));
        verifyNoInteractions(users, identities);
    }
}
