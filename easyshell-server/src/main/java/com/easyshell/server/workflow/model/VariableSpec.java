package com.easyshell.server.workflow.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Data;

/**
 * Declared input specification in definition.variables, used to validate trigger inputs (§2.7).
 */
@Data
@JsonIgnoreProperties(ignoreUnknown = false)
public class VariableSpec {

    /** string, number, boolean, or JSON. File, host-list, and secret are deferred to M2. */
    private String type;

    /** Optional display label for the trigger form. Fall back to name if absent. */
    private String label;

    private Boolean required;

    /** The definition_json key is default. Match it with JsonProperty so the server does not reject it as unknown. */
    @JsonProperty("default")
    private Object defaultValue;

    /**
     * Optional allowed values for type=string only.
     *
     * <p>Affects trigger input validation and the UI picker. If absent, retain free-text input.</p>
     */
    private java.util.List<String> options;

    private String description;
}
