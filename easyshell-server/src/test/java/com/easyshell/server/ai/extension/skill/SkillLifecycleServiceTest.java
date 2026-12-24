package com.easyshell.server.ai.extension.skill;

import com.easyshell.server.ai.extension.ExtensionController;
import com.easyshell.server.ai.extension.ExtensionService;
import com.easyshell.server.ai.extension.McpRemoteClient;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class SkillLifecycleServiceTest {
    private static final long ADMIN = 1L;
    private static final long READER = 2L;
    private static final long OTHER_ADMIN = 3L;
    private static final String NAME = "public-checklist";
    private static final String SOURCE = "https://example.test/catalog/";
    private static final String REF = "references/checks.md";
    private static final String SCRIPT = "scripts/check.py";
    private static final String CODE = "\ufeffdef main(input):\r\n\treturn '✓'  \r\n";

    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private ExtensionService registry;
    private SkillImportService imports;
    private SkillLifecycleService lifecycle;

    @BeforeEach
    void setUp() {
        var source = new DriverManagerDataSource(TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
        jdbc = new JdbcTemplate(source);
        var transactions = new DataSourceTransactionManager(source);
        tx = new TransactionTemplate(transactions);
        var users = mock(LiteUserAccess.class);
        when(users.requireActive(anyLong())).thenAnswer(invocation -> {
            var user = new User();
            user.setId(invocation.getArgument(0));
            user.setUsername("fixture");
            return user;
        });
        registry = new ExtensionService(jdbc, users, new ObjectMapper(), mock(AuditLogService.class),
                mock(McpRemoteClient.class), transactions, "");
        imports = mock(SkillImportService.class);
        lifecycle = new SkillLifecycleService(registry, imports);
    }

    @Test
    void archivesImmutableRevisionsAndRetiresTheInstallation() {
        String id = atomic(() -> registry.installSkill(ADMIN, manual("First draft", "1"))).id();
        assertThat(atomic(() -> registry.installSkill(ADMIN, manual("First draft", "1"))).id()).isEqualTo(id);
        var first = registry.skillSnapshot(ADMIN, id, 1);
        registry.setSkillPublished(ADMIN, id, 1, true);
        registry.setSkillDiscovery(ADMIN, id, 1, true);
        assertCode(409, () -> registry.uninstallSkill(ADMIN, id, 1));
        assertThat(registry.skillSnapshot(READER, id, 1)).isEqualTo(first);

        var next = atomic(() -> registry.updateManualSkill(ADMIN, id, 1, manual("Reviewed draft", "2")));
        assertThat(next.revision()).isEqualTo(2);
        assertThat(next.enabled()).isFalse();
        assertThat(registry.skillSnapshot(READER, id, 2).definitionJson()).contains("Reviewed draft");
        assertThat(next.approvalMode()).isEqualTo("EACH_CALL");
        assertThat(registry.skillSnapshot(ADMIN, id, 1)).isEqualTo(first);
        assertCode(409, () -> registry.setSkillPublished(ADMIN, id, 1, true));

        var restored = atomic(() -> registry.rollbackSkill(ADMIN, id, 2, 1));
        var snapshot = registry.skillSnapshot(ADMIN, id, restored.revision());
        assertThat(restored.revision()).isEqualTo(3);
        assertThat(snapshot.definitionJson()).isEqualTo(first.definitionJson());
        assertThat(snapshot.revision().digest()).isEqualTo(first.revision().digest());
        assertThat(registry.skillHistory(ADMIN, id, null)).extracting(ExtensionService.SkillRevision::version)
                .containsExactly("1", "2", "1");
        assertThat(registry.skillHistory(ADMIN, id, 1L)).containsExactly(first.revision());

        atomic(() -> { registry.uninstallSkill(ADMIN, id, 3); return null; });
        assertThat(registry.list(ADMIN)).isEmpty();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_extension_revision WHERE extension_id=?", Long.class, id)).isZero();
        assertThat(atomic(() -> registry.installSkill(ADMIN, manual("First draft", "1"))).id()).isNotEqualTo(id);
    }

    @Test
    void previewsAndRevisesManualPackagesWithoutLosingUneditedFiles() throws Exception {
        var json = new ObjectMapper();
        var files = new LinkedHashMap<String, String>();
        files.put(SCRIPT, CODE);
        files.put(REF, "Notes");
        var input = new ExtensionService.SkillInput(NAME, "Review a public checklist", null,
                "Read checklist", List.of(), "1", files);
        var preview = registry.previewSkill(ADMIN, input);
        assertThat(registry.list(ADMIN)).isEmpty();
        var installed = atomic(() -> registry.installSkill(ADMIN, input));
        String id = installed.id();
        assertThat(installed.definitionJson()).isEqualTo(preview.definitionJson());
        assertThat(json.readTree(installed.definitionJson()).path("files")).isEqualTo(json.valueToTree(files));
        var first = registry.skillSnapshot(ADMIN, id, 1);
        files.clear();
        files.put(REF, "Notes");
        files.put(SCRIPT, CODE);
        assertThat(atomic(() -> registry.installSkill(ADMIN, input)).id()).isEqualTo(id);
        assertThat(atomic(() -> registry.updateManualSkill(ADMIN, id, 1, input)).revision()).isEqualTo(1);
        registry.setSkillPublished(ADMIN, id, 1, true);
        registry.setSkillDiscovery(ADMIN, id, 1, true);
        session("mine", READER, null);
        assertThat(registry.useSkill(READER, id, "mine", 1, SCRIPT)).isEqualTo(CODE);
        assertThat(registry.loadDiscoveredSkill(READER, "mine", id, 1, SCRIPT)).isEqualTo(CODE);
        assertCode(404, () -> registry.loadDiscoveredSkill(READER, "mine", id, 1, "scripts/Check.py"));
        assertCode(403, () -> registry.useSkill(ADMIN, id, "mine", 1, SCRIPT));

        files.put(SCRIPT, "New source\n");
        var updated = atomic(() -> registry.updateManualSkill(ADMIN, id, 1, input));
        assertThat(updated.revision()).isEqualTo(2);
        assertThat(updated.enabled()).isFalse();
        assertThat(updated.approvalMode()).isEqualTo("EACH_CALL");
        assertCode(404, () -> registry.useSkill(READER, id, "mine", 2, SCRIPT));
        assertThat(registry.skillSnapshot(ADMIN, id, 1)).isEqualTo(first);
        var legacy = atomic(() -> registry.updateManualSkill(ADMIN, id, 2, manual("New body", "2")));
        assertThat(json.readTree(legacy.definitionJson()).path("files")).isEqualTo(json.valueToTree(files));
        files.clear();
        var removed = atomic(() -> registry.updateManualSkill(ADMIN, id, 3, input));
        assertThat(json.readTree(removed.definitionJson()).required("files").isEmpty()).isTrue();
        var restored = atomic(() -> registry.rollbackSkill(ADMIN, id, 4, 1));
        assertThat(restored.definitionJson()).isEqualTo(first.definitionJson());
        assertThat(registry.skillSnapshot(ADMIN, id, 5).revision().digest()).isEqualTo(first.revision().digest());
    }

    @Test
    void rejectsInvalidFilesOrLegacyReferencesWithoutSavingPartialDefinitions() {
        var files = Map.of(SCRIPT, CODE);
        var references = new ExtensionService.SkillInput(NAME, "Review", null, "body", List.of(REF), "1", files);
        assertCode(400, () -> registry.installSkill(ADMIN, references));
        var invalid = new ExtensionService.SkillInput(NAME, "Review", null, "body", List.of(), "1",
                Map.of(SCRIPT, CODE, "scripts/../oops.js", "other"));
        assertCode(400, () -> registry.previewSkill(ADMIN, invalid));
        assertCode(400, () -> registry.installSkill(ADMIN, invalid));
        assertThat(registry.list(ADMIN)).isEmpty();
        String id = atomic(() -> registry.installSkill(ADMIN, manual("original", "1"))).id();
        assertCode(400, () -> registry.updateManualSkill(ADMIN, id, 1, invalid));
        assertThat(registry.skillHistory(ADMIN, id, null)).hasSize(1);
    }

    @Test
    void confirmsOnlyTheInitialReviewedFilesAndKeepsTheImportedIdentity() throws Exception {
        var users = mock(LiteUserAccess.class);
        var auth = mock(Authentication.class);
        var user = new User();
        user.setId(ADMIN);
        when(users.requireActive(auth)).thenReturn(user);
        var controller = new ExtensionController(registry, users, imports, null, null, null);
        var files = new LinkedHashMap<>(Map.of(SCRIPT, CODE, "scripts/run.sh", "#!/bin/sh\n"));
        var snapshot = new SkillImportService.Snapshot(NAME, "Review", "Body", files, "1", SOURCE, true);
        when(imports.preview(SOURCE, NAME)).thenReturn(snapshot);
        var preview = controller.importPreview(new ExtensionController.ImportRequest(SOURCE, NAME), auth).getData();
        assertThat(preview.skill().get("files")).isEqualTo(files);
        files.put(SCRIPT, "Changed after preview");
        var installed = atomic(() -> controller.confirmImport(new ExtensionController.ConfirmImport(preview.token()), auth).getData());
        var json = new ObjectMapper();
        assertThat(json.readTree(installed.definitionJson())).isEqualTo(json.valueToTree(preview.skill()));
        assertThat(installed.enabled()).isFalse();
        assertThat(installed.approvalMode()).isEqualTo("EACH_CALL");
        assertThat(registry.chatSkills(READER)).isEmpty();
        var summary = registry.summaries(ADMIN).get(0);
        assertThat(summary.revision()).isEqualTo(installed.revision());
        assertThat(json.readTree(summary.definitionJson())).isEqualTo(json.valueToTree(Map.of("description", "Review", "version", "1")));
        assertThat(registry.list(ADMIN).get(0).definitionJson()).isEqualTo(installed.definitionJson());
        assertCode(400, () -> registry.updateManualSkill(ADMIN, installed.id(), 1, manual("Edited", "2")));
        registry.setSkillPublished(ADMIN, installed.id(), 1, true);
        assertThat(registry.chatSkills(READER)).containsExactly(new ExtensionService.ChatConnection(installed.id(), NAME));
        assertThat(registry.loadSkill(READER, installed.id(), SCRIPT)).isEqualTo(CODE);
        verify(imports).preview(SOURCE, NAME);
    }

    @Test
    void discoversShortMetadataAndReauthorizesBodyAndReferences() {
        var installed = imported();
        String id = installed.id();
        session("mine", READER, null);
        session("another", ADMIN, null);
        session("child", READER, "mine");
        session("scan_test", READER, null);
        registry.setSkillPublished(ADMIN, id, 1, true);
        assertThat(registry.publishedSkills(READER, "mine")).isEmpty(); // The imported hint is not opt-in.
        assertCode(404, () -> registry.loadDiscoveredSkill(READER, "mine", id, 1, null));
        registry.setSkillDiscovery(ADMIN, id, 1, true);

        assertThat(registry.skillPage(READER, "mine", 0, 8)).singleElement().satisfies(item -> {
            assertThat(item.id()).isEqualTo(id);
            assertThat(item.name()).isEqualTo(NAME);
            assertThat(item.description()).startsWith("Public checklist ").hasSize(160).doesNotContain("\n");
            assertThat(item.revision()).isEqualTo(1);
        });
        assertThat(registry.loadDiscoveredSkill(READER, "mine", id, 1, null)).isEqualTo("Read checklist\n\nAvailable references: " + REF);
        assertThat(registry.loadDiscoveredSkill(READER, "mine", id, 1, REF)).isEqualTo("Stored reference");
        assertCode(404, () -> registry.loadDiscoveredSkill(READER, "mine", id, 1, "../checks.md"));
        assertCode(404, () -> registry.loadDiscoveredSkill(READER, "mine", id, 2, REF));
        assertThat(registry.publishedSkills(READER, "scan_test")).hasSize(1);
        jdbc.update("""
                INSERT INTO host_security_scan(scan_type,actor_user_id,ai_session_id,submission_key_digest,
                    request_digest,status,request_snapshot_json)
                VALUES('MANUAL',?,'scan_test',?,?,'COMPLETED','{}')
                """, READER, "a".repeat(64), "b".repeat(64));
        session("opaque", READER, null);
        jdbc.update("""
                INSERT INTO ai_ops_start(session_id,plan_id,plan_version,actor_id,status)
                VALUES('opaque',1,1,?,'PENDING')
                """, READER);
        for (String unavailable : List.of("another", "child", "scan_test", "opaque", "nonexistent")) {
            assertCode(403, () -> registry.publishedSkills(READER, unavailable));
            assertCode(403, () -> registry.skillPage(READER, unavailable, 0, 8));
            assertCode(403, () -> registry.loadDiscoveredSkill(READER, unavailable, id, 1, REF));
        }
        registry.setSkillPublished(ADMIN, id, 1, false);
        assertThat(registry.publishedSkills(READER, "mine")).isEmpty();
        assertCode(404, () -> registry.loadDiscoveredSkill(READER, "mine", id, 1, REF));
        registry.setSkillPublished(ADMIN, id, 1, true);
        registry.setSkillDiscovery(ADMIN, id, 1, false);
        assertCode(404, () -> registry.loadDiscoveredSkill(READER, "mine", id, 1, null));
        assertThat(registry.useSkill(READER, id, "mine", 1, REF)).isEqualTo("Stored reference");
        registry.setSkillDiscovery(ADMIN, id, 1, true);
        jdbc.update("UPDATE ai_chat_session SET archived_at=CURRENT_TIMESTAMP WHERE id='mine'");
        assertCode(403, () -> registry.loadDiscoveredSkill(READER, "mine", id, 1, REF));
    }

    @Test
    void confirmsOnlyTheReviewedImportedSnapshotAndBindsTheTokenToItsActorAndRevision() {
        String id = imported().id();
        var reviewed = new SkillImportService.Snapshot(NAME, "Updated checklist", "New text", Map.of(REF, "New reference", SCRIPT, CODE),
                "2", SOURCE, true);
        when(imports.preview(SOURCE, NAME)).thenReturn(reviewed);
        var stale = lifecycle.previewUpdate(ADMIN, id, 1, SOURCE);
        var preview = lifecycle.previewUpdate(ADMIN, id, 1, SOURCE);
        assertThat(preview.skill()).isEqualTo(reviewed);
        assertCode(410, () -> lifecycle.confirmUpdate(OTHER_ADMIN, id, preview.token()));
        assertCode(410, () -> lifecycle.confirmUpdate(ADMIN, "another-install", preview.token()));
        var updated = atomic(() -> lifecycle.confirmUpdate(ADMIN, id, preview.token()));
        assertThat(updated.definitionJson()).contains("New text", "New reference");
        registry.setSkillPublished(ADMIN, id, 2, true);
        assertThat(registry.loadSkill(READER, id, SCRIPT)).isEqualTo(CODE);
        assertCode(409, () -> lifecycle.confirmUpdate(ADMIN, id, stale.token()));
        assertCode(410, () -> lifecycle.confirmUpdate(ADMIN, id, preview.token()));
        verify(imports, times(2)).preview(SOURCE, NAME);
    }

    private ExtensionService.Extension imported() {
        return atomic(() -> registry.installSkillSnapshot(ADMIN, NAME, SOURCE, "1", Map.of("name", NAME,
                "description", "Public checklist\n" + "details ".repeat(30), "content", "Read checklist",
                "files", Map.of(REF, "Stored reference"), "source", SOURCE, "version", "1", "autoDiscover", true)));
    }

    private void session(String id, long user, String parent) {
        jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count,parent_session_id) VALUES(?,?,?,0,?)",
                id, user, "fixture", parent);
    }

    @Test void catalogPagesPastEightAndCannotAdoptAChangedPublication() throws Exception {
        session("mine", READER, null);
        for (int i = 0; i < 10; i++) {
            var input = new ExtensionService.SkillInput("guide-" + i, "Description " + i, null, "Guide " + i, List.of(), "1");
            var id = atomic(() -> registry.installSkill(ADMIN, input)).id();
            registry.setSkillPublished(ADMIN, id, 1, true);
            registry.setSkillDiscovery(ADMIN, id, 1, true);
        }
        var catalog = registry.publishedSkills(READER, "mine");
        assertThat(catalog).hasSize(10);
        var context = new com.easyshell.server.ai.tool.scope.AiToolContext(READER, null, "mine",
                new com.easyshell.server.ai.tool.scope.AiToolContext.Global());
        var tool = new com.easyshell.server.ai.extension.SkillChatTool(registry, context, catalog);
        var json = new ObjectMapper();
        var first = json.readTree(tool.call("{}"));
        assertThat(first.path("items")).hasSize(8);
        var next = json.createObjectNode().set("cursor", first.required("nextCursor")).toString();
        var last = json.readTree(tool.call(next));
        assertThat(last.path("items")).hasSize(2);
        assertThat(last.has("nextCursor")).isFalse();
        var id = last.at("/items/1/id").asText();
        var read = json.createObjectNode().put("skillId", id).toString();
        assertThat(tool.call(read)).isEqualTo("Guide 9");
        registry.setSkillPublished(ADMIN, id, 1, false);
        assertCode(404, () -> tool.call(next));
        assertCode(404, () -> tool.call(read));
    }

    private static ExtensionService.SkillInput manual(String body, String version) {
        return new ExtensionService.SkillInput(NAME, "Review a public checklist", null, body, List.of(), version);
    }

    private <T> T atomic(Supplier<T> work) {
        return tx.execute(status -> work.get());
    }

    private static void assertCode(int code, Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(BusinessException.class,
                failure -> assertThat(failure.getCode()).isEqualTo(code));
    }
}
