package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.capability.CapabilityRegistry;
import com.easyshell.server.ai.attachment.AttachmentInputs;
import com.easyshell.server.ai.extension.SkillReferences;
import com.easyshell.server.ai.capability.ToolSnapshot;
import com.easyshell.server.ai.chat.BuiltinPrompt;
import com.easyshell.server.ai.config.PromptSettings;
import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.resource.ResourceScope;
import com.easyshell.server.ai.service.ChatSessionLinks;
import com.easyshell.server.ai.tool.scope.ResourceScopes;
import com.easyshell.server.ai.usage.ActualUsageRecorder;
import com.easyshell.server.common.exception.BusinessException;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/** An allowlisted projection of a single final prompt. Never serialize the SDK request or callbacks. */
final class RequestEvidence {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ObjectReader READER = JSON.readerFor(Snapshot.class)
            .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .withFeatures(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES,
                    DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
            .without(DeserializationFeature.ACCEPT_FLOAT_AS_INT);
    private RequestEvidence() {}

    record Definition(CapabilityRegistry.Identity identity, String connectionId, String description, String inputSchema,
                      InstructionSet.Visibility visibility) {}
    record Resource(String agent, String type, String id, long generation, long membership) {}
    enum Kind { MESSAGE, DELEGATION, ATTACHMENT, REPORT, SKILL, CHECKPOINT, WITHHELD, UNAVAILABLE }
    record Reference(Kind kind, String sessionId, Long messageId, String textDigest, Long checkpointId,
                     Long keepFrom, List<AttachmentInputs.Part> attachments) {}
    record Audience(@JsonProperty(required = true) boolean delegated, ChatSessionLinks links, List<Resource> resources,
                    List<ResourceScope.HostTarget> hosts, String connector, String knowledge, String mcp,
                    String skill, String skillPath, Long skillRevision) {}
    record Snapshot(int version, ChatExecutionMode mode, Audience audience, List<InstructionSet.Snapshot> instructions,
                    BuiltinPrompt.Definition retryInstruction, List<Reference> inputs, boolean compacted,
                    RequestWindow estimate, Long bindingRevision, int schemaBytes, String offerDigest,
                    List<Definition> tools) {}

    static ActualUsageRecorder.Request capture(OrchestratorRequest request, Prompt prompt, ToolSnapshot snapshot,
                                               RequestWindow estimate, int iteration, int retry) {
        var run = request.getRun();
        var context = request.getToolContext();
        var scope = context.scope();
        var skill = request.getSelectedSkill();
        boolean bound = ResourceScopes.isBound(scope);
        var audience = new Audience(run.isDelegated(), context.links(), bound ? ResourceScopes.parentProofs(scope).stream()
                .map(p -> new Resource(p.resourceAgentId(), p.resourceType().name(), p.resourceId(),
                        p.resourceGeneration(), p.membershipRevision())).toList() : List.of(),
                bound ? ResourceScopes.selectedHosts(scope) : List.of(), request.getConnectorId(),
                request.getSelectedKnowledgeBaseId(), request.getSelectedMcpId(), skill == null ? null : skill.id(),
                skill == null ? null : skill.path(), skill == null ? null : skill.revision());
        var inputs = new ArrayList<Reference>();
        var instructions = new ArrayList<InstructionSet.Snapshot>();
        boolean compacted = false;
        for (var message : prompt.getInstructions()) {
            if (message instanceof SystemMessage system) {
                var assembled = request.getInstructions().get(system);
                if (assembled == null || !assembled.sha256().equals(digest(system.getText()))) {
                    throw new IllegalStateException("UNVERIFIED_SYSTEM_INSTRUCTIONS");
                }
                instructions.add(assembled);
            } else if (message instanceof UserMessage user) {
                var metadata = user.getMetadata();
                compacted |= ContinuationPayload.CHECKPOINT.equals(metadata.get(ContinuationPayload.REFERENCE));
                inputs.add(reference(request, user));
            }
        }
        var definitions = definitions(prompt, snapshot);
        var data = new Snapshot(1, context.executionMode(), audience, instructions,
                retry == 0 ? null : BuiltinPrompt.EMPTY_RETRY.definition(), inputs, compacted, estimate,
                snapshot.bindingRevision(), snapshot.schemaBytes(), digest(encode(snapshot.identities())), definitions);
        return new ActualUsageRecorder.Request(context.userId(), run.runId(), iteration, retry, encode(data));
    }

    private static Reference reference(OrchestratorRequest request, UserMessage user) {
        var metadata = user.getMetadata();
        Object source = metadata.get(ContinuationPayload.REFERENCE);
        var proof = AttachmentInputs.evidence(user, request.getUserId());
        Long id = proof != null ? proof.messageId() : (Long) metadata.get(ContinuationPayload.USER_MESSAGE_ID);
        String session = proof == null ? request.getSessionId() : proof.sessionId();
        Kind kind;
        if (ContinuationPayload.isReport(user)) {
            kind = Kind.REPORT;
            session = (String) metadata.get(ContinuationPayload.REPORT_SESSION_ID);
            id = (Long) metadata.get(ContinuationPayload.REPORT_MESSAGE_ID);
            if (session == null || session.isBlank() || id == null || id <= 0) throw new IllegalStateException("INVALID_REPORT_SOURCE");
        } else if (ContinuationPayload.CHECKPOINT.equals(source)) {
            kind = metadata.containsKey("checkpointId") ? Kind.CHECKPOINT : Kind.UNAVAILABLE;
        } else if (ContinuationPayload.ATTACHMENT.equals(source)) {
            kind = Kind.ATTACHMENT;
        } else if (SkillReferences.SOURCE.equals(source)) {
            kind = request.getSkillReferences().supplied(user) ? Kind.SKILL : Kind.UNAVAILABLE;
        } else if (id != null) {
            kind = request.getRun().isDelegated() ? Kind.DELEGATION : Kind.MESSAGE;
        } else {
            kind = Kind.WITHHELD;
        }
        String hash = kind == Kind.WITHHELD || kind == Kind.UNAVAILABLE ? null : digest(user.getText());
        return new Reference(kind, session, id, hash, (Long) metadata.get("checkpointId"),
                (Long) metadata.get("keepFrom"), proof == null ? List.of() : proof.attachments());
    }

    private static List<Definition> definitions(Prompt prompt, ToolSnapshot snapshot) {
        var offered = prompt.getOptions() instanceof ToolCallingChatOptions options ? options.getToolCallbacks() : null;
        if (offered == null && snapshot.identities().isEmpty()) return List.of();
        if (offered == null || offered.size() != snapshot.identities().size()) throw changed();
        var result = new ArrayList<Definition>(offered.size());
        for (int i = 0; i < offered.size(); i++) {
            var id = snapshot.identities().get(i);
            var tool = offered.get(i).getToolDefinition();
            if (!id.capabilityKey().equals(tool.name()) || !id.definitionDigest().equals(
                    digest(tool.name() + '\0' + tool.description() + '\0' + tool.inputSchema()))) throw changed();
            // Safe JSON may be reformatted by the filter. Keep the reviewed wire definition byte-exact.
            boolean withheld = !safeDefinition(tool.description(), tool.inputSchema());
            result.add(new Definition(id, snapshot.connectionId(tool.name()), withheld ? null : tool.description(),
                    withheld ? null : tool.inputSchema(), withheld ? InstructionSet.Visibility.WITHHELD : InstructionSet.Visibility.INCLUDED));
        }
        return result;
    }

    private static IllegalStateException changed() { return new IllegalStateException("TOOL_OFFER_CHANGED"); }

    static boolean safeDefinition(String description, String schema) {
        return unchanged(description) && unchanged(schema);
    }

    private static boolean unchanged(String original) {
        String filtered = PromptSettings.safeText(original);
        if (filtered == null || "***".equals(filtered)) return false;
        if (filtered.equals(original)) return true;
        try {
            return JSON.readTree(original).equals(JSON.readTree(filtered));
        } catch (JsonProcessingException malformed) {
            return false;
        }
    }

    static Snapshot verified(String body, String sha256, int retry) {
        if (body == null || !digest(body).equals(sha256)) throw invalid();
        try {
            Snapshot snapshot = READER.readValue(body);
            if (snapshot == null || snapshot.version() != 1 || snapshot.mode() == null || snapshot.audience() == null
                    || snapshot.audience().delegated() || snapshot.audience().links() == null
                    || snapshot.audience().resources() == null || snapshot.audience().hosts() == null
                    || snapshot.instructions() == null || snapshot.instructions().isEmpty() || snapshot.inputs() == null
                    || snapshot.tools() == null || snapshot.schemaBytes() < 0
                    || snapshot.bindingRevision() != null && snapshot.bindingRevision() <= 0
                    || retry < 0 || retry > 1 || (retry == 1) != (snapshot.retryInstruction() != null)) throw invalid();
            var instruction = snapshot.retryInstruction();
            if (instruction != null && (!"core".equals(instruction.module()) || !"empty-retry".equals(instruction.id())
                    || instruction.version() <= 0 || !digest(instruction.content()).equals(instruction.sha256()))) throw invalid();
            snapshot.instructions().forEach(RequestEvidence::verifyInstruction);
            var identities = snapshot.tools().stream().map(Definition::identity).toList();
            if (!digest(encode(identities)).equals(snapshot.offerDigest())) throw invalid();
            snapshot.tools().forEach(RequestEvidence::verifyDefinition);
            return snapshot;
        } catch (JsonProcessingException | IllegalArgumentException | NullPointerException malformed) {
            throw invalid();
        }
    }

    private static void verifyInstruction(InstructionSet.Snapshot instruction) {
        if (instruction.content() == null || instruction.sources().isEmpty() || !isDigest(instruction.sha256())) throw invalid();
        boolean redacted = false;
        for (var source : instruction.sources()) {
            if (source.module().isBlank() || source.id().isBlank() || !isDigest(source.sha256())
                    || source.visibility() == null || source.version() != null && source.version() <= 0) throw invalid();
            redacted |= source.visibility() == InstructionSet.Visibility.WITHHELD;
        }
        if (redacted != (instruction.redactedSha256() != null) || !digest(instruction.content()).equals(
                redacted ? instruction.redactedSha256() : instruction.sha256())) throw invalid();
    }

    private static void verifyDefinition(Definition tool) {
        var id = tool.identity();
        if (tool.visibility() == null || id.contractVersion() <= 0 || id.capabilityKey().isBlank()
                || !isDigest(id.definitionDigest())) throw invalid();
        boolean included = tool.visibility() == InstructionSet.Visibility.INCLUDED;
        if (included != (tool.description() != null) || included != (tool.inputSchema() != null)) throw invalid();
        if (included && !id.definitionDigest().equals(digest(id.capabilityKey() + '\0' + tool.description()
                + '\0' + tool.inputSchema()))) throw invalid();
    }

    private static boolean isDigest(String value) {
        return value.length() == 64 && value.chars().allMatch(HexFormat::isHexDigit);
    }

    static BusinessException invalid() {
        return BusinessException.coded(404, "CHAT_REQUEST_UNAVAILABLE");
    }

    private static String encode(Object value) {
        try { return JSON.writeValueAsString(value); }
        catch (JsonProcessingException e) { throw new IllegalStateException("REQUEST_EVIDENCE_UNAVAILABLE", e); }
    }

    static String digest(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
