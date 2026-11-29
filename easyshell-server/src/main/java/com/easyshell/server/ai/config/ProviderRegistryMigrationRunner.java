package com.easyshell.server.ai.config;

import com.easyshell.server.ai.service.ProviderConnectionService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** Copies configured legacy provider slots into stable connections exactly once. */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "easyshell.ai.provider-registry.auto-migrate",
        havingValue = "true", matchIfMissing = true)
public class ProviderRegistryMigrationRunner implements ApplicationRunner {
    private final ProviderConnectionService connections;

    @Override
    public void run(ApplicationArguments args) {
        if (connections.migrated()) return;
        try {
            var imported = connections.migrateLegacyOnce(null);
            log.info("Provider registry migration completed: {} legacy connection(s) imported", imported.size());
        } catch (RuntimeException failure) {
            log.error("Provider registry migration failed; refusing to start with ambiguous provider state", failure);
            throw failure;
        }
    }
}
