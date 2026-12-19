package com.easyshell.server.ai.ops;

import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.orchestrator.ToolOutcome;
import com.easyshell.server.ai.resource.ResourceScope;
import com.easyshell.server.ai.resource.ResourceType;
import com.easyshell.server.ai.service.ChatSessionLinks;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.ai.tool.scope.ServerToolInvocation;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.*;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.easyshell.server.ai.ops.AiOpsModels.PlanInput;
import static com.easyshell.server.ai.ops.MonitorSourceDecisions.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class MonitorSourceDecisionsTest {
    private static final ActiveUser OWNER = new ActiveUser(71L, "operator");
    private static final String ENDPOINT = "https://monitor.example/Case?q=a";
    private static final String SCRIPT = "printf '{\"queue\":4,\"other\":5}'\n";
    private static final String CONTRACT = """
            {"metrics":[{"key":"queue","unit":"jobs","jsonPath":"$.queue"},
                        {"key":"other","unit":"s","jsonPath":"$.other"}]}
            """;
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private final AiOpsTargets targets = mock(AiOpsTargets.class);
    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private AiOpsStore store;
    private MonitorSourceDecisionController api;
    private MonitorSourceDecisions decisions;
    private AiOpsSessionTools tools;
    private AiToolContext context;

    @BeforeEach
    void setup() {
        var data = new DriverManagerDataSource(TemplateH2Database.newUrl(), "sa", "");
        jdbc = new JdbcTemplate(data);
        tx = new TransactionTemplate(new DataSourceTransactionManager(data));
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        store = new AiOpsStore(jdbc, mapper);
        when(targets.actorActive(71)).thenReturn(true);
        when(targets.actorActive(72)).thenReturn(true);
        when(targets.generations(any(), eq(71L))).thenAnswer(call -> {
            PlanInput plan = call.getArgument(0);
            var generations = new TreeMap<String, Long>();
            for (var id : plan.targetIds()) {
                var members = "cluster".equals(plan.targetType())
                        ? jdbc.queryForList("SELECT agent_id FROM cluster_agent WHERE cluster_id=?", String.class, Long.parseLong(id))
                        : List.of(id);
                for (String member : members) {
                    generations.put(member, jdbc.queryForObject("""
                            SELECT generation FROM host_identity WHERE agent_id=?
                            """, Long.class, member));
                }
            }
            return generations;
        });
        when(targets.current(any(), eq(71L), anyString(), anyLong())).thenReturn(true);
        var contexts = new AiOpsIncidentContext(store, targets);
        var sessions = new AiOpsSessionAccess(store, targets, contexts);
        decisions = new MonitorSourceDecisions(store, targets, sessions, new MonitorPassiveSources(store),
                new MonitorTriggerCommands(store, targets));
        api = new MonitorSourceDecisionController(decisions);
        tools = new AiOpsSessionTools(sessions, store, mock(AiOpsRules.class), mock(AiOpsIncidents.class),
                contexts, mock(AiOpsNativeMonitors.class), decisions);
        jdbc.update("INSERT INTO sys_user(id,username,password,role,status) VALUES(71,'operator','unused','USER',1)");
        for (String id : List.of("a", "b", "c")) {
            jdbc.update("INSERT INTO agent(id,hostname,ip,status) VALUES(?,?,'192.0.2.5',1)", id, id);
            jdbc.update("INSERT INTO host_identity(agent_id,generation,active) VALUES(?,3,1)", id);
        }
        jdbc.update("INSERT INTO cluster(id,name,created_by) VALUES(12,'first',71),(13,'second',71)");
        jdbc.update("INSERT INTO cluster_agent(cluster_id,agent_id) VALUES(12,'a'),(12,'b'),(13,'b'),(13,'c')");
        plan(1, "agent", List.of("a", "b"));
        plan(2, "cluster", List.of("12", "13"));
        plan(3, "agent", List.of("b", "c"));
        context = new AiToolContext(71L, null, "opaque-decisions", new AiToolContext.Global());
        jdbc.update("""
                INSERT INTO ai_ops_start(session_id,plan_id,plan_version,actor_id,run_id,status,trigger_kind,requested_by)
                VALUES(?,1,1,71,'run','RUNNING','MANUAL_RUN',71)
                """, context.sessionId());
        OpsChatAdmission.recordFirstAttempt(jdbc, context.sessionId());
        context = context.withLinks(ChatSessionLinks.read(jdbc, context.sessionId()));
    }

    private void plan(long plan, String type, List<String> ids) {
        var definition = new PlanInput("plan", "monitor", type, ids, List.of(), true, false, List.of(),
                null, null, List.of(), List.of(ENDPOINT, "db.example:5432"));
        jdbc.update("""
                INSERT INTO ai_ops_plan(id,actor_id,name,definition_json,version,enabled) VALUES(?,71,'plan',?,1,TRUE)
                """, plan, store.json(definition));
    }

    @Test
    void overlappingPlansClaimOnePassiveSlotPerHostAndReuseTheExactCondition() throws Exception {
        var first = heartbeat("first", "*", 80);
        var next = heartbeat("next", "*", 80);
        assertThat(preview(1, first).created()).isEqualTo(2);
        assertThat(number("SELECT COUNT(*) FROM monitor_probe")).isZero();
        var start = new CyclicBarrier(2);
        var executor = Executors.newFixedThreadPool(2);
        try {
            var results = executor.invokeAll(List.<Callable<Result>>of(() -> {
                start.await(5, TimeUnit.SECONDS);
                return apply(1, first);
            }, () -> {
                start.await(5, TimeUnit.SECONDS);
                return apply(3, next);
            }));
            var left = results.get(0).get();
            var right = results.get(1).get();
            assertThat(left.created() + right.created()).isEqualTo(3);
            assertThat(left.additionalTasksPerDay() + right.additionalTasksPerDay()).isZero();
            assertThat(left.items().get(1).triggerId()).isEqualTo(right.items().get(0).triggerId());
        } finally {
            executor.shutdownNow();
        }
        assertThat(apply(1, first).items()).extracting(Item::action).containsOnly("SUBSCRIBED");
        assertThat(apply(2, heartbeat("overlap", "*", 90)).items()).extracting(Item::agentId)
                .containsExactly("a", "b", "c");
        assertThat(number("SELECT COUNT(*) FROM monitor_probe")).isEqualTo(3);
        assertThat(number("SELECT COUNT(*) FROM monitor_trigger")).isEqualTo(6);
        assertThat(number("SELECT COUNT(*) FROM monitor_subscription")).isEqualTo(7);
        assertThatThrownBy(() -> apply(1, heartbeat("first", "*", 81))).hasMessage("MONITOR_REQUEST_KEY_CONFLICT");
        assertThat(number("SELECT COUNT(*) FROM monitor_trigger")).isEqualTo(6);
        assertThat(number("SELECT COUNT(*) FROM monitor_probe_run")).isZero();
    }

    @Test
    void thirtyHostsUseBoundedDiscoveryAndReplayDoesNotWriteSlotsOrCacheAuthorization() {
        var hosts = new TreeMap<String, Long>();
        tx.executeWithoutResult(s -> {
            for (int i = 1; i <= 30; i++) {
                String agent = "host-" + i;
                hosts.put(agent, (long) i);
                jdbc.update("INSERT INTO agent(id,hostname,ip,status) VALUES(?,?,'192.0.2.5',1)", agent, agent);
                jdbc.update("INSERT INTO host_identity(agent_id,generation,active) VALUES(?,?,1)", agent, i);
            }
            plan(4, "agent", List.copyOf(hosts.keySet()));
        });
        // Isolate the resolver from the fixture's per-member generation queries.
        doReturn(hosts).when(targets).generations(any(), eq(71L));
        var request = heartbeat("fleet", "*", 75);
        jdbc.execute("SET QUERY_STATISTICS TRUE");
        try {
            assertThat(preview(4, request).created()).isEqualTo(30);
            assertThat(number("""
                    SELECT SUM(execution_count) FROM information_schema.query_statistics
                    WHERE LOWER(TRIM(sql_statement)) LIKE 'select%' AND LOWER(sql_statement) NOT LIKE '%query_statistics%'
                    """)).isBetween(1L, 8L);
        } finally {
            jdbc.execute("SET QUERY_STATISTICS FALSE");
        }
        var created = apply(4, request);
        assertThat(created.created()).isEqualTo(30);
        jdbc.execute("SET QUERY_STATISTICS TRUE");
        try {
            var replay = apply(4, request);
            assertThat(replay.items()).extracting(Item::action).containsOnly("SUBSCRIBED");
            assertThat(replay.items()).extracting(Item::triggerId)
                    .containsExactlyElementsOf(created.items().stream().map(Item::triggerId).toList());
            assertThat(number("""
                    SELECT SUM(execution_count) FROM information_schema.query_statistics
                    WHERE LOWER(sql_statement) LIKE '%monitor_passive_slot%'
                      AND LOWER(sql_statement) NOT LIKE '%query_statistics%'
                    """)).isOne();
        } finally {
            jdbc.execute("SET QUERY_STATISTICS FALSE");
        }
        when(targets.current(any(), eq(71L), eq("host-9"), eq(9L))).thenReturn(false);
        assertThatThrownBy(() -> apply(4, request)).hasMessage("MONITOR_TARGET_OUT_OF_SCOPE");
        jdbc.update("UPDATE host_identity SET generation=99 WHERE agent_id='host-9'");
        assertThatThrownBy(() -> apply(4, request)).hasMessage("MONITOR_TARGET_CHANGED");
        assertThat(number("SELECT COUNT(*) FROM monitor_passive_slot")).isEqualTo(30);
        assertThat(number("SELECT COUNT(*) FROM monitor_subscription")).isEqualTo(30);
    }

    @Test
    void hostBatchRechecksTheExactSlotContractAndNeverClaimsAMissingPinnedTarget() {
        var source = apply(1, heartbeat("one", "a", 80)).items().get(0);
        var pinned = new Input("pin", source.probeId(), source.probeVersion(), "agent", "b", "HEARTBEAT",
                "HOST", 60, "%", null, null, null, "CPU", "cpu_percent", "GT", 80., 1, null, 1, true);
        assertThat(preview(1, pinned).items()).extracting(Item::reason).containsExactly("PROBE_CHANGED");
        assertThatThrownBy(() -> apply(1, pinned)).hasMessage("MONITOR_PROBE_CHANGED");
        var both = heartbeat("both", "*", 80);
        jdbc.update("UPDATE monitor_probe SET result_contract_json=? WHERE id=?",
                "{\"metrics\":[{\"key\":\"memory_percent\",\"unit\":\"%\"}]}", source.probeId());
        assertThatThrownBy(() -> preview(1, both)).hasMessage("MONITOR_PASSIVE_SLOT_CHANGED");
        assertThatThrownBy(() -> apply(1, both)).hasMessage("MONITOR_PASSIVE_SLOT_CHANGED");
        assertThat(number("SELECT COUNT(*) FROM monitor_passive_slot")).isOne();
        assertThat(number("SELECT COUNT(*) FROM monitor_probe")).isOne();
        jdbc.update("UPDATE monitor_probe SET created_by=72 WHERE id=?", source.probeId());
        assertThat(preview(1, both).items()).extracting(Item::action, Item::probeId)
                .containsExactly(tuple("CREATE", null), tuple("CREATE", null));
        jdbc.update("UPDATE sys_user SET status=0 WHERE id=71");
        assertThatThrownBy(() -> apply(1, both)).hasMessage("ACCESS_DENIED");
    }

    @Test
    void aRejoinedHostCannotReuseItsOldBindingUnlessAnotherSelectedMembershipWasContinuous() {
        var request = heartbeat("cluster-hosts", "*", 85);
        apply(2, request);
        jdbc.update("UPDATE monitor_subscription_change SET created_at=TIMESTAMPADD(DAY,-2,CURRENT_TIMESTAMP(6))");
        jdbc.update("UPDATE monitor_subscription SET created_at=TIMESTAMPADD(DAY,-2,CURRENT_TIMESTAMP(6))");
        jdbc.update("""
                UPDATE cluster_agent SET created_at=TIMESTAMPADD(DAY,-1,CURRENT_TIMESTAMP(6))
                WHERE cluster_id=12 AND agent_id='b'
                """);
        assertThat(apply(2, request).items()).extracting(Item::action).containsOnly("SUBSCRIBED");
        jdbc.update("DELETE FROM cluster_agent WHERE cluster_id=13 AND agent_id='b'");
        assertThatThrownBy(() -> preview(2, request)).hasMessage("MONITOR_TARGET_OUT_OF_SCOPE");
        assertThatThrownBy(() -> apply(2, request)).hasMessage("MONITOR_TARGET_OUT_OF_SCOPE");
        tx.executeWithoutResult(s -> {
            var plan = store.plan(2, true);
            var hosts = targets.generations(plan.definition(), plan.actorId());
            var membership = new AiOpsMembership(jdbc, plan.definition()).membershipSince(hosts.keySet());
            new AiOpsHostBindings(store).reconcile(plan, hosts, membership);
        });
        assertThatThrownBy(() -> apply(2, request)).hasMessage("MONITOR_REQUEST_KEY_CONFLICT");
        assertThat(apply(2, heartbeat("after-return", "*", 85)).items())
                .extracting(Item::action).containsOnly("SUBSCRIBED");
        assertThat(number("SELECT COUNT(*) FROM monitor_subscription")).isEqualTo(3);
    }

    @Test
    void clusterAggregationNeverBecomesAHostBindingOrSubstitutesAnUnselectedCluster() {
        var any = new Input("any", null, null, "cluster", "12", "CLUSTER", "ANY", 60, "%", null, null,
                null, "fleet", "memory_percent", "GTE", 75., 2, 65., 2, true);
        var average = new Input("avg", null, null, "cluster", "12", "CLUSTER", "AVERAGE", 60, "%", null, null,
                null, "fleet", "memory_percent", "GTE", 75., 2, 65., 2, true);
        assertThatThrownBy(() -> apply(1, any)).hasMessage("AI_OPS_SESSION_SCOPE_UNAVAILABLE");
        assertThat(apply(2, any).items()).singleElement().satisfies(item -> assertThat(item.agentId()).isNull());
        assertThat(apply(2, average).created()).isOne();
        assertThat(number("SELECT COUNT(*) FROM monitor_subscription WHERE agent_id IS NULL AND generation IS NULL"))
                .isEqualTo(2);
        assertThat(number("SELECT COUNT(*) FROM monitor_probe WHERE kind='CLUSTER'")).isEqualTo(2);
    }

    @Test
    void pausedPassiveSlotIsNotAdvertisedAsNewAndBlocksTheWholeBatchOnCommit() {
        var source = apply(1, heartbeat("original", "b", 85)).items().get(0).probeId();
        jdbc.update("UPDATE monitor_probe SET enabled=FALSE WHERE id=?", source);
        var both = heartbeat("both", "*", 75);
        var result = preview(1, both);
        assertThat(result.items()).extracting(Item::agentId, Item::action, Item::reason)
                .containsExactly(tuple("a", "CREATE", null), tuple("b", "BLOCKED", "PROBE_PAUSED"));
        assertThat(result.created()).isOne();
        assertThat(result.reused()).isZero();
        assertThatThrownBy(() -> apply(1, both)).hasMessage("MONITOR_PROBE_PAUSED");
        assertThat(number("SELECT COUNT(*) FROM monitor_probe")).isOne();
        assertThat(number("SELECT COUNT(*) FROM monitor_probe WHERE enabled=TRUE")).isZero();
        assertThat(number("SELECT COUNT(*) FROM monitor_subscription")).isOne();
    }

    @Test
    void aReplayCannotReenableOrRecreateADetachedBindingOrFollowANewHostGeneration() {
        var request = heartbeat("pinned-scope", "a", 90);
        var trigger = apply(1, request).items().get(0).triggerId();
        jdbc.update("UPDATE monitor_subscription SET enabled=FALSE,version=2 WHERE trigger_id=?", trigger);
        assertThat(apply(1, request).items()).singleElement().satisfies(item -> {
            assertThat(item.action()).isEqualTo("SUBSCRIBED");
            assertThat(item.reason()).isEqualTo("SUBSCRIPTION_DISABLED");
        });
        assertThat(number("SELECT COUNT(*) FROM monitor_subscription WHERE enabled=TRUE")).isZero();
        jdbc.update("UPDATE monitor_subscription SET retired=TRUE WHERE trigger_id=?", trigger);
        assertThatThrownBy(() -> apply(1, request)).hasMessage("MONITOR_REQUEST_KEY_CONFLICT");
        assertThat(number("SELECT COUNT(*) FROM monitor_subscription WHERE retired=FALSE")).isZero();
        jdbc.update("UPDATE host_identity SET generation=4 WHERE agent_id='a'");
        assertThatThrownBy(() -> apply(1, request)).hasMessage("MONITOR_REQUEST_KEY_CONFLICT");
        assertThat(number("SELECT COUNT(*) FROM monitor_probe")).isOne();
        assertThat(apply(1, heartbeat("replacement", "a", 90)).created()).isOne();
        assertThat(number("SELECT generation FROM monitor_subscription WHERE retired=FALSE")).isEqualTo(4);
    }

    @Test
    void fasterSourcesRequireExplicitWindowsAndNeverAliasPerSampleOrSlowerConditions() {
        long id = shellProbe();
        var minute = new Input("minute", null, null, "agent", "a", "SHELL", null, 60, "jobs", 5, SCRIPT,
                null, "Queue", "queue", "GT", 20., 1, null, 1, true, 60);
        jdbc.update("UPDATE monitor_probe SET interval_seconds=90 WHERE id=?", id);
        assertThat(preview(1, minute).reused()).isZero();
        jdbc.update("UPDATE monitor_probe SET interval_seconds=15 WHERE id=?", id);
        var every = apply(1, shell("each", SCRIPT, 15, 5, "jobs", null, null)).items().get(0);
        var window = apply(1, minute).items().get(0);
        assertThat(window.sourceIntervalSeconds()).isEqualTo(15);
        assertThat(window.probeId()).isEqualTo(every.probeId());
        assertThat(window.triggerId()).isNotEqualTo(every.triggerId());
        assertThat(apply(1, minute).items().get(0).triggerId()).isEqualTo(window.triggerId());
        assertThat(number("SELECT interval_seconds FROM monitor_probe")).isEqualTo(15);
        assertThat(number("SELECT COUNT(*) FROM monitor_trigger WHERE window_seconds=60")).isOne();
        long exact = shellProbe();
        assertThat(preview(1, minute).items().get(0).probeId()).isEqualTo(exact);
    }

    @Test
    void passiveWindowDiscoveryUsesTheExistingGenerationAndRejectsAFasterThanSourceWindow() {
        var selected = apply(1, heartbeat("original", "a", 90)).items().get(0);
        var slower = new Input("latest", null, null, "agent", "a", "HEARTBEAT", "HOST", 120, "%", null, null,
                null, "CPU", "cpu_percent", "GT", 90., 1, null, 1, true, 120);
        assertThat(apply(1, slower).items().get(0).probeId()).isEqualTo(selected.probeId());
        assertThat(number("SELECT COUNT(*) FROM monitor_probe")).isOne();
        assertThat(number("SELECT COUNT(*) FROM monitor_trigger")).isEqualTo(2);
        var invalid = new Input("too-fast", null, null, "agent", "a", "HEARTBEAT", "HOST", 60, "%", null, null,
                null, "CPU", "cpu_percent", "GT", 90., 1, null, 1, true, 15);
        assertThatThrownBy(() -> preview(1, invalid)).hasMessageContaining("INTERVAL");
    }

    @Test
    void exactShellBytesConsentUnitIntervalAndGenerationAreRevalidatedWithoutAProbeOrTrialGrant() {
        long id = shellProbe();
        var exact = shell("shell", SCRIPT, 60, 4, "jobs", null, null);
        assertThat(preview(1, exact).reused()).isOne();
        for (var incompatible : List.of(shell("space", SCRIPT.strip(), 60, 5, "jobs", null, null),
                shell("slow", SCRIPT, 15, 5, "jobs", null, null), shell("fast", SCRIPT, 120, 5, "jobs", null, null),
                shell("unit", SCRIPT, 60, 5, "Jobs", null, null), shell("timeout", SCRIPT, 60, 6, "jobs", null, null))) {
            assertThat(preview(1, incompatible).items()).extracting(Item::action).containsExactly("TRIAL_REQUIRED");
        }
        var pinned = shell("pinned", null, 60, 5, "jobs", id, 0L);
        jdbc.update("UPDATE monitor_probe SET consume_shell_version=NULL WHERE id=?", id);
        assertThatThrownBy(() -> apply(1, pinned)).hasMessage("MONITOR_PROBE_CHANGED");
        assertThat(preview(1, exact).reused()).isZero();
        jdbc.update("UPDATE monitor_probe SET consume_shell_version=1,collection_revision=2 WHERE id=?", id);
        assertThat(preview(1, exact).reused()).isZero();
        jdbc.update("UPDATE monitor_probe SET consume_shell_version=2,managed=TRUE WHERE id=?", id);
        assertThat(preview(1, exact).reused()).isZero();
        jdbc.update("UPDATE monitor_probe SET managed=FALSE,created_by=72 WHERE id=?", id);
        assertThat(preview(1, exact).reused()).isZero();
        jdbc.update("UPDATE monitor_probe SET created_by=71,target_generation=4 WHERE id=?", id);
        assertThat(preview(1, exact).reused()).isZero();
        jdbc.update("UPDATE monitor_probe SET target_generation=3 WHERE id=?", id);
        long earlier = store.insert("""
                INSERT INTO monitor_probe_run(probe_id,status,probe_version,started_at)
                VALUES(?,'RUNNING',0,CURRENT_TIMESTAMP(6))
                """, id);
        assertThat(apply(1, pinned).items().get(0).probeId()).isEqualTo(id);
        assertThat(number("SELECT after_run_id FROM monitor_subscription WHERE authorized_metric='queue'")).isEqualTo(earlier);
        assertThat(number("SELECT COUNT(*) FROM ai_ops_rule_instance")).isZero();
        assertThat(number("SELECT COUNT(*) FROM monitor_probe_run")).isOne();
        assertThat(number("SELECT COUNT(*) FROM ai_ops_collector_consent")).isZero();
        assertThatThrownBy(() -> api.preview(1, exact, new ActiveUser(72L, "other"))).hasMessage("AI_OPS_PLAN_NOT_FOUND");
    }

    @Test
    void diskPreviewRejectsHeartbeatAndAcceptsTheBuiltinWithoutExecutingIt() {
        var search = tool("findOpsMonitorSources");
        var disk = new Input("disk", null, null, "agent", "a", "HEARTBEAT", null, 300, "%", null, null,
                "DISK_ROOT_PERCENT", "Root usage", "value", "GTE", 85d, 1, null, 1, true);
        var args = mapper.valueToTree(Map.of("source", disk));
        var failed = ServerToolInvocation.capture("preview", context, "findOpsMonitorSources",
                () -> tx.execute(s -> search.call(args.toString())));
        assertThat(failed.outcome()).isEqualTo(new ToolOutcome("preview", "findOpsMonitorSources",
                ToolOutcome.Status.REJECTED, "MONITOR_COLLECTOR_INVALID"));
        ((com.fasterxml.jackson.databind.node.ObjectNode) args.required("source")).put("kind", "SHELL");
        String preview = tx.execute(s -> search.call(args.toString()));
        assertThat(preview).contains("TRIAL_REQUIRED");
        assertThat(number("SELECT COUNT(*) FROM monitor_probe_run")).isZero();
    }

    @Test
    void callbacksRecheckRoleScopeAndSessionAndDoNotRevealOrGrantManualSourceContents() throws Exception {
        var readOnly = context.withExecutionMode(ChatExecutionMode.PLAN);
        var definition = new ResourceScope("single", ResourceType.HOST, "b", 3, 71L, null,
                List.of(new ResourceScope.HostTarget("b", 3)));
        var bounded = new AiToolContext(71L, null, context.sessionId(), new AiToolContext.Resource(definition))
                .withLinks(context.links());
        assertThat(names(readOnly)).contains("findOpsMonitorSources").doesNotContain("subscribeOpsMonitorSource");
        assertThat(names(bounded)).contains("findOpsMonitorSources")
                .doesNotContain("subscribeOpsMonitorSource", "findReusableOpsNetworkMonitors");
        assertThat(names(context)).contains("findOpsMonitorSources", "subscribeOpsMonitorSource");
        long id = shellProbe();
        var selected = shell("subscription", null, 60, 5, "jobs", id, 0L);
        assertThatThrownBy(() -> decisions.search(bounded, selected)).hasMessage("AI_OPS_SESSION_SCOPE_UNAVAILABLE");
        assertThatThrownBy(() -> decisions.subscribe(readOnly, selected)).hasMessage("AI_OPS_SESSION_SCOPE_UNAVAILABLE");
        var search = tool("findOpsMonitorSources");
        var subscribe = tool("subscribeOpsMonitorSource");
        String args = store.json(Map.of("source", selected));
        String preview = tx.execute(s -> search.call(args));
        assertThat(preview).contains("REUSE").doesNotContain("printf", "other", "scriptContent", "result_json");
        var result = tx.execute(s -> subscribe.call(args));
        assertThat(result).contains("REUSE").doesNotContain("printf", "other");
        tx.executeWithoutResult(s -> subscribe.call(args));
        var grant = grant();
        assertThat(grant.path("sessionId").asText()).isEqualTo(context.sessionId());
        assertThat(grant.path("endpoint").isNull()).isTrue();
        assertThat(grant.path("probeId").asLong()).isEqualTo(id);
        assertThat(grant.path("metric").asText()).isEqualTo("queue");
        assertThat(number("SELECT COUNT(*) FROM monitor_subscription_change WHERE action='AI_SUBSCRIBE'")).isOne();
        var untrusted = mapper.valueToTree(selected);
        for (String field : List.of("allowShell", "planIds", "notifyChannels", "version", "rawResults")) {
            var mutated = ((com.fasterxml.jackson.databind.node.ObjectNode) untrusted).deepCopy().put(field, true);
            assertThatThrownBy(() -> mapper.treeToValue(mutated, Input.class)).isInstanceOf(Exception.class);
        }
        jdbc.update("UPDATE ai_ops_start SET status='CANCELLED'");
        assertThatThrownBy(() -> tx.execute(s -> subscribe.call(args))).hasRootCauseMessage("AI_OPS_SESSION_SCOPE_UNAVAILABLE");
        assertThat(names(context)).isEmpty();
    }

    @Test
    void exactNetworkTransportAndVersionAreRequiredAndReplaysPreserveManualProvenance() {
        var http = network("http", ENDPOINT, "HTTP", "status_code", "code", null, null);
        long id = networkProbe("HTTP", ENDPOINT, "{\"expectedStatus\":204}");
        assertThat(preview(1, http).reused()).isOne();
        for (String bad : List.of("{\"url\":\"https://elsewhere.example/\"}", "{\"connectionMode\":\"REUSE\"}",
                "{\"headers\":{\"Authorization\":\"secret\"}}", "{\"expectedStatus\":200}{}")) {
            jdbc.update("UPDATE monitor_probe SET config_json=? WHERE id=?", bad, id);
            assertThat(preview(1, http).reused()).isZero();
        }
        jdbc.update("UPDATE monitor_probe SET config_json=NULL,version=1 WHERE id=?", id);
        var stale = network("selected", ENDPOINT, "HTTP", "status_code", "code", id, 0L);
        assertThatThrownBy(() -> apply(1, stale)).hasMessage("MONITOR_PROBE_CHANGED");
        var manual = apply(1, http);
        var repeat = network("ai", ENDPOINT, "HTTP", "status_code", "code", null, null);
        var existing = tx.execute(s -> decisions.subscribe(context, repeat));
        assertThat(existing.items().get(0).triggerId()).isEqualTo(manual.items().get(0).triggerId());
        assertThat(number("SELECT COUNT(*) FROM monitor_subscription_change WHERE action='AI_SUBSCRIBE'")).isZero();
        var tcp = network("tcp", "db.example:5432", "TCP", "success_percent", "%", null, null);
        long tcpId = networkProbe("TCP", "db.example", "{\"port\":5433}");
        assertThat(preview(1, tcp).reused()).isZero();
        jdbc.update("UPDATE monitor_probe SET config_json=? WHERE id=?", "{\"port\":5432,\"attempts\":3}", tcpId);
        tx.executeWithoutResult(s -> decisions.subscribe(context, tcp));
        assertThat(grant().path("endpoint").asText()).isEqualTo("db.example:5432");
        var sub = store.optional("SELECT * FROM monitor_subscription WHERE authorized_metric='success_percent'",
                MonitorBindings::subscription).orElseThrow();
        var plan = store.plan(1, false);
        assertThat(MonitorAiBinding.allowed(store, plan, sub, tcpId, 0)).isTrue();
        assertThat(MonitorAiBinding.allowed(store, plan, sub, tcpId, 1)).isFalse();
        assertThat(number("SELECT COUNT(*) FROM monitor_subscription WHERE agent_id IS NOT NULL")).isZero();
        assertThatThrownBy(() -> decisions.search(context, network("path", ENDPOINT.toLowerCase(Locale.ROOT), "HTTP",
                "status_code", "code", id, 1L))).hasMessage("AI_OPS_SESSION_SCOPE_UNAVAILABLE");
    }

    private ToolCallback tool(String name) {
        return Arrays.stream(tools.operationsCallbacks(context)).filter(t -> name.equals(t.getToolDefinition().name()))
                .findFirst().orElseThrow();
    }

    private List<String> names(AiToolContext actor) {
        return Arrays.stream(tools.operationsCallbacks(actor)).map(t -> t.getToolDefinition().name()).toList();
    }

    private JsonNode grant() {
        return store.read(jdbc.queryForObject("""
                SELECT snapshot_json FROM monitor_subscription_change WHERE action='AI_SUBSCRIBE'
                """, String.class), JsonNode.class);
    }

    private long shellProbe() {
        return store.insert("""
                INSERT INTO monitor_probe(name,kind,target,target_agent_id,target_generation,created_by,interval_seconds,
                    timeout_seconds,script_content,result_contract_json,consume_shell_version)
                VALUES('secret','SHELL','a','a',3,71,60,5,?,?,1)
                """, SCRIPT, CONTRACT);
    }

    private long networkProbe(String kind, String target, String config) {
        return store.insert("""
                INSERT INTO monitor_probe(name,kind,target,config_json,created_by,interval_seconds,timeout_seconds)
                VALUES('endpoint',?,?,?,71,60,10)
                """, kind, target, config);
    }

    private static Input heartbeat(String key, String host, double threshold) {
        return new Input(key, null, null, "agent", host, "HEARTBEAT", "HOST", 60, "%", null, null, null,
                "CPU", "cpu_percent", "GT", threshold, 1, null, 1, true);
    }

    private static Input shell(String key, String script, int interval, int timeout, String unit, Long id, Long version) {
        return new Input(key, id, version, "agent", "a", "SHELL", null, interval, unit, timeout, script, null,
                "Queue", "queue", "GT", 20., 1, null, 1, true);
    }

    private static Input network(String key, String target, String kind, String metric, String unit, Long id, Long version) {
        return new Input(key, id, version, "network", target, kind, null, 60, unit, 10, null, null,
                "Check", metric, "GT", 400., 1, null, 1, true);
    }

    private long number(String sql) {
        return jdbc.queryForObject(sql, Long.class);
    }

    private Result apply(long plan, Input input) {
        return tx.execute(s -> api.apply(plan, input, OWNER).getData());
    }

    private Result preview(long plan, Input input) {
        return tx.execute(s -> api.preview(plan, input, OWNER).getData());
    }
}
