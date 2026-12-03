package com.easyshell.server.ai.tool;

import com.easyshell.server.model.entity.User;
import com.easyshell.server.model.vo.HostCredentialVO;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.service.HostProvisionService;
import com.easyshell.server.service.HostUninstallService;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class HostManageToolSecurityTest {
    @Test
    void springCreatesComponentWithMultipleConstructors() {
        try (var context = new AnnotationConfigApplicationContext()) {
            context.registerBean(HostProvisionService.class, () -> mock(HostProvisionService.class));
            context.registerBean(UserRepository.class, () -> mock(UserRepository.class));
            context.register(HostManageTool.class);
            context.refresh();
            assertNotNull(context.getBean(HostManageTool.class));
        }
    }

    @Test
    void boundUsersRemainIsolatedAndAreRecheckedOnEveryCall() {
        var service = mock(HostProvisionService.class);
        var users = mock(UserRepository.class);
        var admin = new User();
        admin.setRole("super_admin");
        admin.setStatus(1);
        var viewer = new User();
        viewer.setRole("viewer");
        viewer.setStatus(1);
        when(users.findById(1L)).thenReturn(Optional.of(admin));
        when(users.findById(2L)).thenReturn(Optional.of(viewer));
        var singleton = new HostManageTool(service, users);
        var first = singleton.forUser(1L, null);
        var second = singleton.forUser(2L, null);

        assertTrue(first.requestRemoveHost("a").contains("平台操作确认不可用"));
        assertTrue(second.requestRemoveHost("a").contains("平台操作确认不可用"));
        assertTrue(singleton.requestRemoveHost("a").contains("拒绝"));
        admin.setStatus(0);
        assertTrue(first.requestRemoveHost("a").contains("拒绝"));
        verify(users, times(2)).findById(1L);
        verify(users).findById(2L);
        verify(service, never()).uninstall(anyString());
    }

    @Test
    void perUserToolRetainsManagedUninstallService() {
        var service = mock(HostProvisionService.class);
        var users = mock(UserRepository.class);
        var uninstall = mock(HostUninstallService.class);
        User user = new User();
        user.setStatus(1);
        when(users.findById(7L)).thenReturn(Optional.of(user));
        when(uninstall.info("a")).thenReturn(new HostUninstallService.Info(true, null));
        when(uninstall.requestUninstall("a", 7L, "AI", false))
                .thenAnswer(call -> {
                    assertEquals(7L, SecurityContextHolder.getContext().getAuthentication().getPrincipal());
                    return new HostUninstallService.UninstallTicket("attempt-1", 4L);
                });
        var singleton = new HostManageTool(service, users);
        ReflectionTestUtils.setField(singleton, "hostUninstall", uninstall);
        var bound = singleton.forUser(7L, null);

        assertTrue(bound.removeHostNow("a", true).contains("已提交远端卸载任务"));
        assertTrue(bound.removeHostNow("a", true).contains("attempt-1"));

        verify(uninstall, times(2)).requestUninstall("a", 7L, "AI", false);
    }

    @Test
    void missingDemotedDisabledAndDeletedUsersFailClosed() {
        var service = mock(HostProvisionService.class);
        var users = mock(UserRepository.class);
        var tool = new HostManageTool(service, users);
        assertTrue(tool.addHost("ip", 22, "u", "p").contains("拒绝"));
        assertTrue(tool.requestRemoveHost("a").contains("拒绝"));
        User user = new User();
        user.setRole("admin");
        user.setStatus(0);
        when(users.findById(7L)).thenReturn(Optional.of(user), Optional.of(user), Optional.empty());
        var bound = tool.forUser(7L, null);
        assertTrue(bound.addHost("ip", 22, "u", "p").contains("拒绝"));
        user.setRole("super_admin");
        user.setStatus(0);
        assertTrue(bound.requestRemoveHost("a").contains("拒绝"));
        assertTrue(bound.requestRemoveHost("a").contains("拒绝"));
        verifyNoInteractions(service);
    }

    @Test
    void activeSuperAdminCanProvisionAndUninstallAndIsRechecked() {
        var service = mock(HostProvisionService.class);
        var users = mock(UserRepository.class);
        User user = new User();
        user.setRole("super_admin");
        when(users.findById(7L)).thenReturn(Optional.of(user));
        var queued = HostCredentialVO.builder().id(3L).ip("ip").sshPort(22)
                .latestAttemptId("attempt-3").provisionStatus("QUEUED").build();
        var saved = HostCredentialVO.builder().id(4L).ip("ip").sshPort(22)
                .queueErrorCode("DEPLOY_NOT_ACCEPTED_503").provisionStatus("SAVED").build();
        when(service.saveAndMaybeDeploy(any())).thenReturn(queued, saved);
        var bound = new HostManageTool(service, users).forUser(7L, null);
        assertTrue(bound.addHost("ip", 22, "u", "p").contains("已提交"));
        String rejected = bound.addHost("ip", 22, "u", "p");
        assertTrue(rejected.contains("已保存主机连接，部署未受理"));
        assertFalse(rejected.contains("已提交"));
        assertTrue(bound.requestRemoveHost("a").contains("平台操作确认不可用"));
        verify(service, times(2)).saveAndMaybeDeploy(any());
        verify(service, never()).startUninstallAsync(anyLong());
        user.setStatus(0);
        assertTrue(bound.requestRemoveHost("a").contains("拒绝"));
        verify(service, never()).uninstall(anyString());
    }
}
