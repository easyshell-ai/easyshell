package com.easyshell.server.ai.knowledge.external;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Public protocol IDs are their own wire values. Only catalog instances enter the payload. */
public final class ExternalQuery {
    private ExternalQuery() { }

    public static final int MAX_IDS = 8;
    private static final int MAX_LENGTH = 250; // Common limit for HTTP JSON and Dify.

    private static final List<String> IDS = Stream.of("""
            400 401 403 404 405 408 409 410 413 414 415 422 429 431 499 500 501 502 503 504 505 507
            econnrefused econnreset etimedout enospc enomem eacces emfile epipe nxdomain oom oomkilled
            crashloopbackoff imagepullbackoff gateway upstream downstream bad health checks timeout latency
            unavailable overload connection refused reset network routing route redirect proxy ingress load
            balancing cache dns tcp http https tls ssl certificate handshake expiry nginx apache redis mysql
            postgres postgresql docker kubernetes k8s linux cpu memory disk space storage database replication
            backup restore deployment rollback
            check easyshell startup installation install setup configuration configure migration upgrade update rollout
            restart recovery availability failover failback maintenance monitoring performance tuning optimization
            scaling capacity compression rotation quota retention container image volume pod cluster reverse
            queue service systemd firewall ssh vpn dhcp udp ipv6 ipv4 port websocket elasticsearch kafka
            rabbitmq mongodb mariadb java jvm python nodejs prometheus grafana ansible helm git ci cd blue green
            canary release disaster policy procedure best practices
            """.strip().split("\\s+")).sorted().toList();
    private static final Map<String, String> TOKENS = IDS.stream()
            .collect(Collectors.toUnmodifiableMap(Function.identity(), Function.identity()));

    static List<String> ids() { return IDS; }

    /** Never normalize, truncate, reorder or silently drop any part of the decision. */
    public static String serialize(List<String> ids) {
        if (ids == null || ids.isEmpty() || ids.size() > MAX_IDS) return null;
        var selected = new HashSet<String>();
        var query = new StringJoiner(" ");
        for (String id : ids) {
            String token = id == null ? null : TOKENS.get(id);
            if (token == null || !selected.add(token)) return null;
            query.add(token);
        }
        return query.length() <= MAX_LENGTH ? query.toString() : null;
    }
}
