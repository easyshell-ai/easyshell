package com.easyshell.server.ai.retrieval;

import com.easyshell.server.ai.knowledge.KnowledgeBaseService;
import com.easyshell.server.ai.knowledge.KnowledgeSearchService;
import com.easyshell.server.ai.retrieval.KeywordRetrievalCorpus.Document;
import com.easyshell.server.ai.retrieval.KeywordRetrievalCorpus.Group;
import com.easyshell.server.ai.retrieval.KeywordRetrievalCorpus.Kind;
import com.easyshell.server.ai.retrieval.KeywordRetrievalCorpus.Library;
import com.easyshell.server.ai.retrieval.KeywordRetrievalCorpus.Sample;
import com.easyshell.server.ai.retrieval.KeywordRetrievalCorpus.Section;
import com.easyshell.server.ai.retrieval.KeywordRetrievalCorpus.Split;
import com.easyshell.server.support.TemplateH2Database;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static com.easyshell.server.ai.retrieval.KeywordRetrievalCorpus.GROUPS;
import static java.util.stream.Collectors.joining;
import static org.assertj.core.api.Assertions.assertThat;

class KeywordRetrievalRegressionTest {
    private static final long AUTHOR = 7L;
    private static final long READER = 8L;
    private static final int K = 5;
    private static final EnumSet<Kind> EXACT = EnumSet.of(
            Kind.IDENTIFIER, Kind.IP, Kind.PATH, Kind.VERSION, Kind.ERROR);
    private static final EnumSet<Kind> NEGATIVE = EnumSet.of(Kind.ABSENT, Kind.NEAR_MISS, Kind.FRAGMENT);

    private final Map<Library, String> bases = new EnumMap<>(Library.class);
    private final Map<String, Document> documents = new HashMap<>();
    private final Map<String, String> documentByLabel = new HashMap<>();
    private final Map<String, String> references = new HashMap<>();

    @Test
    void keywordOnlyHoldoutFindsTheLabeledBlockInAtLeastNinetyPercentOfAnswerableQueries() {
        var data = new DriverManagerDataSource(
                TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
        var jdbc = new JdbcTemplate(data);
        var knowledge = new KnowledgeBaseService(jdbc);
        var search = new KnowledgeSearchService(jdbc, List.of());
        new TransactionTemplate(new DataSourceTransactionManager(data))
                .executeWithoutResult(status -> indexCorpus(jdbc, knowledge));

        // Both splits face all the same competitors. Neither the group nor the gold library is a search filter.
        var results = new ArrayList<Result>();
        for (Group group : GROUPS) {
            for (Sample sample : group.samples()) {
                var ranked = retrieve(search, sample.query());
                var relevantDocs = sample.expected().stream().map(documentByLabel::get).toList();
                // The legacy API returns entries. Compare both systems at document level separately.
                boolean baseline = knowledge.search(READER, null, sample.query(), null, K).stream()
                        .anyMatch(hit -> relevantDocs.contains(hit.entryId()));
                boolean documentHit = ranked.stream().map(documentByLabel::get).anyMatch(relevantDocs::contains);
                results.add(new Result(group, sample, ranked, baseline, documentHit));
            }
        }

        for (Split split : Split.values()) {
            report(split, results.stream().filter(r -> r.group().split() == split).toList());
        }
        var gateway = results.stream().filter(r -> r.sample().query().equals("网关报５０２怎么查")).findFirst().orElseThrow();
        assertThat(gateway.ranked()).as("K03: 502 must not bring back the certificate section for port 5020")
                .contains("bad-gateway").doesNotContain("renewal");
    }

    private void indexCorpus(JdbcTemplate jdbc, KnowledgeBaseService knowledge) {
        assertThat(GROUPS).extracting(Group::name).doesNotHaveDuplicates();
        assertThat(GROUPS.stream().flatMap(g -> g.samples().stream()).map(Sample::query).toList())
                .hasSizeGreaterThanOrEqualTo(60).doesNotHaveDuplicates();
        for (Library library : Library.values()) {
            bases.put(library, knowledge.createBase(AUTHOR,
                    new KnowledgeBaseService.BaseRequest(library.name(), null, true, null)).id());
        }
        for (Group group : GROUPS) {
            var labels = new ArrayList<String>();
            for (Document doc : group.documents()) {
                assertThat(documents.put(doc.id(), doc)).as("duplicate document %s", doc.id()).isNull();
                for (Section section : doc.sections()) {
                    assertThat(documentByLabel.put(section.label(), doc.id()))
                            .as("duplicate section %s", section.label()).isNull();
                    labels.add(section.label());
                }
                // Stable entry IDs keep tied ranks reproducible. Publish the Markdown via the real indexer.
                String base = bases.get(doc.library());
                jdbc.update("""
                        INSERT INTO ai_knowledge_entry(id,knowledge_base_id,title,content,version)
                        VALUES(?,?,?,'draft',0)
                        """, doc.id(), base, doc.title());
                var patch = new KnowledgeBaseService.EntryPatch();
                patch.setContent(doc.sections().stream()
                        .map(section -> "## " + section.heading() + "\n" + section.body()).collect(joining("\n")));
                knowledge.updateEntry(AUTHOR, base, doc.id(), patch);
            }
            for (Sample sample : group.samples()) {
                int expected = NEGATIVE.contains(sample.kind()) ? 0 : sample.kind() == Kind.MULTI ? 2 : 1;
                assertThat(sample.expected()).as(sample.query()).hasSize(expected).doesNotHaveDuplicates();
                if (expected > 0) {
                    assertThat(labels).as("evidence outside %s: %s", group.name(), sample.query())
                            .containsAll(sample.expected());
                }
            }
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_knowledge_block", Integer.class))
                .isEqualTo(documentByLabel.size());
    }

    @SuppressWarnings("unchecked")
    private List<String> retrieve(KnowledgeSearchService search, String query) {
        var response = search.retrieve(READER, query, null, K, null);
        assertThat(response).as(query).containsEntry("coverage", "COMPLETE");
        var items = (List<Map<String, Object>>) response.get("items");
        assertThat(items).as(query).hasSizeLessThanOrEqualTo(K);
        assertThat(response).as(query).containsEntry("status", items.isEmpty() ? "NO_MATCH" : "HIT");
        var ranked = new ArrayList<String>();
        for (var item : items) {
            var doc = documents.get(item.get("documentId"));
            assertThat(doc).as("unknown document for %s: %s", query, item).isNotNull();
            int ordinal = (int) item.get("ordinal");
            assertThat(ordinal).as(query).isBetween(1, doc.sections().size());
            var section = doc.sections().get(ordinal - 1);
            String base = bases.get(doc.library());
            assertThat(item).as(query).containsEntry("source", "LOCAL").containsEntry("baseId", base)
                    .containsEntry("revision", "1").containsEntry("title", section.heading()).containsEntry("complete", true);
            assertThat(((String) item.get("snippet")).stripTrailing()).as("short block boundary: %s", query)
                    .isEqualTo(section.body());
            String ref = (String) item.get("blockRef");
            assertThat(ref).as(query).startsWith("local:");
            String prior = references.putIfAbsent(section.label(), ref);
            if (prior == null) {
                assertThat(search.read(READER, ref, base, "CURRENT", null, null)).as("citation for %s", query)
                        .containsEntry("status", "HIT").containsEntry("documentId", doc.id())
                        .containsEntry("ordinal", ordinal).containsEntry("content", item.get("snippet"));
            } else {
                assertThat(ref).as(section.label()).isEqualTo(prior);
            }
            ranked.add(section.label());
        }
        assertThat(ranked).as(query).doesNotHaveDuplicates();
        return ranked;
    }

    private record Result(Group group, Sample sample, List<String> ranked, boolean legacyHit, boolean documentHit) {
        boolean answerable() {
            return !sample.expected().isEmpty();
        }

        long recovered() {
            return sample.expected().stream().filter(ranked::contains).count();
        }

        boolean hit() {
            return recovered() > 0;
        }

        boolean firstCorrect() {
            return !ranked.isEmpty() && sample.expected().contains(ranked.get(0));
        }

        boolean falsePositive() {
            return !answerable() && !ranked.isEmpty();
        }

        boolean needsReview() {
            return falsePositive() || recovered() < sample.expected().size()
                    || EXACT.contains(sample.kind()) && !firstCorrect();
        }

        String diagnostic() {
            return "%s/%s %s -> expected=%s ranked=%s".formatted(
                    group.name(), sample.kind(), sample.query(), sample.expected(), ranked);
        }
    }

    private static void report(Split split, List<Result> rows) {
        var positive = rows.stream().filter(Result::answerable).toList();
        var exact = positive.stream().filter(r -> EXACT.contains(r.sample().kind())).toList();
        var multi = positive.stream().filter(r -> r.sample().kind() == Kind.MULTI).toList();
        long hits = positive.stream().filter(Result::hit).count();
        long fp = rows.stream().filter(Result::falsePositive).count();
        long recovered = multi.stream().mapToLong(Result::recovered).sum();
        int required = multi.stream().mapToInt(r -> r.sample().expected().size()).sum();
        var failures = rows.stream().filter(Result::needsReview).map(Result::diagnostic).toList();
        System.out.printf(Locale.ROOT,
                "B1 %s groups=%d samples=%d block Hit@5=%d/%d (%.2f%%) no-answer FP=%d/%d "
                        + "exact ID top-1=%d/%d multi-evidence recall@5=%d/%d "
                        + "document Hit@5 legacy=%d/%d current=%d/%d%n",
                split, rows.stream().map(r -> r.group().name()).distinct().count(), rows.size(),
                hits, positive.size(), 100.0 * hits / positive.size(), fp, rows.size() - positive.size(),
                exact.stream().filter(Result::firstCorrect).count(), exact.size(), recovered, required,
                positive.stream().filter(Result::legacyHit).count(), positive.size(),
                positive.stream().filter(Result::documentHit).count(), positive.size());
        for (Kind kind : Kind.values()) {
            var samples = rows.stream().filter(r -> r.sample().kind() == kind).toList();
            if (samples.isEmpty()) continue;
            boolean negative = NEGATIVE.contains(kind);
            long count = negative ? samples.stream().filter(Result::falsePositive).count()
                    : samples.stream().filter(Result::hit).count();
            System.out.printf("B1 %s %s %s=%d/%d%n", split, kind, negative ? "FP" : "Hit@5", count, samples.size());
        }
        failures.forEach(line -> System.out.printf("B1 %s review: %s%n", split, line));
        if (split == Split.HOLDOUT) {
            assertThat(positive).hasSizeGreaterThanOrEqualTo(60);
            assertThat(rows).extracting(r -> r.sample().kind()).contains(Kind.values());
            assertThat(hits * 10).as("Holdout Hit@5 %d/%d, no-answer FP %d/%d%n%s", hits, positive.size(),
                    fp, rows.size() - positive.size(), String.join("\n", failures)).isGreaterThanOrEqualTo(9L * positive.size());
        }
    }
}
