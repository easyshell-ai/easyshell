package com.easyshell.server.model.vo;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class UserVO {

    /**
     * The only role the lite edition exposes. All valid accounts have equal business
     * capabilities; this value is compatibility output, not an authorization input.
     */
    public static final String LITE_ROLE = "user";

    private Long id;
    private String username;
    private String email;
    /** Legacy compatibility output; always {@link #LITE_ROLE} in the lite edition. */
    private String role;
    private Integer status;
    private LocalDateTime lastLoginAt;
    private LocalDateTime createdAt;
}
