package com.easyshell.server.service;

import com.easyshell.server.model.entity.Job;
import com.easyshell.server.repository.JobRepository;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

/** Proves the authoritative job row receives the same payload as the send attempt. */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:job_result_payload_jpa;MODE=MySQL;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE",
        "spring.flyway.enabled=false",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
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
        entityManager.clear();

        assertThat(jobs.findById("job-current").orElseThrow().getResultPayload())
                .isEqualTo("{\"schemaVersion\":1}");
        assertThat(jobs.findById("job-legacy").orElseThrow().getResultPayload()).isNull();
        assertThat(jobs.findById("job-current").orElseThrow().getOutput()).isEqualTo("output");
    }
}
