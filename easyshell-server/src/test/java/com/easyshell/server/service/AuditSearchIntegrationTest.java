package com.easyshell.server.service;

import com.easyshell.server.model.entity.AuditLog;
import com.easyshell.server.repository.AuditLogRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.context.ActiveProfiles;

import static org.junit.jupiter.api.Assertions.*;

@DataJpaTest
@ActiveProfiles("test")
@org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase(
        replace = org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase.Replace.NONE)
@org.springframework.test.context.TestPropertySource(properties =
        "spring.datasource.url=jdbc:h2:mem:lite-audit-search;DB_CLOSE_DELAY=-1;MODE=MySQL")
class AuditSearchIntegrationTest {
    @Autowired AuditLogRepository repository;

    @Test
    void actorResourceAndActionFiltersAreCombinedRatherThanSilentlyIgnored() {
        save(7L, "task", "CREATE");
        save(7L, "task", "CANCEL");
        save(7L, "user", "CREATE");
        save(8L, "task", "CREATE");
        repository.flush();
        var page = repository.search(7L, "task", "CREATE", PageRequest.of(0, 10));
        assertEquals(1, page.getTotalElements());
        assertEquals(7L, page.getContent().get(0).getUserId());
        assertEquals(4, repository.search(null, null, null, PageRequest.of(0, 10)).getTotalElements());
    }

    @Test
    void keywordSearchCoversTerminalCommandDetail() {
        var event = new AuditLog();
        event.setUserId(7L);
        event.setUsername("account-7");
        event.setResourceType("agent");
        event.setResourceId("agent-1");
        event.setAction("TERMINAL_COMMAND");
        event.setDetail("session=term_1; command=echo AUDIT_MARKER_123");
        event.setResult("success");
        repository.save(event);
        repository.flush();

        var page = repository.searchAdvanced(null, null, "TERMINAL_COMMAND", null,
                "AUDIT_MARKER_123", null, null, PageRequest.of(0, 10));
        assertEquals(1, page.getTotalElements());
        assertEquals("agent-1", page.getContent().get(0).getResourceId());
    }

    @Test
    void aggregateStatisticsCoverTheWholeLog() {
        save(7L, "task", "CREATE");
        save(7L, "task", "CANCEL");
        save(8L, "host", "CREATE");
        repository.flush();
        var stats = repository;
        assertEquals(3, stats.countAll());
        assertEquals(3, stats.countByResult("success"));
        assertEquals(0, stats.countByResult("failed"));
        assertEquals(2, stats.countDistinctUsers());
        assertEquals(3, stats.countSince(java.time.LocalDate.now().minusDays(1).atStartOfDay()));
        assertEquals(2, stats.topActions(PageRequest.of(0, 8)).size());
    }

    private void save(Long actor, String resource, String action) {
        var event = new AuditLog();
        event.setUserId(actor); event.setUsername("account-" + actor);
        event.setResourceType(resource); event.setAction(action); event.setResult("success");
        repository.save(event);
    }
}
