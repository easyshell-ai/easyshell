package com.easyshell.server.ai.extension.skill;

import com.easyshell.server.common.exception.BusinessException;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.error.YAMLException;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.NodeTuple;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.Tag;

import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

record SkillDocument(String name, String description, String body, String version, boolean autoDiscover) {
    static final int MAX_DOCUMENT_BYTES = 256_000;
    static final int MAX_RESOURCE_BYTES = 64_000;
    static final int MAX_SNAPSHOT_BYTES = 512_000;
    static final int MAX_RESOURCES = 24;
    static final int MAX_VERSION_LENGTH = 128;
    private static final int MAX_FRONTMATTER_CHARS = 16_384;
    private static final Pattern NAME = Pattern.compile("[a-z0-9]+(?:-[a-z0-9]+)*");
    private static final Pattern SEGMENT = Pattern.compile("[a-zA-Z0-9_.-]{1,128}");
    private static final Pattern FRONTMATTER_END = Pattern.compile("(?m)^---[ \\t]*(?:\n|$)");
    private static final Set<String> FIELDS = Set.of("name", "description", "license", "compatibility",
            "metadata", "allowed-tools", "disable-model-invocation");

    static SkillDocument parse(String text, String expectedName) {
        return parse(text, expectedName, false);
    }

    static SkillDocument parse(String text, String expectedName, boolean openCodeCatalog) {
        requireText(text, MAX_DOCUMENT_BYTES, "SKILL_DOCUMENT_INVALID");
        String normalized = text.replace("\r\n", "\n").replace('\r', '\n');
        if (normalized.startsWith("\ufeff")) {
            normalized = normalized.substring(1);
        }
        int firstLine = normalized.indexOf('\n');
        if (firstLine < 0 || !normalized.substring(0, firstLine).equals("---")) {
            throw invalid("SKILL_FRONTMATTER_INVALID");
        }
        var end = FRONTMATTER_END.matcher(normalized).region(firstLine + 1, normalized.length());
        if (!end.find() || end.start() - firstLine > MAX_FRONTMATTER_CHARS) {
            throw invalid("SKILL_FRONTMATTER_INVALID");
        }

        Map<String, Node> frontmatter;
        LoaderOptions options = new LoaderOptions();
        options.setNestingDepthLimit(8);
        options.setMaxAliasesForCollections(0);
        options.setCodePointLimit(MAX_FRONTMATTER_CHARS);
        try {
            frontmatter = mapping(new Yaml(options).compose(
                    new StringReader(normalized.substring(firstLine + 1, end.start()))));
        } catch (YAMLException e) {
            throw invalid("SKILL_FRONTMATTER_INVALID");
        }
        if (!FIELDS.containsAll(frontmatter.keySet())) {
            throw invalid("SKILL_FRONTMATTER_INVALID");
        }

        String label = requiredString(frontmatter.get("name"), openCodeCatalog ? 128 : 64);
        // OpenCode's catalog entry is the ID; frontmatter may use a human-readable display name.
        String name = openCodeCatalog ? expectedName : label;
        if (!validName(name) || expectedName != null && !expectedName.equals(name)) {
            throw invalid("SKILL_NAME_INVALID");
        }
        String description = requiredString(frontmatter.get("description"), 1024);
        checkOptional(frontmatter, "license", 1024);
        checkOptional(frontmatter, "compatibility", 500);
        checkOptional(frontmatter, "allowed-tools", 1024); // Inert metadata; never grants a tool.

        Boolean disableInvocation = frontmatter.containsKey("disable-model-invocation")
                ? booleanValue(frontmatter.get("disable-model-invocation")) : null;
        Boolean autoInvoke = null;
        String version = null;
        if (frontmatter.containsKey("metadata")) {
            for (var entry : mapping(frontmatter.get("metadata")).entrySet()) {
                switch (entry.getKey()) {
                    case "opencode/autoinvoke" -> autoInvoke = booleanValue(entry.getValue());
                    case "version" -> version = version(string(entry.getValue()));
                    default -> string(entry.getValue());
                }
            }
        }
        String body = normalized.substring(end.end());
        if (body.isBlank()) {
            throw invalid("SKILL_BODY_INVALID");
        }
        return new SkillDocument(name, description, body, version,
                autoInvoke != null ? autoInvoke : !Boolean.TRUE.equals(disableInvocation));
    }

    private static Map<String, Node> mapping(Node node) {
        if (!(node instanceof MappingNode mapping) || !Tag.MAP.equals(node.getTag()) || node.getAnchor() != null) {
            throw invalid("SKILL_FRONTMATTER_INVALID");
        }
        Map<String, Node> result = new LinkedHashMap<>();
        for (NodeTuple pair : mapping.getValue()) {
            String key = requiredString(pair.getKeyNode(), 256);
            if (result.putIfAbsent(key, pair.getValueNode()) != null) {
                throw invalid("SKILL_FRONTMATTER_INVALID");
            }
        }
        return result;
    }

    private static String string(Node node) {
        if (!(node instanceof ScalarNode scalar) || !Tag.STR.equals(node.getTag()) || node.getAnchor() != null) {
            throw invalid("SKILL_FRONTMATTER_INVALID");
        }
        return requireText(scalar.getValue(), MAX_FRONTMATTER_CHARS, "SKILL_FRONTMATTER_INVALID");
    }

    private static String requiredString(Node node, int limit) {
        String value = string(node);
        if (value.isBlank() || value.length() > limit) {
            throw invalid("SKILL_FRONTMATTER_INVALID");
        }
        return value;
    }

    private static void checkOptional(Map<String, Node> fields, String name, int limit) {
        if (fields.containsKey(name)) {
            requiredString(fields.get(name), limit);
        }
    }

    private static boolean booleanValue(Node node) {
        if (node instanceof ScalarNode scalar && node.getAnchor() == null
                && (Tag.STR.equals(node.getTag()) || Tag.BOOL.equals(node.getTag()))) {
            if ("true".equals(scalar.getValue())) return true;
            if ("false".equals(scalar.getValue())) return false;
        }
        throw invalid("SKILL_FRONTMATTER_INVALID");
    }

    static String version(String version) {
        if (version.isBlank() || version.length() > MAX_VERSION_LENGTH
                || version.chars().anyMatch(Character::isISOControl)) {
            throw invalid("SKILL_VERSION_INVALID");
        }
        return version;
    }

    static boolean validName(String name) {
        return name != null && name.length() <= 64 && NAME.matcher(name).matches();
    }

    static boolean safeRelativePath(String path) {
        if (path == null || path.length() > 256) return false;
        String[] parts = path.split("/", -1);
        if (parts.length > 8) return false;
        for (String part : parts) {
            if (!SEGMENT.matcher(part).matches() || part.equals(".") || part.equals("..")) return false;
        }
        return true;
    }

    static boolean documentResource(String path) {
        if (!safeRelativePath(path)) return false;
        for (String part : path.split("/")) {
            if (part.startsWith(".") || part.equalsIgnoreCase("scripts")
                    || part.equalsIgnoreCase("node_modules") || part.equalsIgnoreCase("SKILL.md")) return false;
        }
        String lower = path.toLowerCase(Locale.ROOT);
        return lower.endsWith(".md") || lower.endsWith(".txt");
    }

    static String decode(byte[] bytes) {
        try {
            return requireText(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString(),
                    bytes.length, "SKILL_TEXT_INVALID");
        } catch (CharacterCodingException e) {
            throw invalid("SKILL_TEXT_INVALID");
        }
    }

    static String requireText(String text, int limit, String error) {
        if (text == null || text.length() > limit || !StandardCharsets.UTF_8.newEncoder().canEncode(text)
                || text.getBytes(StandardCharsets.UTF_8).length > limit
                || text.chars().anyMatch(c -> Character.isISOControl(c) && c != '\n' && c != '\r' && c != '\t')) {
            throw invalid(error);
        }
        return text;
    }

    static BusinessException invalid(String error) {
        return new BusinessException(400, error, error);
    }
}
