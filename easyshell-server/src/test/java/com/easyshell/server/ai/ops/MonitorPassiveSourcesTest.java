package com.easyshell.server.ai.ops;

import com.easyshell.server.ai.ops.MonitorPassiveSources.Input;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.AgentHeartbeatRequest;
import com.easyshell.server.model.dto.AgentRegisterRequest;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.model.entity.BaseEntity;
import com.easyshell.server.model.entity.MetricSnapshot;
import com.easyshell.server.monitor.service.MonitorPassiveSampler;
import com.easyshell.server.monitor.service.MonitorPassiveScope;
import com.easyshell.server.monitor.service.MonitorRunCompleted;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.MetricSnapshotRepository;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.AgentCredentialContext;
import com.easyshell.server.security.AgentCredentialGenerationValidator;
import com.easyshell.server.service.AgentCredentialGate;
import com.easyshell.server.service.AgentRuntimeService;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.ClusterMembershipService;
import com.easyshell.server.service.HostIdentityService;
import com.easyshell.server.service.RegistrationAuthority;
import com.easyshell.server.service.SystemConfigService;
import com.easyshell.server.service.impl.AgentServiceImpl;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManagerFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.FilterType;
import org.springframework.context.annotation.Import;
import org.springframework.context.event.EventListener;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;
import org.springframework.orm.jpa.persistenceunit.PersistenceManagedTypes;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Real identity lock, JPA heartbeat, source mutex, history and evaluation, without scheduler timing. */
@SpringJUnitConfig
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class MonitorPassiveSourcesTest {
    @Configuration
    @EnableTransactionManagement
    @EnableJpaRepositories(basePackageClasses = AgentRepository.class,
            excludeFilters = @ComponentScan.Filter(type = FilterType.REGEX,
                    pattern = "^(?!.*[.](AgentRepository|MetricSnapshotRepository)$).*$"))
    @Import({AiOpsStore.class, MonitorTriggerEngine.class, MonitorPassiveSources.class,
            MonitorPassiveController.class, ClusterMembershipService.class, AbortCompletion.class})
    @ComponentScan(basePackageClasses = MonitorPassiveSampler.class, useDefaultFilters = false,
            includeFilters = @ComponentScan.Filter(type = FilterType.REGEX,
                    pattern = ".*[.](MonitorProbeHistory|MonitorPassiveSampler)"))
    static class Config {
        @Bean DataSource dataSource() { return new DriverManagerDataSource(TemplateH2Database.newUrl(), "sa", ""); }
        @Bean JdbcTemplate jdbc(DataSource data) { return new JdbcTemplate(data); }
        @Bean ObjectMapper mapper() { return new ObjectMapper().findAndRegisterModules(); }
        @Bean LocalContainerEntityManagerFactoryBean entityManagerFactory(DataSource data) {
            var factory = new LocalContainerEntityManagerFactoryBean();
            factory.setDataSource(data);
            factory.setManagedTypes(PersistenceManagedTypes.of(Agent.class.getName(), BaseEntity.class.getName(),
                    MetricSnapshot.class.getName()));
            factory.setJpaVendorAdapter(new HibernateJpaVendorAdapter());
            factory.setJpaPropertyMap(Map.of("hibernate.connection.handling_mode", "DELAYED_ACQUISITION_AND_HOLD"));
            return factory;
        }
        @Bean JpaTransactionManager transactionManager(EntityManagerFactory factory) {
            return new JpaTransactionManager(factory);
        }
        @Bean TransactionTemplate tx(JpaTransactionManager manager) { return new TransactionTemplate(manager); }
    }

    static class AbortCompletion {
        long probe;
        @EventListener public void abort(MonitorRunCompleted event) {
            if (event.probeId() == probe) throw new IllegalStateException("Abort sample transaction");
        }
    }

    private static final ActiveUser OWNER = new ActiveUser(71L, "operator");
    private static final Input CPU = new Input("agent", "node", "cpu_percent", "HOST", 10, "CPU");
    @Autowired JdbcTemplate jdbc;
    @Autowired AgentRepository agents;
    @Autowired MetricSnapshotRepository snapshots;
    @Autowired TransactionTemplate tx;
    @Autowired ClusterMembershipService membership;
    @Autowired MonitorPassiveSources sources;
    @Autowired MonitorPassiveController api;
    @Autowired MonitorPassiveSampler sampler;
    @Autowired MonitorTriggerEngine engine;
    @Autowired AbortCompletion abort;
    @Autowired ObjectMapper mapper;
    private AgentServiceImpl agent;
    private int sequence;

    @BeforeEach
    void reset() {
        abort.probe = 0;
        for (String table : List.of("monitor_trigger", "monitor_probe_run", "monitor_metric_point",
                "monitor_probe_trend", "monitor_passive_slot", "monitor_probe", "cluster_agent", "cluster",
                "metric_snapshot", "host_identity", "agent", "sys_user")) jdbc.update("DELETE FROM " + table);
        engine.drainHints();
        jdbc.update("""
                INSERT INTO sys_user(id,username,password,role,status)
                VALUES(71,'operator','unused','USER',1),(72,'other','unused','USER',1),(73,'off','unused','USER',0)
                """);
        var identities = new HostIdentityService(jdbc, agents);
        var credentials = mock(AgentCredentialGenerationValidator.class);
        when(credentials.permitsLegacyLocked("node")).thenReturn(true);
        var gate = new AgentCredentialGate(identities, credentials, mock(SystemConfigService.class));
        agent = new AgentServiceImpl(agents, snapshots, identities, credentials, gate, mock(AuditLogService.class),
                new AgentRuntimeService(mapper, jdbc));
        var request = new AgentRegisterRequest();
        request.setAgentId("node");
        request.setHostname("machine");
        request.setIp("192.0.2.4");
        tx.executeWithoutResult(status -> agent.register(request, "192.0.2.4", RegistrationAuthority.legacyToken()));
    }

    @Test
    void concurrentCreationOnlyReusesAnEnabledExactOwnerAndGeneration() throws Exception {
        assertThat(api.targets(OWNER).getData().agents()).containsExactly(new MonitorPassiveSources.Choice("node", "machine"));
        assertThatThrownBy(() -> sources.targets(73)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> sources.create(73, CPU)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> sources.create(71, new Input("agent", "node", "cpu_percent", "ANY", 10, "x")))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> sources.create(71, new Input("agent", "node", "cpu_percent", "HOST", 9, "x")))
                .isInstanceOf(BusinessException.class);
        var pool = Executors.newFixedThreadPool(2);
        long id;
        try {
            var start = new CyclicBarrier(2);
            var calls = IntStream.range(0, 2).mapToObj(i -> pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return api.create(CPU, OWNER).getData();
            })).toList();
            id = calls.get(0).get(10, TimeUnit.SECONDS);
            assertThat(calls.get(1).get(10, TimeUnit.SECONDS)).isEqualTo(id);
        } finally {
            pool.shutdownNow();
        }
        assertThat(count("monitor_probe")).isOne();
        assertThat(sources.find(71, new Input("agent", "node", "cpu_percent", "HOST", 10, "new name"))).isEqualTo(id);
        assertThat(sources.find(72, CPU)).isNull();
        assertThat(sources.create(72, CPU)).isNotEqualTo(id);
        assertThat(sources.create(71, new Input("agent", "node", "cpu_percent", "HOST", 60, "CPU"))).isNotEqualTo(id);
        jdbc.update("UPDATE monitor_probe SET enabled=FALSE WHERE id=?", id);
        assertThat(sources.find(71, CPU)).isNull();
        assertThatThrownBy(() -> sources.create(71, CPU)).isInstanceOf(BusinessException.class);
        jdbc.update("UPDATE monitor_probe SET retired_at=CURRENT_TIMESTAMP WHERE id=?", id);
        long replacement = sources.create(71, CPU);
        assertThat(replacement).isNotEqualTo(id);
        jdbc.update("UPDATE host_identity SET generation=2");
        assertThat(sources.find(71, CPU)).isNull();
        assertThat(sources.create(71, CPU)).isNotEqualTo(replacement);
    }

    @Test
    void registrationReplayLegacyZeroAndInvalidReadingsCannotRecoverAHost() throws Exception {
        long cpu = sources.create(71, CPU);
        long memory = sources.create(71, new Input("agent", "node", "memory_percent", "HOST", 10, "Memory"));
        trigger(cpu, 1);
        tick();
        assertThat(count("monitor_metric_point")).isZero();
        assertThat(count("monitor_probe_run WHERE status='UNKNOWN'")).isEqualTo(2);
        send(sample("first", 95, true));
        tick();
        assertThat(firing()).isTrue();
        assertThat(result(cpu).at("/_sample/generation").asLong()).isOne();
        assertThat(result(cpu).at("/_sample/sampleId").asText()).isEqualTo("first");
        assertThat(result(memory).at("/memory_percent/value").asDouble()).isEqualTo(35);
        send(sample("first", 0, true));
        tick();
        assertThat(count("monitor_metric_point")).isEqualTo(2);
        send(sample("failed", 0, false));
        tick();
        assertThat(result(cpu).has("cpu_percent")).isFalse();
        assertThat(result(memory).at("/memory_percent/value").asDouble()).isEqualTo(35);
        var legacy = new AgentHeartbeatRequest();
        legacy.setAgentId("node");
        legacy.setCpuUsage(0.0);
        legacy.setMemUsage(29.0);
        send(legacy);
        tick();
        assertThat(result(cpu).has("cpu_percent")).isFalse();
        assertThat(result(memory).at("/memory_percent/value").asDouble()).isEqualTo(29);
        assertThat(firing()).isTrue();
        send(sample("idle", 0, true));
        tick();
        assertThat(result(cpu).at("/cpu_percent/value").isNumber()).isTrue();
        assertThat(firing()).isFalse();
        assertThat(count("metric_snapshot")).isOne();
        assertThat(count("monitor_probe_run WHERE trusted=TRUE")).isZero();
        assertThat(count("monitor_probe_observation")).isZero();
        assertThat(count("monitor_probe_run WHERE evaluation_state='DONE'")).isEqualTo(6);
        assertThat(count("monitor_probe_run WHERE evaluation_state IS NULL")).isEqualTo(6);
        jdbc.update("UPDATE host_identity SET generation=2");
        assertThatThrownBy(() -> send(sample("stale", 92, true))).isInstanceOf(BusinessException.class);
        tick();
        assertThat(result(cpu).has("cpu_percent")).isFalse();
    }

    @Test
    void outOfOrderAndMalformedSamplesDoNotRefreshTheReceiptOrCrossAPause() throws Exception {
        long cpu = sources.create(71, CPU);
        send(sample("real", 89, true));
        var before = jdbc.queryForMap("SELECT metric_sample_id,metric_sampled_at,metric_received_at,cpu_usage FROM agent");
        for (String time : List.of("invalid", Instant.now().minusSeconds(2).toString(),
                Instant.now().plusSeconds(120).toString())) {
            var malformed = sample("unusable", 0, true);
            malformed.setSampledAt(time);
            send(malformed);
        }
        assertThat(jdbc.queryForMap("SELECT metric_sample_id,metric_sampled_at,metric_received_at,cpu_usage FROM agent"))
                .isEqualTo(before);
        jdbc.update("UPDATE monitor_probe SET enabled=FALSE,version=version+1,next_run_at=NULL");
        send(sample("paused", 12, true));
        sampler.sweep();
        assertThat(count("monitor_probe_run")).isZero();
        jdbc.update("""
                UPDATE monitor_probe SET enabled=TRUE,version=version+1,next_run_at=CURRENT_TIMESTAMP(6),
                    updated_at=TIMESTAMPADD(SECOND,-1,CURRENT_TIMESTAMP(6))
                """);
        sampler.sweep();
        assertThat(result(cpu).has("cpu_percent")).isFalse();
        send(sample("resumed", 60, true));
        tick();
        assertThat(result(cpu).at("/_sample/sampleId").asText()).isEqualTo("resumed");
    }

    @Test
    void distinctOrderedWindowsIncludeGapsAndRollbackWithTheSynchronousCompletionMarker() {
        long cpu = sources.create(71, CPU);
        trigger(cpu, 2);
        send(sample("high-1", 92, true));
        abort.probe = cpu;
        tick();
        assertThat(count("monitor_probe_run")).isZero();
        assertThat(count("monitor_metric_point")).isZero();
        assertThat(count("monitor_probe_trend")).isZero();
        abort.probe = 0;
        jdbc.update("UPDATE monitor_probe SET last_status=NULL");
        tick();
        sampler.sweep();
        assertThat(count("monitor_probe_run")).isOne();
        assertThat(firing()).isFalse();
        send(sample("high-2", 92, true));
        jdbc.update("UPDATE monitor_probe SET next_run_at=TIMESTAMPADD(SECOND,-21,CURRENT_TIMESTAMP(6))");
        sampler.sweep();
        assertThat(count("monitor_probe_run WHERE evaluation_state='PENDING'")).isEqualTo(2);
        assertThat(count("monitor_probe_run WHERE error_code='MISSED_SLOTS'")).isOne();
        engine.sweep();
        assertThat(firing()).isFalse();
        send(sample("high-3", 92, true));
        tick();
        assertThat(firing()).isTrue();
        assertThat(jdbc.queryForObject("SELECT raw_run_count FROM monitor_probe", Integer.class)).isEqualTo(4);
        assertThat(jdbc.queryForObject("SELECT SUM(sample_count) FROM monitor_probe_trend", Integer.class)).isEqualTo(3);
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 10, 50})
    void clusterWindowsKeepMemberEvidenceAndNeverTurnPartialCoverageIntoAnAverage(int size) throws Exception {
        cluster(size);
        long any = sources.create(71, clusterInput("ANY"));
        long average = sources.create(71, clusterInput("AVERAGE"));
        assertThat(api.targets(OWNER).getData().clusters()).containsExactly(new MonitorPassiveSources.Choice("12", "fleet"));
        assertThat(sources.create(71, clusterInput("ANY"))).isEqualTo(any);
        assertThat(count("monitor_probe WHERE target_agent_id IS NOT NULL OR target_generation IS NOT NULL")).isZero();
        refresh();
        tick();
        assertThat(result(any).at("/cpu_percent/value").asDouble()).isEqualTo(95);
        assertThat(result(average).at("/cpu_percent/value").asDouble()).isEqualTo(20 + 75.0 / size);
        var coverage = result(any).path("_cluster");
        assertThat(coverage.path("expected").asInt()).isEqualTo(size);
        assertThat(coverage.path("covered").asInt()).isEqualTo(size);
        assertThat(coverage.path("members").size()).isEqualTo(size);
        assertThat(coverage.path("clusterId").asLong()).isEqualTo(12);
        assertThat(coverage.at("/members/0/agentId").asText()).isEqualTo("h0");
        assertThat(coverage.at("/members/0/generation").asLong()).isEqualTo(3);
        assertThat(coverage.at("/members/0/sampleId").asText()).isEqualTo("sample:1:h0");
        LocalDateTime.parse(coverage.at("/members/0/sampledAt").asText());
        String scope = coverage.path("scope").asText();
        assertThat(scope).isNotBlank().isEqualTo(MonitorPassiveScope.current(jdbc, 12));
        tick();
        assertThat(result(any).at("/_cluster/covered").asInt()).isZero();
        assertThat(count("monitor_metric_point")).isEqualTo(2);
        refresh();
        jdbc.update("UPDATE agent SET status=0 WHERE id=?", "h" + (size - 1));
        tick();
        assertThat(result(any).at("/_cluster/covered").asInt()).isEqualTo(size - 1);
        assertThat(result(any).has("cpu_percent")).isEqualTo(size > 1);
        assertThat(result(average).has("cpu_percent")).isFalse();
        assertThat(MonitorPassiveScope.current(jdbc, 12)).isEqualTo(scope);
        membership.removeAgent(12L, "h0");
        membership.addAgents(12L, List.of("h0"));
        String rejoined = MonitorPassiveScope.current(jdbc, 12);
        assertThat(rejoined).isNotBlank().isNotEqualTo(scope);
        jdbc.update("UPDATE host_identity SET generation=4 WHERE agent_id='h0'");
        assertThat(MonitorPassiveScope.current(jdbc, 12)).isNotEqualTo(rejoined);
        refresh();
        tick();
        assertThat(result(any).at("/_cluster/covered").asInt()).isEqualTo(size - 1);
        assertThat(count("task")).isZero();
        assertThat(count("job")).isZero();
    }

    @Test
    void rejectsOversizeClustersAndExcludesStaleOrMismatchedMembers() throws Exception {
        cluster(50);
        long any = sources.create(71, clusterInput("ANY"));
        refresh();
        jdbc.update("UPDATE agent SET metric_sampled_at=TIMESTAMPADD(SECOND,-100,CURRENT_TIMESTAMP) WHERE id='h0'");
        jdbc.update("UPDATE agent SET cpu_usage=105 WHERE id='h1'");
        jdbc.update("UPDATE agent SET metric_generation=NULL WHERE id='h2'");
        tick();
        assertThat(result(any).at("/_cluster/covered").asInt()).isEqualTo(47);
        assertThat(result(any).at("/cpu_percent/value").asDouble()).isEqualTo(20);
        membership.addAgents(12L, List.of("node"));
        assertThatThrownBy(() -> sources.create(71, clusterInput("AVERAGE")))
                .isInstanceOf(BusinessException.class).hasMessage("AI_OPS_TARGET_LIMIT");
        refresh();
        tick();
        assertThat(result(any).at("/_cluster/expected").asInt()).isEqualTo(51);
        assertThat(result(any).has("cpu_percent")).isFalse();
        assertThat(MonitorPassiveScope.current(jdbc, 12)).isNull();
    }

    private void cluster(int size) {
        jdbc.update("INSERT INTO cluster(id,name,created_by) VALUES(12,'fleet',71)");
        var ids = IntStream.range(0, size).mapToObj(i -> new Object[]{"h" + i}).toList();
        jdbc.batchUpdate("INSERT INTO agent(id,hostname,ip,status) VALUES(?,'host','192.0.2.5',1)", ids);
        jdbc.batchUpdate("INSERT INTO host_identity(agent_id,generation,active) VALUES(?,3,1)", ids);
        jdbc.batchUpdate("INSERT INTO cluster_agent(cluster_id,agent_id,created_at) VALUES(12,?,CURRENT_TIMESTAMP(6))", ids);
    }

    private void refresh() {
        jdbc.update("""
                UPDATE agent SET status=1,cpu_usage=CASE WHEN id='h0' THEN 95 ELSE 20 END,metric_generation=3,
                    metric_sample_id=CONCAT('sample:',?,':',id),metric_sampled_at=CURRENT_TIMESTAMP(6),
                    metric_received_at=CURRENT_TIMESTAMP(6) WHERE id LIKE 'h%'
                """, ++sequence);
    }

    private Input clusterInput(String aggregation) {
        return new Input("cluster", "12", "cpu_percent", aggregation, 10, "cluster CPU");
    }

    private void trigger(long id, int consecutive) {
        jdbc.update("""
                INSERT INTO monitor_trigger(probe_id,probe_version,owner_id,name,metric,unit,comparator,threshold,consecutive)
                VALUES(?,0,71,'hot','cpu_percent','%','GT',80,?)
                """, id, consecutive);
    }

    private boolean firing() {
        return jdbc.queryForObject("SELECT firing FROM monitor_trigger", Boolean.class);
    }

    private AgentHeartbeatRequest sample(String id, double cpu, boolean valid) {
        var request = new AgentHeartbeatRequest();
        request.setAgentId("node");
        request.setSampleId(id);
        request.setSampledAt(Instant.now().toString());
        request.setCpuUsage(cpu);
        request.setCpuValid(valid);
        request.setMemUsage(35.0);
        request.setMemValid(true);
        return request;
    }

    private void send(AgentHeartbeatRequest request) {
        var credential = new AgentCredentialContext("node", AgentCredentialContext.Kind.BOUND, 1L,
                Instant.now().plusSeconds(120));
        tx.executeWithoutResult(status -> agent.heartbeat(request, "192.0.2.4", credential));
    }

    private void tick() {
        jdbc.update("UPDATE monitor_probe SET next_run_at=CURRENT_TIMESTAMP(6)");
        sampler.sweep();
        engine.drainHints();
    }

    private int count(String from) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + from, Integer.class);
    }

    private JsonNode result(long id) throws Exception {
        return mapper.readTree(jdbc.queryForObject("""
                SELECT result_json FROM monitor_probe_run WHERE probe_id=? ORDER BY id DESC LIMIT 1
                """, String.class, id));
    }
}
