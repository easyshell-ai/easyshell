package com.easyshell.server.ai.tool;

import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.model.vo.ClusterCustomFieldVO;
import com.easyshell.server.model.vo.ClusterDetailVO;
import com.easyshell.server.model.vo.ClusterVO;
import com.easyshell.server.service.ClusterService;
import com.easyshell.server.service.ClusterCatalog;
import com.easyshell.server.service.HostAclService;
import com.easyshell.server.service.classification.RuleRepository;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class ClusterManageToolTest {
    @Test
    void springCreatesBeanAndUserBindingsRemainIsolated() {
        ClusterService service = mock(ClusterService.class);
        HostAclService acl = mock(HostAclService.class);
        Agent agent = new Agent();
        agent.setId("a");
        agent.setHostname("visible");
        agent.setIp("1.1.1.1");
        agent.setStatus(1);
        when(service.getDetail(1L)).thenReturn(ClusterDetailVO.builder().id(1L).agents(List.of(agent)).build());
        when(acl.requireActiveAgentIds(1L)).thenReturn(java.util.Set.of("a"));

        try (var context = new AnnotationConfigApplicationContext()) {
            context.registerBean(ClusterService.class, () -> service);
            context.registerBean(ClusterCatalog.class, () -> mock(ClusterCatalog.class));
            context.registerBean(HostAclService.class, () -> acl);
            context.registerBean(RuleRepository.class, () -> mock(RuleRepository.class));
            context.registerBean(com.easyshell.server.security.LiteUserAccess.class,()->mock(com.easyshell.server.security.LiteUserAccess.class));
            context.register(ClusterManageTool.class);
            context.refresh();

            ClusterManageTool bean = context.getBean(ClusterManageTool.class);
            var first = bean.forUser(1L, "");
            var second = bean.forUser(2L, "");
            assertThat(first.getClusterDetail(1L)).contains("visible");
            assertThat(second.getClusterDetail(1L)).doesNotContain("visible", "1.1.1.1");
            assertThat(first.getClusterDetail(1L)).contains("visible");
            assertThat(bean.getClusterDetail(1L)).contains("拒绝");
            verify(acl).requireActiveAgentIds(2L);
        }
    }

    @Test
    void identityAndViewPermissionFilterMembersAndCounts() {
        ClusterService service = mock(ClusterService.class);
        HostAclService acl = mock(HostAclService.class);
        ClusterManageTool tool = new ClusterManageTool(service, acl);
        org.springframework.test.util.ReflectionTestUtils.setField(tool,"users",mock(com.easyshell.server.security.LiteUserAccess.class));
        assertThat(tool.listClusters()).contains("拒绝");
        assertThat(tool.getClusterDetail(1L)).contains("拒绝");
        verifyNoInteractions(service, acl);

        Agent visible = new Agent();
        visible.setId("a"); visible.setHostname("visible"); visible.setIp("1.1.1.1"); visible.setStatus(1);
        Agent hidden = new Agent();
        hidden.setId("b"); hidden.setHostname("secret"); hidden.setIp("2.2.2.2"); hidden.setStatus(1);
        var catalog = mock(ClusterCatalog.class);
        org.springframework.test.util.ReflectionTestUtils.setField(tool, "catalog", catalog);
        when(catalog.list(1L)).thenReturn(List.of(ClusterVO.builder().id(1L).name("cluster").agentCount(1).build()));
        when(service.getDetail(1L)).thenReturn(ClusterDetailVO.builder().id(1L).name("cluster").agents(List.of(visible, hidden)).build());
        when(acl.requireActiveAgentIds(1L)).thenReturn(java.util.Set.of("a"));
        var bound = tool.forUser(1L, "");
        assertThat(bound.listClusters()).contains("主机数: 1");
        assertThat(bound.getClusterDetail(1L)).contains("visible").doesNotContain("secret", "2.2.2.2");
        verify(acl).requireActiveAgentIds(1L);
    }

    @Test
    void aclFailuresDoNotReturnPartialResults() {
        ClusterService service = mock(ClusterService.class);
        HostAclService acl = mock(HostAclService.class);
        Agent agent = new Agent();
        agent.setId("a");
        when(service.getDetail(1L)).thenReturn(ClusterDetailVO.builder().id(1L).agents(List.of(agent)).build());
        when(acl.requireActiveAgentIds(42L)).thenThrow(new IllegalStateException("secret"));
        var root=new ClusterManageTool(service,acl);
        org.springframework.test.util.ReflectionTestUtils.setField(root,"users",mock(com.easyshell.server.security.LiteUserAccess.class));
        var tool = root.forUser(42L, "");
        assertThat(tool.getClusterDetail(1L)).contains("失败").doesNotContain("secret");
    }

    @Test
    void customFieldDefinitionsAndMemberValuesAreVisibleToTheModel() {
        ClusterService service = mock(ClusterService.class);
        HostAclService acl = mock(HostAclService.class);
        Agent agent = new Agent();
        agent.setId("a"); agent.setHostname("visible"); agent.setIp("1.1.1.1"); agent.setStatus(1);
        var environment = ClusterCustomFieldVO.builder().id(10L).label("Environment")
                .type("text").options(List.of()).required(true).sortOrder(0).build();
        var tier = ClusterCustomFieldVO.builder().id(11L).label("Tier")
                .type("single_select").options(List.of("prod", "test")).required(false).sortOrder(1).build();
        var catalog = mock(ClusterCatalog.class);
        when(catalog.list(1L)).thenReturn(List.of(ClusterVO.builder().id(1L).name("prod")
                .agentCount(1).customFields(List.of(environment)).build()));
        when(service.getDetail(1L)).thenReturn(ClusterDetailVO.builder().id(1L).name("prod")
                .agents(List.of(agent)).customFields(List.of(environment, tier))
                .memberFieldValues(java.util.Map.of("a", java.util.Map.of("10", "production", "11", "prod")))
                .build());
        when(acl.requireActiveAgentIds(1L)).thenReturn(java.util.Set.of("a"));

        var root = new ClusterManageTool(service, acl);
        org.springframework.test.util.ReflectionTestUtils.setField(root, "catalog", catalog);
        org.springframework.test.util.ReflectionTestUtils.setField(root, "users",
                mock(com.easyshell.server.security.LiteUserAccess.class));
        var tool = root.forUser(1L, "");
        assertThat(tool.listClusters()).contains("Environment(text", "必填");
        assertThat(tool.getClusterDetail(1L)).contains("Environment=production", "Tier=prod");
    }
}
