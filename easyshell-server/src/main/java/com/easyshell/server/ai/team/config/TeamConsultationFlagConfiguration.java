package com.easyshell.server.ai.team.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.core.env.Environment;

/** Validates flags even when the model runtime configuration is excluded. Never touches storage. */
@Configuration(proxyBeanMethods = false)
public class TeamConsultationFlagConfiguration {
    @Bean static BeanFactoryPostProcessor teamConsultationFlagGuard(Environment environment) {
        return factory -> {
            try {
                if (environment.getProperty("easyshell.ai.team.consultation.enabled", Boolean.class, false)
                        && (!environment.getProperty("easyshell.ai.team.enabled", Boolean.class, false)
                        || !environment.getProperty("easyshell.ai.team.execution.enabled", Boolean.class, false))) {
                    throw new IllegalArgumentException();
                }
                if (environment.getProperty("easyshell.ai.team.bound-read.enabled", Boolean.class, false)
                        && (!environment.getProperty("easyshell.ai.team.consultation.enabled", Boolean.class, false)
                        || !environment.getProperty("easyshell.ai.team.enabled", Boolean.class, false)
                        || !environment.getProperty("easyshell.ai.team.execution.enabled", Boolean.class, false))) {
                    throw new IllegalArgumentException();
                }
            } catch (RuntimeException invalid) {
                throw new IllegalStateException("TEAM_CONSULTATION_FLAGS_INVALID");
            }
        };
    }
}
