package com.easyshell.server.model.vo;

import com.easyshell.server.model.dto.InventoryAppearance;
import com.easyshell.server.service.classification.RuleModels.Summary;
import com.fasterxml.jackson.annotation.JsonInclude;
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
    private InventoryAppearance appearance;
    private int agentCount;
    /** Visible members that are currently online; null when unknown. */
    private Integer onlineAgentCount;
    /** Averages over visible members with a reported value; null when no member has one. */
    private Double avgCpuUsage;
    private Double avgMemUsage;
    private Double avgDiskUsage;
    private Long createdBy;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
    private List<ClusterCustomFieldVO> customFields;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Summary ruleSummary;
}
