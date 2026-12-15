package com.easyshell.server.hostsecurity;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;

/** Static lock: the security package cannot grow a second dispatch gate or write task rows directly. */
@DisplayName("H-1/H-2 security dispatch architecture lock")
class SecurityDispatchArchTest {

    private static final Path ROOT = Path.of("src/main/java/com/easyshell/server/hostsecurity");

    @Test
    void securityPackageNeverDispatchesOrSavesTasksDirectly() throws Exception {
        assertThat(ROOT).isDirectory();
        List<Path> sources;
        try (var paths = Files.walk(ROOT)) {
            sources = paths.filter(path -> path.toString().endsWith(".java")).toList();
        }
        assertThat(sources).isNotEmpty();
        for (Path source : sources) {
            String text = Files.readString(source, StandardCharsets.UTF_8);
            assertThat(text).as(source.toString())
                    .doesNotContain("AgentWebSocketHandler")
                    .doesNotContain("DispatchAuthority")
                    .doesNotContain("TaskServiceImpl")
                    .doesNotContainPattern("\\bTaskRepository\\b")
                    .doesNotContainPattern("\\bdispatchJob(?:Detailed)?\\s*\\(");
        }
    }

    @Test
    void hostSecurityControllerOwnsTheExpectedMinimalEndpointSet() throws Exception {
        String controller = Files.readString(
                ROOT.resolve("controller/HostSecurityController.java"), StandardCharsets.UTF_8)
                .toLowerCase(Locale.ROOT);
        assertThat(controller).contains("@postmapping(\"/scans\")")
                .contains("@getmapping(\"/scans\")")
                .contains("@getmapping(\"/scans/{id}\")")
                .contains("@postmapping(\"/scans/{id}/start\")")
                .contains("@postmapping(\"/scans/{id}/stop\")")
                .contains("@postmapping(\"/scans/{id}/finish\")")
                .contains("@getmapping(\"/findings\")")
                .contains("@getmapping(\"/findings/{id}\")")
                .contains("@postmapping(\"/findings/{id}/disposition\")")
                .contains("@postmapping(\"/findings/{id}/script-versions\")")
                .contains("@getmapping(\"/findings/{id}/script-versions\")")
                .contains("@getmapping(\"/findings/{id}/script-versions/{versionid}/preview\")")
                .contains("@postmapping(\"/findings/{id}/script-versions/{versionid}/execute\")")
                .contains("@getmapping(\"/findings/{id}/attempts\")")
                .contains("@getmapping(\"/findings/{id}/attempts/{attemptid}\")")
                .contains("@postmapping(\"/scans/{id}/reports\")")
                .contains("@getmapping(\"/scans/{id}/reports\")")
                .contains("@getmapping(\"/reports/{id}\")")
                .contains("@getmapping(\"/reports/{id}/download\")")
                .contains("@getmapping(\"/overview\")");
    }
}
