package com.easyshell.server.service;

import com.easyshell.server.model.entity.AuditLog;
import com.easyshell.server.repository.AuditLogRepository;
import com.easyshell.server.service.impl.AuditLogServiceImpl;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataAccessResourceFailureException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AuditLogSafetyTest {
    @Test
    void auditKeepsAccountAndResourceButMasksSecretValues() {
        var repository = mock(AuditLogRepository.class);
        var service = new AuditLogServiceImpl(repository);
        service.logSync(7L, "alice", "UPDATE_CONFIG", "system_config", "2",
                "password=private-password token=private-token", "127.0.0.1", "success");
        var captured = ArgumentCaptor.forClass(AuditLog.class);
        verify(repository).save(captured.capture());
        AuditLog event = captured.getValue();
        assertEquals(7L, event.getUserId());
        assertEquals("alice", event.getUsername());
        assertEquals("2", event.getResourceId());
        assertFalse(event.getDetail().contains("private-password"));
        assertFalse(event.getDetail().contains("private-token"));
    }

    @Test
    void criticalAuditFailurePropagatesToBusinessTransaction() {
        var repository = mock(AuditLogRepository.class);
        when(repository.save(any())).thenThrow(new DataAccessResourceFailureException("unavailable"));
        var service = new AuditLogServiceImpl(repository);
        assertThrows(DataAccessResourceFailureException.class, () -> service.logSync(
                7L, "alice", "CREATE_USER", "user", "2", null, null, "success"));
    }
}
