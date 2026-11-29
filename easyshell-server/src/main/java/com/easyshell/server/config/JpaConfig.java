package com.easyshell.server.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.data.jpa.repository.config.EnableJpaAuditing;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;

@Configuration
@org.springframework.context.annotation.Profile("!workspace-final")
@EnableJpaAuditing
@EnableJpaRepositories(basePackages = {
        "com.easyshell.server.repository",
        "com.easyshell.server.ai.repository",
        "com.easyshell.server.ai.attachment.repository",
        "com.easyshell.server.ai.agent",
        "com.easyshell.server.ai.resource",
        "com.easyshell.server.hostsecurity.repository",
        "com.easyshell.server.monitor.repository"
})
public class JpaConfig {
}
