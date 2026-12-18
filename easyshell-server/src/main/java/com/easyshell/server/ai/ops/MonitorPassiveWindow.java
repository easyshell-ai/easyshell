package com.easyshell.server.ai.ops;

import com.easyshell.server.ai.ops.AiOpsModels.Evidence;
import com.easyshell.server.ai.ops.AiOpsModels.Evidence.Member;
import com.easyshell.server.ai.ops.AiOpsModels.Evidence.Passive;
import com.easyshell.server.monitor.service.MonitorPassiveMembership;
import com.fasterxml.jackson.databind.JsonNode;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

import static com.easyshell.server.ai.ops.AiOpsIncidents.breach;

/** Validated once per window. ANY's stored maximum is a chart point, not a trigger decision. */
record MonitorPassiveWindow(MonitorPassiveContract contract, MonitorPassiveMembership membership,
                            List<Member> members) {
    private static final Pattern SAMPLE_ID = Pattern.compile("[A-Za-z0-9._:-]{1,64}");

    static MonitorPassiveWindow read(MonitorPassiveContract contract, MonitorPassiveMembership membership,
                                     LocalDateTime finished, JsonNode result) {
        if (result == null || finished == null || membership.scope() == null) return null;
        var metric = result.path(contract.metric());
        if (!contract.metric().equals(metric.path("key").textValue()) || !"%".equals(metric.path("unit").textValue())
                || !metric.path("value").isNumber()) return null;
        var members = new ArrayList<Member>();
        if (contract.clusterId() != null) {
            var cluster = result.path("_cluster");
            var samples = cluster.path("members");
            if (!contract.aggregation().equals(cluster.path("aggregation").textValue())
                    || !integer(cluster.path("clusterId"), contract.clusterId())
                    || !membership.scope().equals(cluster.path("scope").textValue())
                    || !integer(cluster.path("expected"), membership.expected())
                    || !samples.isArray() || samples.isEmpty() || samples.size() > membership.expected()
                    || !integer(cluster.path("covered"), samples.size())
                    || "AVERAGE".equals(contract.aggregation()) && samples.size() != membership.expected()) return null;
            for (JsonNode sample : samples) members.add(member(sample));
        } else {
            members.add(member(result.path("_sample")));
        }
        var agents = new HashSet<String>();
        for (var member : members) {
            if (!valid(member, finished) || !agents.add(member.agentId())
                    || !Objects.equals(membership.generations().get(member.agentId()), member.generation())) return null;
        }
        double summary = value(contract.aggregation(), "GT", members);
        return summary == metric.path("value").doubleValue()
                ? new MonitorPassiveWindow(contract, membership, List.copyOf(members)) : null;
    }

    private static boolean integer(JsonNode node, long expected) {
        return node.isIntegralNumber() && node.canConvertToLong() && node.longValue() == expected;
    }

    private static Member member(JsonNode node) {
        var generation = node.path("generation");
        var receipt = node.path("receivedAt");
        if (!generation.isIntegralNumber() || !generation.canConvertToLong() || !node.path("value").isNumber()
                || !node.path("sampledAt").isTextual()
                || !(receipt.isMissingNode() || receipt.isNull() || receipt.isTextual())) return null;
        try {
            return new Member(node.path("agentId").textValue(), generation.longValue(), node.path("sampleId").textValue(),
                    LocalDateTime.parse(node.path("sampledAt").textValue()),
                    receipt.isTextual() ? LocalDateTime.parse(receipt.textValue()) : null, node.path("value").doubleValue());
        } catch (DateTimeParseException invalid) {
            return null;
        }
    }

    private static boolean valid(Member member, LocalDateTime finished) {
        return member != null && member.agentId() != null && !member.agentId().isBlank() && member.generation() > 0
                && member.sampleId() != null && SAMPLE_ID.matcher(member.sampleId()).matches()
                && member.sampledAt() != null && member.sampledAt().isAfter(finished.minusSeconds(90))
                && !member.sampledAt().isAfter(finished.plusSeconds(5))
                && (member.receivedAt() == null || member.receivedAt().isAfter(finished.minusSeconds(90))
                    && !member.receivedAt().isAfter(finished) && !member.sampledAt().isAfter(member.receivedAt().plusSeconds(5)))
                && member.value() >= 0 && member.value() <= 100;
    }

    // Old frozen proof remains readable, but a missing receipt cannot establish freshness across a
    // grant change. Both clocks must clear the exclusive database boundary at TIMESTAMP(6) precision.
    private static boolean fresh(Member member, LocalDateTime boundary) {
        return member.receivedAt() != null && member.receivedAt().truncatedTo(ChronoUnit.MICROS).isAfter(boundary)
                && member.sampledAt().truncatedTo(ChronoUnit.MICROS).isAfter(boundary);
    }

    MonitorPassiveWindow after(LocalDateTime boundary) {
        if (boundary == null || members.stream().allMatch(m -> fresh(m, boundary))) return this;
        if (!"ANY".equals(contract.aggregation())) return null;
        var eligible = members.stream().filter(m -> fresh(m, boundary)).toList();
        return eligible.isEmpty() ? null : new MonitorPassiveWindow(contract, membership, eligible);
    }

    /** Only a firing edge is a wakeup. Its qualifying subset and coverage are destination-specific. */
    static Evidence forDestination(Evidence reading, List<Member> covered, LocalDateTime boundary) {
        var proof = reading.passive();
        if (proof == null || boundary == null) return reading;
        int count = (int) covered.stream().filter(m -> fresh(m, boundary)).count();
        if (count == proof.covered()) return reading;
        if (count == 0 || !"ANY".equals(proof.aggregation())) return null;
        var hits = proof.members().stream().filter(m -> fresh(m, boundary)).toList();
        if (hits.isEmpty()) return null;
        return new Evidence(reading.probeId(), reading.probeVersion(), reading.runId(), reading.kind(), reading.target(),
                reading.observationAgentId(), reading.observationGeneration(), reading.observedAt(), reading.metric(),
                value(proof.aggregation(), reading.comparator(), hits), reading.unit(), reading.comparator(), reading.threshold(),
                new Passive(proof.aggregation(), proof.clusterId(), proof.scope(), proof.expected(), count, hits));
    }

    static double value(String aggregation, String comparator, List<Member> samples) {
        var values = samples.stream().mapToDouble(Member::value);
        if ("AVERAGE".equals(aggregation)) return values.average().orElseThrow();
        return ("LT".equals(comparator) || "LTE".equals(comparator) ? values.min() : values.max()).orElseThrow();
    }

    Passive evidence(int covered, List<Member> selected) {
        return new Passive(contract.aggregation(), contract.clusterId(),
                contract.clusterId() == null ? null : membership.scope(), membership.expected(), covered, List.copyOf(selected));
    }

    /** Delivery cannot consult a raw run: it may already have been trimmed. */
    static boolean matches(MonitorPassiveContract contract, MonitorPassiveState state, Evidence evidence) {
        Passive proof = evidence.passive();
        if (contract == null || state == null || proof == null || !contract.metric().equals(evidence.metric())
                || !"%".equals(evidence.unit()) || !contract.aggregation().equals(proof.aggregation())
                || !Objects.equals(contract.clusterId(), proof.clusterId())
                || !Objects.equals(contract.clusterId() == null ? null : state.scope(), proof.scope())
                || proof.expected() != state.expected() || proof.covered() < 1 || proof.covered() > state.expected()
                || proof.members() == null || proof.members().isEmpty() || proof.members().size() > proof.covered()) {
            return false;
        }
        boolean anyHit = "ANY".equals(proof.aggregation()) && breach(evidence);
        if (!anyHit && (proof.covered() != proof.expected() || proof.members().size() != proof.expected())) return false;
        var agents = new HashSet<String>();
        for (var member : proof.members()) {
            if (!valid(member, evidence.observedAt()) || !agents.add(member.agentId()) || !state.known(member)
                    || anyHit && !breach(evidence.comparator(), member.value(), evidence.threshold())) return false;
        }
        return value(proof.aggregation(), evidence.comparator(), proof.members()) == evidence.value();
    }

    /** Use the existing subscriptionLatest query's revision and episode fences; never substitute ANY's chart maximum. */
    static Evidence latest(AiOpsStore store, Evidence frozen, ResultSet rs) throws SQLException {
        var proof = frozen.passive();
        var contract = new MonitorPassiveContract(frozen.metric(), proof.aggregation(), frozen.target(),
                frozen.observationGeneration(), proof.clusterId());
        var membership = contract.membership(store);
        if (proof.clusterId() != null && !Objects.equals(proof.scope(), membership.scope())) return frozen;
        LocalDateTime observed = AiOpsStore.time(rs, "finished_at");
        MonitorPassiveWindow window;
        MonitorPassiveState state;
        try {
            window = read(contract, membership, observed, store.read(rs.getString("result_json"), JsonNode.class));
            state = store.read(rs.getString("member_state_json"), MonitorPassiveState.class);
        } catch (IllegalStateException invalid) {
            return frozen;
        }
        if (window != null) window = window.after(AiOpsStore.time(rs, "trigger_measure_after"));
        if (window != null) window = window.after(AiOpsStore.time(rs, "subscription_measure_after"));
        if (window == null || state == null || !state.current(membership)) return frozen;
        // Members may expire by window close or repeat a previous sample. Only ANY allows
        // a partial set; a host reading or an average requires the entire accepted population.
        long run = rs.getLong("id");
        List<Member> selected = window.members().stream().filter(m -> state.counted(m, run)).toList();
        int covered = selected.size();
        if (covered == 0) return frozen;
        if ("ANY".equals(proof.aggregation())) {
            var hits = selected.stream().filter(m -> breach(frozen.comparator(), m.value(), frozen.threshold())).toList();
            if (!hits.isEmpty()) selected = hits;
        } else if (covered != membership.expected()) return frozen;
        return new Evidence(frozen.probeId(), rs.getLong("probe_version"), run, frozen.kind(),
                frozen.target(), frozen.observationAgentId(), frozen.observationGeneration(), observed, frozen.metric(),
                value(proof.aggregation(), frozen.comparator(), selected), frozen.unit(), frozen.comparator(),
                frozen.threshold(), window.evidence(covered, selected));
    }
}
