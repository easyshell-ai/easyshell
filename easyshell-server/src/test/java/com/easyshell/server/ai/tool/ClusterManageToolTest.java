package com.easyshell.server.ai.tool;

import com.easyshell.server.ai.orchestrator.PlatformOperationConfirmationManager;
import com.easyshell.server.ai.orchestrator.PlatformOperationGate;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.model.vo.ClusterCustomFieldVO;
import com.easyshell.server.model.vo.ClusterVO;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.ClusterService;
import com.easyshell.server.service.ClusterCatalog;
import com.easyshell.server.service.ClusterCatalog.ChatDetail;
import com.easyshell.server.service.ClusterCatalog.ChatMember;
import com.easyshell.server.service.HostAclService;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class ClusterManageToolTest {
    private static final ChatMember VISIBLE = new ChatMember("a", "visible", "1.1.1.1", 1, Map.of());

    static ClusterManageTool readTool(ClusterService service, HostAclService acl, LiteUserAccess users, ClusterCatalog catalog) {
        return new ClusterManageTool(service, acl, users, mock(UserRepository.class), new SensitiveDataFilter(),
                catalog, mock(PlatformOperationGate.class), mock(AuditLogService.class), mock(PlatformTransactionManager.class));
    }

    @Test
    void springCreatesBeanAndUserBindingsRemainIsolated() {
        ClusterService service = mock(ClusterService.class);
        HostAclService acl = mock(HostAclService.class);
        var catalog = mock(ClusterCatalog.class);
        when(catalog.chatDetail(1L, 1L)).thenReturn(new ChatDetail(1L, "cluster", null, List.of(), List.of(VISIBLE)));
        when(catalog.chatDetail(2L, 1L)).thenReturn(new ChatDetail(1L, "cluster", null, List.of(), List.of()));

        try (var context = new AnnotationConfigApplicationContext()) {
            context.registerBean(ClusterService.class, () -> service);
            context.registerBean(ClusterCatalog.class, () -> catalog);
            context.registerBean(HostAclService.class, () -> acl);
            context.register(SensitiveDataFilter.class);
            context.registerBean(LiteUserAccess.class, () -> mock(LiteUserAccess.class));
            context.registerBean(UserRepository.class, () -> mock(UserRepository.class));
            context.registerBean(AuditLogService.class, () -> mock(AuditLogService.class));
            context.registerBean(PlatformTransactionManager.class, () -> mock(PlatformTransactionManager.class));
            context.register(ClusterManageTool.class, PlatformOperationGate.class, PlatformOperationConfirmationManager.class);
            context.refresh();

            ClusterManageTool bean = context.getBean(ClusterManageTool.class);
            var first = bean.forUser(1L, "");
            var second = bean.forUser(2L, "");
            assertThat(first.getClusterDetail(1L)).contains("visible");
            assertThat(second.getClusterDetail(1L)).contains("cluster").doesNotContain("visible", "1.1.1.1");
            assertThat(first.getClusterDetail(1L)).contains("visible");
            assertThat(bean.getClusterDetail(1L)).contains("拒绝");
            verify(catalog).chatDetail(2L, 1L);
            verifyNoInteractions(service, acl);
        }
    }

    @Test
    void identityAndViewPermissionFilterMembersAndCounts() {
        ClusterService service = mock(ClusterService.class);
        HostAclService acl = mock(HostAclService.class);
        var catalog = mock(ClusterCatalog.class);
        var tool = readTool(service, acl, mock(LiteUserAccess.class), catalog);
        assertThat(tool.listClusters()).contains("拒绝");
        assertThat(tool.getClusterDetail(1L)).contains("拒绝");
        verifyNoInteractions(service, acl);

        when(catalog.list(1L)).thenReturn(List.of(ClusterVO.builder().id(1L).name("cluster").agentCount(1).build()));
        when(catalog.chatDetail(1L, 9L)).thenReturn(new ChatDetail(9L, "cluster", null, List.of(), List.of(VISIBLE)));
        var bound = tool.forUser(1L, "");
        assertThat(bound.listClusters()).contains("主机数: 1");
        assertThat(bound.getClusterDetail(9L)).contains("visible", "ID: 9", "1.1.1.1");
        verifyNoInteractions(service, acl);
    }

    @Test
    void aclFailuresDoNotReturnPartialResults() {
        ClusterService service = mock(ClusterService.class);
        HostAclService acl = mock(HostAclService.class);
        var catalog = mock(ClusterCatalog.class);
        when(catalog.chatDetail(42L, 1L)).thenThrow(new IllegalStateException("secret"));
        var root = readTool(service, acl, mock(LiteUserAccess.class), catalog);
        var tool = root.forUser(42L, "");
        assertThat(tool.getClusterDetail(1L)).contains("失败").doesNotContain("secret");
        verify(catalog).chatDetail(42L, 1L);
        verifyNoInteractions(service, acl);
    }

    @Test
    void customFieldDefinitionsAndMemberValuesAreVisibleToTheModel() {
        ClusterService service = mock(ClusterService.class);
        HostAclService acl = mock(HostAclService.class);
        var agent = new ChatMember("a", "visible", "1.1.1.1", 1, Map.of(10L, "production", 11L, "prod"));
        var environment = ClusterCustomFieldVO.builder().id(10L).label("Environment")
                .type("text").options(List.of()).required(true).sortOrder(0).build();
        var tier = ClusterCustomFieldVO.builder().id(11L).label("Tier")
                .type("single_select").options(List.of("prod", "test")).required(false).sortOrder(1).build();
        var catalog = mock(ClusterCatalog.class);
        when(catalog.list(1L)).thenReturn(List.of(ClusterVO.builder().id(1L).name("prod")
                .agentCount(1).customFields(List.of(environment)).build()));
        when(catalog.chatDetail(1L, 1L)).thenReturn(new ChatDetail(1L, "prod", null,
                List.of(environment, tier), List.of(agent)));

        var root = readTool(service, acl, mock(LiteUserAccess.class), catalog);
        var tool = root.forUser(1L, "");
        assertThat(tool.listClusters()).contains("Environment(text", "必填");
        assertThat(tool.getClusterDetail(1L)).contains("Environment=production", "Tier=prod");
    }
}
