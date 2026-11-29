package com.easyshell.server.controller;

import com.easyshell.server.common.result.R;
import com.easyshell.server.model.dto.PasswordResetRequest;
import com.easyshell.server.model.dto.UserCreateRequest;
import com.easyshell.server.model.dto.UserUpdateRequest;
import com.easyshell.server.model.vo.UserDirectoryVO;
import com.easyshell.server.model.vo.UserVO;
import com.easyshell.server.security.AccountAdminGuard;
import com.easyshell.server.service.UserService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1/user")
@RequiredArgsConstructor
public class UserController {

    private final UserService userService;
    private final AccountAdminGuard accountAdminGuard;

    /**
     * Active-account directory for ordinary features. Any authenticated account may read it;
     * it exposes only id, username and the active status, never email or role.
     */
    @GetMapping("/directory")
    public R<List<UserDirectoryVO>> directory() {
        return R.ok(userService.findDirectory());
    }

    @GetMapping("/list")
    public R<List<UserVO>> list(HttpServletRequest httpRequest) {
        accountAdminGuard.require(httpRequest);
        return R.ok(userService.findAll());
    }

    @GetMapping("/{id}")
    public R<UserVO> detail(@PathVariable Long id, HttpServletRequest httpRequest) {
        accountAdminGuard.require(httpRequest);
        return R.ok(userService.findById(id));
    }

    @PostMapping
    public R<UserVO> create(@Valid @RequestBody UserCreateRequest request, Authentication auth,
                             HttpServletRequest httpRequest) {
        accountAdminGuard.require(httpRequest);
        UserVO user = userService.create(request);
        return R.ok(user);
    }

    @PutMapping("/{id}")
    public R<UserVO> update(@PathVariable Long id, @Valid @RequestBody UserUpdateRequest request,
                            Authentication auth, HttpServletRequest httpRequest) {
        accountAdminGuard.require(httpRequest);
        UserVO user = userService.update(id, request);
        return R.ok(user);
    }

    @DeleteMapping("/{id}")
    public R<Void> delete(@PathVariable Long id, Authentication auth, HttpServletRequest httpRequest) {
        accountAdminGuard.require(httpRequest);
        userService.delete(id);
        return R.ok();
    }

    @PutMapping("/{id}/password")
    public R<Void> resetPassword(@PathVariable Long id, @Valid @RequestBody PasswordResetRequest request,
                                 Authentication auth, HttpServletRequest httpRequest) {
        accountAdminGuard.require(httpRequest);
        userService.resetPassword(id, request);
        return R.ok();
    }
}
