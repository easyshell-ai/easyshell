package com.easyshell.server.model.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class JobResultRequest {

    private String jobId;
    private String agentId;
    private Integer status;
    private Integer exitCode;
    private String output;
    private String resultPayload;

    /** Source-compatible constructor for callers written before H-2. */
    public JobResultRequest(String jobId, String agentId, Integer status, Integer exitCode, String output) {
        this(jobId, agentId, status, exitCode, output, null);
    }
}
