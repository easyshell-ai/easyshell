package com.easyshell.server.ai.extension.skill;

import com.easyshell.server.ai.extension.ExtensionService.SkillInput;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.LinkedHashMap;
import java.util.Map;

import static com.easyshell.server.ai.extension.skill.SkillImportServiceTest.assertFailure;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SkillFilesTest {
    @Test
    void bindsOptionalFilesWithoutCoercionOrDuplicateKeys() throws Exception {
        var json = new ObjectMapper();
        assertThat(json.readValue("{}", SkillInput.class).files()).isNull();
        var input = json.readValue("""
                {"files":{"scripts/x.py":"\\t# note\\r\\n","assets/empty.txt":""}}
                """, SkillInput.class);
        assertThat(input.files()).containsEntry("scripts/x.py", "\t# note\r\n").containsEntry("assets/empty.txt", "");
        for (String invalid : new String[]{"1", "true", "null", "{}", "\"first\",\"x.py\":\"second\""}) {
            String request = "{\"files\":{\"x.py\":" + invalid + "}}";
            assertThatThrownBy(() -> json.readValue(request, SkillInput.class)).isInstanceOf(JsonMappingException.class);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {".env", "a/.hidden/file.json", "SKILL.md", "nested/skill.MD", "SKILL.md/file.py",
            "node_modules/a.js", "lib/NODE_MODULES/a.js", "scripts/../a.py", "/a.py", "scripts\\x.py",
            "a//b.txt", "a/b/c/d/e/f/g/h/i.py", "scripts/%2e%2e/x.sh", "scripts/binary.exe", "assets/logo.png"})
    void rejectsUnsafeOrUnsupportedManualPaths(String path) {
        assertFailure(() -> SkillFiles.snapshot("body", Map.of(path, "text")), "SKILL_RESOURCE_PATH_INVALID");
    }

    @Test
    void rejectsPathAliasesAndBothKindsOfFileDirectoryCollision() {
        for (var paths : new String[][]{{"scripts/a.py", "scripts/A.PY"}, {"a.py", "a.py/b.py"},
                {"B.js/c.txt", "b.JS"}, {"scripts/Lib/a.py", "scripts/lib/b.js"}}) {
            assertFailure(() -> SkillFiles.snapshot("body", Map.of(paths[0], "a", paths[1], "b")),
                    "SKILL_RESOURCE_PATH_INVALID");
        }
    }

    @Test
    void countsUtf8BytesIncludingTheBodyAndRejectsMalformedText() {
        String full = "🙂".repeat(16_000);
        var files = new LinkedHashMap<String, String>();
        for (int i = 1; i <= 7; i++) files.put("scripts/test" + i + ".js", full);
        assertThat(SkillFiles.snapshot(full, files)).isEqualTo(files);
        assertFailure(() -> SkillFiles.snapshot(full + "a", files), "SKILL_IMPORT_TOO_LARGE");
        assertFailure(() -> SkillFiles.snapshot("body", Map.of("a.py", full + "x")), "SKILL_IMPORT_TOO_LARGE");
        assertFailure(() -> SkillFiles.snapshot("body", Map.of("a.py", "x\0y")), "SKILL_TEXT_INVALID");
        assertFailure(() -> SkillFiles.snapshot("body", Map.of("a.py", "\ud800")), "SKILL_TEXT_INVALID");
        files.clear();
        for (int i = 0; i < 24; i++) files.put("assets/" + i, "");
        assertThat(SkillFiles.snapshot("body", files)).hasSize(24);
        files.put("extra.txt", "");
        assertFailure(() -> SkillFiles.snapshot("body", files), "SKILL_IMPORT_TOO_LARGE");
    }
}
