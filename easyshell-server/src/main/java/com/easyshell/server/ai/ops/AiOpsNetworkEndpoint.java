package com.easyshell.server.ai.ops;

import com.easyshell.server.common.exception.BusinessException;

import java.net.URI;
import java.util.Locale;
import java.util.regex.Pattern;

/** Exact selections saved in the plan; only the endpoint type determines the wire destination. */
record AiOpsNetworkEndpoint(String value, String type, String target, Integer port) {
    private static final Pattern HOST = Pattern.compile(
            "[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?(?:\\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)*\\.?");

    static AiOpsNetworkEndpoint parse(String input) {
        String value = AiOpsPlans.required(input, 512, "NETWORK_TARGET_INVALID");
        try {
            if (value.contains("://")) return url(value);
            if (value.startsWith("[")) {
                int close = value.indexOf(']');
                if (close < 0) throw invalid();
                String host = ipv6(value.substring(1, close));
                return close == value.length() - 1 ? ping(host) : tcp(host, value.substring(close + 1));
            }
            int firstColon = value.indexOf(':');
            if (firstColon == -1) return ping(host(value));
            if (firstColon != value.lastIndexOf(':')) return ping(ipv6(value));
            return tcp(host(value.substring(0, firstColon)), value.substring(firstColon));
        } catch (IllegalArgumentException malformed) {
            throw invalid();
        }
    }

    boolean supports(String kind) {
        return switch (type) {
            case "URL" -> "HTTP".equals(kind) || "BANDWIDTH".equals(kind);
            default -> type.equals(kind);
        };
    }

    private static AiOpsNetworkEndpoint url(String value) {
        var uri = URI.create(value);
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if ((!scheme.equals("http") && !scheme.equals("https")) || uri.getHost() == null
                || uri.getRawUserInfo() != null || uri.getRawFragment() != null
                || uri.getPort() == 0 || uri.getPort() > 65535 || uri.getRawAuthority().endsWith(":")) {
            throw invalid();
        }
        String authority = uri.getHost();
        authority = authority.startsWith("[")
                ? "[" + ipv6(authority.substring(1, authority.length() - 1)) + "]" : host(authority);
        if (uri.getPort() > 0) authority += ":" + uri.getPort();
        String query = uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery();
        String canonical = scheme + "://" + authority + uri.getRawPath() + query;
        return new AiOpsNetworkEndpoint(canonical, "URL", canonical, null);
    }

    private static String host(String value) {
        if (value.length() > 253 || !HOST.matcher(value).matches()) throw invalid();
        return value.toLowerCase(Locale.ROOT);
    }

    private static String ipv6(String value) {
        if (!value.contains(":") || value.contains("%")
                || URI.create("http://[" + value + "]").getHost() == null) throw invalid();
        return value.toLowerCase(Locale.ROOT);
    }

    private static AiOpsNetworkEndpoint ping(String host) {
        return new AiOpsNetworkEndpoint(host, "PING", host, null);
    }

    private static AiOpsNetworkEndpoint tcp(String host, String suffix) {
        if (!suffix.matches(":[0-9]{1,5}")) throw invalid();
        int port = Integer.parseInt(suffix.substring(1));
        if (port < 1 || port > 65535) throw invalid();
        String authority = host.contains(":") ? "[" + host + "]" : host;
        return new AiOpsNetworkEndpoint(authority + ":" + port, "TCP", host, port);
    }

    private static BusinessException invalid() {
        return AiOpsPlans.invalid("NETWORK_TARGET_INVALID");
    }
}
