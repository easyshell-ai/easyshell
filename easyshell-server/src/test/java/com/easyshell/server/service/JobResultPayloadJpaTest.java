package com.easyshell.server.service;

import com.easyshell.server.model.entity.Job;
import com.easyshell.server.repository.JobRepository;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

/** Checks the job repository's atomic update independently of send-attempt persistence. */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:testdb;MODE=MySQL",
        "spring.flyway.enabled=false",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
@DirtiesContext
class JobResultPayloadJpaTest {

    @Autowired
    private JobRepository jobs;
    @Autowired
    private EntityManager entityManager;

    @Test
    void resolveSentJobWritesPayloadAndLeavesOlderRowsNull() throws Exception {
        Job legacy = new Job();
        legacy.setId("job-legacy");
        legacy.setTaskId("task-1");
        legacy.setAgentId("host");
        legacy.setStatus(1);
        jobs.saveAndFlush(legacy);

        Job current = new Job();
        current.setId("job-current");
        current.setTaskId("task-1");
        current.setAgentId("host");
        current.setStatus(1);
        jobs.saveAndFlush(current);
        entityManager.clear();

        assertThat(jobs.resolveSentJobAtomically("job-current", 2, 0, "output", "{\"schemaVersion\":1}",
                LocalDateTime.now())).isEqualTo(1);
        assertThat(jobs.resolveSentJobAtomically("job-current", 3, 1, "late", "{\"schemaVersion\":2}",
                LocalDateTime.now())).isZero();
        entityManager.clear();

        var saved = jobs.findById("job-current").orElseThrow();
        assertThat(saved.getResultPayload()).isEqualTo("{\"schemaVersion\":1}");
        assertThat(saved.getStatus()).isEqualTo(2);
        assertThat(saved.getOutput()).isEqualTo("output");
        assertThat(jobs.findById("job-legacy").orElseThrow().getResultPayload()).isNull();
    }
}
