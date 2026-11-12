package com.easyshell.server.controller;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.security.LiteUserAccess;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.web.bind.annotation.RequestMapping;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class HostAclControllerTest {
    @Test void activeAccountsReceiveGoneInsteadOfGrantingResources() {
        var users=mock(LiteUserAccess.class);
        var controller=new HostAclController(users);
        for (long actor:List.of(1L,2L)) {
            var auth=new UsernamePasswordAuthenticationToken(actor,"account",List.of());
            assertEquals(410,assertThrows(BusinessException.class,()->controller.removed(auth)).getCode());
            verify(users).requireActive(actor);
        }
    }

    @Test void unavailableIdentityIsRejectedBeforeGone() {
        var users=mock(LiteUserAccess.class);
        var controller=new HostAclController(users);
        doThrow(new BusinessException(401,"Authentication required")).when(users).requireActive((Long)null);
        assertEquals(401,assertThrows(BusinessException.class,()->controller.removed(null)).getCode());
        doThrow(new BusinessException(403,"Disabled account")).when(users).requireActive(3L);
        assertEquals(403,assertThrows(BusinessException.class,()->controller.removed(
                new UsernamePasswordAuthenticationToken(3L,"disabled",List.of()))).getCode());
    }

    @Test void tombstoneCoversEveryLegacySubroute() throws Exception {
        var mapping=HostAclController.class.getMethod("removed",org.springframework.security.core.Authentication.class)
                .getAnnotation(RequestMapping.class);
        assertArrayEquals(new String[]{"","/**"},mapping.value());
    }
}
