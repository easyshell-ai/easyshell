package com.easyshell.server.config;

import org.apache.catalina.connector.Connector;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Opt-in SSH-tunnel listener, never the ordinary nginx/API bridge. */
@Configuration(proxyBeanMethods = false)
public class AgentIdentityTransportConfig {
    public static final String ENABLED = "${easyshell.agent.identity.enrollment-loopback-enabled:false}";
    public static final String PORT = "${easyshell.agent.identity.enrollment-loopback-port:18081}";

    @Bean
    public WebServerFactoryCustomizer<TomcatServletWebServerFactory> agentIdentityConnector(
            @Value(ENABLED) boolean enabled, @Value(PORT) int identityPort) {
        return factory -> {
            if (!enabled) return;
            if (identityPort < 1024 || identityPort > 65535 || identityPort == factory.getPort())
                throw new IllegalArgumentException("Identity connector requires a distinct unprivileged port");
            Connector connector = new Connector(TomcatServletWebServerFactory.DEFAULT_PROTOCOL);
            connector.setPort(identityPort);
            connector.setProperty("address", "127.0.0.1");
            connector.setProperty("maxPostSize", "8192");
            connector.setProperty("maxConnections", "32");
            connector.setProperty("acceptCount", "16");
            connector.setProperty("connectionTimeout", "10000");
            connector.setProperty("maxThreads", "8");
            factory.addAdditionalTomcatConnectors(connector);
        };
    }
}
