package com.easyshell.server.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import static org.junit.jupiter.api.Assertions.*;

class AgentIdentityTransportConfigTest {
    @Test void disabledByDefaultAndEnabledConnectorBindsOnlyLoopback() {
        var factory = new TomcatServletWebServerFactory(18080);
        var config = new AgentIdentityTransportConfig();
        config.agentIdentityConnector(false, 18081).customize(factory);
        assertTrue(factory.getAdditionalTomcatConnectors().isEmpty());
        config.agentIdentityConnector(true, 18081).customize(factory);
        var connector = factory.getAdditionalTomcatConnectors().get(0);
        assertEquals(18081, connector.getPort());
        assertEquals("127.0.0.1", ((java.net.InetAddress) connector.getProperty("address")).getHostAddress());
    }
    @Test void ordinaryPortAndInvalidPortsCannotBecomePrivateIdentityConnector() {
        var factory = new TomcatServletWebServerFactory(18080);
        var config = new AgentIdentityTransportConfig();
        for (int port : new int[]{0, 80, 18080, 65536}) {
            assertThrows(IllegalArgumentException.class,
                    () -> config.agentIdentityConnector(true, port).customize(factory));
        }
    }
}
