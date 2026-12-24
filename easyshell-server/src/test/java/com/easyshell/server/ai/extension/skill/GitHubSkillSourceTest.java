package com.easyshell.server.ai.extension.skill;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import static com.easyshell.server.ai.extension.skill.SkillImportServiceTest.assertFailure;
import static org.assertj.core.api.Assertions.assertThat;

class GitHubSkillSourceTest {
    private static final String COMMIT = "a".repeat(40);
    private static final String ROOT_TREE = "b".repeat(40);
    private static final String SKILL_TREE = "c".repeat(40);
    private static final String SCRIPTS = "d".repeat(40);
    private static final String CHILD = "e".repeat(40);
    private static final String EXCLUDED = "f".repeat(40);
    private static final String API = "https://api.github.com/repos/example/tools/git/";
    private static final String SKILL = "---\nname: runbook\ndescription: Check release notes\n---\n# Release\n";
    private static final String GUIDE = "Example notes\n";
    private static final String SHELL = "#!/bin/sh\r\nprintf 'ok'  \r\n";
    private static final String PYTHON = "def main(input):\n    return '✓'\n";
    private static final String JS = "function main(input) { return input; }\n";
    private static final String ENTRY = GitHubSkillSource.blobId(SKILL.getBytes(StandardCharsets.UTF_8));

    @ParameterizedTest
    @ValueSource(strings = {"https://github.com/example/tools/tree/%s/runbook",
            "https://github.com/example/tools/blob/%s/runbook/SKILL.md",
            "https://raw.githubusercontent.com/example/tools/%s/runbook/SKILL.md"})
    void commitImportPreservesRegularTextBlobsAndIsolatesNestedSkills(String url) {
        var sources = new java.util.HashMap<>(Map.of(
                API + "commits/" + COMMIT, """
                    {"sha":"%s","tree":{"sha":"%s","url":"https://ignored.invalid"}}
                    """.formatted(COMMIT, ROOT_TREE),
                API + "trees/" + ROOT_TREE, tree(ROOT_TREE, """
                    {"path":"runbook","mode":"040000","type":"tree","sha":"%s"}
                    """.formatted(SKILL_TREE)),
                API + "trees/" + CHILD, tree(CHILD, excluded("SKILL.md", "100644", "blob") + ","
                        + excluded("private.py", "100755", "blob"))));
        sources.put(API + "trees/" + SKILL_TREE, tree(SKILL_TREE, String.join(",",
                blob(sources, "SKILL.md", "100755", SKILL), blob(sources, "notes.txt", "100644", GUIDE),
                blob(sources, "settings.toml", "100644", "[review]\n"), blob(sources, "note.j2", "100644", "{{ note }}"),
                excluded("symlink.md", "120000", "blob"), excluded(".hidden", "040000", "tree"),
                excluded("node_modules", "040000", "tree"), excluded("submodule", "160000", "commit"),
                directory("scripts", SCRIPTS), directory("nested", CHILD))));
        sources.put(API + "trees/" + SCRIPTS, tree(SCRIPTS, String.join(",",
                blob(sources, "run.sh", "100755", SHELL), blob(sources, "main.py", "100644", PYTHON),
                blob(sources, "main.js", "100755", JS), blob(sources, "helper", "100755", "helper text"),
                excluded(".hidden.sh", "100755", "blob"), excluded("link.py", "120000", "blob"),
                excluded("other.bin", "100755", "blob"))));
        var fixture = new SkillImportServiceTest.Fixture(sources);

        String source = url.formatted(COMMIT);
        var result = fixture.service.preview(source, "runbook");

        assertThat(result).isEqualTo(new SkillImportService.Snapshot("runbook", "Check release notes", "# Release\n",
                Map.of("notes.txt", GUIDE, "settings.toml", "[review]\n", "note.j2", "{{ note }}",
                        "scripts/run.sh", SHELL, "scripts/main.py", PYTHON, "scripts/main.js", JS,
                        "scripts/helper", "helper text"), COMMIT, source, true));
        assertThat(fixture.targets).containsExactlyInAnyOrderElementsOf(sources.keySet());
    }

    @Test
    void rejectsCaseAliasedFileAndDirectoryBeforeReadingTheirBlobs() {
        var fixture = new SkillImportServiceTest.Fixture(Map.of(
                API + "commits/" + COMMIT, """
                    {"sha":"%s","tree":{"sha":"%s"}}
                    """.formatted(COMMIT, ROOT_TREE),
                API + "trees/" + ROOT_TREE, tree(ROOT_TREE, String.join(",",
                        """
                        {"path":"SKILL.md","mode":"100644","type":"blob","sha":"%s","size":%d}
                        """.formatted(ENTRY, SKILL.length()),
                        directory("Guide.md", CHILD), excluded("guide.md", "100644", "blob"))),
                API + "trees/" + CHILD, tree(CHILD, excluded("data.json", "100644", "blob")),
                API + "blobs/" + ENTRY, SKILL));
        assertFailure(() -> fixture.service.preview("https://github.com/example/tools/tree/" + COMMIT, null),
                "SKILL_RESOURCE_PATH_INVALID");
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://github.com/example/tools/blob/main/runbook/SKILL.md",
            "https://github.com/example/tools/tree/1234567/runbook",
            "https://raw.githubusercontent.com/example/tools/main/runbook/SKILL.md"})
    void rejectsUnpinnedGitHubReferencesBeforeAnyRead(String url) {
        var fixture = new SkillImportServiceTest.Fixture(Map.of());
        assertFailure(() -> fixture.service.preview(url, null), "SKILL_GITHUB_COMMIT_REQUIRED");
        assertThat(fixture.targets).isEmpty();
    }

    @Test
    void rejectsTruncatedTrees() {
        var fixture = new SkillImportServiceTest.Fixture(Map.of(
                API + "commits/" + COMMIT, """
                    {"sha":"%s","tree":{"sha":"%s"}}
                    """.formatted(COMMIT, ROOT_TREE),
                API + "trees/" + ROOT_TREE, tree(ROOT_TREE, "").replace("false", "true")));
        assertFailure(() -> fixture.service.preview("https://github.com/example/tools/tree/" + COMMIT, null),
                "SKILL_GITHUB_RESPONSE_INVALID");
    }

    @Test
    void rejectsBlobIfBytesDoNotMatchThePinnedObjectId() {
        var fixture = new SkillImportServiceTest.Fixture(Map.of(
                API + "commits/" + COMMIT, """
                    {"sha":"%s","tree":{"sha":"%s"}}
                    """.formatted(COMMIT, ROOT_TREE),
                API + "trees/" + ROOT_TREE, tree(ROOT_TREE, """
                    {"path":"SKILL.md","mode":"100644","type":"blob","sha":"%s","size":%d}
                    """.formatted(ENTRY, SKILL.length())),
                API + "blobs/" + ENTRY, SKILL.replace("# Release", "# Changed")));
        assertFailure(() -> fixture.service.preview("https://github.com/example/tools/tree/" + COMMIT, null),
                "SKILL_GITHUB_RESPONSE_INVALID");
    }

    private static String tree(String sha, String entries) {
        return "{\"sha\":\"%s\",\"truncated\":false,\"tree\":[%s]}".formatted(sha, entries);
    }

    private static String directory(String name, String sha) {
        return """
                {"path":"%s","mode":"040000","type":"tree","sha":"%s"}
                """.formatted(name, sha);
    }

    private static String excluded(String name, String mode, String type) {
        return """
                {"path":"%s","mode":"%s","type":"%s","sha":"%s","size":10}
                """.formatted(name, mode, type, EXCLUDED);
    }

    private static String blob(Map<String, String> sources, String name, String mode, String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        String sha = GitHubSkillSource.blobId(bytes);
        sources.put(API + "blobs/" + sha, text);
        return """
                {"path":"%s","mode":"%s","type":"blob","sha":"%s","size":%d}
                """.formatted(name, mode, sha, bytes.length);
    }
}
