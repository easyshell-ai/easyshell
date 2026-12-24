package com.easyshell.server.ai.extension.skill;

import com.easyshell.server.common.exception.BusinessException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SkillImportServiceTest {
    private static final String HOST = "https://skills.example.org";
    private static final String DIRECT = HOST + "/ops/runbook/SKILL.md";
    private static final String BASE = HOST + "/catalog/";
    private static final String BODY = "\n## Review\nCheck the deployment notes.\n";
    private static final String DOCUMENT = "---\nname: runbook\ndescription: >-\n  Review release\n  notes.\n"
            + "metadata:\n  version: '1.2'\n  opencode/autoinvoke: false\ndisable-model-invocation: false\n"
            + "allowed-tools: Bash\n---\n" + BODY;

    @Test
    void directPreviewParsesDocumentWithoutFollowingLinksOrGrantingTools() {
        String text = "\ufeff" + (DOCUMENT + "[Resource](references/notes.md)\n").replace("\n", "\r\n");
        var fixture = new Fixture(Map.of(DIRECT, text));

        var result = fixture.service.preview(DIRECT, "runbook");

        assertThat(result).isEqualTo(new SkillImportService.Snapshot("runbook", "Review release notes.",
                BODY + "[Resource](references/notes.md)\n", Map.of(), "1.2", DIRECT, false));
        assertThat(fixture.targets).containsExactly(DIRECT);
    }

    @Test
    void catalogListsAndImportsSelectedEntryUsingOpenCodeLayout() {
        var fixture = new Fixture(Map.of(
                BASE + "index.json", """
                    {"skills":[
                      {"name":"runbook","version":"3","files":["runbook.md","references/notes.md",
                          "assets/template.txt","assets/logo.png","scripts/example.md","bin/run.sh","scripts/main.py",
                          "scripts/main.js","config.yaml","templates/Makefile","nested/scripts/run.py","nested/SKILL.md",
                          "node_modules/pkg/index.js",".hidden/file.js","assets/.hidden.txt"]},
                      {"name":"review","version":"1","files":["SKILL.md"]}
                    ]}
                    """,
                BASE + "runbook/runbook.md", DOCUMENT.replace("name: runbook", "name: Release Runbook"),
                BASE + "runbook/references/notes.md", "# Notes\n",
                BASE + "runbook/assets/template.txt", "Example template\n",
                BASE + "runbook/scripts/example.md", "Guide",
                BASE + "runbook/bin/run.sh", "#!/bin/sh\n",
                BASE + "runbook/scripts/main.py", "def main(input):\r\n    return input\r\n",
                BASE + "runbook/scripts/main.js", "function main(input) { return input; }\n",
                BASE + "runbook/config.yaml", "count: 1\n",
                BASE + "runbook/templates/Makefile", "all:\n\t@true\n"));

        assertThat(fixture.service.listCatalog(BASE + "index.json")).containsExactly(
                new SkillImportService.CatalogEntry("runbook", "3"), new SkillImportService.CatalogEntry("review", "1"));
        assertFailure(() -> fixture.service.preview(BASE, null), "SKILL_CATALOG_SELECTION_REQUIRED");
        assertFailure(() -> fixture.service.preview(BASE, "missing"), "SKILL_CATALOG_ENTRY_NOT_FOUND");
        assertThat(fixture.targets).containsOnly(BASE + "index.json");
        fixture.targets.clear();

        var result = fixture.service.preview(BASE.substring(0, BASE.length() - 1), "runbook");

        assertThat(result.name()).isEqualTo("runbook");
        assertThat(result.version()).isEqualTo("3");
        assertThat(result.source()).isEqualTo(BASE);
        assertThat(result.autoDiscover()).isFalse();
        assertThat(result.files().keySet()).containsExactly("assets/template.txt", "bin/run.sh", "config.yaml",
                "references/notes.md", "scripts/example.md", "scripts/main.js", "scripts/main.py", "templates/Makefile");
        assertThat(result.files()).containsEntry("scripts/main.py", "def main(input):\r\n    return input\r\n")
                .containsEntry("templates/Makefile", "all:\n\t@true\n");
        assertThatThrownBy(() -> result.files().put("other.md", "other")).isInstanceOf(UnsupportedOperationException.class);
        assertThat(fixture.targets).containsExactly(BASE + "index.json", BASE + "runbook/runbook.md",
                BASE + "runbook/references/notes.md", BASE + "runbook/assets/template.txt", BASE + "runbook/scripts/example.md",
                BASE + "runbook/bin/run.sh", BASE + "runbook/scripts/main.py", BASE + "runbook/scripts/main.js",
                BASE + "runbook/config.yaml", BASE + "runbook/templates/Makefile");
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"a.js\",\"A.js\"", "\"a.js\",\"a.js/b.js\"", "\"A.js/b.py\",\"a.js\"",
            "\"Scripts/a.py\",\"scripts/b.js\"", "\"SKILL.md/a.py\""})
    void rejectsAmbiguousCatalogTreesBeforeReadingTheEntry(String resources) {
        var fixture = new Fixture(Map.of(BASE + "index.json", """
                {"skills":[{"name":"runbook","version":"1","files":["SKILL.md",%s]}]}
                """.formatted(resources)));
        assertFailure(() -> fixture.service.preview(BASE, null), "SKILL_RESOURCE_PATH_INVALID");
        assertThat(fixture.targets).containsExactly(BASE + "index.json");
    }

    @ParameterizedTest
    @ValueSource(strings = {"../outside.md", "%2e%2e/outside.md", "/outside.md", "//elsewhere.test/guide.md",
            "https://elsewhere.test/guide.md", "references/../guide.md", "ref.md?key=value", "ref.md#section"})
    void rejectsUnsafeManifestPathsBeforeReadingContent(String resource) {
        var fixture = new Fixture(Map.of(BASE + "index.json", """
                {"skills":[{"name":"runbook","version":"1","files":["SKILL.md","%s"]}]}
                """.formatted(resource)));
        assertFailure(() -> fixture.service.preview(BASE, null), "SKILL_RESOURCE_PATH_INVALID");
        assertThat(fixture.targets).containsExactly(BASE + "index.json");
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://skills.example.org/SKILL.md", "https://user@skills.example.org/SKILL.md",
            "https://skills.example.org:8443/SKILL.md", "https://skills.example.org/SKILL.md?token=value",
            "https://skills.example.org/%2e%2e/SKILL.md", "https://skills.example.org/SKILL.md#view"})
    void rejectsUnsupportedUrlsBeforeAnyRead(String url) {
        var fixture = new Fixture(Map.of());
        assertFailure(() -> fixture.service.preview(url, null), "SKILL_SOURCE_URL_INVALID");
        assertThat(fixture.targets).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"name: extra\nname: runbook\ndescription: Doc", "name: Runbook\ndescription: Doc",
            "name: bad--name\ndescription: Doc", "name: runbook\ndescription: [not, a, string]",
            "name: runbook\ndescription: true", "name: runbook\ndescription: &value Doc\nlicense: *value",
            "name: runbook\ndescription: !custom Doc", "name: runbook\ndescription: Doc\nunknown: true",
            "name: runbook\ndescription: Doc\nmetadata: {version: '1', version: '2'}",
            "name: runbook\ndescription: Doc\nmetadata: {owner: false}", "name: runbook\ndescription: Doc\n<<: {}"})
    void rejectsInvalidFrontmatter(String frontmatter) {
        var fixture = new Fixture(Map.of(DIRECT, "---\n" + frontmatter + "\n---\n" + BODY));
        assertThatThrownBy(() -> fixture.service.preview(DIRECT, null)).isInstanceOf(BusinessException.class);
    }

    @Test
    void discoverySettingsHonorOpenCodePrecedence() {
        var explicit = SkillDocument.parse("---\nname: runbook\ndescription: Doc\nmetadata:\n  opencode/autoinvoke: 'true'\n"
                + "disable-model-invocation: true\n---\n" + BODY, null);
        var legacy = SkillDocument.parse("---\nname: runbook\ndescription: Doc\ndisable-model-invocation: true\n---\n"
                + BODY, null);
        assertThat(explicit.autoDiscover()).isTrue();
        assertThat(legacy.autoDiscover()).isFalse();
    }

    @Test
    void requiresUtf8TextAndClosesTheAggregateResourceBudget() {
        assertFailure(() -> SkillDocument.decode(new byte[]{(byte) 0xc3, 0x28}), "SKILL_TEXT_INVALID");
        assertFailure(() -> SkillDocument.decode(new byte[]{0x00}), "SKILL_TEXT_INVALID");

        var sources = new java.util.LinkedHashMap<String, String>();
        List<String> files = new ArrayList<>(List.of("SKILL.md"));
        for (int i = 0; i < 5; i++) {
            String filename = "note-" + i + ".md";
            files.add(filename);
            sources.put(BASE + "runbook/" + filename, "x".repeat(SkillDocument.MAX_RESOURCE_BYTES));
        }
        sources.put(BASE + "index.json", """
                {"skills":[{"name":"runbook","version":"1","files":["%s"]}]}
                """.formatted(String.join("\",\"", files)));
        sources.put(BASE + "runbook/SKILL.md", DOCUMENT + "x".repeat(SkillDocument.MAX_DOCUMENT_BYTES - DOCUMENT.length()));
        var fixture = new Fixture(sources);

        assertFailure(() -> fixture.service.preview(BASE, null), "SKILL_IMPORT_TOO_LARGE");
        assertThat(fixture.targets).doesNotContain(BASE + "runbook/note-4.md");
    }

    static void assertFailure(Runnable action, String error) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(BusinessException.class,
                failure -> assertThat(failure.getErrorCode()).isEqualTo(error));
    }

    static final class Fixture {
        final List<String> targets = new ArrayList<>();
        final SkillImportService service;

        Fixture(Map<String, String> sources) {
            service = new SkillImportService((origin, target, accept, limit, deadline) -> {
                SkillHttpReader.requireSameOrigin(origin, target);
                assertThat(target).returns("https", URI::getScheme);
                assertThat(deadline).isGreaterThan(System.nanoTime());
                String url = target.toASCIIString();
                targets.add(url);
                assertThat(sources).containsKey(url);
                byte[] result = sources.get(url).getBytes(StandardCharsets.UTF_8);
                if (result.length > limit) throw SkillDocument.invalid("SKILL_IMPORT_TOO_LARGE");
                return result;
            });
        }
    }
}
