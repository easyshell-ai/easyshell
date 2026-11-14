package com.easyshell.server.ai.team.credential;

import com.easyshell.server.ai.team.model.CredentialReference;
import com.easyshell.server.ai.team.model.CredentialResolver;
import com.easyshell.server.model.entity.SystemConfig;
import com.easyshell.server.repository.SystemConfigRepository;
import com.easyshell.server.util.CryptoUtils;
import jakarta.persistence.EntityManagerFactory;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.jpa.repository.support.JpaRepositoryFactory;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;
import org.springframework.orm.jpa.SharedEntityManagerCreator;
import org.springframework.orm.jpa.persistenceunit.PersistenceManagedTypes;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Isolated H2/JPA evidence for the actual transaction proxy and native joined projection. */
class AiTeamCredentialTransactionTest {
    @Test void mandatoryTransactionRollbackRotationAndClearPreserveExactBinding() {
        try (var context = new AnnotationConfigApplicationContext(Config.class)) {
            var writer = context.getBean(AiTeamCredentialWriter.class);
            // Transaction advice uses a JDK proxy for the resolver's public interface.
            var resolver = context.getBean(CredentialResolver.class);
            var metadata = context.getBean(AiTeamCredentialRepository.class);
            var configs = context.getBean(SystemConfigRepository.class);
            var tx = new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
            tx.executeWithoutResult(status -> metadata.save(AiTeamCredentialWriterTest.metadata()));
            assertThrows(IllegalTransactionStateException.class, () -> writer.writeOpenAiKey("synthetic-one"));

            tx.executeWithoutResult(status -> writer.writeOpenAiKey("synthetic-one"));
            var first = reference(metadata);
            assertEquals("synthetic-one", resolver.resolveExact(first));
            assertThrows(IllegalStateException.class, () -> tx.executeWithoutResult(status -> {
                writer.writeOpenAiKey("synthetic-two");
                throw new IllegalStateException("synthetic-audit-write-failure");
            }));
            assertEquals(first, reference(metadata));
            assertEquals("synthetic-one", resolver.resolveExact(first));
            assertEquals("sealed-one", configs.findByConfigKey(AiTeamCredentialWriter.OPENAI_KEY).orElseThrow().getConfigValue());

            tx.executeWithoutResult(status -> writer.writeOpenAiKey("synthetic-two"));
            var second = reference(metadata);
            assertEquals(first.opaqueReference(), second.opaqueReference());
            assertNotEquals(first.version(), second.version());
            assertThrows(IllegalStateException.class, () -> resolver.resolveExact(first));
            assertEquals("synthetic-two", resolver.resolveExact(second));
            tx.executeWithoutResult(status -> writer.writeOpenAiKey(""));
            assertNull(metadata.findById(AiTeamCredentialWriter.OPENAI_KEY).orElseThrow().getCredentialVersion());
            assertThrows(IllegalStateException.class, () -> resolver.resolveExact(second));
        }
    }

    private static CredentialReference reference(AiTeamCredentialRepository metadata) {
        var row = metadata.findById(AiTeamCredentialWriter.OPENAI_KEY).orElseThrow();
        return new CredentialReference(row.getCredentialRef(), row.getCredentialVersion());
    }

    @Configuration(proxyBeanMethods = false)
    @EnableTransactionManagement
    static class Config {
        @Bean LocalContainerEntityManagerFactoryBean entityManagerFactory() {
            var factory = new LocalContainerEntityManagerFactoryBean();
            factory.setDataSource(new DriverManagerDataSource("jdbc:h2:mem:credential_" + UUID.randomUUID()
                    + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""));
            factory.setJpaVendorAdapter(new HibernateJpaVendorAdapter());
            factory.setManagedTypes(PersistenceManagedTypes.of(AiTeamCredentialMetadata.class.getName(), SystemConfig.class.getName()));
            factory.setJpaPropertyMap(Map.of("hibernate.hbm2ddl.auto", "create-drop", "hibernate.show_sql", "false"));
            return factory;
        }
        @Bean PlatformTransactionManager transactionManager(EntityManagerFactory factory) {
            return new JpaTransactionManager(factory);
        }
        @Bean AiTeamCredentialRepository credentials(EntityManagerFactory factory) {
            return new JpaRepositoryFactory(SharedEntityManagerCreator.createSharedEntityManager(factory))
                    .getRepository(AiTeamCredentialRepository.class);
        }
        @Bean SystemConfigRepository configs(EntityManagerFactory factory) {
            return new JpaRepositoryFactory(SharedEntityManagerCreator.createSharedEntityManager(factory))
                    .getRepository(SystemConfigRepository.class);
        }
        @Bean CryptoUtils crypto() {
            var crypto = mock(CryptoUtils.class);
            when(crypto.encrypt("synthetic-one")).thenReturn("sealed-one");
            when(crypto.encrypt("synthetic-two")).thenReturn("sealed-two");
            when(crypto.decrypt("sealed-one")).thenReturn("synthetic-one");
            when(crypto.decrypt("sealed-two")).thenReturn("synthetic-two");
            return crypto;
        }
        @Bean AiTeamCredentialWriter writer(AiTeamCredentialRepository credentials, SystemConfigRepository configs, CryptoUtils crypto) {
            return new AiTeamCredentialWriter(credentials, configs, crypto);
        }
        @Bean AiTeamCredentialResolver resolver(AiTeamCredentialRepository credentials, CryptoUtils crypto) {
            return new AiTeamCredentialResolver(credentials, crypto);
        }
    }
}
