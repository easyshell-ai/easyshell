package com.easyshell.server.ai.model.dto;

import com.fasterxml.jackson.annotation.JsonAnySetter;

/** Settings requests must not silently discard misspelled/unsupported JSON fields. */
public abstract class StrictSettingsFields {
    @JsonAnySetter
    public void rejectUnknownField(String name, Object ignored) {
        throw new IllegalArgumentException("Unknown settings field: " + name);
    }
}
