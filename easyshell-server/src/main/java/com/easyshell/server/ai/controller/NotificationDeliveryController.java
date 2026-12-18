package com.easyshell.server.ai.controller;

import com.easyshell.server.ai.channel.NotificationDeliveries;
import com.easyshell.server.ai.channel.NotificationDeliveries.Receipt;
import com.easyshell.server.ai.channel.NotificationDeliveries.Request;
import com.easyshell.server.common.result.R;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.CurrentUser;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/ai/notifications/deliveries")
@PreAuthorize("hasRole('USER')")
@RequiredArgsConstructor
public class NotificationDeliveryController {
    private final NotificationDeliveries deliveries;

    @PostMapping
    public R<Receipt> submit(@CurrentUser ActiveUser actor,
                             @RequestHeader(value = "Idempotency-Key", required = false) String key,
                             @RequestBody Request request) {
        return R.ok(deliveries.submit(actor.id(), key, request));
    }

    @GetMapping
    public R<Receipt> lookup(@CurrentUser ActiveUser actor,
                             @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        return R.ok(deliveries.lookup(actor.id(), key));
    }
}
