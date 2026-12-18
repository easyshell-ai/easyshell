package com.easyshell.server.service;

import com.easyshell.server.model.dto.DispatchProvenance;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.json.JsonMapper;

/** Strict, single encoding boundary for persisted confirmation/task provenance. */
@org.springframework.stereotype.Component
public final class DispatchProvenanceCodec {
    private final ObjectMapper json = JsonMapper.builder(JsonFactory.builder()
                    .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                    DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES, DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS).build();

    public String encode(DispatchProvenance value) {
        try {
            var tree = (com.fasterxml.jackson.databind.node.ObjectNode) json.valueToTree(value);
            if (value.version() == 1) tree.remove("hostProofs");
            if (value.version() < 3) tree.remove("incident");
            return json.writeValueAsString(tree);
        }
        catch (Exception invalid) { throw invalid(); }
    }

    public DispatchProvenance decode(String value) {
        if (value == null || value.length() > 131072) throw invalid();
        try {
            var tree = json.readTree(value);
            // Version one predates host selections; retain its strict required-field checks.
            if (tree.isObject() && tree.path("version").asInt() == 1 && !tree.has("hostProofs"))
                ((com.fasterxml.jackson.databind.node.ObjectNode) tree).putArray("hostProofs");
            if (tree.isObject() && tree.path("version").asInt() < 3) {
                if (tree.has("incident")) throw invalid();
                ((com.fasterxml.jackson.databind.node.ObjectNode) tree).putNull("incident");
            }
            var decoded = json.treeToValue(tree, DispatchProvenance.class);
            if (decoded.resourceScope() != null && tree.path("resourceScope").path("hosts").size() != decoded.resourceScope().hosts().size())
                throw invalid();
            if (decoded.mode() == DispatchProvenance.Mode.HOST_SELECTION) {
                for (var proof : tree.path("hostProofs"))
                    if (proof.path("hosts").size() != 1) throw invalid();
            }
            return decoded;
        }
        catch (Exception invalid) { throw invalid(); }
    }
    private static IllegalArgumentException invalid() { return new IllegalArgumentException("Invalid dispatch provenance"); }
}
