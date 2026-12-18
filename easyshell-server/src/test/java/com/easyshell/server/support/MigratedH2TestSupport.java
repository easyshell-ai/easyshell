package com.easyshell.server.support;

import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** Isolated application fixtures only. Upgrade tests must start with an empty database. */
@DirtiesContext
public abstract class MigratedH2TestSupport {
    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        String url = TemplateH2Database.newUrl();
        registry.add("spring.datasource.url", () -> url);
    }
}
