package com.easyshell.server.ai.controller;

import com.easyshell.server.ai.service.ChatNotificationService;
import com.easyshell.server.common.result.R;
import com.easyshell.server.security.LiteUserAccess;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/ai/chat/notifications")
public class AiChatNotificationController {
    private final ChatNotificationService notifications;
    private final LiteUserAccess users;

    public AiChatNotificationController(ChatNotificationService notifications, LiteUserAccess users) {
        this.notifications = notifications;
        this.users = users;
    }

    public record ReadRequest(List<String> ids) { }
    public record NotificationList(List<ChatNotificationService.NotificationView> items, int unread, String nextCursor) { }

    @GetMapping
    @PreAuthorize("hasRole('USER')")
    public R<NotificationList> list(@RequestParam(value = "limit", defaultValue = "50") int limit,
            @RequestParam(value = "excludeSessionId", required = false) String excludeSessionId,
            @RequestParam(value = "summaryOnly", defaultValue = "false") boolean summaryOnly,
            @RequestParam(value = "unreadOnly", defaultValue = "false") boolean unreadOnly,
            @RequestParam(value = "cursor", required = false) String cursor,
            Authentication authentication) {
        Long userId = users.requireActive(authentication).getId();
        int unread = notifications.unread(userId, excludeSessionId);
        if (summaryOnly) return R.ok(new NotificationList(List.of(), unread, null));
        var page = notifications.page(userId, excludeSessionId, limit, unreadOnly, cursor);
        return R.ok(new NotificationList(page.items(), unread, page.nextCursor()));
    }

    @PostMapping("/read")
    @PreAuthorize("hasRole('USER')")
    public R<Map<String, Integer>> read(@RequestBody(required = false) ReadRequest body,
            @RequestParam(value = "excludeSessionId", required = false) String excludeSessionId,
            Authentication authentication) {
        Long userId = users.requireActive(authentication).getId();
        int changed = body == null ? 0 : notifications.markRead(userId, body.ids());
        return R.ok(Map.of("changed", changed, "unread", notifications.unread(userId, excludeSessionId)));
    }

    @PostMapping("/read-all")
    @PreAuthorize("hasRole('USER')")
    public R<Map<String, Integer>> readAll(
            @RequestParam(value = "excludeSessionId", required = false) String excludeSessionId,
            Authentication authentication) {
        Long userId = users.requireActive(authentication).getId();
        int changed = notifications.markAllRead(userId, excludeSessionId);
        return R.ok(Map.of("changed", changed, "unread", notifications.unread(userId, excludeSessionId)));
    }

    @PostMapping("/read-session/{sessionId}")
    @PreAuthorize("hasRole('USER')")
    public R<Map<String, Integer>> readSession(@PathVariable String sessionId, Authentication authentication) {
        Long userId = users.requireActive(authentication).getId();
        return R.ok(Map.of("changed", notifications.markSessionRead(userId, sessionId),
                "unread", notifications.unread(userId, null)));
    }
}
