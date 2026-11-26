package com.easyshell.server.config.schema;

import org.springframework.context.annotation.*;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.data.jpa.repository.config.EnableJpaAuditing;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;

/** Explicit core scan; resource/dispatch packages remain available. */
@Configuration(proxyBeanMethods=false)
@Profile("workspace-final")
@EnableJpaAuditing
@EntityScan(basePackages={"com.easyshell.server.model.entity","com.easyshell.server.ai.model.entity",
        "com.easyshell.server.ai.agent","com.easyshell.server.ai.resource","com.easyshell.server.ai.attachment",
        "com.easyshell.server.hostsecurity.entity","com.easyshell.server.monitor.model"})
@EnableJpaRepositories(basePackages={"com.easyshell.server.repository","com.easyshell.server.ai.repository",
        "com.easyshell.server.ai.attachment.repository","com.easyshell.server.ai.agent","com.easyshell.server.ai.resource",
        "com.easyshell.server.hostsecurity.repository","com.easyshell.server.monitor.repository"})
public class FinalPersistenceConfiguration {
}
