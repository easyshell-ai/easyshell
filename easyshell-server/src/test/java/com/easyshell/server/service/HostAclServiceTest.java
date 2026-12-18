package com.easyshell.server.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.support.TemplateH2Database;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Final lite adapter contract: no ACL tables, roles or migration-completion dependency. */
class HostAclServiceTest {
    private final HostIdentityService identities = mock(HostIdentityService.class);
    private final UserRepository users = mock(UserRepository.class);
    private final HostAclService service = new HostAclService(identities, users);

    @Test void admissionAndExecutionEachReadOneAccountAndOneIdentityBatchPerFiveHundredHosts() {
        var db = new JdbcTemplate(new DriverManagerDataSource(
                TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", ""));
        try {
            db.update("""
                    INSERT INTO agent(id,hostname,ip,status)
                    SELECT CONCAT('host-',n),'fixture','127.0.0.1',0 FROM SYSTEM_RANGE(1,1001) AS ids(n)
                    """);
            db.update("""
                    INSERT INTO host_identity(agent_id,generation,active)
                    SELECT CONCAT('host-',n),n,1 FROM SYSTEM_RANGE(1,1001) AS ids(n)
                    """);
            var acl = new HostAclService(new HostIdentityService(db, mock(AgentRepository.class)), users);
            var user = new User();
            user.setStatus(1);
            when(users.findById(1L)).thenReturn(Optional.of(user));
            var count = new HostBatchReadCount(db);
            for (int size : List.of(1, 500, 501, 1000, 1001)) {
                var ids = IntStream.rangeClosed(1, size).mapToObj(i -> "host-" + i).toList();
                clearInvocations(users);
                var admitted = acl.requireActiveGenerations(1L, ids);
                assertEquals(size, admitted.size());
                assertEquals((size + 499) / 500, count.reads());
                verify(users).findById(1L);
                assertTrue(acl.matchesGenerations(1L, admitted));
                assertEquals((size + 499) / 500, count.reads());
                verify(users, times(2)).findById(1L);
            }
            var frozen = acl.requireActiveGenerations(1L, List.of("host-1", "host-2"));
            db.update("UPDATE host_identity SET generation=3 WHERE agent_id='host-2'");
            assertFalse(acl.matchesGenerations(1L, frozen));
            db.update("UPDATE host_identity SET active=0 WHERE agent_id='host-2'");
            assertThrows(BusinessException.class, () -> acl.requireActiveGenerations(1L, frozen.keySet()));
        } finally {
            db.execute("SHUTDOWN");
        }
    }

    @Test void admissionRequiresExactTargetsAndAnActiveAccountEvenForAnEmptySelection() {
        var ids = Set.of("host", "peer");
        var user = new User();
        user.setStatus(0);
        when(users.findById(1L)).thenReturn(Optional.of(user));
        assertThrows(BusinessException.class, () -> service.requireActiveGenerations(1L, ids));
        assertThrows(BusinessException.class, () -> service.requireActiveGenerations(1L, List.of()));
        user.setStatus(1);
        assertTrue(service.requireActiveGenerations(1L, List.of()).isEmpty());
        for (String invalid : Arrays.asList(null, " ", "host")) {
            assertThrows(BusinessException.class, () -> service.requireActiveGenerations(1L, Arrays.asList("host", invalid)));
        }
        verifyNoInteractions(identities);
        when(identities.activeGenerations(ids)).thenReturn(Map.of("host", 1L, "PEER", 2L))
                .thenReturn(Map.of("host", 1L)).thenThrow(new DataAccessResourceFailureException("unavailable"));
        for (int i = 0; i < 3; i++) {
            assertEquals(403, assertThrows(BusinessException.class,
                    () -> service.requireActiveGenerations(1L, ids)).getCode());
        }
    }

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
