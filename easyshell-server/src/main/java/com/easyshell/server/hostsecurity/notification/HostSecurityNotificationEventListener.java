package com.easyshell.server.hostsecurity.notification;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Notification work starts only after the business transaction commits. A delivery failure,
 * missing channel or policy problem can therefore never roll back a finding or scan. Events
 * published without an active transaction (tests and direct service calls) still execute.
 */
@Slf4j
@Component
public class HostSecurityNotificationEventListener {
    private final HostSecurityNotificationService notifications;

    public HostSecurityNotificationEventListener(HostSecurityNotificationService notifications) {
        this.notifications = notifications;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onSecurityEvent(HostSecurityNotificationEvent event) {
        try {
            notifications.deliver(event);
        } catch (RuntimeException failure) {
            log.warn("Security notification event failed event={} class={}",
                    event == null ? null : event.eventId(), failure.getClass().getSimpleName());
        }
    }
}
