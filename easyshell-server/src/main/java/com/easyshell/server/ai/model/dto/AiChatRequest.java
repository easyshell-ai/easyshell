package com.easyshell.server.ai.model.dto;

import com.easyshell.server.ai.knowledge.external.ExternalQuery;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import lombok.Data;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

@Data
public class AiChatRequest {
    /** Capability mode is independent of agentKey and plan confirmation. */
    private com.easyshell.server.ai.context.ChatExecutionMode executionMode = com.easyshell.server.ai.context.ChatExecutionMode.BUILD;
    private String sessionId;
    /** Optional queue/steer admission identity, never a run submission key. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String deliveryKey;
    /** The run seen when composing a steer. Omit it from legacy receipt and submission digests. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String expectedRunId;
    /** Obtained only from the authenticated HTTP request, never from JSON. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private Long deliveryGeneration;
    /** One explicit decision, bound to the question version displayed to the user. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonSetter(nulls = Nulls.FAIL)
    private CancelQuestion cancelQuestion;
    /** Optional references select data, never an execution scope. Omit nulls from legacy submission digests. */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private String incidentRef;
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private String viewerZone;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonProperty("connectorId")
    private String connectorId;
    @com.fasterxml.jackson.annotation.JsonIgnore
    @lombok.Getter(lombok.AccessLevel.NONE)
    @lombok.Setter(lombok.AccessLevel.NONE)
    private transient boolean connectorIdSeen;
    /** Ordered, human-selected public IDs. Omission preserves pre-consent submission digests. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonProperty("connectorQueryIds")
    private List<String> connectorQueryIds;
    /** Only a fresh, directly submitted chat may initialize a policy. */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private com.easyshell.server.ai.service.AiAutoApproveService.PolicyRequest autoApprove;
    /** Real cluster id for a new workspace session; null means global. */
    private Long workspaceClusterId;
    private String resourceAgentId;
    private String agentKey;
    /** Opaque ids returned by the authenticated attachment upload endpoint. */
    private List<String> attachmentIds;
    private String message;
    private String provider;
    private String model;
    /** Optional reasoning/thinking effort override: low, medium, high (null/blank = provider default). */
    private String reasoningEffort;
    private Boolean enableTools;
    private List<String> targetAgentIds;
    private Boolean skipPlanning;
    private Boolean planConfirmed;
    /** Set by authenticated interactive Chat entry points; never part of the request body. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private boolean interactiveChat;

    /** Authenticated run submission using the relay contract, without site-only interactions. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private boolean relayChat;

    /** Queue dispatch restores human site access without opting into direct-entry callbacks. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private boolean queuedChat;

    @com.fasterxml.jackson.annotation.JsonIgnore
    public boolean isSiteSubmission() { return interactiveChat || queuedChat; }

    private static final Pattern UUID_TEXT = Pattern.compile(
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    /** Validate the pair independent of JSON field order. Direct run routes reject delivery keys. */
    @JsonCreator
    private static AiChatRequest fromDelivery(@JsonProperty("deliveryKey") JsonNode key,
                                               @JsonProperty("expectedRunId") JsonNode expected) {
        var request = new AiChatRequest();
        if (key != null) {
            if (!key.isTextual() || !UUID_TEXT.matcher(key.textValue()).matches()) {
                throw new IllegalArgumentException("deliveryKey must be a UUID string");
            }
            request.deliveryKey = key.textValue().toLowerCase(Locale.ROOT);
        }
        if (expected != null) {
            if (key == null || !expected.isTextual() || expected.textValue().isBlank() || expected.textValue().length() > 64) {
                throw new IllegalArgumentException("expectedRunId requires a run id and deliveryKey");
            }
            request.expectedRunId = expected.textValue();
        }
        return request;
    }

    /** Stripping admission credentials on queue take or dispatch removes the run expectation too. */
    public void setDeliveryKey(String deliveryKey) {
        this.deliveryKey = deliveryKey;
        if (deliveryKey == null) expectedRunId = null;
    }

    // Reject ambiguous repeated JSON fields while allowing internal callers to clear a draft.
    @com.fasterxml.jackson.annotation.JsonIgnore
    public void setConnectorId(String value) { connectorId = value; }

    @com.fasterxml.jackson.annotation.JsonIgnore
    public void setConnectorQueryIds(List<String> ids) { connectorQueryIds = ids; }

    @JsonSetter("connectorId")
    private void readConnectorId(String value) {
        if (connectorIdSeen) throw new IllegalArgumentException("Duplicate connector selection");
        connectorIdSeen = true;
        connectorId = value;
    }

    @JsonSetter(value = "connectorQueryIds", nulls = Nulls.FAIL)
    @JsonDeserialize(using = ConnectorQueryReader.class)
    private void readConnectorQueryIds(List<String> ids) {
        if (connectorQueryIds != null) throw new IllegalArgumentException("Duplicate connector query selection");
        connectorQueryIds = ids;
    }

    /** Numeric status codes must be selected as strings, never coerced from JSON numbers. */
    public static final class ConnectorQueryReader extends JsonDeserializer<List<String>> {
        @Override
        public List<String> deserialize(JsonParser parser, DeserializationContext context) throws IOException {
            if (parser.hasToken(JsonToken.START_ARRAY)) {
                var ids = new ArrayList<String>();
                while (parser.nextToken() == JsonToken.VALUE_STRING && ids.size() < ExternalQuery.MAX_IDS) {
                    ids.add(parser.getText());
                }
                if (parser.hasToken(JsonToken.END_ARRAY) && ExternalQuery.serialize(ids) != null) return List.copyOf(ids);
            }
            return context.reportInputMismatch(AiChatRequest.class, "Invalid connector query selection");
        }
    }

    @JsonDeserialize(using = CancelQuestionReader.class)
    public record CancelQuestion(String id, long version) {}

    /** Do not coerce a boolean, numeric id, string version or fractional version into consent. */
    public static final class CancelQuestionReader extends JsonDeserializer<CancelQuestion> {
        @Override
        public CancelQuestion deserialize(JsonParser parser, DeserializationContext context) throws IOException {
            String id = null;
            Long version = null;
            if (parser.hasToken(JsonToken.START_OBJECT)) {
                while (parser.nextToken() == JsonToken.FIELD_NAME) {
                    String field = parser.currentName();
                    JsonToken token = parser.nextToken();
                    if ("id".equals(field) && id == null && token == JsonToken.VALUE_STRING) {
                        id = parser.getText();
                    } else if ("version".equals(field) && version == null && token == JsonToken.VALUE_NUMBER_INT) {
                        version = parser.getLongValue();
                    } else {
                        return context.reportInputMismatch(CancelQuestion.class, "Invalid question decision");
                    }
                }
                if (parser.hasToken(JsonToken.END_OBJECT) && id != null && !id.isBlank() && id.length() <= 64
                        && version != null && version > 0) return new CancelQuestion(id, version);
            }
            return context.reportInputMismatch(CancelQuestion.class, "Question id and version required");
        }
    }
}
