package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SubagentReportDeliveryTest {
    @Test
    void reportCannotBorrowAnotherOperatorsSettingsOrStartToolsWhenQueued() throws Exception {
        var db = new DriverManagerDataSource(
                TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
        var jdbc = new JdbcTemplate(db);
        var queue = new AiChatQueueRepository(jdbc);
        var gate = mock(SessionDeliveryGate.class);
        var runs = mock(AiChatRuns.class);
        var filter = mock(SensitiveDataFilter.class);
        when(filter.filter(anyString())).thenAnswer(call -> call.getArgument(0));
        var json = new ObjectMapper();
        var notifications = new SubagentTerminalNotificationService(jdbc, mock(AiChatSessionRepository.class),
                queue, gate, runs, filter, json, new DataSourceTransactionManager(db));
        var parent = new AiChatSession();
        parent.setId("parent");
        parent.setUserId(7L);
        when(gate.evaluateLocked("parent")).thenReturn(
                new SessionDeliveryGate.Decision(parent, true, false, true, false, false));
        SteerRunFixture.start(jdbc, "parent", "other-run", 8L);
        when(runs.deliverySource("parent")).thenReturn(new AiChatRuns.DeliverySource("other-run",
                new AiChatRuns.DeliverySettings("other-provider", "other-model", List.of("foreign-target"),
                        "BUILD", "other-agent", true)));
        notifications.recordAndDeliver("parent", "child", "child-run", 7L, "local", "worker",
                "check", "COMPLETED", "report");
        var saved = notifications.findByChildRunId("child-run").orElseThrow();
        var row = queue.find(saved.queueItemId(), 7L).orElseThrow();
        assertThat(row.delivery()).isEqualTo("queue");
        assertThat(row.requestJson()).doesNotContain("other-provider", "other-model", "other-agent", "foreign-target");
        assertThat(json.readTree(row.requestJson()).required("enableTools").booleanValue()).isFalse();
    }
}
