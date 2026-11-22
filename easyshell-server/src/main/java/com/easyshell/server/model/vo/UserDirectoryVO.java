package com.easyshell.server.model.vo;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Minimal active-account directory for ordinary features such as scheduled-task account
 * selection. It deliberately omits email, role, login timestamps and other administration
 * fields.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class UserDirectoryVO {

    private Long id;
    private String username;
    private Integer status;
}
