package com.easyshell.server.ai.activity;

import com.easyshell.server.ai.resource.ResourceScope;
import com.easyshell.server.ai.resource.ResourceType;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.time.StorageTime;
import com.easyshell.server.model.dto.DispatchProvenance;
import com.easyshell.server.model.dto.DispatchSource;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.DispatchProvenanceCodec;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementCreator;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SecuritySiteRecordsTest {
    private static final long ALICE = 801L;
    private static final long BOB = 802L;
    private static final String PRIVATE = "PRIVATE_MATERIAL";
    private static final String SESSION = PRIVATE + "-session";
    private static final List<String> DOMAINS = List.of("SECURITY_FINDING", "SECURITY_REPORT", "SECURITY_SCAN");
    private static final Instant NOW = Instant.parse("2026-12-15T01:00:00Z");
    private static final LocalDateTime FROM = StorageTime.parse("2026-12-13T16:00:00Z");
    private static final LocalDateTime TO = FROM.plusDays(1);
    private static final LocalDateTime AT = StorageTime.parse("2026-12-14T01:00:00.123456Z");
    private final DispatchProvenanceCodec codec = new DispatchProvenanceCodec();
    private final ObjectMapper json = new ObjectMapper();
    private JdbcTemplate db;
    private SiteRecords site;
    private int batches;

    @BeforeEach
    void create() {
        var source = new DriverManagerDataSource(TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
        db = new JdbcTemplate(source) {
            @Override
            public void query(PreparedStatementCreator creator, RowCallbackHandler handler) {
                batches++;
                super.query(creator, handler);
            }
        };
        db.update("""
                INSERT INTO sys_user(id,username,password,role,status)
                VALUES(801,'alice','PRIVATE_MATERIAL','viewer',1),(802,'bob','PRIVATE_MATERIAL','viewer',1)
                """);
        var users = mock(UserRepository.class);
        when(users.findById(anyLong())).thenAnswer(call -> {
            Long id = call.getArgument(0);
            var user = new User();
            user.setId(id);
            user.setStatus(db.queryForObject("SELECT status FROM sys_user WHERE id=?", Integer.class, id));
            return Optional.of(user);
        });
        site = new SiteRecords(new LiteUserAccess(users), new DataSourceTransactionManager(source),
                List.of(new SecurityScanReader(db, codec), new SecurityFindingReader(db), new SecurityReportReader(db)),
                Clock.fixed(NOW, ZoneOffset.UTC), "Asia/Shanghai");
    }

    @AfterEach
    void shutdown() { db.execute("SHUTDOWN"); }

    @Test
    void siteWideDateBoundariesStablePagesAndOneTitleLookupPerDomain() {
        seed(1, FROM, 1);
        seed(2, TO.minusNanos(1000), 1);
        seed(3, TO, 1);
        seed(4, FROM.minusNanos(1000), 1);
        seed(5, FROM, 1);
        assertThat(site.domains(BOB)).extracting(SiteRecordReader.Domain::domain).containsExactlyElementsOf(DOMAINS);
        for (var domain : DOMAINS) {
            var prefix = domain.toLowerCase(Locale.ROOT) + ":";
            var page = search(domain, Map.of());
            assertThat(page.at("/counts/total").longValue()).isEqualTo(3);
            assertThat(page.path("from").asText()).isEqualTo("2026-12-13T16:00:00Z");
            assertThat(page.path("toExclusive").asText()).isEqualTo("2026-12-14T16:00:00Z");
            assertThat(page.at("/items/0/startedAt").asText()).isEqualTo("2026-12-14T15:59:59.999999Z");
            assertThat(page.at("/items/0/ref").asText()).isEqualTo(prefix + 2);
            var first = search(domain, Map.of("limit", 2));
            assertThat(first.at("/items/1/ref").asText()).isEqualTo(prefix + 5);
            var last = search(domain, Map.of("limit", 2, "cursor", first.path("nextCursor").asText()));
            assertThat(last.at("/items/0/ref").asText()).isEqualTo(prefix + 1);
            assertThat(last.at("/counts/total").longValue()).isEqualTo(3);
            assertThat(last.path("nextCursor").isNull()).isTrue();

            var detail = read(prefix + 1);
            assertThat(detail).isEqualTo(shared(site.read(ALICE, prefix + 1, SiteReadContext.Origin.USER_API)));
            assertThat(detail.path("scope").asText()).isEqualTo("SITE");
            assertThatThrownBy(() -> site.read(BOB, prefix + 999)).isInstanceOf(BusinessException.class);
            var refs = Set.of(prefix + 1, prefix + 2, prefix + "01", prefix + "1~next", prefix + 999);
            batches = 0;
            var titles = site.visibleTitles(BOB, refs);
            assertThat(batches).isOne();
            assertThat(titles).containsOnlyKeys(prefix + 1, prefix + 2)
                    .containsEntry(prefix + 1, detail.path("title").asText());
            assertThat(titles).isEqualTo(site.visibleTitles(ALICE, refs));
            shared(titles);
            shared(site.projections(BOB, domain, Set.of(prefix + 1, prefix + 2)));
        }
        db.update("UPDATE sys_user SET status=0 WHERE id=802");
        assertThatThrownBy(() -> site.visibleTitles(BOB, Set.of("security_scan:1"))).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> site.read(BOB, "security_finding:1")).isInstanceOf(BusinessException.class);
    }

    @Test
    void oneFrozenPairMustMatchEvenAfterReinstallationAndDuplicateNamesAreAmbiguous() {
        seed(1, AT, 1);
        seed(2, AT, 2);
        db.update("INSERT INTO host_security_scan_target(scan_id,agent_id,generation) VALUES(1,'h2',2)");
        db.update("INSERT INTO host_identity(agent_id,generation,active) VALUES('h1',2,1),('h2',2,1)");
        db.update("INSERT INTO agent(id,status,hostname,ip) VALUES('h1',1,'current','192.0.2.1'),('h2',1,'other','192.0.2.2')");
        for (var domain : DOMAINS) {
            String prefix = domain.toLowerCase(Locale.ROOT) + ":";
            assertThat(search(domain, Map.of("host", "h1")).at("/counts/total").longValue()).isEqualTo(2);
            var current = search(domain, Map.of("host", "current"));
            assertThat(current.at("/counts/total").longValue()).isEqualTo(1);
            assertThat(current.at("/items/0/ref").asText()).isEqualTo(prefix + 2);
            assertThat(current.path("generation").longValue()).isEqualTo(2);
            var old = search(domain, Map.of("host", "h1", "generation", 1));
            assertThat(old.at("/counts/total").longValue()).isEqualTo(1);
            assertThat(old.at("/items/0/ref").asText()).isEqualTo(prefix + 1);
            assertThat(search(domain, Map.of("host", "h2", "generation", 1)).at("/counts/total").asLong(-1)).isZero();
            assertThat(search(domain, Map.of("host", "current", "generation", 1)).at("/missing/total").asText())
                    .isEqualTo("HOST_NOT_RESOLVED");
        }
        db.update("UPDATE agent SET hostname='current' WHERE id='h2'");
        var ambiguous = search("SECURITY_REPORT", Map.of("host", "current"));
        assertThat(ambiguous.at("/missing/total").asText()).isEqualTo("AMBIGUOUS_HOST");
        assertThat(ambiguous.at("/counts/total").isNull()).isTrue();
        db.update("UPDATE host_identity SET active=0");
        assertThat(search("SECURITY_SCAN", Map.of("host", "h1", "generation", 1)).at("/counts/total").longValue()).isOne();
    }

    @Test
    void filtersReflectCurrentBusinessStatesAndNeverSubstituteTheViewerOrScanOwner() {
        seed(1, AT, 1);
        seed(2, AT, 2);
        db.update("UPDATE host_security_scan SET actor_user_id=802,scan_type='SCHEDULED',scheduled_task_id=31,status='WAITING' WHERE id=2");
        db.update("UPDATE host_security_finding SET created_by=802,disposition='RESOLVED',resolved_at=? WHERE id=2", TO);
        db.update("UPDATE host_security_report SET status='FAILED' WHERE id=2");
        var scan = search("SECURITY_SCAN", Map.of("operatorFilter", "ME", "planId", 31, "status", "WAITING"));
        assertThat(scan.at("/counts/total").longValue()).isOne();
        assertThat(scan.at("/items/0/executionPrincipal").longValue()).isEqualTo(BOB);
        assertThat(scan.at("/items/0/operatedBy").isMissingNode()).isTrue();
        assertThat(read("security_scan:1").path("operatedBy").longValue()).isEqualTo(ALICE);
        var finding = search("SECURITY_FINDING", Map.of("operatorFilter", "SPECIFIC", "operatorId", ALICE, "status", "OPEN"));
        assertThat(finding.at("/counts/total").longValue()).isOne();
        assertThat(finding.at("/items/0/createdBy").longValue()).isEqualTo(ALICE);
        assertThat(search("SECURITY_REPORT", Map.of("status", "FAILED")).at("/counts/total").longValue()).isOne();
        assertThat(read("security_finding:2").path("resolvedAt").asText()).isEqualTo("2026-12-14T16:00:00Z");
        for (var domain : DOMAINS) {
            reject(domain, Map.of("status", "ARBITRARY"));
            reject(domain, Map.of("basis", "CURRENT"));
            reject(domain, Map.of("generation", 1));
            reject(domain, Map.of("probeId", 1));
            reject(domain, Map.of("groupBy", "INVESTIGATION_STATUS"));
        }
        reject("SECURITY_REPORT", Map.of("operatorFilter", "ME"));
        reject("SECURITY_FINDING", Map.of("planId", 31));
    }

    @Test
    void observationsCountDistinctFindingsAndBoundHistoryWithoutCrossingScope() {
        seed(1, AT, 1);
        seed(2, AT, 2);
        for (int i = 0; i < 14; i++) observe(1, 1, SESSION);
        observe(1, 2, SESSION);
        observe(1, 1, "unrelated");
        observe(2, 1, SESSION);
        db.update("""
                INSERT INTO host_security_edit(scan_id,finding_id,actor_user_id,session_id,edit_kind,
                        previous_version,current_version,reason,before_json,after_json,created_epoch_ms)
                VALUES(1,1,802,?,'FINDING',1,2,'PRIVATE_MATERIAL','PRIVATE_MATERIAL','PRIVATE_MATERIAL',?),
                      (2,1,801,?,'SCRIPT',1,2,'PRIVATE_MATERIAL',NULL,'PRIVATE_MATERIAL',?)
                """, SESSION, NOW.toEpochMilli(), SESSION, NOW.toEpochMilli());
        db.update("""
                INSERT INTO host_security_state_event(finding_id,from_disposition,to_disposition,
                        actor_user_id,source,reason,expected_version,created_at)
                VALUES(1,'OPEN','ACKNOWLEDGED',802,'USER','PRIVATE_MATERIAL',2,?)
                """, AT);
        db.update("UPDATE host_security_finding SET disposition='ACKNOWLEDGED',version=3 WHERE id=1");
        var scan = read("security_scan:1");
        assertThat(scan.path("findingCount").longValue()).isOne();
        assertThat(scan.path("targetsWithSuccessfulReceipt").asLong(-1)).isZero();
        assertThat(scan.at("/reports/0/ref").asText()).isEqualTo("security_report:1");
        var finding = read("security_finding:1");
        for (var detail : List.of(scan, finding)) {
            assertThat(detail.path("coverage").asText()).isEqualTo("PARTIAL");
            assertThat(detail.path("observationCount").longValue()).isEqualTo(14);
            assertThat(detail.path("observations").size()).isEqualTo(12);
            assertThat(detail.at("/missing/observations").asText()).isEqualTo("LIMIT_REACHED");
            assertThat(detail.at("/observations/0/observedAt").asText()).isEqualTo("2026-12-14T01:00:00.123456Z");
            assertThat(detail.at("/observations/0/receivedAt").asText()).isEqualTo("2026-12-14T01:00:02.123456Z");
            assertThat(detail.path("edits").size()).isOne();
            assertThat(detail.at("/edits/0/operatedBy").longValue()).isEqualTo(BOB);
            assertThat(detail.at("/edits/0/editedAt").asText()).isEqualTo(NOW.toString());
        }
        assertThat(finding.path("status").asText()).isEqualTo("ACKNOWLEDGED");
        assertThat(finding.path("confidence").asText()).isEqualTo("LIKELY");
        assertThat(finding.at("/dispositionEvents/0/operatedBy").longValue()).isEqualTo(BOB);
        assertThat(finding.at("/dispositionEvents/0/to").asText()).isEqualTo("ACKNOWLEDGED");
        assertThat(read("security_scan:2").path("findingCount").asLong(-1)).isZero();
    }

    @Test
    void renderClaimIsNotGenerationAndOnlyUnambiguousGenerationAuditSuppliesActor() {
        seed(1, AT, 1);
        db.update("UPDATE host_security_report SET status='RENDERING',generated_at=? WHERE id=1", AT);
        assertThat(read("security_report:1").has("generatedAt")).isFalse();
        assertThat(read("security_scan:1").at("/reports/0/generatedAt").isMissingNode()).isTrue();
        db.update("UPDATE host_security_report SET status='READY',generated_at=? WHERE id=1", TO);
        audit("SECURITY_REPORT_DOWNLOAD", ALICE);
        var ready = read("security_report:1");
        assertThat(ready.at("/missing/generatedById").asText()).isEqualTo("NOT_RECORDED");
        assertThat(ready.path("generatedAt").asText()).isEqualTo("2026-12-14T16:00:00Z");
        assertThat(ready.path("createdAt").asText()).isEqualTo("2026-12-14T01:00:00.123456Z");
        assertThat(ready.has("operatedBy")).isFalse();
        audit("SECURITY_REPORT_GENERATED", BOB);
        assertThat(read("security_report:1").path("generatedById").longValue()).isEqualTo(BOB);
        audit("SECURITY_REPORT_GENERATED", ALICE);
        assertThat(read("security_report:1").at("/missing/generatedById").asText()).isEqualTo("AMBIGUOUS_ACTOR");
        assertThat(search("SECURITY_REPORT", Map.of("status", "READY")).at("/counts/total").longValue()).isOne();
    }

    @Test
    void consumedApprovalSuccessfulInvocationJobAndReceiptAreIndependentFacts() {
        seed(1, AT, 1);
        assertThat(read("security_scan:1").path("executionStartedAt").isNull()).isTrue();
        db.update("UPDATE host_security_scan SET ai_run_id='PRIVATE_MATERIAL-new',started_at=?,status='RUNNING'", AT.plusSeconds(1));
        db.update("INSERT INTO host_security_scan_target(scan_id,agent_id,generation) VALUES(1,'h2',1)");
        task("executed", 1, SESSION, "h1");
        confirmation("ai_chat", "executed");
        bind("pending", true, ALICE, SESSION);
        var approved = read("security_scan:1");
        assertThat(approved.at("/dispatches/0/approvalStatus").asText()).isEqualTo("APPROVED");
        assertThat(approved.at("/dispatches/0/approvedBy").longValue()).isEqualTo(ALICE);
        assertThat(approved.at("/dispatches/0/sendAttempts").isMissingNode()).isTrue();
        assertThat(approved.path("targetsWithSuccessfulReceipt").asLong(-1)).isZero();
        db.update("UPDATE dispatch_confirmation SET consumed_at=?", AT);
        db.update("UPDATE job_send_attempt SET state='UNKNOWN'");
        db.update("UPDATE job SET status=2,exit_code=0");
        var unknown = read("security_scan:1");
        assertThat(unknown.at("/dispatches/0/unknownSends").longValue()).isOne();
        assertThat(unknown.at("/dispatches/0/receipts").asLong(-1)).isZero();
        assertThat(unknown.path("targetsWithSuccessfulReceipt").asLong(-1)).isZero();
        result("executed", 0);
        var detail = read("security_scan:1");
        assertThat(detail.path("executionStartedAt").asText()).isEqualTo("2026-12-14T01:00:01.123456Z");
        assertThat(detail.path("targetCount").longValue()).isEqualTo(2);
        assertThat(detail.path("targetsWithSuccessfulReceipt").longValue()).isOne();
        assertThat(detail.at("/targets/0/hostId").asText()).isEqualTo("h1");
        assertThat(detail.at("/targets/0/receiptAt").asText()).isEqualTo("2026-12-14T01:00:05.123456Z");
        assertThat(detail.at("/targets/1/successfulReceiptRecorded").asBoolean(true)).isFalse();
        assertThat(detail.at("/dispatches/0/successfulReceipts").longValue()).isOne();
        assertThat(detail.path("status").asText()).isEqualTo("RUNNING");
        task("second", 1, SESSION, "h1");
        result("second", 0);
        bind("second", false, ALICE, SESSION);
        assertThat(read("security_scan:1").path("targetsWithSuccessfulReceipt").longValue()).isOne();
    }

    @Test
    void incompleteEvidenceHasReasonsAndOnlyReportsProvenLowerBounds() {
        seed(1, AT, 1);
        seed(2, AT, 1);
        db.update("DELETE FROM host_security_scan_target WHERE scan_id=2");
        var empty = read("security_scan:2");
        assertThat(empty.at("/missing/targets").asText()).isEqualTo("NOT_RECORDED");
        assertThat(empty.path("targetCount").isNull()).isTrue();
        db.update("UPDATE host_security_scan_target SET state='COMPLETED' WHERE scan_id=1");
        var unproven = read("security_scan:1");
        assertThat(unproven.at("/missing/dispatchEvidence").asText()).isEqualTo("RECEIPT_UNAVAILABLE");
        assertThat(unproven.path("targetsWithSuccessfulReceipt").isNull()).isTrue();
        for (int i = 0; i < 13; i++) {
            String task = "batch-" + i;
            task(task, 1, SESSION, "h1");
            result(task, 0);
            bind(task, false, ALICE, SESSION);
        }
        var bounded = read("security_scan:1");
        assertThat(bounded.path("dispatches").size()).isEqualTo(12);
        assertThat(bounded.at("/missing/dispatches").asText()).isEqualTo("LIMIT_REACHED");
        assertThat(bounded.path("targetsWithSuccessfulReceipt").isNull()).isTrue();
        assertThat(bounded.path("minimumTargetsWithSuccessfulReceipt").longValue()).isOne();
    }

    @Test
    void wrongAttributionGenerationForeignBatchAndConflictingReceiptCannotProveCoverage() {
        seed(1, AT, 1);
        for (var task : List.of("wrong-actor", "wrong-session", "unfinished", "bad-exit")) {
            task(task, 1, SESSION, "h1");
            result(task, "bad-exit".equals(task) ? 1 : 0);
        }
        bind("wrong-actor", false, BOB, SESSION);
        bind("wrong-session", false, ALICE, "elsewhere");
        bind("unfinished", false, ALICE, SESSION);
        bind("bad-exit", false, ALICE, SESSION);
        var scan = read("security_scan:1");
        assertThat(scan.path("dispatches").size()).isOne();
        assertThat(scan.at("/dispatches/0/receipts").longValue()).isOne();
        assertThat(scan.path("targetsWithSuccessfulReceipt").asLong(-1)).isZero();
        task("other-generation", 2, SESSION, "h1");
        task("foreign", 1, SESSION, "h1", "outside");
        for (var task : List.of("other-generation", "foreign")) {
            result(task, 0);
            bind(task, false, ALICE, SESSION);
            var invalid = read("security_scan:1");
            assertThat(invalid.at("/missing/dispatchEvidence").asText()).isEqualTo("TARGET_MISMATCH");
            assertThat(invalid.path("targetsWithSuccessfulReceipt").isNull()).isTrue();
            assertThat(invalid.path("minimumTargetsWithSuccessfulReceipt").asLong(-1)).isZero();
            assertThat(invalid.toString()).doesNotContain("outside");
        }
        task("different-proof", 1, "elsewhere", "h1");
        result("different-proof", 0);
        bind("different-proof", false, ALICE, SESSION);
        assertThat(read("security_scan:1").path("minimumTargetsWithSuccessfulReceipt").asLong(-1)).isZero();
    }

    @Test
    void findingAttemptsKeepApplicationStateSeparateFromReceiptAndRejectOtherInstallations() {
        seed(1, AT, 1);
        db.update("""
                INSERT INTO host_security_script_version(id,finding_id,kind,version,content,sha256,coverage,created_by,created_at)
                VALUES(4,1,'VERIFY',3,'PRIVATE_MATERIAL',?,'FINDING',802,?)
                """, "a".repeat(64), AT);
        task("verification", 1, SESSION, "h1");
        result("verification", 0);
        confirmation("security_script", "verification");
        attempt(1, 1, "pending");
        var before = read("security_finding:1");
        assertThat(before.at("/attempts/0/approvalStatus").asText()).isEqualTo("APPROVED");
        assertThat(before.at("/attempts/0/receiptStatus").asText()).isEqualTo("UNCONFIRMED");
        assertThat(before.at("/attempts/0/reportedResultCode").isMissingNode()).isTrue();
        db.update("UPDATE dispatch_confirmation SET consumed_at=?", AT);
        var detail = read("security_finding:1");
        assertThat(detail.at("/scriptVersions/0/createdBy").longValue()).isEqualTo(BOB);
        assertThat(detail.at("/attempts/0/executionPrincipal").longValue()).isEqualTo(ALICE);
        assertThat(detail.at("/attempts/0/scriptVersion").intValue()).isEqualTo(3);
        assertThat(detail.at("/attempts/0/receiptStatus").asText()).isEqualTo("SUCCEEDED");
        assertThat(detail.at("/attempts/0/applyState").asText()).isEqualTo("LATE");
        assertThat(detail.at("/attempts/0/reportedResultCode").intValue()).isOne();
        assertThat(detail.path("status").asText()).isEqualTo("OPEN");
        assertThat(read("security_scan:1").path("targetsWithSuccessfulReceipt").asLong(-1)).isZero();
        task("new-installation", 2, SESSION, "h1");
        result("new-installation", 0);
        attempt(2, 1, "new-installation");
        attempt(3, 2, "new-installation");
        var stale = read("security_finding:1");
        assertThat(stale.path("attempts").size()).isEqualTo(2);
        assertThat(stale.at("/attempts/0/id").longValue()).isEqualTo(2);
        assertThat(stale.at("/attempts/0/receiptStatus").asText()).isEqualTo("UNCONFIRMED");
        assertThat(stale.at("/missing/receipts").asText()).isEqualTo("RECEIPT_UNAVAILABLE");
        task("conflicting", 1, SESSION, "h1");
        result("conflicting", 1);
        attempt(4, 1, "conflicting");
        var conflict = read("security_finding:1");
        assertThat(conflict.at("/attempts/0/receiptStatus").asText()).isEqualTo("UNCONFIRMED");
        assertThat(conflict.at("/attempts/0/reportedResultCode").isMissingNode()).isTrue();
    }

    private void attempt(int id, int generation, String task) {
        db.update("""
                INSERT INTO host_security_script_attempt(id,finding_id,finding_revision,script_version_id,script_sha256,
                        agent_id,generation,task_id,execution_state,result_code,result_summary,received_at,apply_state,idempotency_key)
                VALUES(?,1,1,4,?,'h1',?,?,'COMPLETED',1,'PRIVATE_MATERIAL',?,'LATE',?)
                """, id, "a".repeat(64), generation, task, AT, PRIVATE + id);
    }

    private void bind(String task, boolean pending, long actor, String session) {
        String invocation = PRIVATE + "-" + task;
        db.update("""
                INSERT INTO ai_resource_tool_call(invocation_id,intent_digest,state,created_at) VALUES(?,?,'STARTED',?)
                """, invocation, "a".repeat(64), AT);
        db.update("""
                INSERT INTO host_security_dispatch_evidence(invocation_id,scan_id,run_id,session_id,actor_user_id,task_id,pending_confirmation)
                VALUES(?,1,'PRIVATE_MATERIAL-old',?,?,?,?)
                """, invocation, session, actor, task, pending);
        if (!"unfinished".equals(task)) {
            db.update("UPDATE ai_resource_tool_call SET state='SUCCEEDED',result_text='PRIVATE_MATERIAL' WHERE invocation_id=?", invocation);
        }
    }

    private void confirmation(String source, String dispatched) {
        db.update("""
                INSERT INTO dispatch_confirmation(id,pending_task_id,submitted_by,submitted_username,source,script_type,
                        final_script,targets_json,script_preview,timeout_seconds,intent_hmac,risk_level,status,created_at,
                        expires_at,decided_by,decided_at,dispatched_task_id)
                VALUES('PRIVATE_MATERIAL','pending',801,'alice',?,'shell','PRIVATE_MATERIAL','[]','PRIVATE_MATERIAL',
                        60,'PRIVATE_MATERIAL','MEDIUM','approved',?,?,801,?,?)
                """, source, AT.minusSeconds(10), AT.plusMinutes(5), AT, dispatched);
    }

    private void task(String task, long generation, String session, String... hosts) {
        var proof = Arrays.stream(hosts).map(host -> new ResourceScope(PRIVATE + host, ResourceType.HOST, host,
                generation, ALICE, "local", List.of(new ResourceScope.HostTarget(host, generation)))).toList();
        var provenance = new DispatchProvenance(2, DispatchProvenance.Mode.HOST_SELECTION, ALICE,
                DispatchSource.chatSession(session, "local"), session, null, null, null, null, 0, 0, null, proof);
        db.update("""
                INSERT INTO task(id,name,status,timeout_seconds,script_type,script_content,created_by,started_at,provenance_json)
                VALUES(?,'PRIVATE_MATERIAL',2,60,'shell','PRIVATE_MATERIAL',801,?,?)
                """, task, AT, codec.encode(provenance));
        db.update("INSERT INTO task_target_snapshot(task_id,target_count,completed) VALUES(?,?,0)", task, hosts.length);
        for (var host : hosts) {
            db.update("INSERT INTO task_target_snapshot_item(task_id,agent_id,generation) VALUES(?,?,?)", task, host, generation);
        }
        db.update("UPDATE task_target_snapshot SET completed=1 WHERE task_id=?", task);
        db.update("""
                INSERT INTO job(id,task_id,agent_id,status,target_generation,bound_required,output)
                VALUES(?,?,'h1',0,?,TRUE,'PRIVATE_MATERIAL')
                """, "job-" + task, task, generation);
        db.update("""
                INSERT INTO job_send_attempt(job_id,attempt_id,task_id,agent_id,generation,connection_id,auth_kind,state,started_at,lease_until)
                VALUES(?,?,?,'h1',?,'PRIVATE_MATERIAL','BOUND','SEND_STARTED',?,?)
                """, "job-" + task, PRIVATE + task, task, generation, AT, AT.plusMinutes(1));
    }

    private void result(String task, int exit) {
        db.update("""
                UPDATE job_send_attempt SET state='RESULT',finished_at=?,result_status=2,result_exit_code=?,
                        result_output='PRIVATE_MATERIAL' WHERE task_id=?
                """, AT.plusSeconds(5), exit, task);
        db.update("UPDATE job SET status=2,exit_code=0 WHERE task_id=?", task);
    }

    private void seed(int id, LocalDateTime at, long generation) {
        db.update("""
                INSERT INTO host_security_scan(id,scan_type,actor_user_id,ai_session_id,submission_key_digest,
                    request_digest,status,request_snapshot_json,definition_snapshot_json,ai_run_id,ai_summary,created_at)
                VALUES(?,'MANUAL',801,?,?,'PRIVATE_MATERIAL','PENDING','PRIVATE_MATERIAL','PRIVATE_MATERIAL',
                    NULL,'PRIVATE_MATERIAL',?)
                """, id, SESSION, PRIVATE + id, at);
        db.update("INSERT INTO host_security_scan_target(scan_id,agent_id,generation) VALUES(?,'h1',?)", id, generation);
        db.update("""
                INSERT INTO host_security_finding(id,fingerprint,agent_id,generation,severity,type,confidence,title,
                    description,location,verification_json,first_seen_at,last_seen_at,created_by)
                VALUES(?,?,'h1',?,'HIGH','EXPOSURE','LIKELY','PRIVATE_MATERIAL','PRIVATE_MATERIAL',
                    '/private/path','PRIVATE_MATERIAL',?,?,801)
                """, id, PRIVATE + id, generation, at, TO.plusMinutes(1));
        db.update("""
                INSERT INTO host_security_report(id,scan_id,report_version,snapshot_json,snapshot_sha256,status,
                        file_key,renderer_version,created_at,last_error)
                VALUES(?,?,1,'PRIVATE_MATERIAL','PRIVATE_MATERIAL','PENDING','/private/path','PRIVATE_MATERIAL',?,'PRIVATE_MATERIAL')
                """, id, id, at);
    }

    private void observe(long scan, long finding, String session) {
        db.update("""
                INSERT INTO host_security_observation(scan_id,finding_id,session_id,source,evidence_summary,
                    observed_at,received_at,finding_revision,tool_call_id)
                VALUES(?,?,?,'AI','PRIVATE_MATERIAL',?,?,1,'PRIVATE_MATERIAL')
                """, scan, finding, session, AT, AT.plusSeconds(2));
    }

    private void audit(String action, long user) {
        db.update("""
                INSERT INTO audit_log(user_id,action,resource_type,resource_id,result,detail)
                VALUES(?,?,'host_security_report','1','success','PRIVATE_MATERIAL')
                """, user, action);
    }

    private JsonNode read(String ref) {
        return shared(site.read(BOB, ref));
    }

    private JsonNode search(String domain, Map<String, Object> options) {
        var input = new LinkedHashMap<>(options);
        input.put("domain", domain);
        return shared(site.search(BOB, input, null));
    }

    private void reject(String domain, Map<String, Object> options) {
        assertThatThrownBy(() -> search(domain, options)).isInstanceOf(BusinessException.class)
                .hasMessageContaining("INVALID_SITE_QUERY");
    }

    private JsonNode shared(Object result) {
        JsonNode value = json.valueToTree(result);
        assertThat(value.toString()).doesNotContain(PRIVATE, "/private/path", "192.0.2.", "sessionId", "fileKey",
                "resultSummary", "snapshotJson", "evidenceSummary", "scriptContent", "confirmationId", "jobId");
        return value;
    }
}
