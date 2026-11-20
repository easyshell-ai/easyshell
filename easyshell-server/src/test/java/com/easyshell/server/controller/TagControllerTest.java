package com.easyshell.server.controller;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.TagRequest;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.HostAclService;
import com.easyshell.server.service.TagService;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class TagControllerTest {
    private final TagService tags = mock(TagService.class);
    private final AuditLogService audit = mock(AuditLogService.class);
    private final HostAclService acl = mock(HostAclService.class);
    private final HttpServletRequest request = mock(HttpServletRequest.class);
    private final ActiveUser user = new ActiveUser(1L, "user-1");
    private TagController controller;
    private final com.easyshell.server.service.TagManagementAccess management=mock(com.easyshell.server.service.TagManagementAccess.class);

    @BeforeEach
    void setup() {
        controller = new TagController(tags, audit, acl);
        org.springframework.test.util.ReflectionTestUtils.setField(controller,"tagManagement",management);
    }

    private void forbidden(Runnable action) {
        assertEquals(403, assertThrows(BusinessException.class, action::run).getCode());
    }

    @Test
    void readsRequireView() {
        forbidden(() -> controller.getAgentTags("hidden", user));
        verify(tags, never()).getAgentTags(anyString());
        when(acl.allowed(1L, "visible", HostAclService.Permission.VIEW)).thenReturn(true);
        controller.getAgentTags("visible", user);
        verify(tags).getAgentTags("visible");
    }

    @Test
    void viewDoesNotGrantManagement() {
        when(acl.allowed(anyLong(), anyString(), eq(HostAclService.Permission.VIEW))).thenReturn(true);
        controller.addTagToAgent(2L,"visible",user,request);
        controller.removeTagFromAgent(2L,"visible",user,request);
        verify(tags).addTagToAgent(2L,"visible");
        verify(tags).removeTagFromAgent(2L,"visible");
    }

    @Test
    void adminMustHaveViewOfEachHostAndGlobalChangesFailClosed() {
        doThrow(new BusinessException(403,"Host view permission required")).when(management).requireManage(1L,2L);
        when(acl.allowed(1L, "visible", HostAclService.Permission.VIEW)).thenReturn(true);
        controller.addTagToAgent(2L, "visible", user, request);
        controller.removeTagFromAgent(2L, "visible", user, request);
        forbidden(() -> controller.addTagToAgent(2L, "hidden", user, request));
        forbidden(() -> controller.removeTagFromAgent(2L, "hidden", user, request));
        forbidden(() -> controller.update(2L, new TagRequest(), user, request));
        forbidden(() -> controller.delete(2L, user, request));
        verify(tags).addTagToAgent(2L, "visible");
        verify(tags).removeTagFromAgent(2L, "visible");
        verify(tags, never()).update(anyLong(), any());
        verify(tags, never()).delete(anyLong());
    }

    @Test
    void authorizedGlobalTagChangesUseSharedResourceCheckAndSynchronousAudit() {
        controller.update(2L,new TagRequest(),user,request);
        controller.delete(2L,user,request);
        verify(management,times(2)).requireManage(1L,2L);
        verify(tags).update(eq(2L),any());verify(tags).delete(2L);
        verify(audit).logSync(eq(1L),eq("user-1"),eq("UPDATE_TAG"),eq("tag"),eq("2"),any(),any(),eq("success"));
        verify(audit).logSync(eq(1L),eq("user-1"),eq("DELETE_TAG"),eq("tag"),eq("2"),any(),any(),eq("success"));
    }
}
