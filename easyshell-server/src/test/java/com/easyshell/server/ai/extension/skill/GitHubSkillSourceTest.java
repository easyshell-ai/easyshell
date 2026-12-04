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
    private static final String EXCLUDED = "f".repeat(40);
    private static final String API = "https://api.github.com/repos/example/tools/git/";
    private static final String SKILL = "---\nname: runbook\ndescription: Check release notes\n---\n# Release\n";
    private static final String GUIDE = "Example notes\n";
    private static final String ENTRY = GitHubSkillSource.blobId(SKILL.getBytes(StandardCharsets.UTF_8));
    private static final String RESOURCE = GitHubSkillSource.blobId(GUIDE.getBytes(StandardCharsets.UTF_8));

    @ParameterizedTest
    @ValueSource(strings = {"https://github.com/example/tools/tree/%s/runbook",
            "https://github.com/example/tools/blob/%s/runbook/SKILL.md",
            "https://raw.githubusercontent.com/example/tools/%s/runbook/SKILL.md"})
    void commitImportReadsOnlyRegularDocumentationBlobs(String url) {
        var fixture = new SkillImportServiceTest.Fixture(Map.of(
                API + "commits/" + COMMIT, """
                    {"sha":"%s","tree":{"sha":"%s","url":"https://ignored.invalid"}}
                    """.formatted(COMMIT, ROOT_TREE),
                API + "trees/" + ROOT_TREE, tree(ROOT_TREE, """
                    {"path":"runbook","mode":"040000","type":"tree","sha":"%s"}
                    """.formatted(SKILL_TREE)),
                API + "trees/" + SKILL_TREE, tree(SKILL_TREE, """
                    {"path":"SKILL.md","mode":"100644","type":"blob","sha":"%s","size":%d},
                    {"path":"notes.txt","mode":"100644","type":"blob","sha":"%s","size":%d},
                    {"path":"symlink.md","mode":"120000","type":"blob","sha":"%s","size":10},
                    {"path":"executable.md","mode":"100755","type":"blob","sha":"%s","size":10},
                    {"path":"scripts","mode":"040000","type":"tree","sha":"%s"},
                    {"path":"submodule","mode":"160000","type":"commit","sha":"%s"}
                    """.formatted(ENTRY, SKILL.length(), RESOURCE, GUIDE.length(), EXCLUDED, EXCLUDED, EXCLUDED, EXCLUDED)),
                API + "blobs/" + ENTRY, SKILL,
                API + "blobs/" + RESOURCE, GUIDE));

        String source = url.formatted(COMMIT);
        var result = fixture.service.preview(source, "runbook");

        assertThat(result).isEqualTo(new SkillImportService.Snapshot("runbook", "Check release notes", "# Release\n",
                Map.of("notes.txt", GUIDE), COMMIT, source, true));
        assertThat(fixture.targets).containsExactly(API + "commits/" + COMMIT, API + "trees/" + ROOT_TREE,
                API + "trees/" + SKILL_TREE, API + "blobs/" + ENTRY, API + "blobs/" + RESOURCE);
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
}
