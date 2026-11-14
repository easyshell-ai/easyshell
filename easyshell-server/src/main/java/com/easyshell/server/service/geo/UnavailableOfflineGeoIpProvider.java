package com.easyshell.server.service.geo;

import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** No database is bundled, opened, or downloaded by the default provider. */
public final class UnavailableOfflineGeoIpProvider implements OfflineGeoIpProvider {
    @Override public boolean available() { return false; }
    @Override public Lookup lookup(String publicIpLiteral) {
        throw new IllegalStateException("No offline GeoIP database configured");
    }

    @Configuration(proxyBeanMethods = false)
    public static class DefaultConfiguration {
        @Bean
        @ConditionalOnMissingBean(OfflineGeoIpProvider.class)
        OfflineGeoIpProvider offlineGeoIpProvider() {
            return new UnavailableOfflineGeoIpProvider();
        }
    }
}
