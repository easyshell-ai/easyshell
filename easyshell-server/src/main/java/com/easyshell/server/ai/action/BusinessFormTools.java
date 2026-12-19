package com.easyshell.server.ai.action;

import com.easyshell.server.ai.capability.CapabilityRegistry;
import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.context.PlanToolPolicy.Origin;
import com.easyshell.server.ai.orchestrator.ChatResourceSelection;
import com.easyshell.server.ai.orchestrator.OrchestratorRequest;
import com.easyshell.server.ai.service.HumanTurnProof;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.common.exception.BusinessException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;

/** A live primary may suggest editable fields. Only the domain form can submit them. */
@Component
@RequiredArgsConstructor
public class BusinessFormTools {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final HumanTurnProof proofs;
    private final BusinessDrafts drafts;
    private final List<Source> sources;

    public enum Step {
        OPS_PLAN("prepareOpsPlan"), SECURITY_SCAN("prepareSecurityInvestigation"), MANUAL_PLAN("openManualOpsPlan");

        public final String toolName;
        Step(String toolName) { this.toolName = toolName; }
    }

    public static boolean isForm(String name) {
        return Step.OPS_PLAN.toolName.equals(name) || Step.SECURITY_SCAN.toolName.equals(name)
                || Step.MANUAL_PLAN.toolName.equals(name);
    }

    public interface Source {
        List<Form> forms();
    }

    public record Form(Step step, ToolDefinition definition, Set<String> fields) {
        private static final Map<String, String> HINTS = Map.of(
                "name", "Short display name",
                "objective", "Only the user's goal and constraints. No commands, invented thresholds or extra notifications.",
                "scope", "Describe what to investigate, without commands",
                "host", "Exact host name, IP or ID only if explicitly named by the user",
                "targetSelector", "Omit for the current host selection. ONLINE only for an explicit online-only host metric request; "
                        + "this excludes offline hosts and over 50 matches require manual selection. "
                        + "NETWORK for port availability, HTTP or ping, including on online hosts. "
                        + "The user authorizes exact endpoints. Omit host with either selector.",
                "model", "Exact model only if explicitly requested by the user");

        public static Form of(Step step, String description, String... fields) {
            var schema = JSON.createObjectNode().put("type", "object").put("additionalProperties", false);
            var properties = schema.putObject("properties");
            for (String field : fields) {
                var property = properties.putObject(field).put("type", "string").put("description", Objects.requireNonNull(HINTS.get(field)));
                if (field.equals("targetSelector")) property.putArray("enum").add("ONLINE").add("NETWORK");
            }
            var definition = ToolDefinition.builder().name(step.toolName).description(description)
                    .inputSchema(schema.toString()).build();
            return new Form(step, definition, Set.of(fields));
        }
    }

    public void register(CapabilityRegistry registry, OrchestratorRequest request) {
        if (registry.interactive() && request.getExecutionMode() == ChatExecutionMode.PLAN
                && request.getSelectedMcpId() == null && !ChatResourceSelection.parse(request.getUserMessage()).selected()) {
            sources.forEach(source -> source.forms().forEach(registry::describeForm));
            return;
        }
        if (!eligible(request)) return;
        HumanTurnProof.Proof original;
        try {
            original = proofs.offerDraft(request);
        } catch (BusinessException denied) {
            return;
        }
        if (original == null || !matchesPrimary(request, original)
                || !original.sessionId().equals(request.getSessionId())
                || !Objects.equals(original.actor(), request.getUserId())) return;
        for (var source : sources) {
            for (var form : source.forms()) {
                registry.register(Origin.BUSINESS_FORM, new Preparation(request, request.getToolContext(), original, form, 0));
            }
        }
    }

    private static boolean matchesPrimary(OrchestratorRequest request, HumanTurnProof.Proof original) {
        if (request.getResume() != null) return true;
        return original.runId().equals(request.getRun().runId()) && (!request.getRun().humanSteers().isEmpty()
                || original.question().equals(request.getUserMessage()));
    }

    private static boolean eligible(OrchestratorRequest request) {
        var run = request.getRun();
        var context = request.getToolContext();
        return request.isSiteInteractive() && request.isEnableTools() && !request.readOnlyTurn()
                && request.getExecutionMode() == ChatExecutionMode.BUILD && context != null
                && context.executionMode() == ChatExecutionMode.BUILD && request.getIncidentRef() == null
                && run != null && !run.isDelegated() && !run.isCancelled() && !run.isFailed()
                && !run.isWaitingInput() && !run.isStoppedByUser() && !run.quiescence().isDone()
                && request.getSelectedMcpId() == null && !ChatResourceSelection.parse(request.getUserMessage()).selected();
    }

    /** The catalog holds a non-executable offer. Only dispatch assigns a single-use batch slot. */
    @RequiredArgsConstructor(access = lombok.AccessLevel.PRIVATE)
    public final class Preparation implements ToolCallback {
        private final OrchestratorRequest request;
        private final AiToolContext context;
        private final HumanTurnProof.Proof original;
        private final Form form;
        private final int stepOrdinal;
        private boolean attempted;
        private boolean prepared;

        public Preparation atStep(int ordinal) {
            if (stepOrdinal != 0 || ordinal < 1) throw new IllegalArgumentException("Invalid form step");
            return new Preparation(request, context, original, form, ordinal);
        }

        @Override public ToolDefinition getToolDefinition() { return form.definition(); }
        public Step step() { return form.step(); }
        public synchronized boolean prepared() { return prepared; }
        public synchronized boolean uncertain() { return attempted && !prepared; }

        public boolean current() {
            if (!eligible(request) || !context.equals(request.getToolContext())
                    || !matchesPrimary(request, original)) return false;
            try {
                return original.equals(proofs.offerDraft(request));
            } catch (BusinessException denied) {
                return false;
            }
        }

        @Override
        public synchronized String call(String input) {
            if (request.getRun().isCancelled()) throw new CancellationException();
            if (stepOrdinal == 0 || !current()) return "{\"status\":\"RESTRICTED\"}";
            if (!attempted) {
                var suggestions = suggestions(input);
                if (suggestions == null) return "{\"status\":\"INVALID_ARGUMENTS\"}";
                attempted = true;
                drafts.prepare(request, form.step().name(), stepOrdinal, suggestions);
                if (request.getRun().isCancelled()) throw new CancellationException();
                prepared = true;
            }
            return prepared ? "{\"status\":\"PREPARED\",\"submitted\":false}" : "{\"status\":\"UNAVAILABLE\"}";
        }

        private Map<String, String> suggestions(String input) {
            if (input == null || input.length() > 16_384) return null;
            try {
                var args = JSON.readTree(input);
                if (args == null || !args.isObject()) return null;
                var values = new LinkedHashMap<String, String>();
                for (var field : args.properties()) {
                    if (!form.fields().contains(field.getKey()) || !field.getValue().isTextual()) return null;
                    values.put(field.getKey(), field.getValue().textValue());
                }
                return DraftInputs.validSuggestions(form.step().name(), values) ? Map.copyOf(values) : null;
            } catch (JsonProcessingException malformed) {
                return null;
            }
        }
    }
}
