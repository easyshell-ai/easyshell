package com.easyshell.server.ai.service;

import com.easyshell.server.service.DispatchConfirmationHmac;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.jpa.repository.config.EnableJpaAuditing;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;

import java.util.Base64;

/** Explicit JPA slice without application timers or a second auto-discovered boot application. */
@TestComponent
@Configuration(proxyBeanMethods = false)
@EnableAutoConfiguration
@EnableJpaAuditing
@EntityScan("com.easyshell.server")
@EnableJpaRepositories({"com.easyshell.server.repository", "com.easyshell.server.ai.repository"})
class ScheduledExecutionTestConfig {
    @Bean ObjectMapper mapper() { return new ObjectMapper(); }
    @Bean DispatchConfirmationHmac signatures() {
        return new DispatchConfirmationHmac(Base64.getEncoder().encodeToString(new byte[32]));
    }
}
