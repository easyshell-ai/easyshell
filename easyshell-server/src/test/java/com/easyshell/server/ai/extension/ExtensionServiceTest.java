package com.easyshell.server.ai.extension;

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

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class ExtensionServiceTest {
    private static final String ENDPOINT = "https://catalog.example/mcp";
    private static final String TOOL = "public_status";
    private static final String DIGEST = "a".repeat(64);
    private final McpRemoteClient remote = mock(McpRemoteClient.class);
    private ExtensionService service;
    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        var source = new DriverManagerDataSource(
                TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
        var users = mock(LiteUserAccess.class);
        when(users.requireActive(anyLong())).thenAnswer(invocation -> {
            var user = new User();
            user.setId(invocation.getArgument(0));
            user.setUsername("fixture");
            return user;
        });
        jdbc = new JdbcTemplate(source);
        service = new ExtensionService(jdbc, users, new ObjectMapper(), mock(AuditLogService.class),
                remote, new DataSourceTransactionManager(source), "1", ENDPOINT + "|" + TOOL + "|" + DIGEST);
        var crypto = new com.easyshell.server.util.CryptoUtils();
        org.springframework.test.util.ReflectionTestUtils.setField(crypto, "encryptionKey", "test-only-encryption-key");
        crypto.init();
        org.springframework.test.util.ReflectionTestUtils.setField(service, "crypto", crypto);
    }

    @Test
    void authenticatedConnectionsAreSharedWithoutDisclosingTheirCredentials() {
        String url = "https://service.example/mcp/private-path?key=fixture-key";
        var headers = Map.of("Authorization", "Bearer fixture-token");
        var input = new ExtensionService.McpInput("Shared catalog", url, headers);
        var connection = McpRemoteClient.connection(url, headers);
        when(remote.discoverTools(connection)).thenReturn(List.of(new ExtensionService.McpTool("tool-1", "", "{}", DIGEST, false)));
        var installed = service.installMcp(2L, input);
        assertThat(installed.enabled()).isFalse();
        assertThat(installed.sourceUrl()).isEqualTo("https://service.example");
        assertThat(installed.toString()).doesNotContain("fixture-key", "fixture-token", "private-path");
        assertThat(jdbc.queryForObject("SELECT ciphertext FROM ai_extension_credential WHERE extension_id=? AND user_id=0",
                String.class, installed.id())).startsWith("v2:").doesNotContain("fixture-key", "fixture-token");
        assertThat(service.list(3L)).contains(installed);
        assertThat(service.discoverTools(3L, installed.id())).allMatch(tool -> !tool.eligible());
        assertThatThrownBy(() -> service.installMcp(3L, input)).hasMessage("MCP_CONNECTION_ALREADY_EXISTS");
        verify(remote).discoverTools(connection);
        verify(remote, never()).call(anyString(), anyString(), anyMap(), anyString());
    }

    @Test
    void lookupRecoveryNeverDispatchesAndOnlyReturnsTheActorsOwnRecord() {
        when(remote.permitsEndpoint(ENDPOINT)).thenReturn(true);
        when(remote.permitsLookup(ENDPOINT, TOOL, Map.of())).thenReturn(true);
        when(remote.listTools(ENDPOINT)).thenReturn(List.of(new ExtensionService.McpTool(TOOL, "Read public status",
                "{\"type\":\"object\",\"properties\":{}}", DIGEST, false)));
        when(remote.call(ENDPOINT, TOOL, Map.of(), DIGEST)).thenReturn("Available");

        String extension = service.installMcp(1L, new ExtensionService.McpInput("Public catalog", ENDPOINT)).id();
        service.discoverTools(2L, extension);
        service.grantTool(2L, extension, TOOL, DIGEST, true);
        service.setEnabled(2L, extension, true);

        String requestId = UUID.randomUUID().toString();
        assertThat(service.recoverLookup(1L, extension, TOOL, requestId)).isNull();
        verify(remote, never()).call(anyString(), anyString(), anyMap(), anyString());
        var sent = service.lookup(1L, extension, TOOL, requestId);
        assertThat(sent.state()).isEqualTo("SUCCEEDED");
        assertThat(service.lookup(1L, extension, TOOL, requestId)).isEqualTo(sent);
        assertThat(service.recoverLookup(2L, extension, TOOL, requestId)).isNull();

        service.setEnabled(1L, extension, false);
        assertThat(service.recoverLookup(1L, extension, TOOL, requestId)).isEqualTo(sent);
        assertThatThrownBy(() -> service.lookup(1L, extension, TOOL, UUID.randomUUID().toString()))
                .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(403));
        verify(remote).call(ENDPOINT, TOOL, Map.of(), DIGEST);
    }

    @Test
    void documentSkillRequiresPublicationAndAssignment() {
        var input = new ExtensionService.SkillInput("demo-checklist", "Review a catalog handoff", null,
                "# Review\nCheck the public catalog status.", List.of(), null);
        assertThatThrownBy(() -> service.installSkill(2L, input)).isInstanceOfSatisfying(BusinessException.class,
                error -> assertThat(error.getCode()).isEqualTo(403));
        var skill = service.installSkill(1L, input);
        assertThatThrownBy(() -> service.loadSkill(1L, skill.id(), null)).isInstanceOf(BusinessException.class);
        service.publishSkill(1L, skill.id());
        assertThat(service.loadSkill(1L, skill.id(), null)).contains("# Review");
        assertThatThrownBy(() -> service.loadSkill(2L, skill.id(), null)).isInstanceOf(BusinessException.class);
        service.assign(1L, skill.id(), 2L, true);
        assertThat(service.loadSkill(2L, skill.id(), null)).contains("# Review");
        service.assign(1L, skill.id(), 2L, false);
        assertThatThrownBy(() -> service.loadSkill(2L, skill.id(), null)).isInstanceOf(BusinessException.class);
    }
}
