package com.easyshell.server.ai.tool;

import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.AgentTagRepository;
import com.easyshell.server.repository.TagRepository;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.service.ClusterCustomFieldService;
import com.easyshell.server.service.HostAclService;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Set;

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
        var tags = mock(TagRepository.class);
        var acl = mock(HostAclService.class);
        var users = mock(UserRepository.class);
        var fields = mock(ClusterCustomFieldService.class);
        when(acl.activeAgentIds(1L)).thenReturn(Set.of("a"));
        when(agents.findAllById(any())).thenReturn(List.of(agent));
        when(hostTags.findByAgentId("a")).thenReturn(List.of());
        when(fields.forAgent("a")).thenReturn(List.of(
                new ClusterCustomFieldService.HostCustomFieldValue(7L, "prod", 10L, "Environment",
                        "text", "production"),
                new ClusterCustomFieldService.HostCustomFieldValue(7L, "prod", 11L, "Tags",
                        "multi_select", List.of("web", "db"))));

        var tool = new HostListTool(agents, hostTags, tags, acl, users);
        ReflectionTestUtils.setField(tool, "customFields", fields);
        String result = tool.forUser(1L, "").listHosts();

        assertThat(result).contains("集群自定义字段", "[prod]", "Environment: production", "Tags: web, db");
    }
}
