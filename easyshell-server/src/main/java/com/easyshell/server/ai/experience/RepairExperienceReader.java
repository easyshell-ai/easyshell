package com.easyshell.server.ai.experience;

import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.common.time.StorageTime;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.*;
import java.util.function.Consumer;

/** Read only the publication and its original receipt. Execution assets remain opaque. */
@Component
@RequiredArgsConstructor
class RepairExperienceReader {
    private final JdbcTemplate jdbc;
    private final SensitiveDataFilter filter;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String SQL = """
            SELECT a.id,a.agent_id,a.generation,a.actor_id,a.receipt_at,
                   CASE WHEN CHAR_LENGTH(a.after_json)<=65536 THEN a.after_json END AS after_json,
                   v.id AS asset_id,v.library_version,i.id AS incident_id,
                   e.id AS publication,e.scope_kind,e.cluster_id,e.title,e.summary,e.created_at
              FROM ai_ops_repair_attempt a
              JOIN ai_ops_repair_experience e ON e.origin_attempt_id=a.id
              JOIN ai_ops_repair_asset v ON v.id=a.asset_id
              LEFT JOIN ai_ops_incident i ON i.id=a.incident_id AND i.actor_id=a.actor_id
                    AND i.plan_id=a.plan_id AND i.session_id=a.session_id
                    AND i.agent_id=a.agent_id AND i.generation=a.generation
             WHERE a.state='VERIFIED' AND a.generation>0 AND a.receipt_at IS NOT NULL
               AND a.job_id IS NOT NULL AND a.after_json IS NOT NULL
               AND ((e.scope_kind='HOST' AND e.verified_attempt_id=a.id AND e.cluster_id IS NULL)
                 OR (e.scope_kind='CLUSTER' AND e.cluster_id>0 AND e.verified_attempt_id IS NULL)
                 OR (e.scope_kind='GENERAL' AND e.cluster_id IS NULL AND e.verified_attempt_id IS NULL))
            """;

    void visit(Long attempt, Consumer<ExperienceBlock> consumer) {
        String sql = SQL + (attempt == null ? "" : " AND a.id=?") + " ORDER BY a.id,e.id";
        var publications = new ArrayList<Publication>();
        ExperienceScan.rows(jdbc, sql, attempt, rs -> {
            var row = publication(rs);
            if (!publications.isEmpty() && publications.get(0).attempt != row.attempt) {
                emit(publications, consumer);
                publications.clear();
            }
            publications.add(row);
        });
        emit(publications, consumer);
    }

    private record Publication(long attempt, long id, String scope, Long cluster, String title, String summary,
                               String host, long generation, long asset, Integer libraryVersion, long actor,
                               String receipt, String created, Long incident, List<Long> samples) {}

    private Publication publication(ResultSet rs) throws SQLException {
        return new Publication(rs.getLong("id"), rs.getLong("publication"), rs.getString("scope_kind"),
                rs.getObject("cluster_id", Long.class), ExperienceBlock.label(rs.getString("title"), filter),
                ExperienceBlock.label(rs.getString("summary"), filter),
                ExperienceBlock.key(rs.getString("agent_id"), filter), rs.getLong("generation"), rs.getLong("asset_id"),
                rs.getObject("library_version", Integer.class), rs.getLong("actor_id"),
                StorageTime.iso(rs.getObject("receipt_at", LocalDateTime.class)),
                StorageTime.iso(rs.getObject("created_at", LocalDateTime.class)),
                rs.getObject("incident_id", Long.class), sampleIds(rs.getString("after_json")));
    }

    private List<Long> sampleIds(String value) {
        if (value == null || value.isBlank()) return List.of();
        try {
            var samples = JSON.readTree(value);
            if (!samples.isArray() || samples.isEmpty() || samples.size() > 8) return List.of();
            var ids = new LinkedHashSet<Long>();
            for (var sample : samples) {
                var run = sample.path("runId");
                if (!run.isIntegralNumber() || !run.canConvertToLong() || run.longValue() <= 0) return List.of();
                ids.add(run.longValue());
            }
            return List.copyOf(ids);
        } catch (JsonProcessingException invalid) {
            return List.of();
        }
    }

    private void emit(List<Publication> publications, Consumer<ExperienceBlock> consumer) {
        var origin = publications.stream().filter(p -> "HOST".equals(p.scope)).findFirst().orElse(null);
        if (origin == null || origin.host == null || origin.samples.isEmpty()) return;
        var scopes = new LinkedHashSet<String>();
        var clusters = new LinkedHashSet<Long>();
        var notes = new StringJoiner("; ");
        for (var p : publications) {
            scopes.add(p.scope);
            if (p.cluster != null) clusters.add(p.cluster);
            if (!"HOST".equals(p.scope)) {
                notes.add(p.scope + (p.cluster == null ? "" : " " + p.cluster) + ": " + p.title + " — " + p.summary);
            }
        }
        var facts = new LinkedHashMap<String, Object>();
        facts.put("verification", "ORIGINAL_HOST_ONLY");
        facts.put("repairStatus", "VERIFIED");
        facts.put("verifiedHostIds", List.of(origin.host));
        facts.put("generation", origin.generation);
        facts.put("recommendationScopes", List.copyOf(scopes));
        facts.put("clusterIds", List.copyOf(clusters));
        facts.put("attemptId", origin.attempt);
        facts.put("scriptVersion", origin.asset);
        if (origin.libraryVersion != null) facts.put("libraryVersion", origin.libraryVersion);
        facts.put("receiptAt", origin.receipt);
        facts.put("verifiedAt", origin.created);
        facts.put("sampleRunIds", origin.samples);
        facts.put("operatedBy", origin.actor);
        if (origin.incident != null) facts.put("eventRef", "ops:" + origin.incident);
        var lesson = new ExperienceLesson("Original host retest passed — " + origin.title,
                origin.host + " generation " + origin.generation, origin.title, origin.summary,
                "Receipt " + origin.receipt + "; retest runs " + origin.samples,
                "Historical repair version " + origin.asset, "VERIFIED on this original host generation only",
                "Recommendation only. Recheck applicability and permissions for every target. " + notes,
                List.copyOf(scopes));
        var reference = "repair:" + origin.attempt + (origin.incident == null ? "" : "; ops:" + origin.incident);
        consumer.accept(ExperienceBlock.of("repair", origin.attempt, lesson, reference,
                publications.toString(), facts));
    }
}
