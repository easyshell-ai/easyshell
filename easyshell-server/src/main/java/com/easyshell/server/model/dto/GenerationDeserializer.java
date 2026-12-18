package com.easyshell.server.model.dto;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;

import java.io.IOException;

/** Host generation is an exact identity, never a truncated numeric value. */
public final class GenerationDeserializer extends JsonDeserializer<Long> {
    @Override
    public Long deserialize(JsonParser parser, DeserializationContext context) throws IOException {
        var value = context.readTree(parser);
        return value.isIntegralNumber() && value.canConvertToLong() ? value.longValue() : null;
    }
}
