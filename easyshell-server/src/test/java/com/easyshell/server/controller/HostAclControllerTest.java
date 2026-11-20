package com.easyshell.server.controller;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.security.ActiveUser;
import org.junit.jupiter.api.Test;
import org.springframework.web.bind.annotation.RequestMapping;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class HostAclControllerTest {
    @Test void activeAccountsReceiveGoneInsteadOfGrantingResources() {
        var controller = new HostAclController();
        for (long actor : List.of(1L, 2L)) {
            assertEquals(410, assertThrows(BusinessException.class,
                    () -> controller.removed(new ActiveUser(actor, "account"))).getCode());
        }
    }

    @Test void tombstoneCoversEveryLegacySubroute() throws Exception {
        var mapping = HostAclController.class.getMethod("removed", ActiveUser.class)
                .getAnnotation(RequestMapping.class);
        assertArrayEquals(new String[]{"", "/**"}, mapping.value());
    }
}
