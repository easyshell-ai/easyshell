package com.easyshell.server.ai.tool;

import com.easyshell.server.ai.channel.*;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class ToolActiveAccountTest {
    @Test void notificationBindingRechecksActorAndMasksOutput() {
        var users=mock(LiteUserAccess.class);var router=mock(ChannelMessageRouter.class);
        var root=new NotificationTool(router);
        org.springframework.test.util.ReflectionTestUtils.setField(root,"users",users);
        org.springframework.test.util.ReflectionTestUtils.setField(root,"filter",new SensitiveDataFilter());
        var first=root.forUser(1L,"");var second=root.forUser(2L,"");
        when(router.pushMessageDetailed(eq("telegram"),anyString()))
                .thenReturn(new ChannelMessageRouter.PushReceipt(PushOutcome.DELIVERED, java.util.Map.of()));
        assertTrue(first.sendNotification("password=hidden","telegram","info").contains("已发送"));
        doThrow(new IllegalStateException("disabled")).when(users).requireActive(1L);
        assertTrue(first.sendNotification("never","telegram","info").contains("失败"));
        assertTrue(second.sendNotification("safe","telegram","info").contains("已发送"));
        verify(router,never()).pushMessageDetailed(anyString(),contains("hidden"));
        verify(router,never()).pushMessageDetailed(anyString(),contains("never"));
    }

    @Test void disabledClusterActorCannotReadEvenEmptyMetadata() {
        var service=mock(ClusterService.class);var users=mock(LiteUserAccess.class);
        var root=new ClusterManageTool(service,mock(HostAclService.class));
        org.springframework.test.util.ReflectionTestUtils.setField(root,"users",users);
        var bound=root.forUser(1L,"");
        doThrow(new IllegalStateException("disabled")).when(users).requireActive(1L);
        assertTrue(bound.listClusters().contains("失败"));assertTrue(bound.getClusterDetail(7L).contains("失败"));
        verifyNoInteractions(service);
    }
}
