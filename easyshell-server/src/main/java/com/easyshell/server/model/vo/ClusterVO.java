package com.easyshell.server.model.vo;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ClusterVO {

    private Long id;
    private String name;
    private String description;
    private int agentCount;
    /** Visible members that are currently online; null when unknown. */
    private Integer onlineAgentCount;
    /** Averages over visible members with a reported value; null when no member has one. */
    private Double avgCpuUsage;
    private Double avgMemUsage;
    private Double avgDiskUsage;
    private Long createdBy;
    private LocalDateTime createdAt;
    private List<ClusterCustomFieldVO> customFields;
}
