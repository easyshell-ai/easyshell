package com.easyshell.server.model.vo;

import com.easyshell.server.model.entity.Agent;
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
    private Long createdBy;
    private LocalDateTime createdAt;
    private List<Agent> agents;
    private List<ClusterCustomFieldVO> customFields;
    /** Agent id -> field id (as a string) -> stored value. */
    private Map<String, Map<String, Object>> memberFieldValues;
}
