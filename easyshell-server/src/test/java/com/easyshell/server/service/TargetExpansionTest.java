package com.easyshell.server.service;

import com.easyshell.server.ai.model.entity.AiScheduledTask;
import com.easyshell.server.ai.service.ScheduledTargetResolver;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.AgentTagRepository;
import com.easyshell.server.repository.ClusterAgentRepository;
import com.easyshell.server.repository.ClusterRepository;
import com.easyshell.server.repository.TagRepository;
import com.easyshell.server.service.impl.ClusterServiceImpl;
import com.easyshell.server.service.impl.TagServiceImpl;
import com.easyshell.server.support.MigratedH2TestSupport;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

@DataJpaTest(showSql = false, properties = "spring.jpa.properties.hibernate.generate_statistics=true")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
class TargetExpansionTest extends MigratedH2TestSupport {
    @Autowired JdbcTemplate db;
    @Autowired ClusterAgentRepository clusterLinks;
    @Autowired AgentTagRepository tagLinks;
    @Autowired EntityManagerFactory factory;
    private ClusterService clusters;
    private TagService tags;
    private ScheduledTargetResolver schedules;

    @BeforeEach void setup() {
        clusters = new ClusterServiceImpl(mock(ClusterRepository.class), clusterLinks,
                mock(AgentRepository.class), mock(ClusterMembershipService.class));
        tags = new TagServiceImpl(mock(TagRepository.class), tagLinks, mock(HostTagMemberships.class));
        schedules = new ScheduledTargetResolver(clusterLinks, tagLinks);
    }

    @Test void firstParentWinsAndOnlySchedulesFilterMissingOfflineAndUnstableMembers() {
        db.update("""
                INSERT INTO agent(id,hostname,ip,status) VALUES
                ('a','a','192.0.2.1',1),('b','b','192.0.2.2',1),('z','z','192.0.2.3',1),
                ('offline','offline','192.0.2.4',0),('unstable','unstable','192.0.2.5',2)
                """);
        db.update("""
                INSERT INTO cluster_agent(cluster_id,agent_id) VALUES
                (2,'a'),(2,'b'),(7,'z'),(7,'unstable'),(7,'offline'),(7,'missing'),(7,'b')
                """);
        db.update("""
                INSERT INTO agent_tag(tag_id,agent_id) VALUES
                (2,'b'),(2,'z'),(7,'z'),(7,'unstable'),(7,'offline'),(7,'missing'),(7,'a')
                """);
        var parents = Arrays.asList(7L, null, 99L, 2L, 7L);
        assertThat(clusters.getAgentIdsByClusterIds(parents)).containsExactly("b", "missing", "offline", "unstable", "z", "a");
        assertThat(tags.getAgentIdsByTagIds(parents)).containsExactly("a", "missing", "offline", "unstable", "z", "b");
        String csv = "bad, 007 , ,99,9223372036854775808,+2,7,";
        assertThat(resolve("cluster", csv)).containsExactly("b", "z", "a");
        assertThat(resolve("tag", csv)).containsExactly("a", "z", "b");

        db.update("UPDATE agent SET status=0 WHERE id='z'");
        db.update("DELETE FROM cluster_agent WHERE cluster_id=2 AND agent_id='a'");
        db.update("DELETE FROM agent_tag WHERE tag_id=2 AND agent_id='b'");
        assertThat(clusters.getAgentIdsByClusterIds(parents)).containsExactly("b", "missing", "offline", "unstable", "z");
        assertThat(tags.getAgentIdsByTagIds(parents)).containsExactly("a", "missing", "offline", "unstable", "z");
        assertThat(resolve("cluster", csv)).containsExactly("b");
        assertThat(resolve("tag", csv)).containsExactly("a");
    }

    @Test void explicitAgentIdsRemainOpaqueAndRepeatedWhileEmptyParentsSkipDatabaseReads() {
        assertThat(reads(0, () -> resolve("agent", " missing, ,offline, missing,001,offline,")))
                .containsExactly("missing", "offline", "missing", "001", "offline");
        for (String type : List.of("tag", "cluster", "unknown")) {
            assertThat(reads(0, () -> resolve(type, " , invalid,1.5, 9223372036854775808,"))).isEmpty();
        }
        assertThat(reads(0, () -> clusters.getAgentIdsByClusterIds(List.of()))).isEmpty();
        assertThat(reads(0, () -> tags.getAgentIdsByTagIds(List.of()))).isEmpty();
    }

    @Test void oneQueryPerFiveHundredDistinctParentsEvenWithSharedMembersAcrossBatches() {
        db.update("""
                INSERT INTO agent(id,hostname,ip,status)
                SELECT CONCAT('h-',x),'test','192.0.2.1',1 FROM SYSTEM_RANGE(1,1000)
                """);
        db.update("INSERT INTO cluster_agent(cluster_id,agent_id) SELECT x,CONCAT('h-',x) FROM SYSTEM_RANGE(1,1000)");
        db.update("INSERT INTO cluster_agent(cluster_id,agent_id) SELECT x,'h-1000' FROM SYSTEM_RANGE(1,999)");
        db.update("INSERT INTO agent_tag(tag_id,agent_id) SELECT cluster_id,agent_id FROM cluster_agent");
        for (int size : List.of(1, 100, 500, 501, 1000)) {
            var ids = new ArrayList<>(LongStream.range(0, size).map(i -> 1000 - i).boxed().toList());
            var expected = ids.stream().map(id -> "h-" + id).toList();
            ids.add(1000L);
            String csv = ids.stream().map(String::valueOf).collect(Collectors.joining(","));
            int budget = size <= 500 ? 1 : 2;
            assertThat(reads(budget, () -> clusters.getAgentIdsByClusterIds(ids))).isEqualTo(expected);
            assertThat(reads(budget, () -> tags.getAgentIdsByTagIds(ids))).isEqualTo(expected);
            assertThat(reads(budget, () -> resolve("cluster", csv))).isEqualTo(expected);
            assertThat(reads(budget, () -> resolve("tag", csv))).isEqualTo(expected);
        }
    }

    private List<String> resolve(String type, String ids) {
        var task = new AiScheduledTask();
        task.setTargetType(type);
        task.setTargetIds(ids);
        return schedules.resolve(task);
    }

    private List<String> reads(int expected, Supplier<List<String>> query) {
        var statistics = factory.unwrap(SessionFactory.class).getStatistics();
        statistics.clear();
        var result = query.get();
        assertThat(statistics.getPrepareStatementCount()).isEqualTo(expected);
        assertThat(statistics.getEntityLoadCount()).isZero();
        return result;
    }
}
