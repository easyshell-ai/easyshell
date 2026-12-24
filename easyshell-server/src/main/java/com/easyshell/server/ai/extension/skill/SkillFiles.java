package com.easyshell.server.ai.extension.skill;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;

import java.io.IOException;
import java.util.Collections;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import static com.easyshell.server.ai.extension.skill.SkillDocument.invalid;

/** Relative paths and UTF-8 contents only. File names and Git modes convey no execution rights. */
public final class SkillFiles {
    private static final Set<String> EXTENSIONS = Set.of(
            "md", "markdown", "mdx", "txt", "rst", "adoc", "csv", "tsv", "sql", "graphql", "xml", "html", "htm", "css", "svg",
            "json", "jsonc", "jsonl", "ndjson", "yaml", "yml", "toml", "ini", "cfg", "conf", "config", "properties",
            "env", "lock", "tf", "hcl", "proto", "example", "sample", "tpl", "tmpl", "template", "j2", "jinja",
            "jinja2", "mustache", "hbs", "handlebars", "ejs", "erb", "liquid", "gotmpl", "patch", "diff",
            "sh", "bash", "zsh", "fish", "ps1", "bat", "cmd", "py", "pyi", "js", "mjs", "cjs", "jsx", "ts",
            "mts", "cts", "tsx", "rb", "pl", "php", "lua", "r", "go", "rs", "java", "kt", "kts", "swift",
            "c", "h", "cpp", "hpp", "cs", "awk", "sed");
    private static final Set<String> TEXT_NAMES = Set.of("readme", "license", "notice", "changelog", "makefile", "dockerfile");
    private static final Set<String> TEXT_DIRECTORIES = Set.of("scripts", "bin", "lib", "helpers", "config", "configs",
            "assets", "templates", "references", "examples");

    private SkillFiles() { }

    static boolean usableSegment(String name) {
        return !name.startsWith(".") && !name.equalsIgnoreCase("node_modules") && !name.equalsIgnoreCase("SKILL.md");
    }

    static boolean supported(String path) {
        if (!SkillDocument.safeRelativePath(path)) return false;
        for (String part : path.split("/")) {
            if (!usableSegment(part)) return false;
        }
        String lower = path.toLowerCase(Locale.ROOT);
        String name = lower.substring(lower.lastIndexOf('/') + 1);
        int dot = name.lastIndexOf('.');
        if (dot >= 0) return EXTENSIONS.contains(name.substring(dot + 1));
        int slash = lower.indexOf('/');
        return TEXT_NAMES.contains(name) || slash > 0 && TEXT_DIRECTORIES.contains(lower.substring(0, slash));
    }

    /** Each prefix has exactly one spelling and one kind, regardless of insertion order. */
    static void checkPaths(Iterable<String> paths) {
        var nodes = new TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER);
        for (String path : paths) {
            if (!SkillDocument.safeRelativePath(path)) throw invalid("SKILL_RESOURCE_PATH_INVALID");
            for (int i = path.indexOf('/'); i >= 0; i = path.indexOf('/', i + 1)) {
                String prefix = path.substring(0, i);
                String directory = prefix + "/";
                String existing = nodes.putIfAbsent(prefix, directory);
                if (existing != null && !existing.equals(directory)) throw invalid("SKILL_RESOURCE_PATH_INVALID");
            }
            if (nodes.putIfAbsent(path, path) != null) throw invalid("SKILL_RESOURCE_PATH_INVALID");
        }
    }

    public static Map<String, String> snapshot(String body, Map<?, ?> files) {
        int bodyBytes = SkillDocument.textBytes(body, SkillDocument.MAX_DOCUMENT_BYTES, "SKILL_TEXT_INVALID", "SKILL_IMPORT_TOO_LARGE");
        if (files == null) throw invalid("SKILL_RESOURCE_PATH_INVALID");
        if (files.size() > SkillDocument.MAX_RESOURCES) throw invalid("SKILL_IMPORT_TOO_LARGE");
        int remaining = SkillDocument.MAX_SNAPSHOT_BYTES - bodyBytes;
        var snapshot = new TreeMap<String, String>();
        for (var file : files.entrySet()) {
            if (!(file.getKey() instanceof String path) || !supported(path)) throw invalid("SKILL_RESOURCE_PATH_INVALID");
            if (!(file.getValue() instanceof String text)) throw invalid("SKILL_TEXT_INVALID");
            remaining -= SkillDocument.textBytes(text, Math.min(remaining, SkillDocument.MAX_RESOURCE_BYTES),
                    "SKILL_TEXT_INVALID", "SKILL_IMPORT_TOO_LARGE");
            snapshot.put(path, text);
        }
        checkPaths(snapshot.keySet());
        return Collections.unmodifiableMap(snapshot);
    }

    /** Jackson's default String map binding coerces scalar values and silently overwrites duplicate names. */
    public static final class Reader extends JsonDeserializer<Map<String, String>> {
        @Override
        public Map<String, String> deserialize(JsonParser parser, DeserializationContext context) throws IOException {
            if (parser.hasToken(JsonToken.START_OBJECT)) {
                var files = new TreeMap<String, String>();
                while (parser.nextToken() == JsonToken.FIELD_NAME) {
                    String path = parser.currentName();
                    if (files.size() >= SkillDocument.MAX_RESOURCES || files.containsKey(path)
                            || parser.nextToken() != JsonToken.VALUE_STRING
                            || parser.getTextLength() > SkillDocument.MAX_RESOURCE_BYTES) {
                        return context.reportInputMismatch(Map.class, "Invalid Skill file");
                    }
                    files.put(path, parser.getText());
                }
                if (parser.hasToken(JsonToken.END_OBJECT)) return files;
            }
            return context.reportInputMismatch(Map.class, "Expected a Skill file map");
        }
    }
}
