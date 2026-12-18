package com.easyshell.server.ai.tool;

import com.easyshell.server.ai.channel.ChannelMessageRouter;
import com.easyshell.server.ai.channel.NotificationDeliveries;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ToolActiveAccountTest {
    @Test void notificationBindingRechecksActorAndCannotSendOutsideAnInteractiveRun() {
        var users = mock(LiteUserAccess.class);
        var router = mock(ChannelMessageRouter.class);
        var deliveries = mock(NotificationDeliveries.class);
        var root = new NotificationTool(router, deliveries, users, new SensitiveDataFilter(), null, new ObjectMapper());
        var first = root.forContext(new AiToolContext(1L, "", "a", new AiToolContext.Global()));
        var second = root.forContext(new AiToolContext(2L, "", "b", new AiToolContext.Global()));
        when(router.enabledChannels()).thenReturn(Map.of("telegram", true));
        assertEquals("NOTIFICATION_DENIED",first.sendNotification("password=hidden","telegram","info"));
        doThrow(new IllegalStateException("disabled")).when(users).requireActive(1L);
        assertEquals("NOTIFICATION_CHANNELS_UNAVAILABLE",first.listChannels());
        assertEquals("{\"telegram\":true}",second.listChannels());
        verifyNoInteractions(deliveries);
    }

    @Test void disabledClusterActorCannotReadEvenEmptyMetadata() {
        var service=mock(ClusterService.class);var users=mock(LiteUserAccess.class);
        var root=ClusterManageToolTest.readTool(service,mock(HostAclService.class),users,mock(ClusterCatalog.class));
        var bound=root.forUser(1L,"");
        doThrow(new IllegalStateException("disabled")).when(users).requireActive(1L);
        assertTrue(bound.listClusters().contains("失败"));assertTrue(bound.getClusterDetail(7L).contains("失败"));
        verifyNoInteractions(service);
    }
}
