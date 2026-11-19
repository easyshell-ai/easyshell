package com.easyshell.server.model.vo;

import java.time.LocalDateTime;

/** List projection without the potentially large script body. */
public record ScriptSummaryVO(Long id, String name, String description, String scriptType,
                              Boolean isPublic, Boolean isTemplate, Integer version,
                              LocalDateTime updatedAt) {
}
