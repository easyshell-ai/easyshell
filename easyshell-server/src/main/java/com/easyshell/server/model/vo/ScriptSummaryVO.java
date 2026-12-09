package com.easyshell.server.model.vo;

import java.time.LocalDateTime;
import java.util.List;

/** List projection without the potentially large script body. */
public record ScriptSummaryVO(Long id, String name, String description, String scriptType,
                              Boolean isPublic, Boolean isTemplate, Integer version,
                              LocalDateTime updatedAt, List<String> supportedOS) {
    public ScriptSummaryVO(Long id, String name, String description, String scriptType,
                           Boolean isPublic, Boolean isTemplate, Integer version, LocalDateTime updatedAt) {
        this(id, name, description, scriptType, isPublic, isTemplate, version, updatedAt, List.of());
    }
}
