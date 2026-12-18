package com.easyshell.server.service.classification;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.TaskTargetSnapshot;
import com.easyshell.server.model.vo.ClassificationPreviewVO.Decision;
import com.easyshell.server.repository.TaskTargetSnapshotRepository;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.HostAclService;
import com.easyshell.server.service.TaskService;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.LongStream;

import static com.easyshell.server.service.classification.RuleModels.*;
import static com.easyshell.server.service.classification.RuleRepository.timestamp;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class RuleReadQueryBudgetTest {
    private static final Instant NOW = Instant.parse("2026-12-17T12:00:00Z");
    private static final Schedule DAILY = new Schedule(Frequency.DAILY, "03:00", null, "UTC");
    private static final ShellCondition READY = new ShellCondition("echo ready", null, ShellComparison.EQUALS, "ready");

    private final LiteUserAccess users = mock(LiteUserAccess.class);
    private final HostAclService acl = mock(HostAclService.class);
    private final TaskService tasks = mock(TaskService.class);
    private JdbcTemplate jdbc;
    private DataSourceTransactionManager manager;
    private RuleRepository rules;
    private RuleShellService shell;
    private RuleService service;

    @BeforeEach
    void setUp() {
        var ds = new DriverManagerDataSource(TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
        jdbc = new JdbcTemplate(ds);
        manager = new DataSourceTransactionManager(ds);
        rules = new RuleRepository(jdbc, new ObjectMapper());
        shell = new RuleShellService(jdbc, rules, tasks, acl, null, users);
        var basis = new RulePreviewBasis(jdbc, rules, null, acl, shell);
        var proxy = new ProxyFactory(new RuleService(jdbc, rules, basis, users, null, shell, null));
        proxy.addAdvice(new TransactionInterceptor(manager, new AnnotationTransactionAttributeSource()));
        service = (RuleService) proxy.getProxy();
        when(acl.requireActiveAgentIds(1L)).thenReturn(Set.of("api", "db"));
    }

    @Test
    void oneAndOneHundredRulesUseTheSamePageCountAndMemberReads() {
        new TransactionTemplate(manager).executeWithoutResult(tx -> {
            for (long id = 101; id > 0; id--) {
                insertRule(id);
                if (id != 3) jdbc.update("INSERT INTO cluster_agent(cluster_id,agent_id) VALUES(?,'api'),(?,'private')", id, id);
            }
            jdbc.update("INSERT INTO cluster_agent(cluster_id,agent_id) VALUES(1,'db'),(2,'DB')");
            rules.insertVersion(shellVersion(1));
            rules.insertVersion(shellVersion(2));
            rules.updateCurrent(new Current(2, 2, 7, RuleStatus.PAUSED, "PAUSED", 2, null));
        });

        var one = withSelects(3, () -> service.listForAi(1, 2, 1));
        var full = withSelects(3, () -> service.listForAi(1, 1, 100));
        assertThat(full.total()).isEqualTo(101);
        assertThat(full.items()).extracting(AiRule::clusterId)
                .containsExactlyElementsOf(LongStream.rangeClosed(1, 100).boxed().toList());
        assertThat(full.items().get(0)).isEqualTo(new AiRule(1, "rule-1", "observed", 1, 1,
                RuleStatus.ENABLED, DAILY, 2, false, null));
        assertThat(full.items().get(1)).isEqualTo(new AiRule(2, "edited-2", null, 2, 7,
                RuleStatus.PAUSED, DAILY, 1, true, null));
        assertThat(one.items()).containsExactly(full.items().get(1));
        assertThat(full.items().get(2).visibleMembers()).isZero();
        assertThat(full.items().subList(3, 100)).allMatch(rule -> rule.visibleMembers() == 1);
        assertThat(withSelects(2, () -> service.listForAi(1, 3, 100))).isEqualTo(new Page<>(List.of(), 3, 100, 101));
        verify(users, times(3)).requireActive(1L);
        verify(acl, times(3)).requireActiveAgentIds(1L);
        verifyNoInteractions(tasks);
    }

    @Test
    void aPublicationCommittedDuringTheReadIsVisibleOnlyToTheNextList() {
        insertRule(1);
        var publisher = new TransactionTemplate(manager);
        publisher.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        when(acl.requireActiveAgentIds(1L)).thenAnswer(call -> {
            // Establish the reader's snapshot before committing on a separate connection.
            assertThat(rules.findCurrent(1).ruleVersion()).isOne();
            publisher.executeWithoutResult(tx -> {
                rules.insertVersion(shellVersion(1));
                rules.updateCurrent(new Current(1, 2, 7, RuleStatus.ENABLED, null, 1, NOW));
            });
            return Set.of("api");
        }).thenReturn(Set.of("api"));

        assertThat(service.listForAi(1, 1, 10).items()).containsExactly(
                new AiRule(1, "rule-1", "observed", 1, 1, RuleStatus.ENABLED, DAILY, 0, false, null));
        assertThat(service.listForAi(1, 1, 10).items()).containsExactly(
                new AiRule(1, "edited-1", null, 2, 7, RuleStatus.ENABLED, DAILY, 0, true, null));
    }

    @Test
    void missingVersionCannotDisappearFromThePageOrBypassAuthorization() {
        insertRule(1);
        insertRule(2);
        jdbc.execute("ALTER TABLE cluster_rule_current SET REFERENTIAL_INTEGRITY FALSE");
        jdbc.update("UPDATE cluster_rule_current SET rule_version=9 WHERE cluster_id=2");
        jdbc.execute("ALTER TABLE cluster_rule_current SET REFERENTIAL_INTEGRITY TRUE");
        assertThat(service.listForAi(1, 1, 1).total()).isEqualTo(2);
        assertThatThrownBy(() -> service.listForAi(1, 2, 1))
                .isInstanceOf(IllegalStateException.class).hasMessage("Current cluster rule version is missing");
        when(users.requireActive(2L)).thenThrow(new BusinessException(403, "Inactive"));
        assertThatThrownBy(() -> service.listForAi(2, 2, 1)).isInstanceOf(BusinessException.class).hasMessage("Inactive");
        verify(acl, never()).requireActiveAgentIds(2L);
    }

    @Test
    void previewReadsLatestTestsPerActiveHostAndDigestInOneSelect() throws Exception {
        var other = new ShellCondition("echo other", null, ShellComparison.EQUALS, "other");
        var stale = new ShellCondition("echo stale", null, ShellComparison.EQUALS, "stale");
        var absent = new ShellCondition("echo absent", null, ShellComparison.EQUALS, "absent");
        var negative = new ShellCondition(READY.script(), null, ShellComparison.NOT_EQUALS, "ready");
        jdbc.update("INSERT INTO host_identity(agent_id,generation,active) VALUES('api',2,1),('db',1,1),('gone',1,0)");
        insertRule(1);
        long batch = rules.insertBatch(1, 1, 1, 1, Trigger.MANUAL, NOW, null, null, 1L);
        run("b-winner", "api", 2, 1, READY, 10, null);
        run("a-tied", "api", 2, 1, READY, 10, null);
        run("z-older", "api", 2, 1, READY, 11, null);
        run("actor", "api", 2, 2, READY, 1, null);
        run("batch", "api", 2, 1, READY, 1, batch);
        run("rotated", "api", 1, 1, READY, 1, null);
        run("retired", "gone", 1, 1, READY, 1, null);
        run("boundary", "api", 2, 1, other, 900, null);
        run("expired", "api", 2, 1, stale, 901, null);
        run("receipt", "db", 1, 1, READY, 5, null);
        receipt("receipt", "db", "ready", "COMPLETE", 2, 0);

        assertThat(withSelects(0, () -> shell.previewRuns(1, Set.of(), NOW))).isEmpty();
        var single = withSelects(1, () -> shell.previewRuns(1, Set.of(READY, negative), NOW));
        var two = withSelects(1, () -> shell.previewRuns(1, Set.of(READY, negative, other), NOW));
        var four = withSelects(1, () -> shell.previewRuns(1, Set.of(READY, other, stale, absent), NOW));
        assertThat(four).isEqualTo(two).containsOnlyKeys("api", "db");
        assertThat(single.get("api")).containsOnlyKeys(digest(READY));
        assertThat(four.get("api")).containsOnlyKeys(digest(READY), digest(other));
        assertThat(four.get("api").get(digest(READY)).id()).isEqualTo("b-winner");
        assertThat(four.get("api").get(digest(other)).id()).isEqualTo("boundary");
        assertThat(RuleShellService.evidence(READY, single.get("db"), NOW).decision()).isEqualTo(Decision.MATCH);
        assertThat(RuleShellService.evidence(negative, single.get("db"), NOW).decision()).isEqualTo(Decision.MISS);
        verifyNoInteractions(tasks);
    }

    @Test
    void persistedCoverageAndTerminalJobGateTheSameNegativeComparison() throws Exception {
        var negative = new ShellCondition(READY.script(), null, ShellComparison.NOT_CONTAINS, "absent");
        record Example(String output, String coverage, int status, int exit, Decision expected) {}
        var examples = List.of(
                new Example("ready", "COMPLETE", 2, 0, Decision.MATCH),
                new Example("ready", "TRUNCATED", 2, 0, Decision.UNKNOWN),
                new Example("ready", "MISSING", 2, 0, Decision.UNKNOWN),
                new Example("ready", null, 2, 0, Decision.UNKNOWN),
                new Example("ready", "COMPLETE", 5, 0, Decision.UNKNOWN),
                new Example("ready", "COMPLETE", 2, 1, Decision.UNKNOWN),
                new Example("***", "MISSING", 2, 0, Decision.UNKNOWN),
                new Example("***", "COMPLETE", 2, 0, Decision.MATCH),
                new Example("[AGENT] Output exceeded limit", "COMPLETE", 2, 0, Decision.MATCH),
                new Example("x".repeat(8193), "COMPLETE", 2, 0, Decision.UNKNOWN));
        for (int i = 0; i < examples.size(); i++) {
            var sample = examples.get(i);
            String host = "host-" + i;
            jdbc.update("INSERT INTO host_identity(agent_id,generation,active) VALUES(?,1,1)", host);
            run("test-" + i, host, 1, 1, READY, 5, null);
            receipt("test-" + i, host, sample.output(), sample.coverage(), sample.status(), sample.exit());
        }
        var runs = withSelects(1, () -> shell.previewRuns(1, Set.of(negative), NOW));
        for (int i = 0; i < examples.size(); i++) {
            var sample = examples.get(i);
            var run = runs.get("host-" + i).get(digest(negative));
            var result = RuleShellService.result(run, negative, NOW);
            assertThat(result.pending()).isFalse();
            assertThat(result.evidence().decision()).as("sample %s", i).isEqualTo(sample.expected());
            assertThat(result.output()).isEqualTo(sample.expected() == Decision.UNKNOWN ? null : sample.output());
        }
        verifyNoInteractions(tasks);
    }

    private void insertRule(long id) {
        jdbc.update("INSERT INTO cluster(id,name,membership_revision) VALUES(?,?,1)", id, "rule-" + id);
        var node = new RuleNode(null, null, ConditionType.UBUNTU, null);
        rules.insertVersion(new Version(id, 1, "rule-" + id, "observed",
                new RuleNode(Operator.ALL, List.of(node), null, null), DAILY, Map.of(), 1, NOW, true));
        rules.insertCurrent(new Current(id, 1, 1, RuleStatus.ENABLED, null, 1, NOW));
    }

    private Version shellVersion(long id) {
        var node = new RuleNode(null, null, ConditionType.SHELL, null, READY);
        return new Version(id, 2, "edited-" + id, "private script",
                new RuleNode(Operator.ALL, List.of(node), null, null), DAILY, Map.of(), 7, NOW);
    }

    private static String digest(ShellCondition check) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(check.script().getBytes(StandardCharsets.UTF_8)));
    }

    private void run(String id, String host, int generation, long actor, ShellCondition check, int age, Long batch)
            throws Exception {
        Instant started = NOW.minusSeconds(age);
        jdbc.update("""
                INSERT INTO cluster_rule_shell_run(id,batch_id,actor_id,agent_id,generation,script_hash,task_id,started_at,deadline_at)
                VALUES(?,?,?,?,?,?,?,?,?)
                """, id, batch, actor, host, generation, digest(check), id, timestamp(started), timestamp(started.plusSeconds(35)));
    }

    private void receipt(String task, String host, String output, String coverage, int status, int exit) {
        String job = "job-" + task;
        jdbc.update("""
                INSERT INTO task(id,name,status,timeout_seconds,created_by,total_count,script_type,script_content)
                VALUES(?,'test',0,12,1,1,'shell',?)
                """, task, READY.script());
        new TaskTargetSnapshotRepository(jdbc).create(new TaskTargetSnapshot(task,
                List.of(new TaskTargetSnapshot.Target(host, 1))));
        jdbc.update("""
                INSERT INTO job(id,agent_id,target_generation,bound_required,task_id,status)
                VALUES(?,?,1,FALSE,?,0)
                """, job, host, task);
        jdbc.update("""
                INSERT INTO job_send_attempt(job_id,attempt_id,task_id,agent_id,generation,connection_id,auth_kind,
                    state,started_at,lease_until)
                VALUES(?,?,?,?,1,'connection','LEGACY','SEND_STARTED',?,?)
                """, job, "attempt-" + task, task, host, timestamp(NOW.minusSeconds(4)), timestamp(NOW.plusSeconds(20)));
        jdbc.update("""
                UPDATE job_send_attempt SET state='RESULT',finished_at=?,result_status=2,result_exit_code=0,
                    result_output=?,result_coverage=? WHERE job_id=?
                """, timestamp(NOW.minusSeconds(2)), output, coverage, job);
        jdbc.update("UPDATE job SET status=?,exit_code=?,finished_at=? WHERE id=?",
                status, exit, timestamp(NOW.minusSeconds(2)), job);
    }

    private <T> T withSelects(int expected, Supplier<T> read) {
        jdbc.execute("SET QUERY_STATISTICS TRUE");
        try {
            T result = read.get();
            assertThat(jdbc.queryForObject("""
                    SELECT COALESCE(SUM(execution_count),0) FROM information_schema.query_statistics
                    WHERE LOWER(TRIM(sql_statement)) LIKE 'select%' AND LOWER(sql_statement) NOT LIKE '%query_statistics%'
                    """, Integer.class)).isEqualTo(expected);
            return result;
        } finally {
            jdbc.execute("SET QUERY_STATISTICS FALSE");
        }
    }
}
