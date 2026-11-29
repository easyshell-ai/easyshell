package com.easyshell.server.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.repository.SystemConfigRepository;
import com.easyshell.server.service.provision.HostProvisionSettings;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

class HostProvisionSettingsTofuTest {

    @Test
    void unsetGlobalKnownHostsEnablesPerHostTofu() throws Exception {
        var settings = new HostProvisionSettings(mock(SystemConfigRepository.class));
        ReflectionTestUtils.setField(settings, "knownHosts", "");
        ReflectionTestUtils.setField(settings, "serverUrl", "https://agents.example.test");
        ReflectionTestUtils.setField(settings, "secret", "bootstrap-token");

        var snapshot = settings.freeze();
        assertThat(snapshot.trustBytes()).isEmpty();
        HostProvisionSettings.validate(snapshot, true, false);
    }

    @Test
    void configuredButInvalidGlobalKnownHostsStillFailsClosed() {
        var settings = new HostProvisionSettings(mock(SystemConfigRepository.class));
        ReflectionTestUtils.setField(settings, "knownHosts", "/definitely/missing/known_hosts");

        assertThatThrownBy(settings::freeze)
                .isInstanceOf(BusinessException.class)
                .extracting(error -> ((BusinessException) error).getCode())
                .isEqualTo(503);
    }
}
