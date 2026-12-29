package com.easyshell.server.model.entity;

import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;

/** Normalize legacy login outcomes without rewriting historical audit evidence. */
@Converter
public class AuditResult implements AttributeConverter<String, String> {
    public static final String SUCCESS = "success";
    public static final String FAILED = "failed";
    public static final String SQL = "CASE LOWER(r.result) WHEN 'failure' THEN 'failed' ELSE LOWER(r.result) END";

    public static String canonical(String value) {
        if ("failure".equalsIgnoreCase(value) || FAILED.equalsIgnoreCase(value)) return FAILED;
        if (SUCCESS.equalsIgnoreCase(value)) return SUCCESS;
        return value;
    }

    @Override public String convertToDatabaseColumn(String value) { return canonical(value); }
    @Override public String convertToEntityAttribute(String value) { return canonical(value); }
}
