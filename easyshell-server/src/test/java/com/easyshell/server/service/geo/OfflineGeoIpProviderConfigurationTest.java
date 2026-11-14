package com.easyshell.server.service.geo;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

class OfflineGeoIpProviderConfigurationTest {
    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withUserConfiguration(UnavailableOfflineGeoIpProvider.DefaultConfiguration.class);

    @Test
    void registersExplicitUnavailableDefaultWithoutDatabase() {
        context.run(application -> {
            assertNull(application.getStartupFailure());
            assertEquals(1, application.getBeansOfType(OfflineGeoIpProvider.class).size());
            assertInstanceOf(UnavailableOfflineGeoIpProvider.class, application.getBean(OfflineGeoIpProvider.class));
            assertFalse(application.getBean(OfflineGeoIpProvider.class).available());
        });
    }

    @Test
    void deploymentCanSupplyAnOfflineAdapterWithoutTwoProviders() {
        OfflineGeoIpProvider adapter = mock(OfflineGeoIpProvider.class);
        context.withBean("deploymentGeoIpProvider", OfflineGeoIpProvider.class, () -> adapter)
                .run(application -> {
                    assertNull(application.getStartupFailure());
                    assertEquals(1, application.getBeansOfType(OfflineGeoIpProvider.class).size());
                    assertSame(adapter, application.getBean(OfflineGeoIpProvider.class));
                });
    }
}
