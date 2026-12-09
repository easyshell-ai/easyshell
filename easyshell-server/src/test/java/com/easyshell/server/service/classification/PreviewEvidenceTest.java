package com.easyshell.server.service.classification;

import com.easyshell.server.model.vo.ClassificationPreviewVO.Template;
import com.easyshell.server.service.facts.HostFactsView;
import com.easyshell.server.service.facts.HostFactsView.Section;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static com.easyshell.server.model.vo.ClassificationPreviewVO.Decision.*;
import static com.easyshell.server.model.vo.ClassificationPreviewVO.Reason.*;
import static com.easyshell.server.model.vo.ClassificationPreviewVO.Source.*;
import static com.easyshell.server.model.vo.ClassificationPreviewVO.Template.*;
import static org.assertj.core.api.Assertions.assertThat;

class PreviewEvidenceTest {
    private static final Instant OBSERVED = Instant.parse("2026-12-07T01:00:00Z");
    private static final Instant EVALUATED = OBSERVED.plusSeconds(60);

    @Test
    void ubuntuUsesTheExactOsReleaseId() {
        var ubuntu = section("OS", "COMPLETE", Map.of("distributionId", "ubuntu", "versionId", "24.04"));
        var debian = section("OS", "COMPLETE", Map.of("distributionId", "debian", "versionId", "12"));
        var derivative = section("OS", "COMPLETE",
                Map.of("distributionId", "linuxmint", "versionId", "22", "distributionLike", "ubuntu"));
        var rollingRelease = section("OS", "COMPLETE", Map.of("distributionId", "arch"));
        assertThat(evaluate(UBUNTU, ubuntu))
                .isEqualTo(new PreviewEvidence(MATCH, DISTRIBUTION_UBUNTU, OS_RELEASE, OBSERVED));
        assertThat(evaluate(UBUNTU, debian))
                .isEqualTo(new PreviewEvidence(MISS, DISTRIBUTION_OTHER, OS_RELEASE, OBSERVED));
        assertThat(evaluate(UBUNTU, derivative).decision()).isEqualTo(MISS);
        assertThat(evaluate(UBUNTU, rollingRelease).decision()).isEqualTo(MISS);
    }

    @Test
    void onlyCompletePackageProofDeterminesMysqlServerInstallation() {
        var stopped = section("SERVICES", "COMPLETE", Map.of("mysqlUnitState", "inactive"));
        var running = section("SERVICES", "COMPLETE", Map.of("mysqlUnitState", "running"));
        var container = section("CONTAINERS", "COMPLETE", Map.of(
                "mysqlPresent", "true", "mysqlCreated", "true", "mysqlRunning", "true"));
        var installed = section("PACKAGES", "COMPLETE", Map.of("mysqlServerInstalled", "true"));
        var notInstalled = section("PACKAGES", "COMPLETE", Map.of(
                "mysqlServerInstalled", "false", "mysqlClientInstalled", "true",
                "mariadbServerInstalled", "true", "mysqlServerResidualConfig", "true"));
        assertThat(evaluate(MYSQL_SYSTEM_PACKAGE, stopped, installed))
                .isEqualTo(new PreviewEvidence(MATCH, MYSQL_SERVER_INSTALLED, DPKG, OBSERVED));
        assertThat(evaluate(MYSQL_SYSTEM_PACKAGE, running, container, notInstalled))
                .isEqualTo(new PreviewEvidence(MISS, MYSQL_SERVER_NOT_INSTALLED, DPKG, OBSERVED));
        assertThat(evaluate(MYSQL_SYSTEM_PACKAGE, running, container)).isEqualTo(unavailable());
    }

    @ParameterizedTest
    @ValueSource(strings = {"PARTIAL", "FAILED", "UNOBSERVED", "UNRECOGNIZED"})
    void incompletePackageCoverageCannotProduceAMiss(String state) {
        assertThat(evaluate(MYSQL_SYSTEM_PACKAGE, section("PACKAGES", state, Map.of("mysqlServerInstalled", "false"))))
                .isEqualTo(unavailable());
    }

    @Test
    void staleAndUnsupportedEvidenceHaveDistinctUnknownReasons() {
        var stale = section("PACKAGES", "STALE", Map.of("mysqlServerInstalled", "true"));
        var unsupported = section("PACKAGES", "UNSUPPORTED", Map.of("mysqlServerInstalled", "false"));
        assertThat(evaluate(MYSQL_SYSTEM_PACKAGE, stale))
                .isEqualTo(new PreviewEvidence(UNKNOWN, EVIDENCE_STALE, DPKG, OBSERVED));
        assertThat(evaluate(MYSQL_SYSTEM_PACKAGE, unsupported))
                .isEqualTo(new PreviewEvidence(UNKNOWN, SOURCE_UNSUPPORTED, null, null));
    }

    @Test
    void malformedAndMismatchedEvidenceFailsClosed() {
        var plausible = section("PACKAGES", "COMPLETE", Map.of("mysqlServerInstalled", "true"));
        assertThat(PreviewEvidence.evaluate(MYSQL_SYSTEM_PACKAGE, "host", 2,
                new HostFactsView("host", 1, null, List.of(plausible)), EVALUATED)).isEqualTo(unavailable());
        assertThat(PreviewEvidence.evaluate(MYSQL_SYSTEM_PACKAGE, "host", 2,
                new HostFactsView("other", 2, null, List.of(plausible)), EVALUATED)).isEqualTo(unavailable());
        assertThat(evaluate(MYSQL_SYSTEM_PACKAGE, plausible, plausible)).isEqualTo(unavailable());
        assertThat(evaluate(MYSQL_SYSTEM_PACKAGE,
                section("PACKAGES", "COMPLETE", Map.of("mysqlServerInstalled", "False")))).isEqualTo(unavailable());
        assertThat(evaluate(MYSQL_SYSTEM_PACKAGE,
                new Section("PACKAGES", "COMPLETE", null, null, null, plausible.facts()))).isEqualTo(unavailable());
        assertThat(evaluate(MYSQL_SYSTEM_PACKAGE,
                new Section("PACKAGES", "COMPLETE", EVALUATED.plusSeconds(1), null, null, plausible.facts())))
                .isEqualTo(unavailable());
        assertThat(evaluate(UBUNTU, section("OS", "COMPLETE",
                Map.of("distributionId", "Ubuntu 24.04", "versionId", "24.04"))))
                .isEqualTo(unavailable());
        assertThat(evaluate(UBUNTU, section("OS", "COMPLETE", Map.of("versionId", "24.04"))))
                .isEqualTo(unavailable());
    }

    private static PreviewEvidence evaluate(Template template, Section... sections) {
        return PreviewEvidence.evaluate(template, "host", 2,
                new HostFactsView("host", 2, null, List.of(sections)), EVALUATED);
    }

    private static Section section(String code, String state, Map<String, String> facts) {
        return new Section(code, state, OBSERVED, OBSERVED, null, facts);
    }

    private static PreviewEvidence unavailable() {
        return new PreviewEvidence(UNKNOWN, EVIDENCE_UNAVAILABLE, null, null);
    }
}
