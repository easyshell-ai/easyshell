package com.easyshell.server.ai.ops;

import com.fasterxml.jackson.databind.JsonNode;
import com.easyshell.server.monitor.service.MonitorReadOnlyProbeScripts;
import com.easyshell.server.monitor.service.MonitorCustomReadOnlyScript;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import static com.easyshell.server.ai.ops.AiOpsModels.RuleInput;

final class AiOpsCollectors {
    static final String CUSTOM_SHELL = "CUSTOM_SHELL";

    private AiOpsCollectors() {}

    static boolean custom(RuleInput rule) {
        return CUSTOM_SHELL.equals(rule.collector());
    }

    static String unit(RuleInput rule) {
        return custom(rule) ? Objects.toString(rule.metricUnit(), "") : MonitorReadOnlyProbeScripts.unit(rule.collector());
    }

    static String script(RuleInput rule) {
        if (!custom(rule)) return MonitorReadOnlyProbeScripts.script(rule.collector());
        try {
            return MonitorCustomReadOnlyScript.compile(rule.scriptContent());
        } catch (IllegalArgumentException outsideReadOnlySubset) {
            return rule.scriptContent();
        }
    }

    static List<MonitorReadOnlyProbeScripts.Definition> available() {
        var definitions = new ArrayList<>(MonitorReadOnlyProbeScripts.available());
        definitions.add(new MonitorReadOnlyProbeScripts.Definition(CUSTOM_SHELL, ""));
        return List.copyOf(definitions);
    }

    static boolean sameCollector(RuleInput a, RuleInput b) {
        return a.collector().equals(b.collector()) && Objects.equals(a.scriptContent(), b.scriptContent())
                && Objects.equals(a.metricUnit(), b.metricUnit());
    }

    static boolean validReading(RuleInput rule, JsonNode metrics) {
        return validReading(AiOpsRuleReconciler.METRIC, unit(rule), metrics);
    }

    static boolean validReading(String key, String unit, JsonNode metrics) {
        if (metrics == null || unit == null) return false;
        JsonNode metric = metrics.path(key);
        JsonNode value = metric.path("value");
        return value.isNumber() && Double.isFinite(value.asDouble()) && unit.equals(metric.path("unit").asText());
    }
}
