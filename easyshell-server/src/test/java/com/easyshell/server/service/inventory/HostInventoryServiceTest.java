package com.easyshell.server.service.inventory;

import com.easyshell.server.ai.model.entity.HostSoftwareInventory;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.repository.HostSoftwareInventoryRepository;
import com.easyshell.server.ai.resource.ResourceScope;
import com.easyshell.server.ai.resource.ResourceType;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.ai.tool.scope.HostSelection;
import com.easyshell.server.ai.tool.scope.ScopedSoftwareInventoryTools;
import com.easyshell.server.ai.tool.scope.ScopedToolAccess;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.JobResultRequest;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.JobSendLedger;
import com.easyshell.server.support.TemplateH2Database;
import com.easyshell.server.websocket.AgentWebSocketHandler;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import static com.easyshell.server.service.inventory.HostInventoryAssetService.*;
import static com.easyshell.server.service.inventory.HostInventoryService.RunStatus.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "easyshell.host-inventory.sweep-delay-ms=600000", "spring.jpa.hibernate.ddl-auto=none"
})
@ActiveProfiles("test")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class HostInventoryServiceTest {
    private static final long ACTOR = 8935;
    private static final String CONNECTION = "inventory-test";
    private static final Evidence EVIDENCE = new Evidence("chat_test", "task_evidence");

    @Autowired HostInventoryService inventory;
    @Autowired HostInventoryAssetService assets;
    @Autowired HostSoftwareInventoryRepository previousInventory;
    @Autowired ObjectMapper mapper;
    @Autowired SensitiveDataFilter dataFilter;
    @Autowired JobSendLedger ledger;
    @Autowired JdbcTemplate jdbc;
    @MockitoBean AgentWebSocketHandler socket;
    @MockitoBean StringRedisTemplate redis;

    private String host;

    @DynamicPropertySource
    static void testDatabase(DynamicPropertyRegistry registry) {
        String url = TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        registry.add("spring.datasource.url", () -> url);
    }

    @BeforeEach
    void host() {
        host = "inventory-" + UUID.randomUUID();
        jdbc.update("""
                INSERT INTO sys_user (id,username,password,role,status) VALUES (?,'inventory-user','hash','USER',1)
                ON DUPLICATE KEY UPDATE status=1
                """, ACTOR);
        jdbc.update("INSERT INTO agent (id,hostname,ip,status) VALUES (?,?,?,1)", host, host, "192.0.2.71");
        jdbc.update("INSERT INTO host_identity (agent_id,generation,active) VALUES (?,1,1)", host);
        when(socket.dispatchJobDetailed(eq(host), any(), eq(HostInventoryProbe.SCRIPT),
                eq(HostInventoryProbe.TIMEOUT_SECONDS), eq(1L), eq(false)))
                .thenReturn(AgentWebSocketHandler.DispatchResult.sent());
    }

    @Test
    void keepsLatestValidSameGenerationSnapshotAcrossRejectedAndOutOfOrderResults() {
        String older = inventory.collect(host, ACTOR);
        String newer = inventory.collect(host, ACTOR);
        String unverified = job(newer);
        jdbc.update("UPDATE job SET output=? WHERE id=?", HostInventoryProbeTest.frame("unverified"), unverified);
        inventory.collectReady();
        assertThat(inventory.read(host, ACTOR, newer).run().status()).isEqualTo(PENDING);
        assertThat(inventory.read(host, ACTOR, null).snapshot()).isNull();

        String observed = openReceipt(newer);
        assertThat(ledger.result(result(observed, HostInventoryProbeTest.frame("rolling")), host, 1L, "foreign")).isFalse();
        ledger.unknown(observed);
        inventory.collectReady();
        assertThat(inventory.read(host, ACTOR, newer).run().status()).isEqualTo(UNKNOWN);
        assertThat(ledger.result(result(observed, HostInventoryProbeTest.frame("rolling")), host, 1L, CONNECTION)).isTrue();
        jdbc.update("UPDATE job SET output=? WHERE id=?", HostInventoryProbeTest.frame("mutable-job"), observed);
        inventory.collectReady();
        report(older, HostInventoryProbeTest.frame("older"));
        assertThat(inventory.read(host, ACTOR, older).run().status()).isEqualTo(COMPLETED);
        assertThat(inventory.read(host, ACTOR, null).snapshot().taskId()).isEqualTo(newer);
        assertThat(inventory.read(host, ACTOR, null).snapshot().sections().get(0).items().get(0).name())
                .isEqualTo("rolling");

        String malformed = inventory.collect(host, ACTOR);
        report(malformed, "EASYSHELL_HOST_INVENTORY|1");
        assertThat(inventory.read(host, ACTOR, malformed).run().status()).isEqualTo(FAILED);
        assertThat(inventory.read(host, ACTOR, null).snapshot().taskId()).isEqualTo(newer);

        String altered = inventory.collect(host, ACTOR);
        jdbc.update("UPDATE task SET script_type='python' WHERE id=?", altered);
        report(altered, HostInventoryProbeTest.frame("wrong-interpreter"));
        assertThat(inventory.read(host, ACTOR, altered).run().status()).isEqualTo(FAILED);
        assertThat(inventory.read(host, ACTOR, null).snapshot().taskId()).isEqualTo(newer);

        String stale = inventory.collect(host, ACTOR);
        String staleJob = openReceipt(stale);
        assertThat(ledger.result(result(staleJob, HostInventoryProbeTest.frame("stale")), host, 1L, CONNECTION)).isTrue();
        jdbc.update("UPDATE host_identity SET generation=2 WHERE agent_id=?", host);
        inventory.collectReady();
        assertThat(inventory.read(host, ACTOR, stale).run().status()).isEqualTo(UNKNOWN);
        assertThat(inventory.read(host, ACTOR, null).snapshot()).isNull();
        assertThatThrownBy(() -> assets.page(host, 1, ACTOR, null, 10)).isInstanceOf(BusinessException.class);
    }

    @Test
    void onlyCompleteCoverageCanReplaceTrustedDataIncludingWithExplicitEmpty() {
        String empty = HostInventoryProbeTest.frame("rolling")
                .replace("ITEM|rolling|12|\nEND|OS|COMPLETE|1", "END|OS|UNSUPPORTED|0")
                .replace("END|PROCESS|UNSUPPORTED|0", "END|PROCESS|COMPLETE|0");
        String full = empty.replace("END|PROCESS|COMPLETE|0", "ITEM|not-redis-server||17\nEND|PROCESS|COMPLETE|1");
        jdbc.update("INSERT INTO tag(name,color) VALUES(?, '#123456')", host);
        jdbc.update("INSERT INTO agent_tag(agent_id,tag_id,created_at) SELECT ?,id,CURRENT_TIMESTAMP FROM tag WHERE name=?", host, host);
        var historical = new HostSoftwareInventory();
        historical.setAgentId(host);
        historical.setSoftwareName("historical");
        historical.setSoftwareType("runtime");
        historical.setDetectedAt(LocalDateTime.now());
        previousInventory.save(historical);

        String initial = inventory.collect(host, ACTOR);
        report(initial, full);
        var trusted = inventory.read(host, ACTOR, initial);
        assertThat(trusted.run().status()).isEqualTo(COMPLETED);
        assertThat(trusted.entries()).extracting(Entry::name).containsExactly("not-redis-server");
        assertThat(trusted.previousEntries()).extracting(PreviousEntry::name).containsExactly("historical");
        for (String invalid : List.of(
                full.replace("EASYSHELL_HOST_INVENTORY_END|1\n", ""),
                full.replace("||17", "||invalid"),
                full.replace("SECTION|PROCESS", "SECTION|PROCESS\nSECTION|PROCESS"),
                full.replace("PROCESS|COMPLETE|1", "PROCESS|LIMITED|1"),
                full.replace("PROCESS|COMPLETE|1", "PROCESS|COMPLETE|0"),
                full.replace("DOCKER|UNSUPPORTED|0", "DOCKER|FAILED|0"),
                empty.replace("PROCESS|COMPLETE|0", "PROCESS|UNSUPPORTED|0"),
                HostInventoryProbeTest.frame("unobserved-processes"))) {
            String task = inventory.collect(host, ACTOR);
            report(task, invalid);
            var rejected = inventory.read(host, ACTOR, task);
            assertThat(rejected.run().status()).isEqualTo(FAILED);
            assertThat(rejected.snapshot()).isEqualTo(trusted.snapshot());
            assertThat(rejected.entries()).isEqualTo(trusted.entries());
        }
        for (String coverage : new String[]{null, "MISSING", "TRUNCATED"}) {
            String task = inventory.collect(host, ACTOR);
            var result = result(openReceipt(task), empty);
            result.setOutputCoverage(coverage);
            assertThat(ledger.result(result, host, 1L, CONNECTION)).isTrue();
            inventory.collectReady();
            var rejected = inventory.read(host, ACTOR, task);
            assertThat(rejected.run().status()).isEqualTo(FAILED);
            assertThat(rejected.snapshot()).isEqualTo(trusted.snapshot());
        }

        String task = inventory.collect(host, ACTOR);
        report(task, empty);
        var cleared = inventory.read(host, ACTOR, task);
        assertThat(cleared.run().status()).isEqualTo(COMPLETED);
        assertThat(cleared.snapshot().taskId()).isEqualTo(task);
        assertThat(cleared.entries()).isEmpty();
        assertThat(cleared.previousEntries()).isEqualTo(trusted.previousEntries());
        assertThat(jdbc.queryForList("SELECT t.name FROM tag t JOIN agent_tag a ON a.tag_id=t.id WHERE a.agent_id=?",
                String.class, host)).containsExactly(host);
    }

    @Test
    void rejectsWrongOwnerTimeoutAndLateSuccessAfterLocalFailure() {
        jdbc.update("INSERT INTO sys_user (id,username,password,role,status) VALUES (?,'inventory-other','hash','USER',1)",
                ACTOR + 1);
        String initial = inventory.collect(host, ACTOR);
        report(initial, HostInventoryProbeTest.frame("trusted"));
        for (String failure : List.of("owner", "timeout", "localTimeout", "exit")) {
            String task = inventory.collect(host, ACTOR);
            String job = openReceipt(task);
            var result = result(job, HostInventoryProbeTest.frame("rejected"));
            switch (failure) {
                case "owner" -> jdbc.update("UPDATE host_inventory_run SET actor_id=? WHERE task_id=?", ACTOR + 1, task);
                case "timeout" -> result.setStatus(4);
                case "localTimeout" -> jdbc.update("UPDATE job SET status=4,finished_at=CURRENT_TIMESTAMP WHERE id=?", job);
                case "exit" -> result.setExitCode(1);
            }
            assertThat(ledger.result(result, host, 1L, CONNECTION)).isTrue();
            inventory.collectReady();
            var view = inventory.read(host, ACTOR, task);
            assertThat(view.run().status()).as(failure).isEqualTo(FAILED);
            assertThat(view.snapshot().taskId()).isEqualTo(initial);
        }
    }

    @Test
    void overlaysAreVersionedAndAuditedAndDoNotReviveOnRediscovery() {
        report(inventory.collect(host, ACTOR), HostInventoryProbeTest.frame("rolling"));
        var automatic = assets.page(host, 1, ACTOR, null, 10).entries().get(0);
        assertThat(automatic.id()).startsWith("os:");
        assertThat(automatic.createdOrigin()).isEqualTo(Origin.AUTOMATIC);
        var curated = assets.update(host, 1, ACTOR, Origin.AI, automatic.id(), automatic.revision(),
                new EntryInput(Kind.OS, "curated distribution", "12", null), EVIDENCE);
        assertThat(assets.page(host, 1, ACTOR, null, 10, new Search("rolling", null, null, null, null)).entries()).isEmpty();
        assertThat(assets.page(host, 1, ACTOR, null, 10, new Search("CURATED", null, "12", Kind.OS, FilterSource.AI))
                .entries()).containsExactly(curated);
        assertThat(curated.evidence()).isEqualTo(EVIDENCE);
        assertThat(assets.readEntry(host, 1, ACTOR, curated.id(), curated.revision())).isEqualTo(curated);
        assertThatThrownBy(() -> assets.readEntry(host, 1, ACTOR, curated.id(), automatic.revision()))
                .isInstanceOfSatisfying(BusinessException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo("INVENTORY_ENTRY_CHANGED"));
        assertThatThrownBy(() -> assets.delete(host, 1, ACTOR, Origin.AI, automatic.id(), automatic.revision(), EVIDENCE))
                .isInstanceOfSatisfying(BusinessException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo("INVENTORY_ENTRY_CHANGED"));

        assertThatThrownBy(() -> assets.delete(host, 1, ACTOR, Origin.AI, curated.id(), curated.revision(), EVIDENCE))
                .isInstanceOfSatisfying(BusinessException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo("INVENTORY_HUMAN_REVIEW_REQUIRED"));
        var deleted = assets.delete(host, 1, ACTOR, Origin.AI, curated.id(), curated.revision(),
                new Evidence("chat_test", null), true);
        report(inventory.collect(host, ACTOR), HostInventoryProbeTest.frame("rolling"));
        var rediscovered = assets.page(host, 1, ACTOR, null, 10).entries().get(0);
        assertThat(rediscovered.id()).isEqualTo(curated.id());
        assertThat(rediscovered.name()).isEqualTo("curated distribution");
        assertThat(rediscovered.deleted()).isTrue();
        assertThat(rediscovered.rediscovered()).isTrue();
        var restored = assets.restore(host, 1, ACTOR, curated.id(), deleted.revision());
        assertThat(restored.deleted()).isFalse();
        assertThat(restored.confirmed()).isTrue();
        assertThatThrownBy(() -> assets.delete(host, 1, ACTOR, Origin.AI, restored.id(), restored.revision(), EVIDENCE))
                .isInstanceOfSatisfying(BusinessException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo("INVENTORY_HUMAN_REVIEW_REQUIRED"));
        assertThat(jdbc.queryForList("""
                SELECT action FROM host_inventory_entry_audit WHERE agent_id=? AND entry_id=? ORDER BY revision
                """, String.class, host, curated.id())).containsExactly("UPDATE", "DELETE", "RESTORE");

        var independent = assets.create(host, 1, ACTOR, Origin.AI, new EntryInput(Kind.SOFTWARE, "unknown", null, null),
                EVIDENCE);
        assertThat(assets.create(host, 1, ACTOR, Origin.AI, new EntryInput(Kind.SOFTWARE, "unknown", null, null),
                EVIDENCE)).isEqualTo(independent);
        assertThatThrownBy(() -> assets.create(host, 1, ACTOR, Origin.AI,
                new EntryInput(Kind.OS, "CURATED DISTRIBUTION", "99", null), EVIDENCE))
                .isInstanceOfSatisfying(BusinessException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo("INVENTORY_ENTRY_EXISTS"));
        var firstPage = assets.page(host, 1, ACTOR, null, 1);
        assertThat(firstPage.entries()).extracting(Entry::id).containsExactly(restored.id());
        assertThat(firstPage.nextCursor()).isEqualTo(restored.id());
        assertThat(assets.page(host, 1, ACTOR, firstPage.nextCursor(), 1).entries()).containsExactly(independent);

        var changed = assets.update(host, 1, ACTOR, Origin.AI, restored.id(), restored.revision(),
                new EntryInput(Kind.OS, "curated distribution", "13", null), EVIDENCE, true);
        assertThat(changed.updatedOrigin()).isEqualTo(Origin.AI);
        assertThat(changed.confirmed()).isTrue();
        assertThat(assets.delete(host, 1, ACTOR, Origin.AI, changed.id(), changed.revision(),
                new Evidence("chat_test", null), true).deleted()).isTrue();
        assertThat(jdbc.queryForList("""
                SELECT chat_approved FROM host_inventory_entry_audit WHERE agent_id=? AND entry_id=? ORDER BY revision
                """, Boolean.class, host, curated.id())).containsExactly(false, true, false, true, true);
    }

    @Test
    void searchesBeforePaginationAndContinuesFromCurrentThroughHistoricalMatches() throws Exception {
        for (int i = 0; i < 102; i++) {
            assets.create(host, 1, ACTOR, Origin.HUMAN, new EntryInput(Kind.OS, "unrelated-" + i, null, null), null);
        }
        var current = assets.create(host, 1, ACTOR, Origin.HUMAN,
                new EntryInput(Kind.SOFTWARE, "Current tool", "1", "Contains ZED_%"), null);
        for (String name : new String[]{"Zed_% previous one", "Zed_% previous two"}) {
            var item = new HostSoftwareInventory();
            item.setAgentId(host);
            item.setSoftwareName(name);
            item.setSoftwareType("runtime");
            item.setDetectedAt(LocalDateTime.now());
            previousInventory.save(item);
        }
        var search = new Search("zed_%", null, null, Kind.SOFTWARE, null);
        var page = assets.page(host, 1, ACTOR, null, 1, search);
        assertThat(page.entries()).containsExactly(current);
        assertThat(page.previousEntries()).isEmpty();
        var next = assets.page(host, 1, ACTOR, page.nextCursor(), 1, search);
        assertThat(next.entries()).isEmpty();
        assertThat(next.previousEntries()).extracting(PreviousEntry::name).containsExactly("Zed_% previous one");
        var last = assets.page(host, 1, ACTOR, next.nextCursor(), 1, search);
        assertThat(last.previousEntries()).extracting(PreviousEntry::name).containsExactly("Zed_% previous two");
        assertThat(last.nextCursor()).isNull();
        var historical = assets.page(host, 1, ACTOR, null, 10, new Search(null, "previous", null, null, FilterSource.PREVIOUS));
        assertThat(historical.entries()).isEmpty();
        assertThat(historical.previousEntries()).hasSize(2);

        var scope = new ResourceScope("inventory-chat-host", ResourceType.HOST, host, 1, ACTOR, "192.0.2.1",
                List.of(new ResourceScope.HostTarget(host, 1)));
        var context = new AiToolContext(ACTOR, "192.0.2.1", "inventory-chat",
                new AiToolContext.Hosts(new HostSelection(List.of(scope))));
        var run = mock(OrchestrationRun.class);
        when(run.hasEventEmitter()).thenReturn(true);
        when(run.matchesInteractiveToolContext(context)).thenReturn(true);
        var tools = new ScopedSoftwareInventoryTools(new ScopedToolAccess(mock(LiteUserAccess.class), proof -> proof),
                assets, null, null, null, mapper, dataFilter);
        var callback = Arrays.stream(tools.callbacks(context, run))
                .filter(tool -> tool.getToolDefinition().name().equals("listSoftwareInventory")).findFirst().orElseThrow();
        var answer = mapper.readTree(callback.call("""
                {"query":"zed_%","kind":"SOFTWARE","source":"PREVIOUS"}
                """));
        assertThat(answer.get("entries").size()).isZero();
        assertThat(answer.get("previousEntries").size()).isEqualTo(2);
        assertThat(answer.get("previousEntries").get(0).get("name").asText()).isEqualTo("Zed_% previous one");
        assertThat(answer.toString()).doesNotContain("unrelated-");
    }

    private void report(String task, String output) {
        String job = openReceipt(task);
        assertThat(ledger.result(result(job, output), host, 1L, CONNECTION)).isTrue();
        inventory.collectReady();
    }

    private String openReceipt(String task) {
        String job = job(task);
        assertThat(ledger.start(job, host, 1L, CONNECTION, "LEGACY", false,
                HostInventoryProbe.TIMEOUT_SECONDS)).isNotBlank();
        return job;
    }

    private String job(String task) {
        return jdbc.queryForObject("SELECT job_id FROM host_inventory_run WHERE task_id=?", String.class, task);
    }

    private JobResultRequest result(String job, String output) {
        return new JobResultRequest(job, host, 2, 0, output, null, "COMPLETE");
    }
}
