package com.easyshell.server.service.impl;

import com.easyshell.server.controller.HostProvisionController;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.prepost.PreAuthorize;
import static org.assertj.core.api.Assertions.assertThat;

class HostProvisionServiceImplTest {
    @Test void metadataEndpointsRequireUserIdentity() throws Exception {
        for(String method:new String[]{"list","getById","unifiedList"}){
            var endpoint=method.equals("getById")?HostProvisionController.class.getMethod(method,Long.class)
                    :method.equals("unifiedList")?HostProvisionController.class.getMethod(method,org.springframework.security.core.Authentication.class)
                    :HostProvisionController.class.getMethod(method);
            assertThat(endpoint.getAnnotation(PreAuthorize.class).value()).isEqualTo("hasRole('USER')");
        }
    }
}
