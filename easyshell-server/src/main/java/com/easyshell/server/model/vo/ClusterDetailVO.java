package com.easyshell.server.model.vo;

import com.easyshell.server.model.dto.InventoryAppearance;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.service.classification.RuleModels.Summary;
import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ClusterDetailVO {

    private Long id;
    private String name;
    private String description;
    private InventoryAppearance appearance;
    private Long createdBy;
    private LocalDateTime createdAt;
    private Long membershipRevision;
    private List<Agent> agents;
    private List<ClusterCustomFieldVO> customFields;
    /** Agent id -> field id (as a string) -> stored value. */
    private Map<String, Map<String, Object>> memberFieldValues;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Summary ruleSummary;
}
