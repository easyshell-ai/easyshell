package com.easyshell.server.ai.tool;

import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.service.HostProvisionService;
import org.junit.jupiter.api.Test;
import org.springframework.ai.support.ToolCallbacks;

import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class HostManageToolSchemaTest {
    @Test
    void exposesConfirmedAddRemoveStatusAndTakeoverTools() {
        var tool = new HostManageTool(mock(HostProvisionService.class), mock(UserRepository.class));
        var callbacks = ToolCallbacks.from(tool);
        var names = Arrays.stream(callbacks).map(callback -> callback.getToolDefinition().name()).toList();
        assertThat(names).containsExactlyInAnyOrder("addHost", "requestRemoveHost", "getHostProvisionStatus", "takeoverHost");
        var add = Arrays.stream(callbacks)
                .filter(callback -> callback.getToolDefinition().name().equals("addHost"))
                .findFirst().orElseThrow();
        assertThat(add.getToolDefinition().inputSchema())
                .contains("privateKeyAttachmentId", "sshPassword", "sshUsername", "ip", "agentMode");
        var remove = Arrays.stream(callbacks)
                .filter(callback -> callback.getToolDefinition().name().equals("requestRemoveHost"))
                .findFirst().orElseThrow();
        assertThat(remove.getToolDefinition().inputSchema()).contains("agentId", "uninstallAgent");
        var takeover = Arrays.stream(callbacks)
                .filter(callback -> callback.getToolDefinition().name().equals("takeoverHost"))
                .findFirst().orElseThrow();
        assertThat(takeover.getToolDefinition().inputSchema()).contains("credentialId", "confirmIp");
    }
}
