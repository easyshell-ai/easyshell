package com.easyshell.server.service;

import com.easyshell.server.repository.SystemConfigRepository;
import com.easyshell.server.service.provision.HostProvisionSettings;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class HostProvisionSettingsUrlTest {

    @Test
    void unconfiguredAdvertisedUrlIsNeverReplacedWithLoopback() {
        SystemConfigRepository configs = mock(SystemConfigRepository.class);
        when(configs.findByConfigKey("server.external-url")).thenReturn(Optional.empty());
        HostProvisionSettings settings = new HostProvisionSettings(configs);
        ReflectionTestUtils.setField(settings, "serverUrl", "");

        assertEquals("", settings.artifactsSnapshot().url);
    }

    @Test
    void explicitEnvironmentUrlSurvivesTrimming() {
        SystemConfigRepository configs = mock(SystemConfigRepository.class);
        when(configs.findByConfigKey("server.external-url")).thenReturn(Optional.empty());
        HostProvisionSettings settings = new HostProvisionSettings(configs);
        ReflectionTestUtils.setField(settings, "serverUrl", " https://agents.example.test/ ");

        assertEquals("https://agents.example.test", settings.artifactsSnapshot().url);
    }
}
