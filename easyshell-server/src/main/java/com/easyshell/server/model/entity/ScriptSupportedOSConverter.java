package com.easyshell.server.model.entity;

import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;

import java.util.List;

/** The validated OS IDs cannot contain commas. Keep storage portable across MySQL and H2. */
@Converter
public class ScriptSupportedOSConverter implements AttributeConverter<List<String>, String> {
    @Override
    public String convertToDatabaseColumn(List<String> values) {
        return values == null ? "" : String.join(",", values);
    }

    @Override
    public List<String> convertToEntityAttribute(String value) {
        return value == null || value.isEmpty() ? List.of() : List.of(value.split(","));
    }
}
