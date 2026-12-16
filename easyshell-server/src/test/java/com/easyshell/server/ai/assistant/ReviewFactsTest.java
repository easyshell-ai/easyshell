package com.easyshell.server.ai.assistant;

import com.easyshell.server.ai.activity.SiteRecordReader;
import com.easyshell.server.ai.activity.SiteRecords;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.config.I18nConfig;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.DispatchProvenanceCodec;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.context.MessageSource;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.i18n.LocaleContext;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.servlet.i18n.AcceptHeaderLocaleResolver;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.ResourceBundle;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class ReviewFactsTest {
    private static final MessageSource MESSAGES = new I18nConfig().messageSource();
    private static final String READ_TIME = "2026-12-14T20:45:06Z";
    private final ReviewFacts facts = new ReviewFacts();
    private final LocaleContext original = LocaleContextHolder.getLocaleContext();

    @BeforeEach
    void useEnglish() {
        LocaleContextHolder.setLocale(Locale.ENGLISH);
    }

    @AfterEach
    void restoreLocale() {
        LocaleContextHolder.setLocaleContext(original);
    }

    @Test
    void everyRegisteredBusinessReaderHasALocalizedSummaryAndRecognizedReference() {
        // Exercise registration metadata only. No schema or records are needed to enumerate readers.
        try (var context = new AnnotationConfigApplicationContext()) {
            context.getBeanFactory().registerSingleton("jdbc", mock(JdbcTemplate.class));
            context.getBeanFactory().registerSingleton("transactions", mock(PlatformTransactionManager.class));
            context.getBeanFactory().registerSingleton("users", mock(LiteUserAccess.class));
            context.register(ObjectMapper.class, SensitiveDataFilter.class, DispatchProvenanceCodec.class);
            context.scan(SiteRecords.class.getPackageName());
            context.refresh();
            var domains = context.getBean(SiteRecords.class).domains(1L);
            assertThat(domains).extracting(SiteRecordReader.Domain::domain).contains("HOST", "TASK",
                    "MONITOR_TRIGGER", "MONITOR_METRIC", "OPS_RULE", "OPS_NOTICE", "CLUSTER_CHANGE", "SOFTWARE_CHANGE");
            var locales = ((AcceptHeaderLocaleResolver) new I18nConfig().localeResolver()).getSupportedLocales();
            assertThat(locales).hasSize(10);
            for (var domain : domains) {
                if ("OPS_INCIDENT".equals(domain.domain())) continue;
                var review = new ReviewFacts();
                String ref = domain.prefix() + ":a.23";
                var page = domain.bases().contains("CURRENT")
                        ? Map.<String, Object>of("domain", domain.domain(), "basis", "CURRENT", "asOf", READ_TIME,
                                "counts", Map.of("total", 19))
                        : dated(domain.domain(), Map.of("total", 19));
                review.observe("SITE", page, "UTC");
                review.observe("DETAIL", Map.of("domain", domain.domain(), "ref", ref, "status", "UNKNOWN",
                        "asOf", READ_TIME), "UTC");
                for (var locale : locales) {
                    LocaleContextHolder.setLocale(locale);
                    var bundle = ResourceBundle.getBundle("messages.ai", locale);
                    String label = bundle.getString("ai.review.domain." + domain.prefix());
                    assertThat(review.render(MESSAGES, null)).as("%s in %s", domain.domain(), locale)
                            .contains(label, "19", ref).doesNotContain("ai.review.", "{0}");
                }
            }
        }
    }

    @Test
    void hostStatesUseSitewideCountsAndNeverTreatMissingMetricsAsZero() {
        facts.observe("SITE", Map.of("domain", "HOST", "basis", "CURRENT", "asOf", READ_TIME, "scope", "SITE",
                "counts", Map.of("total", 43L, "online", 31L, "offline", 7L, "unstable", 3L, "unknown", 2L),
                "items", List.of(Map.of("ref", "host:first", "status", "ONLINE"))), "UTC");
        assertThat(answer()).contains("Hosts: 43", "online 31, offline 7, unstable 3, unknown 2");
        var incomplete = new ReviewFacts();
        incomplete.observe("SITE", Map.of("domain", "HOST", "basis", "CURRENT", "asOf", READ_TIME,
                "counts", Map.of("total", 12L, "offline", 0L, "unstable", 2L)), "UTC");
        assertThat(incomplete.render(MESSAGES, null)).contains("Hosts: 12", "online Unknown", "offline 0", "unstable 2",
                "Some evidence is missing").doesNotContain("online 0", "unknown 0");
    }

    @Test
    void mixedDomainsKeepFullTotalsAndSeparateHostGenerationsEvenForIdenticalPages() {
        var tasks = dated("TASK", Map.of("total", 38L));
        tasks.put("host", "db-02");
        tasks.put("generation", 4L);
        tasks.put("items", List.of(Map.of("ref", "task:alpha_2.1", "status", "FAILED", "operatedBy", 12007L,
                "startedAt", "2026-12-14T02:03:04Z", "title", "private title", "command", "private command")));
        facts.observe("SITE", tasks, "UTC");
        facts.observe("SITE", tasks, "UTC");
        tasks.put("generation", 5L);
        facts.observe("SITE", tasks, "UTC");
        facts.observe("SITE", dated("APPROVAL", Map.of("total", 38L)), "UTC");
        facts.observe("SITE", dated("OPS_INCIDENT",
                Map.of("started", 7, "recoveredInPeriodAmongStarted", 6)), "UTC");
        assertThat(answer()).containsOnlyOnce("Host db-02, generation 4").containsOnlyOnce("Host db-02, generation 5")
                .contains("Tasks: 38", "Approvals: 38", "2026-12-14 (UTC)", "task:alpha_2.1", "FAILED",
                        "Operator ID: 12007", "02:03:04", "New AI operations alerts: 7", "recorded for 6")
                .doesNotContain("private", "Tasks: 1", "12,007", "Tasks: 76");
    }

    @ParameterizedTest
    @CsvSource({
            "en, Security scans, As of", "zh-CN, 安全扫描, 截至", "zh-TW, 安全掃描, 截至",
            "ja, セキュリティスキャン, 時点", "ko, 보안 검사, 기준", "de, Sicherheitsscans, Stand:",
            "fr, Analyses de sécurité, Au", "es-ES, Análisis de seguridad, A fecha de",
            "pt-BR, Verificações de segurança, Posição em", "ru-RU, Проверки безопасности, На"
    })
    void currentUsesTheSnapshotInstantWithoutInventingAWindow(String locale, String scans, String asOf) {
        LocaleContextHolder.setLocale(Locale.forLanguageTag(locale));
        facts.observe("SITE", Map.of("domain", "HOST", "basis", "CURRENT", "asOf", READ_TIME,
                "zone", "Asia/Kathmandu", "coverage", "COMPLETE", "counts", Map.of("total", 1),
                "items", List.of(Map.of("ref", "host:record.5", "status", "ONLINE",
                        "hostId", "edge", "generation", 5))), "UTC");
        facts.observe("SITE", dated("SECURITY_SCAN", Map.of("total", 0L)), "UTC");
        assertThat(answer()).contains(scans, asOf, "2026-12-15 02:30:06 +05:45", "Asia/Kathmandu",
                "host:record.5", "ONLINE", "edge", "5").doesNotContain("ai.review.", "{0}", "[", "null");
    }

    @Test
    void partialHistoryDoesNotTurnMissingTotalsIntoPageSizeOrZero() {
        var runs = dated("MONITOR_RUN", Collections.singletonMap("total", null));
        runs.put("coverage", "PARTIAL");
        runs.put("missing", Map.of("total", "RAW_HISTORY_RETENTION_LIMIT", "private note", "private reason"));
        runs.put("items", List.of(Map.of("ref", "monitor_run:14", "status", "UNKNOWN")));
        facts.observe("SITE", runs, "UTC");
        facts.observe("SITE", dated("AUDIT", Map.of("total", 0)), "UTC");
        facts.observe("DETAIL", Map.of("domain", "SCRIPT", "coverage", "UNAVAILABLE",
                "ref", "script:removed", "status", "LOCAL"), "UTC");
        assertThat(answer()).contains("Probe runs: Unknown", "Older records may have expired", "monitor_run:14",
                        "Recorded status: Unknown", "Some evidence is missing", "Audit events: 0", "Scripts: records unavailable")
                .doesNotContain("Probe runs: 1", "Probe runs: 0", "script:removed", "LOCAL", "private", "null");
    }

    @Test
    void ambiguousIncidentHostOffersOnlyVerifiedIdentityPairsWithoutChoosingACohort() {
        var page = dated("OPS_INCIDENT", Map.of("started", 991, "recoveredInPeriodAmongStarted", 991));
        page.put("coverage", "PARTIAL");
        page.put("missing", Map.of("total", "AMBIGUOUS_HOST"));
        page.put("host", "guessed-host");
        page.put("hostCandidates", List.of(
                new SiteRecordReader.Host("edge-a", 12007L), new SiteRecordReader.Host("edge-b", 3L),
                new SiteRecordReader.Host("edge-a", 12007L), new SiteRecordReader.Host("no-generation", null),
                new SiteRecordReader.Host("zero", 0L), new SiteRecordReader.Host("negative", -1L),
                new SiteRecordReader.Host("unsafe\nmessage", 1L), new SiteRecordReader.Host("secret-key", 1L),
                new SiteRecordReader.Host("x".repeat(65), 1L), Map.of("id", "untyped", "generation", 1)));
        facts.observe("SITE", page, "UTC");
        assertThat(answer()).contains("Multiple hosts match", "exact host ID and generation")
                .containsOnlyOnce("Host edge-a, generation 12007").containsOnlyOnce("Host edge-b, generation 3")
                .doesNotContain("991", "guessed-host", "no-generation", "zero", "negative", "unsafe", "secret",
                        "xxx", "untyped", "12,007", "New AI operations alerts");
        assertThat(facts.render(MESSAGES, "昨天有哪些告警？")).contains("多台主机", "主机 ID", "主机 edge-b，第 3 代");
    }

    @Test
    void incidentClarificationIsBoundedAndKeepsServerOrder() {
        var page = dated("OPS_INCIDENT", Collections.singletonMap("total", null));
        page.put("coverage", "PARTIAL");
        page.put("missing", Map.of("total", "AMBIGUOUS_HOST"));
        page.put("hostCandidates", IntStream.rangeClosed(1, 12)
                .mapToObj(i -> new SiteRecordReader.Host("node-" + i, 2L)).toList());
        facts.observe("SITE", page, "UTC");
        assertThat(answer()).containsSubsequence("node-1,", "node-2,", "node-10,")
                .doesNotContain("node-11", "node-12", "null", "0 new");
    }

    @ParameterizedTest
    @CsvSource({"HOST_NOT_RESOLVED, Could not identify a unique host, 无法唯一确定主机",
            "QUERY_TIMEOUT, Query timed out, 查询超时"})
    void incidentQueryFailuresExplainTheGapWithoutPublishingCandidatesOrCounts(String reason, String en, String zh) {
        var page = dated("OPS_INCIDENT", Collections.singletonMap("total", null));
        page.put("basis", "ACTIVITY_IN_PERIOD");
        page.put("coverage", "PARTIAL");
        page.put("missing", Map.of("total", reason));
        page.put("hostCandidates", List.of(new SiteRecordReader.Host("unrelated", 3L)));
        facts.observe("SITE", page, "UTC");
        assertThat(answer()).contains(en).doesNotContain("unrelated", "0", "null", reason);
        assertThat(facts.render(MESSAGES, "昨天的修复呢？")).contains(zh).doesNotContain("unrelated", "0", "null", reason);
    }

    @Test
    void taskStatusAndApprovalDoNotSubstituteForDeliveryOrAPositiveReceipt() {
        facts.observe("DETAIL", Map.of("domain", "TASK", "ref", "task:task-22", "status", "SUCCEEDED",
                "startedAt", "2026-12-14T01:02:03Z", "finishedAt", "2026-12-14T01:07:10Z",
                "targets", List.of(Map.of("hostId", "web", "generation", 8L, "jobRef", "job:j-11",
                        "status", "SUCCEEDED", "sendStatus", "SEND_STARTED", "receiptStatus", "UNCONFIRMED",
                        "command", "private command"))), "Asia/Shanghai");
        facts.observe("DETAIL", Map.of("domain", "APPROVAL", "ref", "approval:aa23", "status", "APPROVED",
                "operatedById", 12018L, "operatedBy", "private name", "content", "private script",
                "decidedAt", "2026-12-14T00:58:02Z", "startedAt", "2026-12-14T00:57:02Z"), "Asia/Shanghai");
        assertThat(answer()).contains("Recorded status: SUCCEEDED", "09:02:03 +08:00", "09:07:10 +08:00",
                        "Host web, generation 8", "job:j-11", "Send status: SEND_STARTED", "Receipt: UNCONFIRMED",
                        "approval:aa23", "APPROVED", "Operator ID: 12018", "Decision time: 2026-12-14 08:58:02")
                .containsOnlyOnce("does not confirm dispatch or execution")
                .doesNotContain("Receipt: SUCCEEDED", "private");
    }

    @Test
    void untrustedFieldsCannotChooseKeysOrIntroduceProseReferencesAndOperatorNames() {
        facts.observe("KNOWLEDGE", Map.of("domain", "HOST", "ref", "host:unrelated"), "UTC");
        facts.observe("SITE", dated("ai.review.day", Map.of("total", 992)), "UTC");
        var page = dated("JOB", Map.of("total", 3));
        page.put("items", List.of(Map.of("ref", "job:a~cursor", "status", "RUNNING"),
                Map.of("ref", "task:wrong", "status", "SUCCEEDED"),
                Map.of("ref", "job:good-5", "status", "sent\nprivate", "title", "private text",
                        "operatedBy", "private operator", "startedAt", "2026-12-14T09:00:01")));
        facts.observe("SITE", page, "UTC");
        assertThat(answer()).contains("Jobs: 3", "job:good-5", "Recorded status: Unknown", "Record time: Not recorded")
                .doesNotContain("992", "ai.review", "private", "unrelated", "cursor", "wrong", "09:00:01", "SUCCEEDED");
    }

    @Test
    void removalClearsAllEvidenceAndLateObservationsCannotRestoreIt() {
        var result = Map.<String, Object>of("domain", "SECURITY_SCAN", "ref", "security_scan:12",
                "coverage", "COMPLETE", "status", "RUNNING", "operatedById", 34,
                "startedAt", READ_TIME, "targetsWithSuccessfulReceipt", 1, "targetCount", 3);
        facts.observe("DETAIL", result, "UTC");
        assertThat(answer()).contains("security_scan:12", "Operator ID: 34", "Targets with a successful receipt: 1 of 3");
        facts.observe("DETAIL", Map.of("status", "AMBIGUOUS_REFERENCE"), "UTC");
        facts.invalidateSiteEvidence();
        facts.observe("DETAIL", result, "UTC");
        facts.observe("SITE", dated("TASK", Map.of("total", 86L)), "UTC");
        assertThat(answer()).isEqualTo(MESSAGES.getMessage("ai.review.unknown", null, Locale.ENGLISH));
    }

    private static Map<String, Object> dated(String domain, Map<String, ?> counts) {
        return new LinkedHashMap<>(Map.of("domain", domain, "basis", "STARTED_IN_PERIOD", "zone", "UTC",
                "from", "2026-12-14T00:00:00Z", "toExclusive", "2026-12-15T00:00:00Z",
                "coverage", "COMPLETE", "counts", counts));
    }

    private String answer() {
        return facts.render(MESSAGES, null);
    }
}
