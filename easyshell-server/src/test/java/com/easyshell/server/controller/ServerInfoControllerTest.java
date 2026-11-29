package com.easyshell.server.controller;

import com.easyshell.server.model.entity.SystemConfig;
import com.easyshell.server.model.vo.ServerInfoVO;
import com.easyshell.server.repository.SystemConfigRepository;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ServerInfoControllerTest {

    @Test
    void configuredUrlWinsAndHttpsIsSecure() {
        var repository = mock(SystemConfigRepository.class);
        var config = new SystemConfig();
        config.setConfigValue("https://easyshell.example.com/");
        when(repository.findByConfigKey("server.external-url")).thenReturn(Optional.of(config));
        var controller = new ServerInfoController(repository);
        ReflectionTestUtils.setField(controller, "environmentUrl", "http://env.example.com");

        ServerInfoVO info = controller.serverInfo().getData();

        assertEquals("https://easyshell.example.com", info.configuredUrl());
        assertEquals("https://easyshell.example.com", info.effectiveUrl());
        assertEquals("CONFIG", info.source());
        assertTrue(info.effectiveUrlSecure());
    }

    @Test
    void environmentFallbackIsReportedAndPublicHttpIsInsecure() {
        var repository = mock(SystemConfigRepository.class);
        when(repository.findByConfigKey("server.external-url")).thenReturn(Optional.empty());
        var controller = new ServerInfoController(repository);
        ReflectionTestUtils.setField(controller, "environmentUrl", "http://10.0.0.5:18880");

        ServerInfoVO info = controller.serverInfo().getData();

        assertNull(info.configuredUrl());
        assertEquals("http://10.0.0.5:18880", info.effectiveUrl());
        assertEquals("ENV", info.source());
        assertFalse(info.effectiveUrlSecure());
    }

    @Test
    void missingAddressStaysNullAndLoopbackHttpIsSecure() {
        var repository = mock(SystemConfigRepository.class);
        when(repository.findByConfigKey("server.external-url")).thenReturn(Optional.empty());
        var controller = new ServerInfoController(repository);
        ReflectionTestUtils.setField(controller, "environmentUrl", "");

        ServerInfoVO missing = controller.serverInfo().getData();
        assertNull(missing.effectiveUrl());
        assertEquals("NONE", missing.source());
        assertFalse(missing.effectiveUrlSecure());

        ReflectionTestUtils.setField(controller, "environmentUrl", "http://127.0.0.1:18880");
        ServerInfoVO loopback = controller.serverInfo().getData();
        assertEquals("http://127.0.0.1:18880", loopback.effectiveUrl());
        assertTrue(loopback.effectiveUrlSecure());
    }
}
