package com.easyshell.server.controller;

import com.easyshell.server.common.result.R;
import com.easyshell.server.service.SetupService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/setup")
@RequiredArgsConstructor
public class SetupController {
    private final SetupService setup;

    public record Status(boolean initialized) { }

    // Deliberately no generated toString(): this object contains credentials.
    public static class CompleteRequest {
        @NotBlank @Size(max = 4096) public String setupToken;
        @NotBlank @Size(min = 3, max = 64) public String username;
        @NotBlank @Size(min = 6, max = 128) public String password;
        @Size(max = 128) public String email;
        /** Optional: blank keeps the environment fallback and lets the UI show a persistent warning. */
        @Size(max = 512) public String externalUrl;
    }

    @GetMapping("/status")
    public R<Status> status() {
        return R.ok(new Status(setup.isInitialized()));
    }

    @PostMapping("/complete")
    public R<Void> complete(@Valid @RequestBody CompleteRequest request, HttpServletRequest http) {
        setup.complete(request.setupToken, request.username, request.password, request.email, request.externalUrl, http.getRemoteAddr());
        return R.ok();
    }
}
