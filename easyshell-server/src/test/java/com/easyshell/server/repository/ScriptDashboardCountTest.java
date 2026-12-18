package com.easyshell.server.repository;

import com.easyshell.server.model.entity.Script;
import com.easyshell.server.model.dto.ScriptRequest;
import com.easyshell.server.service.impl.ScriptServiceImpl;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

@org.springframework.test.context.junit.jupiter.SpringJUnitConfig(ScriptDashboardCountTest.Config.class)
@org.springframework.transaction.annotation.Transactional
@TestPropertySource(properties={"spring.flyway.enabled=false","spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.datasource.url=jdbc:h2:mem:testdb;MODE=MySQL",
        "spring.datasource.driver-class-name=org.h2.Driver","spring.datasource.username=sa","spring.datasource.password=",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.H2Dialect"})
@DirtiesContext
class ScriptDashboardCountTest {
    @org.springframework.context.annotation.Configuration
    @org.springframework.boot.autoconfigure.ImportAutoConfiguration({
            org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration.class,
            org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration.class,
            org.springframework.boot.transaction.autoconfigure.TransactionAutoConfiguration.class})
    @org.springframework.boot.persistence.autoconfigure.EntityScan(basePackageClasses=Script.class)
    @org.springframework.data.jpa.repository.config.EnableJpaRepositories(basePackageClasses=ScriptRepository.class)
    @org.springframework.data.jpa.repository.config.EnableJpaAuditing
    @Import(ScriptServiceImpl.class)
    static class Config { }
    @Autowired ScriptRepository scripts;
    @Autowired ScriptServiceImpl scriptService;
    @Autowired EntityManager entityManager;

    @Test
    void countsPublicOwnedAndAdministratorReadableScriptsWithoutOtherPrivateScripts() {
        save("public",2L,true);save("owned",1L,false);save("hidden",2L,false);
        assertEquals(2,scripts.countReadable(1L,false));
        assertEquals(2,scripts.countReadable(2L,false));
        assertEquals(1,scripts.countReadable(3L,false));
        assertEquals(3,scripts.countReadable(3L,true));
    }

    @Test
    void retainedLegacyTemplatesRemainReadableButAreNotLibraryEntries() {
        var legacy = new Script();
        legacy.setName("Legacy");
        legacy.setContent("true");
        legacy.setIsTemplate(true);
        scripts.saveAndFlush(legacy);
        save("Imported", 1L, true);
        save("Custom", 1L, false);
        entityManager.clear();

        assertEquals(List.of("Custom", "Imported"), scriptService.findLibrarySummaries().stream()
                .map(summary -> summary.name()).toList());
        assertEquals(2, scripts.countByIsTemplateFalse());
        assertEquals(2, scripts.countReadable(1L, true));
        assertEquals("true", scriptService.findById(legacy.getId()).orElseThrow().getContent());
    }

    @Test
    void retainsOperatingSystemLabelsWhenLegacyClientsEditAndAllowsExplicitClearing() {
        var create = new ScriptRequest();
        create.setName("Disk space");
        create.setContent("df -h");
        create.setSupportedOS(List.of("Ubuntu", "debian", "ubuntu"));
        long id = scriptService.create(create, 1L).getId();
        entityManager.flush();
        entityManager.clear();

        var edit = new ScriptRequest();
        edit.setName("Updated disk space");
        edit.setContent("df -h /");
        scriptService.update(id, edit);
        entityManager.flush();
        entityManager.clear();
        var listed = scripts.findUserSummaries().get(0);
        assertEquals(edit.getName(), listed.name());
        assertEquals(List.of("ubuntu", "debian"), listed.supportedOS());

        edit.setSupportedOS(List.of());
        scriptService.update(id, edit);
        entityManager.flush();
        entityManager.clear();
        assertEquals(List.of(), scripts.findById(id).orElseThrow().getSupportedOS());
    }

    private void save(String name,long owner,boolean publicScript) {
        Script script=new Script();script.setName(name);script.setContent("true");
        script.setCreatedBy(owner);script.setIsPublic(publicScript);scripts.saveAndFlush(script);
    }
}
