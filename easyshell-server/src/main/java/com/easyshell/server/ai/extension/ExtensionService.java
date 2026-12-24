package com.easyshell.server.ai.extension;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.extension.skill.SkillFiles;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.service.AiChatQuestionService;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.ai.service.ChatSessionLinks;
import com.easyshell.server.common.time.StorageTime;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AuditLogService;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

@Service
public class ExtensionService {
    private static final String VISIBLE = """
            SELECT e.*,r.definition_json
            FROM ai_extension e JOIN ai_extension_revision r ON r.extension_id=e.id AND r.revision=e.revision
            """;
    private final JdbcTemplate jdbc;
    private final LiteUserAccess users;
    private final ObjectMapper json;
    private final AuditLogService audit;
    private final McpRemoteClient remote;
    private final TransactionTemplate tx;
    private final TransactionTemplate dispatchTx;
    private final Set<String> approvedLookups;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.easyshell.server.ai.service.McpAutoApprovalPreference mcpAutoApproval;

    @org.springframework.beans.factory.annotation.Autowired
    private com.easyshell.server.util.CryptoUtils crypto;

    public ExtensionService(JdbcTemplate jdbc, LiteUserAccess users, ObjectMapper json, AuditLogService audit,
            McpRemoteClient remote, PlatformTransactionManager transactions,
            @Value("${easyshell.extension.mcp-approved-lookups:}") String approvedLookups) {
        this.jdbc = jdbc;
        this.users = users;
        this.json = json;
        this.audit = audit;
        this.remote = remote;
        this.tx = new TransactionTemplate(transactions);
        this.dispatchTx = new TransactionTemplate(transactions);
        this.dispatchTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.approvedLookups = values(approvedLookups);
    }

    public record Extension(String id, String kind, String name, String sourceUrl, boolean enabled,
                            String approvalMode, long revision, String definitionJson) { }
    public record SkillInput(String name, String description, String sourceUrl, String content,
                             List<String> references, String version,
                             @JsonDeserialize(using = SkillFiles.Reader.class) Map<String, String> files) {
        public SkillInput(String name, String description, String sourceUrl, String content,
                          List<String> references, String version) {
            this(name, description, sourceUrl, content, references, version, null);
        }
    }
    public record McpInput(String name, String sourceUrl, Map<String, String> headers) {
        public McpInput(String name, String sourceUrl) { this(name, sourceUrl, null); }
        @Override public String toString() { return "McpInput[connection details omitted]"; }
    }
    public record McpTool(String name, String description, String inputSchema, String digest, boolean enabled,
                          boolean eligible) {
        public McpTool(String name, String description, String inputSchema, String digest, boolean enabled) {
            this(name, description, inputSchema, digest, enabled, false);
        }
    }
    public record Activity(String id, String toolName, String state, String resultSummary, Instant createdAt) { }

    public record ChatLookup(String extensionId, String toolName, String endpoint, long revision, String digest) {
        public String callbackName() {
            return "mcpLookup_" + ExtensionService.digest(extensionId + "\n" + toolName + "\n"
                    + endpoint + "\n" + revision + "\n" + digest).substring(0, 40);
        }
    }
    private record ChatInvocation(String id, ChatLookup lookup, String state, String result,
                                  LocalDateTime expiresAt, String questionState, String answerJson) { }

    public record SkillRevision(long revision, String version, String digest, Instant createdAt) { }
    public record SkillSnapshot(SkillRevision revision, String definitionJson) { }
    public record SkillMetadata(String id, String name, String description, long revision) { }

    private static final String SKILL_SESSION_FILTER = """
             AND EXISTS (SELECT 1 FROM ai_chat_session s WHERE s.id=? AND s.user_id=?
                AND s.archived_at IS NULL AND s.parent_session_id IS NULL AND s.resource_agent_id IS NULL
                AND s.workspace_cluster_id IS NULL)
            """;

    public List<Extension> list(Long userId) {
        users.requireActive(userId);
        return query(VISIBLE + " ORDER BY e.kind,e.name,e.id LIMIT 200");
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record SkillSummary(String description, String version) { }

    /** Skip the body and resource values while reading each row. Editors fetch a single pinned snapshot. */
    public List<Extension> summaries(Long actor) {
        users.requireActive(actor);
        return jdbc.query(VISIBLE + " ORDER BY e.kind,e.name,e.id LIMIT 200", (rs, row) -> {
            if (!"SKILL".equals(rs.getString("kind"))) return extension(rs, rs.getString("definition_json"));
            try (var reader = rs.getCharacterStream("definition_json")) {
                return extension(rs, encode(json.readValue(reader, SkillSummary.class)));
            } catch (java.io.IOException invalid) {
                throw new BusinessException(500, "EXTENSION_DEFINITION_INVALID");
            }
        });
    }

    public List<ChatConnection> chatSkills(Long actor) {
        users.requireActive(actor);
        return jdbc.query("""
                SELECT e.id,e.name FROM ai_extension e JOIN ai_extension_revision r
                  ON r.extension_id=e.id AND r.revision=e.revision
                WHERE e.kind='SKILL' AND e.enabled=TRUE ORDER BY e.name,e.id LIMIT 200
                """, (rs, row) -> new ChatConnection(rs.getString("id"), rs.getString("name")));
    }

    private List<Extension> query(String sql, Object... args) {
        return jdbc.query(sql, (rs, row) -> extension(rs, rs.getString("definition_json")), args);
    }

    private static Extension extension(java.sql.ResultSet rs, String definition) throws java.sql.SQLException {
        return new Extension(rs.getString("id"), rs.getString("kind"),
                rs.getString("name"), rs.getString("source_url"), rs.getBoolean("enabled"),
                rs.getString("approval_mode"), rs.getLong("revision"), definition);
    }

    private Extension get(String id) {
        return query(VISIBLE + " WHERE e.id=?", id).stream().findFirst()
                .orElseThrow(() -> new BusinessException(404, "EXTENSION_NOT_FOUND"));
    }

    private Extension visible(Long actor, String id, String kind) {
        users.requireActive(actor);
        Extension item = get(id);
        if (!kind.equals(item.kind())) {
            throw new BusinessException(404, "EXTENSION_NOT_FOUND");
        }
        return item;
    }

    public Extension previewSkill(Long actor, SkillInput input) {
        users.requireActive(actor);
        return new Extension("", "SKILL", input == null ? "" : input.name(), null, false, "EACH_CALL", 0,
                skillPayload(manualSkill(input, null)));
    }

    @Transactional
    public Extension installSkill(Long actor, SkillInput input) {
        users.requireActive(actor);
        var definition = manualSkill(input, null);
        return createSkill(actor, input.name(), null, input.version(), definition);
    }

    @Transactional
    public Extension installSkillSnapshot(Long actor, String name, String source, String version,
                                           Map<String, Object> definition) {
        users.requireActive(actor);
        return createSkill(actor, name, source, version, definition);
    }

    private Extension createSkill(Long actor, String name, String source, String version, Map<String, Object> definition) {
        String payload = skillPayload(definition);
        String contentDigest = digest(payload);
        // Serialize installations for this account. A reinstall gets a new ID so old chat
        // selectors and update-preview tokens cannot address a different installation.
        jdbc.queryForList("SELECT id FROM sys_user WHERE id=? FOR UPDATE", Long.class, actor);
        var existing = jdbc.queryForList("""
                SELECT e.id FROM ai_extension e JOIN ai_extension_revision r ON r.extension_id=e.id AND r.revision=e.revision
                WHERE e.kind='SKILL' AND r.created_by=? AND r.content_digest=? ORDER BY e.id LIMIT 1 FOR UPDATE
                """, String.class, actor, contentDigest);
        if (!existing.isEmpty()) return get(existing.get(0));
        String id = "ext_" + digest(UUID.randomUUID().toString()).substring(0, 40);
        jdbc.update("INSERT INTO ai_extension(id,kind,name,source_url,created_by) VALUES(?,'SKILL',?,?,?)",
                id, bounded(name, 128), source, actor);
        insertSkillRevision(actor, id, 1, version, contentDigest, payload);
        audit(actor, "AI_EXTENSION_INSTALL", id, "SKILL");
        return get(id);
    }

    @Transactional
    public Extension installMcp(Long actor, McpInput input) {
        users.requireActive(actor);
        if (input == null || input.sourceUrl() == null) throw invalid("EXTENSION_URL_INVALID");
        var connection = McpRemoteClient.connection(input.sourceUrl(), input.headers());
        if ("localhost".equalsIgnoreCase(connection.endpoint().getHost())
                && (connection.authenticated() || !remote.permitsEndpoint(connection.endpoint().toString()))) {
            throw invalid("MCP_ENDPOINT_INVALID");
        }
        String endpoint = connection.endpoint().toString();
        String displayEndpoint = connection.authenticated() ? "https://" + connection.endpoint().getRawAuthority() : endpoint;
        String name = bounded(input.name(), 128);
        String payload = encode(Map.of("endpoint", displayEndpoint, "hasCredentials", connection.authenticated(), "transport", "streamable-http"));
        if (!connection.authenticated() && !jdbc.queryForList("SELECT id FROM ai_extension WHERE kind='MCP' AND source_url=? LIMIT 1",
                String.class, endpoint).isEmpty()) throw new BusinessException(409, "MCP_CONNECTION_ALREADY_EXISTS");
        // Serialize installs for the same endpoint, including concurrent imports by different users.
        String id = "ext_" + digest("MCP\n" + endpoint).substring(0, 40);
        int inserted = jdbc.update("INSERT INTO ai_extension(id,kind,name,source_url,created_by) VALUES(?,'MCP',?,?,?) "
                        + "ON DUPLICATE KEY UPDATE id=id", id, name, displayEndpoint, actor);
        if (inserted == 0 || !jdbc.queryForList("SELECT revision FROM ai_extension_revision WHERE extension_id=?", Long.class, id).isEmpty()) {
            throw new BusinessException(409, "MCP_CONNECTION_ALREADY_EXISTS");
        }
        jdbc.update("INSERT INTO ai_extension_revision(extension_id,revision,version_label,content_digest,definition_json,created_by) "
                + "VALUES(?,1,NULL,?,?,?)", id, digest(payload), payload, actor);
        if (connection.authenticated()) {
            String secret = encode(Map.of("url", input.sourceUrl().strip(), "headers", connection.headers()));
            // user_id=0 is the shared service credential, not a user's personal credential.
            jdbc.update("INSERT INTO ai_extension_credential(extension_id,user_id,ciphertext) VALUES(?,0,?)", id, crypto.encrypt(secret));
        }
        audit(actor, "AI_EXTENSION_INSTALL", id, "MCP");
        return get(id);
    }

    @Transactional
    public void setEnabled(Long actor, String id, boolean enabled) {
        users.requireActive(actor);
        lockExtension(id);
        if (jdbc.update("UPDATE ai_extension SET enabled=?,updated_at=CURRENT_TIMESTAMP(6) WHERE id=?", enabled, id) != 1) {
            throw new BusinessException(404, "EXTENSION_NOT_FOUND");
        }
        audit(actor, enabled ? "AI_EXTENSION_ENABLE" : "AI_EXTENSION_DISABLE", id, "");
    }

    @Transactional
    public void publishSkill(Long actor, String id) {
        visible(actor, id, "SKILL");
        setEnabled(actor, id, true);
    }

    public Extension managedSkill(Long actor, String id) {
        return visible(actor, id, "SKILL");
    }

    public List<SkillRevision> skillHistory(Long actor, String id, Long throughRevision) {
        managedSkill(actor, id);
        return jdbc.query("SELECT revision,version_label,content_digest,created_at FROM ai_extension_revision "
                        + "WHERE extension_id=? AND revision<=? ORDER BY revision DESC LIMIT 50",
                (rs, row) -> skillRevision(rs), id, throughRevision == null ? Long.MAX_VALUE : throughRevision);
    }

    public SkillSnapshot skillSnapshot(Long actor, String id, long revision) {
        managedSkill(actor, id);
        return storedSkillSnapshot(id, revision);
    }

    private SkillSnapshot storedSkillSnapshot(String id, long revision) {
        return jdbc.query("SELECT revision,version_label,content_digest,created_at,definition_json "
                        + "FROM ai_extension_revision WHERE extension_id=? AND revision=?",
                (rs, row) -> new SkillSnapshot(skillRevision(rs), rs.getString("definition_json")), id, revision)
                .stream().findFirst().orElseThrow(() -> new BusinessException(404, "SKILL_REVISION_NOT_FOUND"));
    }

    private static SkillRevision skillRevision(java.sql.ResultSet row) throws java.sql.SQLException {
        return new SkillRevision(row.getLong("revision"), row.getString("version_label"),
                row.getString("content_digest"), row.getTimestamp("created_at").toInstant());
    }

    @Transactional
    public Extension updateManualSkill(Long actor, String id, long expectedRevision, SkillInput input) {
        Extension current = lockSkill(actor, id, expectedRevision);
        if (current.sourceUrl() != null || input == null || !current.name().equals(input.name())) {
            throw invalid("SKILL_UPDATE_IDENTITY_INVALID");
        }
        String payload = skillPayload(manualSkill(input, current));
        return appendSkillRevision(actor, current, null, input.version(), payload, digest(payload), "AI_SKILL_UPDATE", "");
    }

    @Transactional
    public Extension updateImportedSkill(Long actor, String id, long expectedRevision, String name, String source,
                                         String version, Map<String, Object> definition) {
        Extension current = lockSkill(actor, id, expectedRevision);
        if (current.sourceUrl() == null || source == null || !current.name().equals(name)) {
            throw invalid("SKILL_UPDATE_IDENTITY_INVALID");
        }
        String payload = skillPayload(definition);
        return appendSkillRevision(actor, current, source, version, payload, digest(payload), "AI_SKILL_UPDATE", "");
    }

    @Transactional
    public Extension rollbackSkill(Long actor, String id, long expectedRevision, long targetRevision) {
        Extension current = lockSkill(actor, id, expectedRevision);
        if (targetRevision >= expectedRevision) throw invalid("SKILL_ROLLBACK_REVISION_INVALID");
        SkillSnapshot target = storedSkillSnapshot(id, targetRevision);
        String source = read(target.definitionJson()).path("source").asText(current.sourceUrl());
        return appendSkillRevision(actor, current, source, target.revision().version(), target.definitionJson(),
                target.revision().digest(), "AI_SKILL_ROLLBACK", " from=" + targetRevision);
    }

    private Extension appendSkillRevision(Long actor, Extension current, String source, String version,
                                          String payload, String contentDigest, String action, String detail) {
        if (current.definitionJson().equals(payload) && detail.isEmpty()) return current;
        long next = current.revision() + 1;
        insertSkillRevision(actor, current.id(), next, version, contentDigest, payload);
        jdbc.update("UPDATE ai_extension SET revision=?,source_url=?,enabled=FALSE,approval_mode='EACH_CALL',"
                        + "updated_at=CURRENT_TIMESTAMP(6) WHERE id=? AND kind='SKILL'",
                next, source, current.id());
        audit(actor, action, current.id(), "revision=" + next + detail);
        return get(current.id());
    }

    private void insertSkillRevision(Long actor, String id, long revision, String version, String contentDigest, String payload) {
        jdbc.update("INSERT INTO ai_extension_revision(extension_id,revision,version_label,content_digest,definition_json,created_by) "
                        + "VALUES(?,?,?,?,?,?)", id, revision, version == null || version.isBlank() ? null : bounded(version, 128),
                contentDigest, payload, actor);
    }

    @Transactional
    public void setSkillDiscovery(Long actor, String id, long expectedRevision, boolean enabled) {
        lockSkill(actor, id, expectedRevision);
        jdbc.update("UPDATE ai_extension SET approval_mode=?,updated_at=CURRENT_TIMESTAMP(6) WHERE id=? AND kind='SKILL'",
                enabled ? "AUTO" : "EACH_CALL", id);
        audit(actor, enabled ? "AI_SKILL_DISCOVERY_ENABLE" : "AI_SKILL_DISCOVERY_DISABLE", id, "revision=" + expectedRevision);
    }

    @Transactional
    public void setSkillPublished(Long actor, String id, long expectedRevision, boolean published) {
        lockSkill(actor, id, expectedRevision);
        setEnabled(actor, id, published);
    }

    @Transactional
    public void uninstallSkill(Long actor, String id, long expectedRevision) {
        Extension current = lockSkill(actor, id, expectedRevision);
        if (current.enabled()) throw new BusinessException(409, "SKILL_UNPUBLISH_REQUIRED");
        jdbc.update("DELETE FROM ai_extension WHERE id=? AND kind='SKILL'", id);
        audit(actor, "AI_SKILL_UNINSTALL", id, "revision=" + expectedRevision);
    }

    private Extension lockSkill(Long actor, String id, long expectedRevision) {
        users.requireActive(actor);
        if (jdbc.queryForList("SELECT id FROM ai_extension WHERE id=? AND kind='SKILL' FOR UPDATE", String.class, id).isEmpty()) {
            throw new BusinessException(404, "EXTENSION_NOT_FOUND");
        }
        Extension current = get(id);
        if (current.revision() != expectedRevision) throw new BusinessException(409, "SKILL_REVISION_CHANGED");
        return current;
    }

    public List<McpTool> discoverTools(Long actor, String id) {
        Extension extension = visible(actor, id, "MCP");
        var credential = jdbc.queryForList("SELECT ciphertext FROM ai_extension_credential WHERE extension_id=? AND user_id=0", String.class, id);
        McpRemoteClient.Connection connection;
        if (!credential.isEmpty()) {
            JsonNode secret = read(crypto.decrypt(credential.get(0)));
            Map<String, String> headers = new TreeMap<>();
            secret.path("headers").fields().forEachRemaining(entry -> headers.put(entry.getKey(), entry.getValue().textValue()));
            connection = McpRemoteClient.connection(secret.path("url").textValue(), headers);
        } else connection = McpRemoteClient.connection(extension.sourceUrl(), null);
        List<McpTool> discovered = !connection.authenticated() && remote.permitsEndpoint(extension.sourceUrl())
                ? remote.listTools(extension.sourceUrl()) : remote.discoverTools(connection);
        tx.executeWithoutResult(status -> {
            jdbc.queryForList("SELECT id FROM ai_extension WHERE id=? FOR UPDATE", String.class, id);
            var old = listTools(actor, id).stream().collect(Collectors.toMap(McpTool::name, tool -> tool));
            jdbc.update("DELETE FROM ai_mcp_tool_grant WHERE extension_id=?", id);
            for (McpTool tool : discovered) {
                McpTool previous = old.get(tool.name());
                boolean keep = previous != null && previous.enabled() && previous.digest().equals(tool.digest());
                jdbc.update("INSERT INTO ai_mcp_tool_grant(extension_id,tool_name,definition_digest,description,input_schema,enabled) "
                        + "VALUES(?,?,?,?,?,?)", id, tool.name(), tool.digest(), tool.description(), tool.inputSchema(), keep);
            }
            audit(actor, "AI_MCP_DISCOVER", id, "tools=" + discovered.size());
        });
        return listTools(actor, id);
    }

    public List<McpTool> listTools(Long actor, String id) {
        Extension item = visible(actor, id, "MCP");
        boolean canExecute = !read(item.definitionJson()).path("hasCredentials").asBoolean(false);
        return jdbc.query("SELECT * FROM ai_mcp_tool_grant WHERE extension_id=? ORDER BY tool_name",
                (rs, row) -> {
                    String name = rs.getString("tool_name");
                    String schema = rs.getString("input_schema");
                    String digest = rs.getString("definition_digest");
                    return new McpTool(name, rs.getString("description"), schema, digest,
                            rs.getBoolean("enabled"), canExecute && allowed(item.sourceUrl(), name, digest, schema));
                }, id);
    }

    @Transactional
    public void grantTool(Long actor, String id, String name, String digest, boolean enabled) {
        visible(actor, id, "MCP");
        lockExtension(id);
        if (enabled && listTools(actor, id).stream().noneMatch(tool -> tool.name().equals(name)
                && tool.digest().equals(digest) && tool.eligible())) {
            throw new BusinessException(403, "MCP_TOOL_NOT_APPROVED");
        }
        if (jdbc.update("UPDATE ai_mcp_tool_grant SET enabled=? WHERE extension_id=? AND tool_name=? AND definition_digest=?",
                enabled, id, name, digest) != 1) throw new BusinessException(409, "MCP_TOOL_CHANGED_REFRESH_REQUIRED");
        audit(actor, enabled ? "AI_MCP_TOOL_GRANT" : "AI_MCP_TOOL_REVOKE", id, "tool=" + name);
    }

    public List<Activity> activity(Long actor, String id) {
        users.requireActive(actor);
        visible(actor, id, "MCP");
        return activities("extension_id=? AND user_id=? ORDER BY created_at DESC LIMIT 50", id, actor);
    }

    private void lockExtension(String id) {
        jdbc.queryForList("SELECT id FROM ai_extension WHERE id=? FOR UPDATE", String.class, id);
    }

    private boolean chatMcpSession(AiToolContext context) {
        return context != null && context.scope() instanceof AiToolContext.Global && mcpAutoApproval != null
                && mcpAutoApproval.ordinarySession(context.userId(), context.sessionId(), false);
    }

    private static final String CHAT_LOOKUPS = """
            SELECT e.id,e.name,e.source_url,e.revision,t.tool_name,t.definition_digest,t.input_schema
            FROM ai_extension e
            JOIN ai_mcp_tool_grant t ON t.extension_id=e.id
            WHERE e.kind='MCP' AND e.enabled=TRUE AND t.enabled=TRUE AND e.approval_mode='EACH_CALL'
                AND NOT EXISTS (SELECT 1 FROM ai_extension_credential c WHERE c.extension_id=e.id AND c.user_id=0)
            """;

    private boolean eligibleChatLookup(ResultSet row) throws SQLException {
        // The full frozen endpoint must fit in the approval card (question_text is VARCHAR(2000)).
        String endpoint = row.getString("source_url");
        return endpoint != null && endpoint.length() <= 1650 && allowed(endpoint, row.getString("tool_name"),
                row.getString("definition_digest"), row.getString("input_schema"));
    }

    private List<ChatLookup> chatLookups(String filter, Object... args) {
        return jdbc.query(CHAT_LOOKUPS + filter, (rs, row) -> eligibleChatLookup(rs)
                ? new ChatLookup(rs.getString("id"), rs.getString("tool_name"), rs.getString("source_url"),
                        rs.getLong("revision"), rs.getString("definition_digest")) : null, args)
                .stream().filter(Objects::nonNull).toList();
    }

    public List<ChatLookup> chatLookups(AiToolContext context) {
        return chatLookups(context, null);
    }

    public List<ChatLookup> chatLookups(AiToolContext context, String extensionId) {
        if (context == null || context.executionMode() != ChatExecutionMode.BUILD) return List.of();
        return catalogLookups(context, extensionId);
    }

    /** Local reviewed metadata only. Catalog visibility does not grant execution. */
    List<ChatLookup> catalogLookups(AiToolContext context, String extensionId) {
        if (approvedLookups.isEmpty() || !chatMcpSession(context)) return List.of();
        users.requireActive(context.userId());
        if (extensionId != null) {
            // SQL equality can also match case or padding variants on MySQL.
            return chatLookups(" AND e.id=? ORDER BY t.tool_name", extensionId).stream()
                    .filter(lookup -> extensionId.equals(lookup.extensionId())).toList();
        }
        return chatLookups(" ORDER BY e.id,t.tool_name");
    }

    public record ChatConnection(String id, String name) { }

    public List<ChatConnection> chatConnections(Long actor) {
        users.requireActive(actor);
        if (approvedLookups.isEmpty()) return List.of();
        return jdbc.query(CHAT_LOOKUPS + " ORDER BY e.name,e.id,t.tool_name", (rs, row) -> eligibleChatLookup(rs)
                ? new ChatConnection(rs.getString("id"), rs.getString("name")) : null)
                .stream().filter(Objects::nonNull).distinct().toList();
    }

    private boolean currentChatLookup(AiToolContext context, ChatLookup lookup) {
        if (context == null || context.executionMode() != ChatExecutionMode.BUILD || !chatMcpSession(context)) return false;
        users.requireActive(context.userId());
        return chatLookups(" AND e.id=? AND t.tool_name=? FOR UPDATE", lookup.extensionId(), lookup.toolName())
                .contains(lookup);
    }

    /** Must commit atomically with the typed question referenced by invocationId. Never uses the network. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void stageChatLookup(AiToolContext context, ChatLookup lookup, String invocationId, String runId,
                                String callId, LocalDateTime expiresAt) {
        if (callId == null || callId.isBlank() || callId.length() > 128) throw invalid("MCP_TOOL_CALL_INVALID");
        lockExtension(lookup.extensionId());
        if (!currentChatLookup(context, lookup)) throw new BusinessException(409, "MCP_GRANT_CHANGED");
        jdbc.update("""
                INSERT INTO ai_mcp_invocation(id,extension_id,revision,tool_name,tool_digest,session_id,user_id,run_id,
                  tool_call_id,arguments_json,arguments_digest,arguments_preview,state,approval_mode,expires_at,endpoint)
                VALUES(?,?,?,?,?,?,?,?,?,'{}',?,'{}','PENDING','EACH_CALL',?,?)
                """, invocationId, lookup.extensionId(), lookup.revision(), lookup.toolName(), lookup.digest(),
                context.sessionId(), context.userId(), runId, callId, digest("{}"), expiresAt, lookup.endpoint());
    }

    /** Dispatch can only be reached from a resumed durable QUESTION and never trusts resume answer text. */
    String resumeChatLookup(AiToolContext context, ChatLookup callback, String continuationId, String pendingCallId,
                            BooleanSupplier cancelled, SensitiveDataFilter sensitiveData) {
        if (context == null || context.executionMode() != ChatExecutionMode.BUILD) return chatResult("NOT_EXECUTED", null);
        record Decision(String status, ChatInvocation invocation) { }
        Decision decision = dispatchTx.execute(status -> {
            if (cancelled.getAsBoolean()) return new Decision("NOT_EXECUTED", null);
            // Cancellation and resumption arbitrate on this row. No payload/answer text is authoritative.
            List<String> refs = jdbc.queryForList("""
                    SELECT wait_ref FROM ai_chat_continuation WHERE id=? AND user_id=? AND session_id=?
                      AND wait_kind='QUESTION' AND loop_kind='MAIN' AND state IN ('RESUMING','RESUMED')
                      AND pending_tool_call_id=? AND pending_tool_name=? FOR UPDATE
                    """, String.class, continuationId, context.userId(), context.sessionId(), pendingCallId,
                    callback.callbackName());
            if (refs.isEmpty()) return new Decision("NOT_EXECUTED", null);
            List<ChatInvocation> intents = jdbc.query("""
                    SELECT i.*,q.state AS question_state,q.answer_json FROM ai_mcp_invocation i
                    JOIN ai_chat_question q ON q.id=i.id AND q.session_id=i.session_id AND q.run_id=i.run_id
                    JOIN ai_chat_continuation c ON c.id=? AND c.suspended_run_id=i.run_id
                    WHERE i.id=? AND i.user_id=? AND i.session_id=? AND i.tool_call_id=?
                      AND q.request_type='MCP_APPROVAL' AND q.requested_by=i.user_id AND q.resolved_by=i.user_id
                      AND q.expires_at=i.expires_at AND c.expires_at=i.expires_at
                      AND i.approval_mode='EACH_CALL' AND i.arguments_json='{}' AND i.arguments_digest=?
                    """, (rs, row) -> new ChatInvocation(rs.getString("id"), new ChatLookup(rs.getString("extension_id"),
                            rs.getString("tool_name"), rs.getString("endpoint"), rs.getLong("revision"), rs.getString("tool_digest")),
                            rs.getString("state"), rs.getString("result_summary"),
                            rs.getObject("expires_at", LocalDateTime.class), rs.getString("question_state"),
                            rs.getString("answer_json")),
                    continuationId, refs.get(0), context.userId(), context.sessionId(), pendingCallId, digest("{}"));
            if (intents.isEmpty()) return new Decision("NOT_EXECUTED", null);
            ChatInvocation intent = intents.get(0);
            if (!callback.equals(intent.lookup())) return new Decision("NOT_EXECUTED", null);
            if ("REJECTED".equals(intent.questionState())) return new Decision("DECLINED", null);
            if (!"ANSWERED".equals(intent.questionState())) return new Decision("NOT_EXECUTED", null);
            if (!"PENDING".equals(intent.state())) {
                // In-flight or ambiguous calls are never resent, including after a restart.
                return new Decision("DISPATCHING".equals(intent.state()) ? "OUTCOME_UNKNOWN" : intent.state(), intent);
            }
            lockExtension(callback.extensionId());
            if (!currentChatLookup(context, callback)) {
                closePendingChatLookup(intent.id(), "GRANT_CHANGED");
                return new Decision("GRANT_CHANGED", null);
            }
            if (!currentChatConsent(context, continuationId, intent)) {
                closePendingChatLookup(intent.id(), "NOT_EXECUTED");
                return new Decision("NOT_EXECUTED", null);
            }
            LocalDateTime now = StorageTime.now();
            if (cancelled.getAsBoolean()) return new Decision("NOT_EXECUTED", null);
            if (!intent.expiresAt().isAfter(now)) {
                closePendingChatLookup(intent.id(), "EXPIRED");
                return new Decision("EXPIRED", null);
            }
            int claimed = jdbc.update("UPDATE ai_mcp_invocation SET state='DISPATCHING',resolved_by=? "
                            + "WHERE id=? AND state='PENDING' AND expires_at>?", context.userId(), intent.id(), now);
            if (claimed != 1) return new Decision("OUTCOME_UNKNOWN", null);
            audit(context.userId(), "AI_MCP_APPROVED", intent.id(), "extension=" + callback.extensionId()
                    + " tool=" + callback.toolName());
            return new Decision("SEND", intent);
        });
        if (!"SEND".equals(decision.status())) return chatResult(decision.status(),
                "SUCCEEDED".equals(decision.status()) ? decision.invocation().result() : null);

        ChatInvocation intent = decision.invocation();
        String outcome = "NOT_EXECUTED";
        String summary = null;
        if (!cancelled.getAsBoolean() && intent.expiresAt().isAfter(StorageTime.now())) {
            try {
                summary = sanitizeMcpResult(remote.callFixedLookup(callback.endpoint(), callback.toolName(), callback.digest(),
                                () -> !cancelled.getAsBoolean() && intent.expiresAt().isAfter(StorageTime.now())
                                        && Boolean.TRUE.equals(dispatchTx.execute(status -> currentChatLookup(context, callback)
                                                && currentChatConsent(context, continuationId, intent)))),
                        sensitiveData);
                outcome = "SUCCEEDED";
            } catch (RuntimeException failure) {
                outcome = "OUTCOME_UNKNOWN";
            }
        }
        String finalOutcome = outcome;
        String finalSummary = summary;
        dispatchTx.executeWithoutResult(status -> {
            jdbc.update("UPDATE ai_mcp_invocation SET state=?,result_summary=?,resolved_at=CURRENT_TIMESTAMP(6) "
                    + "WHERE id=? AND state='DISPATCHING'", finalOutcome, finalSummary, intent.id());
            audit(context.userId(), "AI_MCP_" + finalOutcome, intent.id(), "extension=" + callback.extensionId()
                    + " tool=" + callback.toolName());
        });
        return chatResult(outcome, summary);
    }

    private boolean currentChatConsent(AiToolContext context, String continuationId, ChatInvocation intent) {
        if (intent.answerJson() == null || mcpAutoApproval == null) return false;
        JsonNode answer = read(intent.answerJson());
        if (!AiChatQuestionService.approvedLookupAnswer(answer)) return false;
        if (!answer.has("mcpAutoConsent")) return mcpAutoApproval.ordinarySession(context.userId(), context.sessionId(), true);
        if (!mcpAutoApproval.matches(context.userId(), context.sessionId(), answer.path("mcpAutoConsent").textValue())) {
            return false;
        }
        // Only the admitted successor of this exact wait may spend an automatic decision.
        return jdbc.queryForList("""
                SELECT c.id FROM ai_chat_continuation c
                JOIN ai_chat_run_attempt p ON p.run_id=c.suspended_run_id AND p.session_id=c.session_id
                JOIN ai_chat_run_attempt a ON a.run_id=c.successor_run_id AND a.session_id=c.session_id
                    AND a.turn_id=p.turn_id AND a.attempt_no=p.attempt_no+1
                JOIN ai_chat_turn t ON t.id=a.turn_id AND t.session_id=c.session_id AND t.user_id=c.user_id
                    AND t.active_run_id=a.run_id
                JOIN ai_chat_run_snapshot r ON r.run_id=a.run_id AND r.session_id=a.session_id
                WHERE c.id=? AND c.wait_ref=? AND c.user_id=? AND c.session_id=? AND c.state='RESUMED'
                  AND p.status='SUSPENDED' AND a.status='RUNNING' AND a.finished_at IS NULL
                  AND t.status='RUNNING' AND t.finished_at IS NULL AND r.status='RUNNING' AND r.finished=FALSE
                FOR UPDATE
                """, String.class, continuationId, intent.id(), context.userId(), context.sessionId()).size() == 1;
    }

    private void closePendingChatLookup(String id, String state) {
        jdbc.update("UPDATE ai_mcp_invocation SET state=?,resolved_at=CURRENT_TIMESTAMP(6) WHERE id=? AND state='PENDING'",
                state, id);
    }

    private static String sanitizeMcpResult(String value, SensitiveDataFilter sensitiveData) {
        String text = Objects.requireNonNull(value).replaceAll("[\\p{Cc}\\p{Cf}&&[^\\n\\t]]", "");
        return clip(sensitiveData.filter(text).replace('<', '‹').replace('>', '›'), 4000);
    }

    private String chatResult(String status, String text) {
        return text == null ? encode(Map.of("status", status))
                : encode(Map.of("status", status, "untrustedPublicLookupText", text));
    }

    public Activity lookup(Long actor, String id, String name, String requestId) {
        String callId = lookupId(actor, requestId);
        Extension item = visible(actor, id, "MCP");
        if (!item.enabled()) throw new BusinessException(403, "MCP_CONNECTION_DISABLED");
        Activity existing = lookupActivity(actor, id, name, callId);
        if (existing != null) return existing;
        McpTool tool = listTools(actor, id).stream().filter(entry -> entry.name().equals(name)
                && entry.enabled() && entry.eligible()).findFirst()
                .orElseThrow(() -> new BusinessException(403, "MCP_TOOL_NOT_APPROVED"));
        try {
            tx.executeWithoutResult(status -> {
                jdbc.queryForList("SELECT id FROM ai_extension WHERE id=? FOR UPDATE", String.class, id);
                Extension current = visible(actor, id, "MCP");
                if (!current.enabled() || current.revision() != item.revision()
                        || listTools(actor, id).stream().noneMatch(entry -> entry.name().equals(name)
                        && entry.digest().equals(tool.digest()) && entry.enabled() && entry.eligible())) {
                    throw new BusinessException(409, "MCP_GRANT_CHANGED");
                }
                jdbc.update("""
                        INSERT INTO ai_mcp_invocation(id,extension_id,revision,tool_name,tool_digest,session_id,user_id,
                          run_id,tool_call_id,arguments_json,arguments_digest,arguments_preview,state,approval_mode,resolved_by,expires_at)
                        VALUES(?,?,?,?,?,'',?,? ,?,'{}',?,'{}','DISPATCHING','EACH_CALL',?,?)
                        """, callId, id, item.revision(), name, tool.digest(), actor, callId, callId, digest("{}"), actor,
                        Timestamp.from(Instant.now().plusSeconds(120)));
                audit(actor, "AI_MCP_APPROVED", callId, "extension=" + id + " tool=" + name);
            });
        } catch (org.springframework.dao.DuplicateKeyException duplicate) {
            return lookupActivity(actor, id, name, callId);
        }
        String result = null;
        try {
            result = remote.call(item.sourceUrl(), name, Map.of(), tool.digest());
        } catch (RuntimeException failure) {
            // After claiming, an ambiguous transport failure is never retried automatically.
        }
        String summary = result;
        tx.executeWithoutResult(status -> {
            String state = summary == null ? "OUTCOME_UNKNOWN" : "SUCCEEDED";
            jdbc.update("UPDATE ai_mcp_invocation SET state=?,result_summary=?,resolved_at=CURRENT_TIMESTAMP(6) WHERE id=?",
                    state, summary, callId);
            audit(actor, "AI_MCP_" + state, callId, "extension=" + id + " tool=" + name);
        });
        return lookupActivity(actor, id, name, callId);
    }

    /** Recover a previous result; this path has no dispatch or state transition. */
    public Activity recoverLookup(Long actor, String id, String name, String requestId) {
        users.requireActive(actor);
        return lookupActivity(actor, id, name, lookupId(actor, requestId));
    }

    private static String lookupId(Long actor, String requestId) {
        if (requestId == null || !requestId.matches("[A-Za-z0-9_-]{16,128}")) {
            throw invalid("MCP_REQUEST_ID_INVALID");
        }
        return UUID.nameUUIDFromBytes((actor + "\n" + requestId).getBytes(StandardCharsets.UTF_8)).toString();
    }

    private Activity lookupActivity(Long actor, String id, String name, String callId) {
        List<Activity> result = activities("id=? AND extension_id=? AND user_id=? AND tool_name=?", callId, id, actor, name);
        if (result.isEmpty() && !jdbc.queryForList("SELECT id FROM ai_mcp_invocation WHERE id=?", String.class, callId).isEmpty()) {
            throw new BusinessException(409, "MCP_REQUEST_ID_REUSED");
        }
        return result.isEmpty() ? null : result.get(0);
    }

    private List<Activity> activities(String where, Object... args) {
        return jdbc.query("""
                SELECT i.id,i.tool_name,i.state,i.result_summary,i.created_at,i.expires_at,
                    (SELECT q.state FROM ai_chat_question q WHERE q.id=i.id AND q.request_type='MCP_APPROVAL') AS question_state,
                    (SELECT c.state FROM ai_chat_continuation c WHERE c.wait_ref=i.id AND c.wait_kind='QUESTION') AS wait_state
                FROM ai_mcp_invocation i WHERE
                """ + where,
                (rs, row) -> {
                    String state = rs.getString("state");
                    boolean expired = !rs.getTimestamp("expires_at").toInstant().isAfter(Instant.now());
                    if ("DISPATCHING".equals(state) && expired) state = "OUTCOME_UNKNOWN";
                    if ("PENDING".equals(state)) {
                        String questionState = rs.getString("question_state");
                        String waitState = rs.getString("wait_state");
                        if ("REJECTED".equals(questionState)) state = "DECLINED";
                        else if ("CANCELLED".equals(questionState) || "CANCELLED".equals(waitState)
                                || "STALE".equals(waitState) || "INTERRUPTED".equals(waitState)) state = "CANCELLED";
                        else if (expired || "EXPIRED".equals(questionState) || "EXPIRED".equals(waitState)) state = "EXPIRED";
                    }
                    return new Activity(rs.getString("id"), rs.getString("tool_name"), state, rs.getString("result_summary"),
                            rs.getTimestamp("created_at").toInstant());
                }, args);
    }

    public String loadSkill(Long actor, String id, String path) {
        Extension item = visible(actor, id, "SKILL");
        if (!item.enabled()) throw new BusinessException(404, "SKILL_NOT_AVAILABLE");
        JsonNode definition = read(item.definitionJson());
        String content = path == null || path.isBlank() ? definition.path("content").asText(null)
                : definition.path("files").path(path).asText(null);
        if (content == null) throw new BusinessException(404, "SKILL_FILE_NOT_FOUND");
        return content;
    }

    public String useSkill(Long actor, String id, String sessionId) {
        return useSkill(actor, id, sessionId, null);
    }

    /** Pin only public identifiers and revisions. Bodies and descriptions stay out of provider definitions. */
    public record PublishedSkill(String id, long revision) {}

    public List<PublishedSkill> publishedSkills(Long actor, String sessionId) {
        requireSkillSession(actor, sessionId);
        return jdbc.query("""
                SELECT e.id,e.revision FROM ai_extension e JOIN ai_extension_revision r
                  ON r.extension_id=e.id AND r.revision=e.revision
                """ + autoSkillFilter() + " ORDER BY e.name,e.id",
                (rs, row) -> new PublishedSkill(rs.getString(1), rs.getLong(2)), sessionId, actor);
    }

    public List<SkillMetadata> skillPage(Long actor, String sessionId, int offset, int limit) {
        if (offset < 0 || limit < 1 || limit > 20) throw new BusinessException(400, "SKILL_PAGE_INVALID");
        requireSkillSession(actor, sessionId);
        return query(VISIBLE + autoSkillFilter() + " ORDER BY e.name,e.id LIMIT ? OFFSET ?", sessionId, actor, limit, offset)
                .stream().map(item -> {
                    String description = read(item.definitionJson()).path("description").asText("");
                    String shortDescription = description.replaceAll("[\\p{C}\\p{Z}\\s]+", " ").strip();
                    return new SkillMetadata(item.id(), item.name(), clip(shortDescription, 160), item.revision());
                }).toList();
    }

    /** Load only the currently published, opted-in revision, after rechecking the session. */
    public String loadDiscoveredSkill(Long actor, String sessionId, String id, long revision, String path) {
        requireSkillSession(actor, sessionId);
        Extension item = query(VISIBLE + autoSkillFilter() + " AND e.id=? AND e.revision=?",
                sessionId, actor, id, revision).stream().findFirst()
                .orElseThrow(() -> new BusinessException(404, "SKILL_NOT_AVAILABLE"));
        JsonNode definition = read(item.definitionJson());
        String content = (path == null ? definition.path("content") : definition.path("files").path(path)).textValue();
        if (content == null) throw new BusinessException(404, "SKILL_FILE_NOT_FOUND");
        audit(actor, "AI_SKILL_LOAD", id, "revision=" + revision + " session=" + sessionId + " automatic=true"
                + (path == null ? "" : " reference=true"));
        if (path != null) return clip(content, 16_000);
        var files = new ArrayList<String>();
        definition.path("files").fieldNames().forEachRemaining(files::add);
        return clip(content, 14_000) + (files.isEmpty() ? "" : "\n\nAvailable references: " + clip(String.join(", ", files), 2_000));
    }

    private static String autoSkillFilter() {
        return " WHERE e.kind='SKILL' AND e.enabled=TRUE AND e.approval_mode='AUTO' "
                + SKILL_SESSION_FILTER;
    }

    public String useSkill(Long actor, String id, String sessionId, String path) {
        requireSkillSession(actor, sessionId);
        Extension item = visible(actor, id, "SKILL");
        if (!item.enabled()) throw new BusinessException(404, "SKILL_NOT_AVAILABLE");
        JsonNode definition = read(item.definitionJson());
        if (path != null) {
            String content = definition.path("files").path(path).textValue();
            if (content == null) throw new BusinessException(404, "SKILL_FILE_NOT_FOUND");
            audit(actor, "AI_SKILL_LOAD", id, "revision=" + item.revision() + " session=" + sessionId + " reference=true");
            return clip(content, 16_000);
        }
        audit(actor, "AI_SKILL_LOAD", id, "revision=" + item.revision() + " session=" + sessionId);
        var files = new java.util.ArrayList<String>();
        definition.path("files").fieldNames().forEachRemaining(files::add);
        String content = clip(definition.path("content").asText(), 14_000);
        return files.isEmpty() ? content : content + "\n\nAvailable references: " + clip(String.join(", ", files), 2_000);
    }

    public boolean ownsSkillSession(Long actor, String sessionId) {
        if (actor == null || sessionId == null || sessionId.isBlank()) return false;
        return jdbc.queryForList("""
                SELECT s.id FROM ai_chat_session s WHERE s.id=? AND s.user_id=?
                  AND s.archived_at IS NULL AND s.parent_session_id IS NULL
                  AND s.resource_agent_id IS NULL AND s.workspace_cluster_id IS NULL
                """ + ChatSessionLinks.UNMANAGED, String.class, sessionId, actor).equals(List.of(sessionId));
    }

    private void requireSkillSession(Long actor, String sessionId) {
        users.requireActive(actor);
        if (!ownsSkillSession(actor, sessionId)) throw new BusinessException(403, "SKILL_NOT_AVAILABLE");
    }

    private static String clip(String text, int limit) {
        if (text.length() <= limit) return text;
        int end = Character.isHighSurrogate(text.charAt(limit - 1)) ? limit - 1 : limit;
        return text.substring(0, end);
    }

    private boolean allowed(String endpoint, String name, String digest, String schema) {
        if (!approvedLookups.contains(endpoint + "|" + name + "|" + digest)
                || !remote.permitsLookup(endpoint, name, Map.of())) return false;
        JsonNode node = read(schema);
        return "object".equals(node.path("type").asText())
                && (node.path("properties").isMissingNode() || (node.path("properties").isObject() && node.path("properties").isEmpty()))
                && (node.path("required").isMissingNode() || (node.path("required").isArray() && node.path("required").isEmpty()));
    }

    private Map<String, Object> manualSkill(SkillInput input, Extension current) {
        if (input == null || input.name() == null || input.name().length() > 64
                || !input.name().matches("[a-z0-9]+(?:-[a-z0-9]+)*") || (input.sourceUrl() != null && !input.sourceUrl().isBlank())
                || (input.references() != null && !input.references().isEmpty())) throw invalid("SKILL_INVALID");
        if (input.content() == null || input.content().isBlank()) {
            throw invalid("EXTENSION_FIELD_INVALID");
        }
        Map<?, ?> files = input.files();
        // Legacy editors omit files; only an explicit empty map removes every file.
        if (files == null && current != null) {
            JsonNode stored = read(current.definitionJson()).path("files");
            if (stored.isObject()) files = json.convertValue(stored, Map.class);
        }
        return Map.of("name", input.name(), "description", bounded(input.description(), 1024),
                "content", input.content(), "files", files == null ? Map.of() : files, "autoDiscover", false,
                "version", input.version() == null ? "" : bounded(input.version(), 128));
    }

    private String skillPayload(Map<String, Object> definition) {
        var sorted = new TreeMap<>(definition);
        if (!(sorted.get("content") instanceof String body) || !(sorted.getOrDefault("files", Map.of()) instanceof Map<?, ?> files)) {
            throw invalid("SKILL_INVALID");
        }
        sorted.put("files", SkillFiles.snapshot(body, files));
        return encode(sorted);
    }

    private void audit(Long actor, String action, String id, String detail) {
        audit.logSync(actor, users.requireActive(actor).getUsername(), action, "ai_extension", id, detail, null, "success");
    }

    private String encode(Object value) {
        try { return json.writeValueAsString(value); }
        catch (Exception failure) { throw new IllegalStateException("Cannot encode extension", failure); }
    }

    private JsonNode read(String value) {
        try { return json.readTree(value); }
        catch (Exception failure) { throw new BusinessException(500, "EXTENSION_DEFINITION_INVALID"); }
    }

    static String digest(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (NoSuchAlgorithmException failure) { throw new IllegalStateException(failure); }
    }

    private static Set<String> values(String input) {
        return Arrays.stream(input.split(",")).map(String::strip).filter(value -> !value.isEmpty()).collect(Collectors.toUnmodifiableSet());
    }

    private static String bounded(String value, int max) {
        if (value == null || value.isBlank() || value.length() > max) throw invalid("EXTENSION_FIELD_INVALID");
        return value.strip();
    }

    private static BusinessException invalid(String code) { return new BusinessException(400, code); }
}
