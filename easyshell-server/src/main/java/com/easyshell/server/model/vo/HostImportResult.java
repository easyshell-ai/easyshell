package com.easyshell.server.model.vo;

import java.util.List;

/** Row errors contain codes only, never CSV fields or exception messages. */
public record HostImportResult(List<HostCredentialVO> saved, List<RowError> errors) {
    public record RowError(int row, String code) {}
}
