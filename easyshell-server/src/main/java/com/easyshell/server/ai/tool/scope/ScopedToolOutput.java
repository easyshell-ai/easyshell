package com.easyshell.server.ai.tool.scope;

import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.Objects;

/** Serialize only purpose-built views, then use the existing structured/text masking implementation. */
public final class ScopedToolOutput {
    private final ObjectMapper mapper;
    private final SensitiveDataFilter filter;

    public ScopedToolOutput(ObjectMapper mapper, SensitiveDataFilter filter) {
        this.mapper = Objects.requireNonNull(mapper).copy();
        this.filter = Objects.requireNonNull(filter);
    }

    public String encode(Object view) {
        try {
            return filter.filter(mapper.writeValueAsString(view));
        } catch (JsonProcessingException failure) {
            // Do not expose serializer diagnostics or unfiltered view contents.
            throw new IllegalStateException("Unable to encode resource read result");
        }
    }
}
