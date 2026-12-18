package com.easyshell.server.ai.assistant;

import com.easyshell.server.ai.activity.SiteRecordReader;
import com.easyshell.server.ai.activity.SiteRecords;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.DispatchProvenanceCodec;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class ReviewFactsTest {
    private static final String READ_TIME = "2026-12-14T20:45:06Z";
    private final ReviewFacts facts = new ReviewFacts();

    @Test
    void everyRegisteredBusinessReaderHasAStructuredSummaryAndRecognizedReference() {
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
                assertThat(values(review.snapshot())).as(domain.domain()).contains(domain.domain(), "19", ref);
            }
        }
    }

    @Test
    void hostStatesUseSitewideCountsAndNeverTreatMissingMetricsAsZero() {
        facts.observe("SITE", Map.of("domain", "HOST", "basis", "CURRENT", "asOf", READ_TIME, "scope", "SITE",
                "counts", Map.of("total", 43L, "online", 31L, "offline", 7L, "unstable", 3L, "unknown", 2L),
                "items", List.of(Map.of("ref", "host:first", "status", "ONLINE"))), "UTC");
        assertThat(answer()).containsSequence("snapshot", "HOST", "43").containsSequence("host_states", "31", "7", "3", "2");
        var incomplete = new ReviewFacts();
        incomplete.observe("SITE", Map.of("domain", "HOST", "basis", "CURRENT", "asOf", READ_TIME,
                "counts", Map.of("total", 12L, "offline", 0L, "unstable", 2L)), "UTC");
        assertThat(values(incomplete.snapshot())).containsSequence("snapshot", "HOST", "12")
                .containsSequence("host_states", "UNKNOWN", "0", "2", "UNKNOWN").contains("partial");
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
        assertThat(answer()).containsSequence("installation", "db-02", "4").containsSequence("installation", "db-02", "5")
                .containsSequence("total", "TASK", "38", "2026-12-14", "UTC").containsSequence("total", "APPROVAL", "38")
                .containsSequence("task:alpha_2.1", "FAILED", "operator", "12007")
                .containsSequence("window", "2026-12-14", "UTC", "7", "6");
        assertThat(facts.snapshot().sections()).filteredOn(s -> !s.rows().isEmpty()).hasSize(2);
        assertThat(answer().toString()).contains("02:03:04").doesNotContain("private", "12,007", "76");
    }

    @Test
    void currentUsesTheSnapshotInstantWithoutInventingAWindow() {
        facts.observe("SITE", Map.of("domain", "HOST", "basis", "CURRENT", "asOf", READ_TIME,
                "zone", "Asia/Kathmandu", "coverage", "COMPLETE", "counts", Map.of("total", 1),
                "items", List.of(Map.of("ref", "host:record.5", "status", "ONLINE",
                        "hostId", "edge", "generation", 5))), "UTC");
        facts.observe("SITE", dated("SECURITY_SCAN", Map.of("total", 0L)), "UTC");
        assertThat(answer()).containsSequence("snapshot", "HOST", "1", "2026-12-15 02:30:06 +05:45", "Asia/Kathmandu")
                .containsSequence("row", "host:record.5", "ONLINE", "installation", "edge", "5")
                .containsSequence("total", "SECURITY_SCAN", "0");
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
        assertThat(answer()).containsSequence("total", "MONITOR_RUN", "UNKNOWN").contains("retention", "partial")
                .containsSequence("row", "monitor_run:14", "UNKNOWN").containsSequence("total", "AUDIT", "0")
                .containsSequence("unavailable", "SCRIPT");
        assertThat(answer().toString()).doesNotContain("script:removed", "LOCAL", "private", "null");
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
        assertThat(answer()).containsSequence("ambiguous_host", "installation", "edge-a", "12007", "installation", "edge-b", "3")
                .containsOnlyOnce("edge-a", "edge-b").doesNotContain("day", "window");
        assertThat(answer().toString()).doesNotContain("991", "guessed-host", "no-generation", "zero", "negative", "unsafe", "secret", "xxx", "untyped");
    }

    @Test
    void incidentClarificationIsBoundedAndKeepsServerOrder() {
        var page = dated("OPS_INCIDENT", Collections.singletonMap("total", null));
        page.put("coverage", "PARTIAL");
        page.put("missing", Map.of("total", "AMBIGUOUS_HOST"));
        page.put("hostCandidates", IntStream.rangeClosed(1, 12)
                .mapToObj(i -> new SiteRecordReader.Host("node-" + i, 2L)).toList());
        facts.observe("SITE", page, "UTC");
        assertThat(answer()).containsSubsequence("node-1", "node-2", "node-10").doesNotContain("node-11", "node-12", "0");
    }

    @ParameterizedTest
    @CsvSource({"HOST_NOT_RESOLVED, unresolved_host", "QUERY_TIMEOUT, timeout"})
    void incidentQueryFailuresExplainTheGapWithoutPublishingCandidatesOrCounts(String reason, String code) {
        var page = dated("OPS_INCIDENT", Collections.singletonMap("total", null));
        page.put("basis", "ACTIVITY_IN_PERIOD");
        page.put("coverage", "PARTIAL");
        page.put("missing", Map.of("total", reason));
        page.put("hostCandidates", List.of(new SiteRecordReader.Host("unrelated", 3L)));
        facts.observe("SITE", page, "UTC");
        assertThat(answer()).contains(code).doesNotContain("unrelated", "0", reason);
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
        assertThat(answer()).containsSequence("record", "TASK", "task:task-22", "SUCCEEDED")
                .containsSequence("installation", "web", "8", "row", "job:j-11", "SUCCEEDED", "send", "SEND_STARTED", "receipt", "UNCONFIRMED")
                .containsSequence("approval:aa23", "APPROVED", "operator", "12018")
                .containsSequence("decision", "2026-12-14 08:58:02 +08:00").containsOnlyOnce("not_dispatch");
        assertThat(answer().toString()).contains("09:02:03 +08:00", "09:07:10 +08:00").doesNotContain("private");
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
        assertThat(answer()).containsSequence("total", "JOB", "3").containsSequence("row", "job:good-5", "UNKNOWN")
                .containsSequence("record_time", "MISSING");
        assertThat(answer().toString()).doesNotContain("992", "ai.review", "private", "unrelated", "cursor", "wrong", "09:00:01", "SUCCEEDED");
    }

    @Test
    void removalClearsAllEvidenceAndLateObservationsCannotRestoreIt() {
        var result = Map.<String, Object>of("domain", "SECURITY_SCAN", "ref", "security_scan:12",
                "coverage", "COMPLETE", "status", "RUNNING", "operatedById", 34,
                "startedAt", READ_TIME, "targetsWithSuccessfulReceipt", 1, "targetCount", 3);
        facts.observe("DETAIL", result, "UTC");
        assertThat(answer()).containsSequence("operator", "34").containsSequence("scan_receipts", "1", "3")
                .contains("security_scan:12");
        facts.invalidateSiteEvidence();
        facts.observe("DETAIL", result, "UTC");
        facts.observe("SITE", dated("TASK", Map.of("total", 86L)), "UTC");
        assertThat(facts.snapshot()).isEqualTo(GuardedAnswer.Facts.notice("unknown"));
    }

    private static Map<String, Object> dated(String domain, Map<String, ?> counts) {
        return new LinkedHashMap<>(Map.of("domain", domain, "basis", "STARTED_IN_PERIOD", "zone", "UTC",
                "from", "2026-12-14T00:00:00Z", "toExclusive", "2026-12-15T00:00:00Z",
                "coverage", "COMPLETE", "counts", counts));
    }

    @Test
    void partialDayRangeSurvivesStructuredFilteringAndDoesNotLeakPrivateLabels() {
        var page = dated("TASK", Map.of("total", 1));
        page.put("toExclusive", "2026-12-14T03:00:00Z");
        facts.observe("SITE", page, "UTC");
        facts.observe("DETAIL", Map.of("domain", "OPS_INCIDENT", "ref", "ops:9", "repairAttempts",
                List.of(Map.of("id", 3, "operatedBy", "Bearer sensitiveText"))), "UTC");
        var json = new ObjectMapper();
        var filtered = new SensitiveDataFilter().filterJson(json.convertValue(facts.snapshot(), Object.class));
        assertThat(filtered.toString()).contains("00:00:00", "03:00:00", "attempt").doesNotContain("sensitiveText", "***");
        assertThat(json.convertValue(filtered, GuardedAnswer.Facts.class)).isEqualTo(facts.snapshot());
    }

    private List<String> answer() {
        return values(facts.snapshot());
    }

    static List<String> values(GuardedAnswer answer) {
        var result = new java.util.ArrayList<String>();
        for (var section : ((GuardedAnswer.Facts) answer).sections()) {
            collect(result, section.header());
            section.rows().forEach(row -> collect(result, row));
        }
        return result;
    }

    private static void collect(List<String> values, List<GuardedAnswer.Fact> line) {
        for (var fact : line) {
            values.add(fact.code());
            for (var field : fact.fields()) {
                values.add(field.value() == null ? field.kind().name() : field.value());
            }
        }
    }
}
