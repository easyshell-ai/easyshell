package com.easyshell.server.monitor.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Read exactly the sampler's scope and generation facts, without exposing any other metric. */
public record MonitorPassiveMembership(String scope, int expected, Map<String, Long> generations) {
    public static MonitorPassiveMembership cluster(JdbcTemplate jdbc, long id) {
        var cluster = MonitorPassiveScope.cluster(jdbc, id);
        var generations = new HashMap<String, Long>();
        for (var host : cluster.hosts()) {
            if (host.generation() > 0) generations.put(host.agentId(), host.generation());
        }
        return new MonitorPassiveMembership(cluster.scope(), cluster.expected(), Map.copyOf(generations));
    }

    public static MonitorPassiveMembership host(JdbcTemplate jdbc, String agent, long generation) {
        var host = MonitorPassiveScope.hosts(new NamedParameterJdbcTemplate(jdbc), List.of(agent)).get(agent);
        return host != null && host.generation() == generation
                ? new MonitorPassiveMembership("HOST", 1, Map.of(agent, generation))
                : new MonitorPassiveMembership(null, 1, Map.of());
    }
}
