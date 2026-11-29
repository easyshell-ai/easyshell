package com.easyshell.server.model.vo;

import lombok.Builder;
import lombok.Data;

@Data
@Builder
public class FileTransferResultVO {
    /** Final target path; null when the file was skipped. */
    private String targetPath;
    private boolean skipped;
}
