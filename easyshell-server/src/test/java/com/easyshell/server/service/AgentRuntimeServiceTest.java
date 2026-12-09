package com.easyshell.server.service;

import com.easyshell.server.model.dto.AgentRuntimeReport;
import com.easyshell.server.model.entity.Agent;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

class AgentRuntimeServiceTest {

    private final ObjectMapper json = new ObjectMapper();
    private final AgentRuntimeService service = new AgentRuntimeService(json, mock(JdbcTemplate.class));

    @Test
    void storesBoundedRuntimeMetadataWithoutSecrets() {
        Agent agent = new Agent();
        agent.setId("host-1");
        AgentRuntimeReport report = new AgentRuntimeReport();
        report.setAgentVersion("1.2.1");
        report.setBuildCommit("a".repeat(40));
        report.setAuthMode("bound");
        report.setCapabilities(List.of("terminal", "file"));

        service.record(agent, report, 7L);

        assertNotNull(agent.getRuntimeJson());
        assertNotNull(agent.getRuntimeUpdatedAt());
        assertEquals(7L, agent.getRuntimeGeneration());
        assertTrue(agent.getRuntimeJson().contains("1.2.1"));
        assertFalse(agent.getRuntimeJson().contains("token"));
    }

    @Test
    void ignoresAbsurdlyLargeSnapshots() {
        Agent agent = new Agent();
        agent.setId("host-2");
        AgentRuntimeReport report = new AgentRuntimeReport();
        report.setFileRoot("x".repeat(20_000));

        service.record(agent, report, 8L);

        assertNull(agent.getRuntimeJson());
        assertNull(agent.getRuntimeUpdatedAt());
        assertNull(agent.getRuntimeGeneration());
    }
}
