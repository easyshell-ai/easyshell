package com.easyshell.server.ai.activity;

import com.easyshell.server.common.time.StorageTime;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static com.easyshell.server.ai.activity.JdbcSiteReader.code;
import static com.easyshell.server.ai.activity.JdbcSiteReader.time;

/** Only typed, current-generation facts. A failed attempt may still have an older complete payload. */
@Component
final class HostFactsProjection {
    private static final Set<String> STATES = Set.of("COMPLETE", "PARTIAL", "UNSUPPORTED", "FAILED", "UNOBSERVED");
    private static final Set<String> INVENTORY = Set.of("OS", "DPKG", "RPM", "APK", "PACMAN", "SYSTEMD",
            "PROCESS", "DOCKER", "PODMAN");
    private static final Set<String> COVERAGE = Set.of("COMPLETE", "LIMITED", "UNSUPPORTED", "FAILED");
    private static final Set<String> OS = Set.of("UBUNTU", "DEBIAN", "ALPINE", "CENTOS", "RHEL", "ROCKY",
            "FEDORA", "ARCH", "OPENSUSE", "SLES", "ALMALINUX", "AMZN", "OL");
    private static final Map<String, List<String>> FLAGS = Map.of(
            "PACKAGES", List.of("mysqlServerInstalled", "mysqlClientInstalled", "mariadbServerInstalled"),
            "SERVICES", List.of("mysqlServerRunning"),
            "CONTAINERS", List.of("mysqlPresent", "mysqlRunning", "mariadbPresent", "mariadbRunning"));
    private final Map<String, Long> freshness;
    private final ObjectReader reader;

    HostFactsProjection(ObjectMapper json,
                        @Value("${easyshell.host-facts.os-freshness-seconds:86400}") long os,
                        @Value("${easyshell.host-facts.packages-freshness-seconds:86400}") long packages,
                        @Value("${easyshell.host-facts.services-freshness-seconds:3600}") long services,
                        @Value("${easyshell.host-facts.containers-freshness-seconds:3600}") long containers) {
        reader = json.reader().with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,
                DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        freshness = Map.of("OS", os, "CAPACITY", os, "PACKAGES", packages, "SERVICES", services, "CONTAINERS", containers);
    }

    void add(NamedParameterJdbcTemplate sql, Map<String, Object> params, Instant now,
             Map<String, Object> item, Map<String, String> missing) {
        var facts = new LinkedHashMap<String, Object>();
        sql.query("""
                SELECT f.section_code,f.state,f.observed_at,f.last_attempt_at,
                       CASE WHEN f.state='COMPLETE' AND f.attempt_run_id=f.complete_run_id
                             AND r.status='COMPLETED' AND r.probe_version IN ('1','2','3')
                             AND CHAR_LENGTH(f.complete_facts)<=2048 THEN f.complete_facts END AS facts
                  FROM host_facts_section f JOIN host_facts_run r ON r.id=f.attempt_run_id
                   AND r.agent_id=f.agent_id AND r.generation=f.generation
                 WHERE f.agent_id=:agent AND f.generation=:generation ORDER BY f.section_code LIMIT 5
                """, params, row -> {
            String section = row.getString("section_code");
            if (!freshness.containsKey(section)) return;
            var view = new LinkedHashMap<String, Object>();
            String state = code(row.getString("state"), STATES);
            Instant observed = StorageTime.instant(row.getObject("observed_at", LocalDateTime.class));
            view.put("lastAttemptAt", time(row, "last_attempt_at"));
            if (observed != null) view.put("lastCompleteAt", observed.toString());
            if ("COMPLETE".equals(state)) {
                if (observed == null || observed.isAfter(now)) state = "UNKNOWN";
                else if (!now.isBefore(observed.plusSeconds(freshness.get(section)))) state = "STALE";
                else {
                    var values = values(section, row.getString("facts"));
                    if (values.isEmpty()) state = "UNKNOWN";
                    else view.put("values", values);
                }
            }
            view.put("status", state);
            if (!"COMPLETE".equals(state)) missing.put("facts." + section, state);
            facts.put(section, view);
        });
        for (String section : freshness.keySet()) {
            if (!facts.containsKey(section)) missing.put("facts." + section, "UNOBSERVED");
        }
        item.put("facts", facts);
        var inventory = sql.query("""
                SELECT status,started_at,finished_at,actor_id FROM host_inventory_run
                 WHERE agent_id=:agent AND generation=:generation AND started_at<=:asOf ORDER BY id DESC LIMIT 1
                """, params, (rs, n) -> {
            var run = new LinkedHashMap<String, Object>();
            run.put("status", code(rs.getString("status"), Set.of("PENDING", "COMPLETED", "FAILED", "UNKNOWN")));
            run.put("startedAt", time(rs, "started_at"));
            run.put("finishedAt", time(rs, "finished_at"));
            run.put("operatedBy", rs.getLong("actor_id"));
            return run;
        });
        if (inventory.isEmpty()) missing.put("inventoryRun", "NOT_RECORDED");
        else {
            item.put("inventoryRun", inventory.get(0));
            snapshot(sql, params, item, missing);
        }
    }

    private void snapshot(NamedParameterJdbcTemplate sql, Map<String, Object> params,
                          Map<String, Object> item, Map<String, String> missing) {
        // The latest attempt can fail while an earlier snapshot still exists. Section sizes
        // describe observations, not the number of curated entries or confirmed installs.
        var rows = sql.query("""
                SELECT finished_at,CASE WHEN OCTET_LENGTH(sections_json)<=1048576 THEN sections_json END AS sections
                  FROM host_inventory_run WHERE agent_id=:agent AND generation=:generation
                   AND status='COMPLETED' AND finished_at<=:asOf ORDER BY id DESC LIMIT 1
                """, params, (rs, n) -> {
            var sources = new LinkedHashMap<String, Object>();
            JsonNode sections = parse(rs.getString("sections"));
            if (sections != null && sections.isArray() && sections.size() <= INVENTORY.size()) {
                for (var section : sections) {
                    String source = code(section.path("source").asText(), INVENTORY);
                    String state = code(section.path("state").asText(), COVERAGE);
                    JsonNode items = section.path("items");
                    if ("UNKNOWN".equals(source) || sources.containsKey(source) || !items.isArray()
                            || items.size() > 1200) {
                        sources.clear();
                        break;
                    }
                    var summary = new LinkedHashMap<String, Object>();
                    summary.put("status", state);
                    if ("COMPLETE".equals(state) || "LIMITED".equals(state)) summary.put("observations", items.size());
                    sources.put(source, summary);
                    if (!"COMPLETE".equals(state)) missing.put("inventory." + source, state);
                }
            }
            if (sources.size() < INVENTORY.size()) missing.put("inventorySections", "INCOMPLETE");
            return Map.of("observedAt", time(rs, "finished_at"), "sections", sources);
        });
        if (rows.isEmpty()) missing.put("inventorySnapshot", "NOT_RECORDED");
        else item.put("inventorySnapshot", rows.get(0));
    }

    private JsonNode parse(String raw) {
        if (raw == null) return null;
        try {
            return reader.readTree(raw);
        } catch (IOException invalid) {
            return null;
        }
    }

    private Map<String, Object> values(String section, String raw) {
        JsonNode node = parse(raw);
        if (node == null || !node.isObject()) return Map.of();
        var values = new LinkedHashMap<String, Object>();
        if ("OS".equals(section)) {
            String os = node.path("distributionId").asText("").toUpperCase(Locale.ROOT);
            if (OS.contains(os)) values.put("distribution", os);
        } else if ("CAPACITY".equals(section)) {
            for (String name : List.of("cpuCores", "ramBytes", "diskBytes")) {
                String value = node.path(name).asText("");
                if (value.matches("[1-9][0-9]{0,17}")) values.put(name, Long.parseLong(value));
            }
        } else {
            for (String field : FLAGS.getOrDefault(section, List.of())) {
                String value = node.path(field).asText("");
                if ("true".equals(value) || "false".equals(value)) values.put(field, Boolean.valueOf(value));
            }
        }
        return values;
    }
}
