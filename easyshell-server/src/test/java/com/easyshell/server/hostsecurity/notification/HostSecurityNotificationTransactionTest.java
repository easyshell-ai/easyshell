package com.easyshell.server.hostsecurity.notification;

import com.easyshell.server.support.TemplateH2Database;
import com.easyshell.server.ai.channel.ChannelMessageRouter;
import com.easyshell.server.ai.channel.PushOutcome;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.service.ChatNotificationService;
import com.easyshell.server.hostsecurity.entity.HostSecurityNotification;
import com.easyshell.server.hostsecurity.model.HostSecurityNotificationStatus;
import com.easyshell.server.hostsecurity.model.HostSecuritySeverity;
import com.easyshell.server.hostsecurity.repository.HostSecurityNotificationRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanRepository;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AuditLogService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Real JPA/Flyway boundary: the event is published inside a committed transaction and consumed
 * by the production AFTER_COMMIT listener. The notification service must start its own
 * transaction instead of joining the already-committed caller transaction.
 */
@DataJpaTest(properties = {
        "spring.jpa.hibernate.ddl-auto=none",
        "spring.jpa.show-sql=false",
        "spring.flyway.enabled=true",
        "spring.flyway.locations=classpath:db/migration"
})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({HostSecurityNotificationService.class, HostSecurityNotificationEventListener.class,
        SensitiveDataFilter.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@DisplayName("H-3B notification persistence after a committed business transaction")
class HostSecurityNotificationTransactionTest {

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        String url = TemplateH2Database.newUrl();
        registry.add("spring.datasource.url", () -> url);
        registry.add("spring.datasource.username", () -> "sa");
        registry.add("spring.datasource.password", () -> "");
        registry.add("spring.datasource.driver-class-name", () -> "org.h2.Driver");
    }

    @Autowired private HostSecurityNotificationRepository notifications;
    @Autowired private ApplicationEventPublisher events;
    @Autowired private PlatformTransactionManager transactions;

    @MockitoBean private HostSecurityScanRepository scans;
    @MockitoBean private HostSecurityNotificationPolicyResolver policies;
    @MockitoBean private ChannelMessageRouter channels;
    @MockitoBean private ChatNotificationService chat;
    @MockitoBean private AuditLogService audit;
    @MockitoBean private LiteUserAccess users;

    @BeforeEach
    void setup() {
        notifications.deleteAll();
        when(policies.resolve(any())).thenReturn(new HostSecurityNotificationPolicy(
                HostSecuritySeverity.HIGH, Set.of("inapp"),
                Set.of(HostSecurityNotificationEvent.SCAN_PARTIAL)));
        User user = new User();
        user.setId(7L);
        user.setUsername("alice");
        user.setStatus(1);
        when(users.requireActive(7L)).thenReturn(user);
    }

    @Test
    @DisplayName("AFTER_COMMIT in-app success lands one durable notification row")
    void afterCommitInAppSuccessPersists() throws Exception {
        when(chat.securityEvent(eq(7L), isNull(), anyString(), anyString(), anyString())).thenReturn(true);

        publishInCommittedTransaction();

        List<HostSecurityNotification> rows = notifications.findAll();
        assertThat(rows).hasSize(1);
        HostSecurityNotification row = rows.get(0);
        assertThat(row.getEventId()).isEqualTo("scan:8:waiting-expired");
        assertThat(row.getDedupeKey()).isEqualTo("scan:8:waiting-expired");
        assertThat(row.getChannel()).isEqualTo("inapp");
        assertThat(row.getStatus()).isEqualTo(HostSecurityNotificationStatus.DELIVERED);
        assertThat(row.getAttempt()).isEqualTo(1);
        assertThat(row.getSentAt()).isNotNull();
        var json = new ObjectMapper();
        assertThat(json.readTree(row.getDeliveryReceiptJson())).isEqualTo(json.readTree("""
                {"channel":"inapp","outcome":"DELIVERED","targets":1,"counts":{"DELIVERED":1}}
                """));
    }

    @Test
    void partialExternalDeliveryPersistsCountsWithConstrainedStatusAndReplayKeepsTheOriginalReceipt() throws Exception {
        when(policies.resolve(any())).thenReturn(new HostSecurityNotificationPolicy(
                HostSecuritySeverity.HIGH, Set.of("telegram"), Set.of(HostSecurityNotificationEvent.SCAN_PARTIAL)));
        when(channels.pushMessageDetailed(eq("telegram"), anyString())).thenReturn(
                new ChannelMessageRouter.PushReceipt(PushOutcome.DELIVERED,
                        Map.of("destination-a", PushOutcome.DELIVERED, "destination-b", PushOutcome.UNKNOWN)));

        publishInCommittedTransaction();
        publishInCommittedTransaction();

        verify(channels).pushMessageDetailed(eq("telegram"), anyString());
        List<HostSecurityNotification> rows = notifications.findAll();
        assertThat(rows).hasSize(1);
        HostSecurityNotification row = rows.get(0);
        assertThat(row.getStatus()).isEqualTo(HostSecurityNotificationStatus.DELIVERED);
        assertThat(row.getAttempt()).isEqualTo(1);
        assertThat(row.getLastError()).isNull();
        var json = new ObjectMapper();
        assertThat(json.readTree(row.getDeliveryReceiptJson())).isEqualTo(json.readTree("""
                {"channel":"telegram","outcome":"DELIVERED","targets":2,"counts":{"DELIVERED":1,"UNKNOWN":1}}
                """));
    }

    @Test
    @DisplayName("AFTER_COMMIT in-app failure still lands a FAILED row instead of losing the insert")
    void afterCommitInAppFailureStillPersists() {
        when(chat.securityEvent(eq(7L), isNull(), anyString(), anyString(), anyString())).thenReturn(false);

        publishInCommittedTransaction();

        List<HostSecurityNotification> rows = notifications.findAll();
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).getStatus()).isEqualTo(HostSecurityNotificationStatus.FAILED);
        assertThat(rows.get(0).getAttempt()).isEqualTo(1);
        assertThat(rows.get(0).getLastError()).isEqualTo("inapp_write_failed");
    }

    @Test
    @DisplayName("a second delivery of the same event does not duplicate the committed fact")
    void dedupeStillHoldsAcrossNewTransactions() {
        when(chat.securityEvent(eq(7L), isNull(), anyString(), anyString(), anyString())).thenReturn(true);

        publishInCommittedTransaction();
        publishInCommittedTransaction();

        assertThat(notifications.countByEventId("scan:8:waiting-expired")).isEqualTo(1);
    }

    private void publishInCommittedTransaction() {
        new TransactionTemplate(transactions).executeWithoutResult(status ->
                events.publishEvent(new HostSecurityNotificationEvent(
                        "scan:8:waiting-expired", "scan:8:waiting-expired", null, null,
                        HostSecuritySeverity.HIGH, HostSecurityNotificationEvent.SCAN_PARTIAL,
                        "扫描 #8 等待确认过期，部分完成", 7L)));
    }
}
