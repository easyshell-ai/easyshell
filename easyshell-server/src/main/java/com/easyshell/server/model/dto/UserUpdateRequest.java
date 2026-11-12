package com.easyshell.server.model.dto;

import jakarta.validation.constraints.Size;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Max;
import lombok.Data;

@Data
public class UserUpdateRequest {

    @Size(max = 128, message = "邮箱长度不超过128个字符")
    private String email;

    /** Compatibility input only; ignored by the lite edition. */
    private String role;

    @Min(0) @Max(1)
    private Integer status;
}
