package com.easyshell.server.ai.extension.skill;

import com.fasterxml.jackson.databind.JsonNode;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

import static com.easyshell.server.ai.extension.skill.SkillDocument.invalid;

/** Git object reads pinned to a full commit, using GitHub's API to check the file modes before fetching blobs. */
final class GitHubSkillSource {
    private static final URI API = URI.create("https://api.github.com/");
    private static final String JSON = "application/vnd.github+json";
    private static final String RAW = "application/vnd.github.raw+json";
    private static final int MAX_TREE_BYTES = 192_000;
    private static final int MAX_TREES = 16;
    private static final Pattern SHA = Pattern.compile("[a-fA-F0-9]{40}");
    private static final Pattern OWNER = Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9-]{0,38}");
    private static final Pattern REPOSITORY = Pattern.compile("[a-zA-Z0-9_.-]{1,100}");

    private final SkillSourceReader reader;
    private final long deadline;
    private int treesRead;

    GitHubSkillSource(SkillSourceReader reader, long deadline) {
        this.reader = reader;
        this.deadline = deadline;
    }

    SkillImportService.Snapshot preview(URI source) {
        GitHubLocation location = locate(source);
        URI git = API.resolve("repos/" + location.owner() + "/" + location.repository() + "/git/");
        JsonNode commit = json(git.resolve("commits/" + location.commit()), MAX_TREE_BYTES);
        if (!location.commit().equalsIgnoreCase(commit.path("sha").asText())) {
            throw invalid("SKILL_GITHUB_RESPONSE_INVALID");
        }
        String skillTree = objectId(commit.path("tree").path("sha"));
        for (String segment : location.path()) {
            GitEntry directory = tree(git, skillTree).get(segment);
            if (directory == null || !directory.directory()) throw invalid("SKILL_GITHUB_ENTRY_NOT_FOUND");
            skillTree = directory.sha();
        }

        Map<String, GitEntry> entries = tree(git, skillTree);
        GitEntry skill = entries.get("SKILL.md");
        if (skill == null || !skill.regular()) throw invalid("SKILL_GITHUB_ENTRY_NOT_FOUND");
        byte[] entry = readBlob(git, skill, SkillDocument.MAX_DOCUMENT_BYTES);
        String expectedName = location.path().isEmpty() ? null : location.path().get(location.path().size() - 1);
        SkillDocument document = SkillDocument.parse(SkillDocument.decode(entry), expectedName);

        Map<String, GitEntry> candidates = new LinkedHashMap<>();
        collect(git, entries, "", 1, candidates, new HashSet<>());
        Map<String, String> files = new LinkedHashMap<>();
        int remaining = SkillDocument.MAX_SNAPSHOT_BYTES - entry.length;
        for (var candidate : candidates.entrySet()) {
            byte[] data = readBlob(git, candidate.getValue(), SkillImportService.resourceLimit(remaining));
            remaining -= data.length;
            files.put(candidate.getKey(), SkillDocument.decode(data));
        }
        return SkillImportService.snapshot(document, files, location.commit(), source);
    }

    private void collect(URI git, Map<String, GitEntry> entries, String prefix, int depth,
                         Map<String, GitEntry> files, HashSet<String> seen) {
        for (var entry : entries.entrySet()) {
            String name = entry.getKey();
            String path = prefix + name;
            GitEntry object = entry.getValue();
            if (!usableSegment(name) || !SkillDocument.safeRelativePath(path)) continue;
            if (object.regular() && SkillDocument.documentResource(path)) {
                if (!seen.add(path.toLowerCase(Locale.ROOT))) throw invalid("SKILL_RESOURCE_PATH_INVALID");
                if (files.size() >= SkillDocument.MAX_RESOURCES) throw invalid("SKILL_IMPORT_TOO_LARGE");
                files.put(path, object);
            } else if (object.directory() && depth < 8 && !name.equalsIgnoreCase("SKILL.md")) {
                Map<String, GitEntry> child = tree(git, object.sha());
                if (!child.containsKey("SKILL.md")) collect(git, child, path + "/", depth + 1, files, seen);
            }
        }
    }

    private Map<String, GitEntry> tree(URI git, String sha) {
        if (++treesRead > MAX_TREES) throw invalid("SKILL_IMPORT_TOO_LARGE");
        JsonNode root = json(git.resolve("trees/" + sha), MAX_TREE_BYTES);
        JsonNode entries = root.path("tree");
        JsonNode truncated = root.path("truncated");
        if (!sha.equalsIgnoreCase(root.path("sha").asText()) || !entries.isArray()
                || !truncated.isBoolean() || truncated.booleanValue()) {
            throw invalid("SKILL_GITHUB_RESPONSE_INVALID");
        }
        Map<String, GitEntry> files = new LinkedHashMap<>();
        for (JsonNode node : entries) {
            String path = node.path("path").textValue();
            if (path == null || path.contains("/")) throw invalid("SKILL_GITHUB_RESPONSE_INVALID");
            GitEntry entry = new GitEntry(node.path("mode").asText(), node.path("type").asText(),
                    objectId(node.path("sha")), node.path("size"));
            if (files.putIfAbsent(path, entry) != null) throw invalid("SKILL_GITHUB_RESPONSE_INVALID");
        }
        return files;
    }

    private byte[] readBlob(URI git, GitEntry object, int limit) {
        if (!object.size().isIntegralNumber() || !object.size().canConvertToInt() || object.size().intValue() < 0) {
            throw invalid("SKILL_GITHUB_RESPONSE_INVALID");
        }
        int size = object.size().intValue();
        if (size > limit) throw invalid("SKILL_IMPORT_TOO_LARGE");
        byte[] bytes = reader.read(API, git.resolve("blobs/" + object.sha()), RAW, size, deadline);
        if (bytes.length != size || !object.sha().equals(blobId(bytes))) {
            throw invalid("SKILL_GITHUB_RESPONSE_INVALID");
        }
        return bytes;
    }

    static String blobId(byte[] bytes) {
        try {
            // Git's SHA-1 object ID includes the object type and size, not just the raw bytes.
            MessageDigest digest = MessageDigest.getInstance("SHA-1");
            digest.update(("blob " + bytes.length + "\0").getBytes(StandardCharsets.US_ASCII));
            return HexFormat.of().formatHex(digest.digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-1 is required for Git object IDs", e);
        }
    }

    private JsonNode json(URI target, int limit) {
        return SkillImportService.json(reader.read(API, target, JSON, limit, deadline), "SKILL_GITHUB_RESPONSE_INVALID");
    }

    private static String objectId(JsonNode node) {
        String value = node.textValue();
        if (value == null || !SHA.matcher(value).matches()) throw invalid("SKILL_GITHUB_RESPONSE_INVALID");
        return value.toLowerCase(Locale.ROOT);
    }

    private static GitHubLocation locate(URI uri) {
        String path = uri.getPath();
        if (path.isEmpty()) throw invalid("SKILL_GITHUB_SOURCE_INVALID");
        String[] parts = path.substring(1).split("/");
        boolean raw = "raw.githubusercontent.com".equalsIgnoreCase(uri.getHost());
        if (parts.length < 4 || !OWNER.matcher(parts[0]).matches()
                || !REPOSITORY.matcher(parts[1]).matches()) throw invalid("SKILL_GITHUB_SOURCE_INVALID");
        boolean blob = raw || "blob".equals(parts[2]);
        if (!blob && !"tree".equals(parts[2])) throw invalid("SKILL_GITHUB_SOURCE_INVALID");
        int ref = raw ? 2 : 3;
        if (!SHA.matcher(parts[ref]).matches()) throw invalid("SKILL_GITHUB_COMMIT_REQUIRED");
        int end = parts.length;
        if (blob) {
            if (end <= ref + 1 || !parts[end - 1].equals("SKILL.md")) throw invalid("SKILL_GITHUB_SOURCE_INVALID");
            end--;
        }
        List<String> directory = new ArrayList<>();
        for (int i = ref + 1; i < end; i++) {
            if (directory.size() == 8 || !usableSegment(parts[i])) throw invalid("SKILL_GITHUB_SOURCE_INVALID");
            directory.add(parts[i]);
        }
        return new GitHubLocation(parts[0], parts[1], parts[ref].toLowerCase(Locale.ROOT), List.copyOf(directory));
    }

    private static boolean usableSegment(String name) {
        return SkillDocument.safeRelativePath(name) && !name.startsWith(".")
                && !name.equalsIgnoreCase("scripts") && !name.equalsIgnoreCase("node_modules");
    }

    private record GitEntry(String mode, String type, String sha, JsonNode size) {
        boolean regular() { return "100644".equals(mode) && "blob".equals(type); }
        boolean directory() { return "040000".equals(mode) && "tree".equals(type); }
    }

    private record GitHubLocation(String owner, String repository, String commit, List<String> path) { }
}
