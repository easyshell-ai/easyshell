package com.easyshell.server.ai.tool;

import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.AgentTagRepository;
import com.easyshell.server.service.ClusterCustomFieldService;
import com.easyshell.server.service.HostAclService;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class HostListToolCustomFieldsTest {

    @Test
    void hostInventoryCarriesClusterFieldValuesForTheModel() {
        Agent agent = new Agent();
        agent.setId("a");
        agent.setHostname("host-a");
        agent.setIp("192.0.2.1");
        agent.setStatus(1);
        var agents = mock(AgentRepository.class);
        var hostTags = mock(AgentTagRepository.class);
        var acl = mock(HostAclService.class);
        var fields = mock(ClusterCustomFieldService.class);
        var inventory = Map.of("a", 3L);
        when(acl.inventory(1L, null)).thenReturn(inventory);
        when(acl.matchesGenerations(1L, inventory)).thenReturn(true);
        when(agents.findAllById(any())).thenReturn(List.of(agent));
        when(fields.forAgents(List.of("a"))).thenReturn(Map.of("a", List.of(
                new ClusterCustomFieldService.HostCustomFieldValue(7L, "prod", 10L, "Environment",
                        "text", "production"),
                new ClusterCustomFieldService.HostCustomFieldValue(7L, "prod", 11L, "Tags",
                        "multi_select", List.of("web", "db")),
                new ClusterCustomFieldService.HostCustomFieldValue(8L, "prod", 12L, "Environment",
                        "text", "test"))));

        var tool = new HostListTool(agents, hostTags, acl, fields);
        String result = tool.forUser(1L, "").listHosts();

        assertThat(result).contains("集群自定义字段", "[prod] clusterId: 7", "fieldId: 10 Environment: production",
                "Tags: web, db", "[prod] clusterId: 8", "fieldId: 12 Environment: test");
    }
}
