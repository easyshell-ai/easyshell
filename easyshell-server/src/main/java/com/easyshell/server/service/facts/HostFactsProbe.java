package com.easyshell.server.service.facts;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Classification facts. The shell emits a versioned header, exactly one row per
 * section in schema order, and a versioned footer. Each row has a state, reason and
 * zero or more key=value fields, separated by '|'. Only the enumerated schema is kept.
 */
public final class HostFactsProbe {
    public static final String EVIDENCE_REF = "builtin:classification-facts-v1";
    public static final String VERSION = "1";
    public static final String SCRIPT = loadScript(VERSION);
    public static final String EVIDENCE_REF_V2 = "builtin:classification-facts-v2";
    public static final String VERSION_V2 = "2";
    public static final String SCRIPT_V2 = loadScript(VERSION_V2);
    public static final String EVIDENCE_REF_V3 = "builtin:classification-facts-v3";
    public static final String VERSION_V3 = "3";
    public static final String CAPACITY = "CAPACITY";
    public static final String SCRIPT_V3 = SCRIPT_V2
            .replace("EASYSHELL_HOST_FACTS|2", "EASYSHELL_HOST_FACTS|3")
            .replace("printf 'EASYSHELL_HOST_FACTS_END|2", loadResource("/facts/classification-capacity-v3.sh")
                    + "\nprintf 'EASYSHELL_HOST_FACTS_END|3");

    private static final int MAX_OUTPUT_LENGTH = 2048;
    private static final Pattern DISTRIBUTION = Pattern.compile("[a-z0-9._-]{1,32}");
    private static final Pattern VERSION_ID = Pattern.compile("[a-z0-9._-]{1,64}");
    private static final Pattern DISTRIBUTION_LIKE = Pattern.compile("[a-z0-9._-]+(?: [a-z0-9._-]+)*");
    private static final Pattern BOOLEAN = Pattern.compile("true|false");
    private static final Pattern UNIT_STATE = Pattern.compile("running|inactive|failed|absent");
    private static final Pattern POSITIVE_INTEGER = Pattern.compile("[1-9][0-9]{0,18}");

    private enum Section {
        // Only the distribution ID is needed for OS classification. The
        // version, related distributions and architecture are optional facts.
        OS(Map.of("distributionId", DISTRIBUTION, "versionId", VERSION_ID,
                "distributionLike", DISTRIBUTION_LIKE, "arch", DISTRIBUTION),
                Set.of("distributionId"),
                Map.of("OS_RELEASE_UNAVAILABLE", "UNSUPPORTED", "OS_RELEASE_INVALID", "FAILED",
                        "OS_RELEASE_INCOMPLETE", "PARTIAL")),
        PACKAGES(Map.of("mysqlServerInstalled", BOOLEAN, "mysqlClientInstalled", BOOLEAN,
                "mariadbServerInstalled", BOOLEAN, "mysqlServerResidualConfig", BOOLEAN),
                Set.of("mysqlServerInstalled", "mysqlClientInstalled", "mariadbServerInstalled", "mysqlServerResidualConfig"),
                Map.of("DISTRIBUTION_UNSUPPORTED", "UNSUPPORTED", "OS_UNAVAILABLE", "PARTIAL",
                        "DPKG_UNAVAILABLE", "FAILED", "DPKG_QUERY_FAILED", "FAILED", "DPKG_QUERY_INCOMPLETE", "PARTIAL")),
        SERVICES(Map.of("mysqlUnitState", UNIT_STATE, "mariadbUnitState", UNIT_STATE),
                Set.of("mysqlUnitState", "mariadbUnitState"),
                Map.of("SYSTEMCTL_UNAVAILABLE", "UNSUPPORTED", "SYSTEMD_QUERY_FAILED", "FAILED",
                        "SYSTEMD_QUERY_INCOMPLETE", "PARTIAL", "TIMEOUT_TOOL_UNAVAILABLE", "FAILED")),
        SERVICES_V2(Map.of("mysqlServerRunning", BOOLEAN), Set.of("mysqlServerRunning"),
                Map.of("DISTRIBUTION_UNSUPPORTED", "UNSUPPORTED", "SYSTEMCTL_UNAVAILABLE", "UNSUPPORTED",
                        "OS_UNAVAILABLE", "PARTIAL", "MYSQL_PACKAGE_UNCONFIRMED", "PARTIAL",
                        "MYSQL_SERVICE_UNCONFIRMED", "PARTIAL", "SYSTEMD_QUERY_FAILED", "FAILED",
                        "TIMEOUT_TOOL_UNAVAILABLE", "FAILED")),
        CONTAINERS(Map.of("mysqlPresent", BOOLEAN, "mysqlCreated", BOOLEAN, "mysqlRunning", BOOLEAN,
                "mariadbPresent", BOOLEAN, "mariadbCreated", BOOLEAN, "mariadbRunning", BOOLEAN),
                Set.of("mysqlPresent", "mysqlCreated", "mysqlRunning", "mariadbPresent", "mariadbCreated", "mariadbRunning"),
                Map.of("DOCKER_UNAVAILABLE", "UNSUPPORTED", "DOCKER_QUERY_FAILED", "FAILED",
                         "DOCKER_QUERY_INCOMPLETE", "PARTIAL", "TIMEOUT_TOOL_UNAVAILABLE", "FAILED")),
        CAPACITY(Map.of("cpuCores", POSITIVE_INTEGER, "ramBytes", POSITIVE_INTEGER, "diskBytes", POSITIVE_INTEGER),
                Set.of(), Map.of("CAPACITY_UNAVAILABLE", "UNSUPPORTED"));

        private final Map<String, Pattern> fields;
        private final Set<String> required;
        private final Map<String, String> nonCompleteReasons;

        Section(Map<String, Pattern> fields, Set<String> required, Map<String, String> nonCompleteReasons) {
            this.fields = fields;
            this.required = required;
            this.nonCompleteReasons = nonCompleteReasons;
        }

        String code() {
            return this == SERVICES_V2 ? "SERVICES" : name();
        }
    }

    public record ProbeSection(String state, String reason, Map<String, String> facts) {
        public ProbeSection {
            facts = Map.copyOf(facts);
        }
    }

    private HostFactsProbe() {
    }

    /** Reject malformed or truncated frames as a whole, independent of section coverage. */
    public static Map<String, ProbeSection> parse(String output) {
        return parse(VERSION, output);
    }

    public static boolean hasCurrentServiceSchema(String version) {
        return VERSION_V2.equals(version) || VERSION_V3.equals(version);
    }

    /** The persisted run version selects the parser, never the version reported by the Agent. */
    public static Map<String, ProbeSection> parse(String version, String output) {
        if (scriptForVersion(version) == null) throw new IllegalArgumentException("Unsupported classification facts version");
        if (output == null || output.length() > MAX_OUTPUT_LENGTH) {
            throw invalid(version, "missing or oversized output");
        }
        // The Agent joins stdout lines without the final LF. Also accept the direct shell output.
        String frame = output.endsWith("\n") ? output.substring(0, output.length() - 1) : output;
        String[] lines = frame.split("\n", -1);
        boolean currentServices = hasCurrentServiceSchema(version);
        Section[] sections = VERSION_V3.equals(version)
                ? new Section[]{Section.OS, Section.PACKAGES, Section.SERVICES_V2, Section.CONTAINERS, Section.CAPACITY}
                : new Section[]{Section.OS, Section.PACKAGES, currentServices ? Section.SERVICES_V2 : Section.SERVICES, Section.CONTAINERS};
        if (lines.length != sections.length + 2 || !("EASYSHELL_HOST_FACTS|" + version).equals(lines[0])
                || !("EASYSHELL_HOST_FACTS_END|" + version).equals(lines[lines.length - 1])) {
            throw invalid(version, "invalid framing or version");
        }
        Map<String, ProbeSection> result = new LinkedHashMap<>();
        for (int index = 0; index < sections.length; index++) {
            Section section = sections[index];
            result.put(section.code(), parseSection(version, section, lines[index + 1]));
        }
        String distribution = result.get("OS").facts().get("distributionId");
        if ("COMPLETE".equals(result.get("PACKAGES").state())
                && !"ubuntu".equals(distribution) && !"debian".equals(distribution)) {
            throw invalid(version, "dpkg facts require a supported distribution");
        }
        if (currentServices && "COMPLETE".equals(result.get("SERVICES").state())
                && !"true".equals(result.get("PACKAGES").facts().get("mysqlServerInstalled"))) {
            throw invalid(version, "MySQL service facts require a recognized server package");
        }
        return Map.copyOf(result);
    }

    private static ProbeSection parseSection(String version, Section section, String line) {
        String[] parts = line.split("\\|", -1);
        if (parts.length < 3 || !section.code().equals(parts[0])) {
            throw invalid(version, "invalid section order or shape");
        }
        String state = parts[1];
        String reason = parts[2];
        Map<String, String> facts = new LinkedHashMap<>();
        for (int index = 3; index < parts.length; index++) {
            String part = parts[index];
            int equals = part.indexOf('=');
            if (equals < 1) {
                throw invalid(version, "invalid fact shape");
            }
            String name = part.substring(0, equals);
            String value = part.substring(equals + 1);
            Pattern format = section.fields.get(name);
            if (format == null || value.length() > 64 || !format.matcher(value).matches()
                    || facts.putIfAbsent(name, value) != null) {
                throw invalid(version, "invalid or duplicate fact");
            }
        }
        if ("COMPLETE".equals(state)) {
            if (!"OK".equals(reason) || !facts.keySet().containsAll(section.required)
                    || section == Section.CAPACITY && !validCapacity(facts)) {
                throw invalid(version, "incomplete facts in complete section");
            }
        } else if (!state.equals(section.nonCompleteReasons.get(reason)) || !validPartialFacts(section, state, facts)) {
            throw invalid(version, "invalid section state, reason or facts");
        }
        if (section == Section.CONTAINERS) {
            requireContainerPresence(version, facts, "mysql");
            requireContainerPresence(version, facts, "mariadb");
        }
        return new ProbeSection(state, reason, facts);
    }

    private static boolean validPartialFacts(Section section, String state, Map<String, String> facts) {
        if (!"PARTIAL".equals(state)) {
            return facts.isEmpty();
        }
        return switch (section) {
            case OS -> !facts.keySet().containsAll(section.required);
            case SERVICES -> facts.size() == 1;
            case PACKAGES, SERVICES_V2, CONTAINERS, CAPACITY -> facts.isEmpty();
        };
    }

    private static boolean validCapacity(Map<String, String> facts) {
        if (facts.isEmpty()) return false;
        try {
            for (var fact : facts.entrySet()) {
                long value = Long.parseLong(fact.getValue());
                if ("cpuCores".equals(fact.getKey()) && value > 1_048_576) return false;
            }
            return true;
        } catch (NumberFormatException invalid) {
            return false;
        }
    }

    private static void requireContainerPresence(String version, Map<String, String> facts, String product) {
        if (("true".equals(facts.get(product + "Running")) || "true".equals(facts.get(product + "Created")))
                && !"true".equals(facts.get(product + "Present"))) {
            throw invalid(version, "inconsistent container state");
        }
    }

    private static IllegalArgumentException invalid(String version, String reason) {
        // Never put raw Job output into an exception or the logs.
        return new IllegalArgumentException("Invalid classification facts v" + version + ": " + reason);
    }

    static String scriptForVersion(String version) {
        if (VERSION.equals(version)) return SCRIPT;
        if (VERSION_V2.equals(version)) return SCRIPT_V2;
        if (VERSION_V3.equals(version)) return SCRIPT_V3;
        return null;
    }

    private static String loadScript(String version) {
        return loadResource("/facts/classification-facts-v" + version + ".sh");
    }

    private static String loadResource(String resource) {
        try (var input = HostFactsProbe.class.getResourceAsStream(resource)) {
            if (input == null) {
                throw new IllegalStateException("Missing built-in classification probe: " + resource);
            }
            return new String(input.readAllBytes(), StandardCharsets.UTF_8).replace("\r\n", "\n");
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot load built-in classification probe: " + resource, failure);
        }
    }
}
