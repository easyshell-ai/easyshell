package com.easyshell.server.ai.chat;

import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;

/** Closed inventory of shipped instructions. Configuration and request data cannot select a resource path. */
public enum BuiltinPrompt {
    BASE("core", "assistant"),
    TRUST("core", "trust"),
    DISCOVERY("core", "discovery"),
    PERSISTENT_SELECTION("core", "persistent-selection"),
    INTERACTIVE("core", "interactive"),
    CHILD("core", "child"),
    NOTEBOOK("core", "notebook"),
    FORMS("core", "forms"),
    MCP("core", "selected-mcp"),
    KNOWLEDGE("core", "selected-knowledge"),
    EMPTY_TARGETS("core", "empty-targets"),
    EMPTY_RETRY("core", "empty-retry"),
    PLAN("modes", "plan"),
    CHILD_PLAN("modes", "child-plan"),
    NO_TOOLS("modes", "no-tools"),
    REVIEW("modes", "review"),
    RETRIEVAL("modes", "retrieval"),
    EXPERT("agents", "expert"),
    OPERATIONS("agents", "operations"),
    SECURITY("agents", "security"),
    AGENT_SAFETY("agents", "safety"),
    CONFIGURATION("operations", "configuration"),
    INCIDENT("operations", "incident"),
    SUBSCRIPTION("operations", "subscription"),
    GENERATION("security", "finding-generation"),
    INVESTIGATION("security", "investigation"),
    INVESTIGATION_PLAN("security", "investigation-plan"),
    INVESTIGATION_RETRY("security", "investigation-retry"),
    INSPECTION("inspection", "analysis"),
    DRAFT_RECEIPT("internal", "draft-receipt"),
    INQUIRY("internal", "inquiry"),
    CHANNEL("internal", "channel"),
    SCRIPT_EDITOR("internal", "script-editor"),
    SKILL_DRAFT("internal", "skill-draft"),
    SESSION_SUMMARY("internal", "session-summary"),
    TITLE("internal", "title"),
    COMPACTION("internal", "compaction");

    public record Definition(String module, String id, int version, String sha256, String content) {}

    private final Definition definition;
    private static final List<Definition> CATALOG = Arrays.stream(values()).map(BuiltinPrompt::definition).toList();

    BuiltinPrompt(String module, String id) {
        String path = "ai/prompts/" + module + "/" + id + ".txt";
        try {
            String text = new ClassPathResource(path).getContentAsString(StandardCharsets.UTF_8).strip();
            if (text.isEmpty()) throw new IllegalStateException("Empty prompt: " + path);
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            definition = new Definition(module, id, 1, HexFormat.of().formatHex(digest), text);
        } catch (IOException | NoSuchAlgorithmException failure) {
            throw new IllegalStateException("Cannot load prompt: " + path, failure);
        }
    }

    public static List<Definition> catalog() { return CATALOG; }
    public Definition definition() { return definition; }
    public String content() { return definition.content(); }
}
