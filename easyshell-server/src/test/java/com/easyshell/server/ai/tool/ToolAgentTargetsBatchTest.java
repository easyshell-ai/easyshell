package com.easyshell.server.ai.tool;

import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.support.MigratedH2TestSupport;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest(showSql = false, properties = "spring.jpa.properties.hibernate.generate_statistics=true")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
class ToolAgentTargetsBatchTest extends MigratedH2TestSupport {
    @Autowired JdbcTemplate db;
    @Autowired EntityManagerFactory factory;
    @Autowired AgentRepository agents;

    @Test
    void readsOnlyScalarIdsOncePerFiveHundredDistinctTargets() {
        db.update("""
                INSERT INTO agent(id,hostname,ip,status)
                SELECT CONCAT('node-',x),'fixture','127.0.0.1',0 FROM SYSTEM_RANGE(1,1001)
                """);
        db.update("""
                INSERT INTO host_identity(agent_id,generation,active)
                SELECT CONCAT('node-',x),1,1 FROM SYSTEM_RANGE(1,1001)
                """);
        var stats = factory.unwrap(SessionFactory.class).getStatistics();
        for (int count : List.of(0, 1, 500, 501, 1000, 1001)) {
            var input = new ArrayList<String>();
            for (int i = 1; i <= count; i++) input.add("node-" + i);
            if (count > 0) input.add(" node-1 ");
            stats.clear();
            var targets = ToolAgentTargets.check(input, agents);
            assertThat(targets.invalidIds()).isEmpty();
            assertThat(targets.ids()).containsExactlyElementsOf(input.stream().map(String::trim).toList());
            assertThat(stats.getPrepareStatementCount()).isEqualTo((count + 499) / 500);
            assertThat(stats.getEntityLoadCount()).isZero();
        }
    }

    @Test
    void requiresBothAgentAndActivePositiveGenerationRegardlessOfOnlineStatus() {
        db.update("""
                INSERT INTO agent(id,hostname,ip,status) VALUES
                    ('offline','fixture','127.0.0.1',0),('inactive','fixture','127.0.0.1',1),
                    ('zero','fixture','127.0.0.1',1),('unbound','fixture','127.0.0.1',1)
                """);
        db.update("""
                INSERT INTO host_identity(agent_id,generation,active) VALUES
                    ('offline',2,1),('inactive',3,0),('zero',0,1),('orphan',1,1)
                """);
        var input = List.of("offline", " inactive ", "zero", "unbound", "orphan", "missing", "inactive");
        assertThat(ToolAgentTargets.check(input, agents).invalidIds())
                .containsExactly(" inactive ", "zero", "unbound", "orphan", "missing", "inactive");
        db.update("UPDATE host_identity SET active=0 WHERE agent_id='offline'");
        assertThat(ToolAgentTargets.check(List.of("offline"), agents).invalidIds()).containsExactly("offline");
    }
}
