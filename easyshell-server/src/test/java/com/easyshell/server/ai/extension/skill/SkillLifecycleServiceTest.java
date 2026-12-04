package com.easyshell.server.ai.extension.skill;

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
import org.springframework.transaction.support.TransactionTemplate;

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
                mock(McpRemoteClient.class), transactions, "1,3", "");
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
        assertCode(403, () -> registry.skillSnapshot(READER, id, 1));

        var next = atomic(() -> registry.updateManualSkill(ADMIN, id, 1, manual("Reviewed draft", "2")));
        assertThat(next.revision()).isEqualTo(2);
        assertThat(next.enabled()).isFalse();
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
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_extension_grant WHERE extension_id=?", Long.class, id)).isZero();
        assertThat(atomic(() -> registry.installSkill(ADMIN, manual("First draft", "1"))).id()).isNotEqualTo(id);
    }

    @Test
    void discoversShortMetadataAndReauthorizesBodyAndReferences() {
        var installed = imported();
        String id = installed.id();
        session("mine", READER, null);
        session("another", ADMIN, null);
        session("child", READER, "mine");
        session("scan_test", READER, null);
        registry.assign(ADMIN, id, READER, true);
        registry.setSkillPublished(ADMIN, id, 1, true);
        assertThat(registry.discoverSkills(READER, "mine")).isEmpty(); // The imported hint is not opt-in.
        assertCode(404, () -> registry.loadDiscoveredSkill(READER, "mine", id, 1, null));
        registry.setSkillDiscovery(ADMIN, id, 1, true);

        assertThat(registry.discoverSkills(READER, "mine")).singleElement().satisfies(item -> {
            assertThat(item.id()).isEqualTo(id);
            assertThat(item.name()).isEqualTo(NAME);
            assertThat(item.description()).startsWith("Public checklist ").hasSize(160).doesNotContain("\n");
            assertThat(item.revision()).isEqualTo(1);
        });
        assertThat(registry.loadDiscoveredSkill(READER, "mine", id, 1, null)).isEqualTo("Read checklist\n\nAvailable references: " + REF);
        assertThat(registry.loadDiscoveredSkill(READER, "mine", id, 1, REF)).isEqualTo("Stored reference");
        assertCode(404, () -> registry.loadDiscoveredSkill(READER, "mine", id, 1, "../checks.md"));
        assertCode(404, () -> registry.loadDiscoveredSkill(READER, "mine", id, 2, REF));
        for (String unavailable : List.of("another", "child", "scan_test", "nonexistent")) {
            assertCode(403, () -> registry.discoverSkills(READER, unavailable));
            assertCode(403, () -> registry.loadDiscoveredSkill(READER, unavailable, id, 1, REF));
        }
        registry.assign(ADMIN, id, READER, false);
        assertThat(registry.discoverSkills(READER, "mine")).isEmpty();
        assertCode(404, () -> registry.loadDiscoveredSkill(READER, "mine", id, 1, REF));
        registry.assign(ADMIN, id, READER, true);
        registry.setSkillDiscovery(ADMIN, id, 1, false);
        assertCode(404, () -> registry.loadDiscoveredSkill(READER, "mine", id, 1, null));
        assertThat(registry.useSkill(READER, id, "mine", REF)).isEqualTo("Stored reference");
        registry.setSkillDiscovery(ADMIN, id, 1, true);
        jdbc.update("UPDATE ai_chat_session SET archived_at=CURRENT_TIMESTAMP WHERE id='mine'");
        assertCode(403, () -> registry.loadDiscoveredSkill(READER, "mine", id, 1, REF));
    }

    @Test
    void confirmsOnlyTheReviewedImportedSnapshotAndBindsTheTokenToItsActorAndRevision() {
        String id = imported().id();
        var reviewed = new SkillImportService.Snapshot(NAME, "Updated checklist", "New text", Map.of(REF, "New reference"),
                "2", SOURCE, true);
        when(imports.preview(SOURCE, NAME)).thenReturn(reviewed);
        var stale = lifecycle.previewUpdate(ADMIN, id, 1, SOURCE);
        var preview = lifecycle.previewUpdate(ADMIN, id, 1, SOURCE);
        assertThat(preview.skill()).isEqualTo(reviewed);
        assertCode(410, () -> lifecycle.confirmUpdate(OTHER_ADMIN, id, preview.token()));
        assertCode(410, () -> lifecycle.confirmUpdate(ADMIN, "another-install", preview.token()));
        var updated = atomic(() -> lifecycle.confirmUpdate(ADMIN, id, preview.token()));
        assertThat(updated.definitionJson()).contains("New text", "New reference");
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
