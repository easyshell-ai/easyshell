package com.easyshell.server.model.vo;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ClusterCustomFieldVO {

    private Long id;
    private String label;
    /** text, single_select or multi_select. */
    private String type;
    private List<String> options;
    private boolean required;
    private int sortOrder;
}
