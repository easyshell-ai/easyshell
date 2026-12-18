package com.easyshell.server.hostsecurity.notification;

import com.easyshell.server.ai.channel.ChannelMessageRouter;
import com.easyshell.server.ai.channel.PushOutcome;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.service.ChatNotificationService;
import com.easyshell.server.hostsecurity.entity.HostSecurityNotification;
import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.model.HostSecurityNotificationStatus;
import com.easyshell.server.hostsecurity.model.HostSecurityScanType;
import com.easyshell.server.hostsecurity.model.HostSecuritySeverity;
import com.easyshell.server.hostsecurity.repository.HostSecurityNotificationRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityObservationRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanRepository;
import com.easyshell.server.model.entity.SystemConfig;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.SystemConfigRepository;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AuditLogService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@DisplayName("H-3B notification policy, per-channel outcomes, dedupe and masking")
class HostSecurityNotificationServiceTest {

    private final HostSecurityNotificationRepository notifications = mock(HostSecurityNotificationRepository.class);
    private final HostSecurityScanRepository scans = mock(HostSecurityScanRepository.class);
    private final HostSecurityObservationRepository observations = mock(HostSecurityObservationRepository.class);
    private final SystemConfigRepository configs = mock(SystemConfigRepository.class);
    private final ChannelMessageRouter channels = mock(ChannelMessageRouter.class);
    private final ChatNotificationService chat = mock(ChatNotificationService.class);
    private final AuditLogService audit = mock(AuditLogService.class);
    private final LiteUserAccess users = mock(LiteUserAccess.class);

    private final DriverManagerDataSource source = new DriverManagerDataSource(
            "jdbc:h2:mem:security-notify-" + java.util.UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
    private final JdbcTemplate jdbc = new JdbcTemplate(source);
    private final HostSecurityNotificationPolicyResolver resolver = new HostSecurityNotificationPolicyResolver(
            scans, observations, configs, jdbc, new ObjectMapper());
    private final HostSecurityNotificationService service = new HostSecurityNotificationService(
            notifications, scans, resolver, channels, chat, new SensitiveDataFilter(), audit, users, jdbc);

    private final AtomicLong ids = new AtomicLong(500);
    private final java.util.Set<String> insertedKeys = new java.util.HashSet<>();
    private HostSecurityScan scan;

    @BeforeEach
    void setup() {
        User user = new User();
        user.setId(7L);
        user.setUsername("alice");
        user.setStatus(1);
        when(users.requireActive(7L)).thenReturn(user);
        when(configs.findByConfigKey(HostSecurityNotificationPolicyResolver.DEFAULT_POLICY_KEY))
                .thenReturn(Optional.empty());

        scan = new HostSecurityScan();
        scan.setId(11L);
        scan.setScanType(HostSecurityScanType.SCHEDULED);
        scan.setScheduledTaskId(5L);
        scan.setActorUserId(7L);
        scan.setAiSessionId("scan_5_7");
        when(scans.findById(11L)).thenReturn(Optional.of(scan));

        jdbc.execute("CREATE TABLE ai_scheduled_task(id BIGINT PRIMARY KEY,security_policy_json VARCHAR(32000))");
        jdbc.update("INSERT INTO ai_scheduled_task(id,security_policy_json) VALUES(5,?)",
                "{\"objective\":\"check ssh\"}");
        jdbc.execute("CREATE TABLE host_security_scan(id BIGINT PRIMARY KEY,notification_state VARCHAR(24))");
        jdbc.update("INSERT INTO host_security_scan(id,notification_state) VALUES(11,NULL)");
        jdbc.execute("""
                CREATE TABLE host_security_notification(
                    id BIGINT PRIMARY KEY, scan_id BIGINT, channel VARCHAR(32), status VARCHAR(16),
                    attempt INT DEFAULT 0, last_error VARCHAR(500), delivery_receipt_json TEXT
                )
                """);

        when(notifications.saveAndFlush(any(HostSecurityNotification.class))).thenAnswer(invocation -> {
            HostSecurityNotification row = invocation.getArgument(0);
            if (!insertedKeys.add(row.getDedupeKey() + "|" + row.getChannel())) {
                throw new DataIntegrityViolationException("duplicate");
            }
            row.setId(ids.incrementAndGet());
            jdbc.update("INSERT INTO host_security_notification(id,scan_id,channel,status) VALUES(?,?,?,?)",
                    row.getId(), row.getScanId(), row.getChannel(), row.getStatus().name());
            return row;
        });
        when(notifications.save(any(HostSecurityNotification.class))).thenAnswer(invocation -> {
            HostSecurityNotification row = invocation.getArgument(0);
            jdbc.update("""
                    UPDATE host_security_notification SET status=?,attempt=?,last_error=?,delivery_receipt_json=? WHERE id=?
                    """, row.getStatus().name(), row.getAttempt(), row.getLastError(), row.getDeliveryReceiptJson(), row.getId());
            return row;
        });
        when(chat.securityEvent(eq(7L), any(), anyString(), anyString(), anyString())).thenReturn(true);
    }

    @Test
    @DisplayName("severity threshold and event allowlist gate both external and in-app channels")
    void thresholdAndEventAllowlist() {
        policy("HIGH", List.of("telegram", "inapp"), List.of("FINDING_NEW"));
        when(channels.pushMessageDetailed(eq("telegram"), anyString())).thenReturn(
                new ChannelMessageRouter.PushReceipt(PushOutcome.DELIVERED,
                        Map.of("target-1", PushOutcome.DELIVERED)));

        service.deliver(event("FINDING_NEW", HostSecuritySeverity.MEDIUM, "medium risk"));
        verifyNoInteractions(channels, chat);

        service.deliver(event("FINDING_NEW", HostSecuritySeverity.HIGH, "high risk"));
        verify(channels).pushMessageDetailed(eq("telegram"), anyString());
        verify(chat).securityEvent(eq(7L), eq("scan_5_7"), anyString(), anyString(), anyString());
        assertThat(notificationState()).isEqualTo("DELIVERED");

        service.deliver(event("NEEDS_REVIEW", HostSecuritySeverity.HIGH, "review"));
        verifyNoMoreInteractions(channels);
    }

    @Test
    @DisplayName("per-channel receipts map to DELIVERED, SKIPPED and FAILED without changing transport semantics")
    void perChannelOutcomes() {
        policy("HIGH", List.of("telegram", "discord", "slack"), List.of("SCAN_FAILED"));
        when(channels.pushMessageDetailed(eq("telegram"), anyString())).thenReturn(
                new ChannelMessageRouter.PushReceipt(PushOutcome.DELIVERED,
                        Map.of("target-1", PushOutcome.DELIVERED)));
        when(channels.pushMessageDetailed(eq("discord"), anyString())).thenReturn(
                new ChannelMessageRouter.PushReceipt(PushOutcome.CHANNEL_NOT_RUNNING, Map.of()));
        when(channels.pushMessageDetailed(eq("slack"), anyString())).thenReturn(
                new ChannelMessageRouter.PushReceipt(PushOutcome.PUSH_FAILED,
                        Map.of("target-1", PushOutcome.PUSH_FAILED)));

        service.deliver(scanEvent("scan:11:failed", HostSecurityNotificationEvent.SCAN_FAILED));

        ArgumentCaptor<HostSecurityNotification> rows = ArgumentCaptor.forClass(HostSecurityNotification.class);
        verify(notifications, times(3)).saveAndFlush(rows.capture());
        assertThat(rows.getAllValues()).extracting(HostSecurityNotification::getChannel)
                .containsExactlyInAnyOrder("telegram", "discord", "slack");
        assertThat(rows.getAllValues()).extracting(HostSecurityNotification::getStatus)
                .containsExactlyInAnyOrder(HostSecurityNotificationStatus.DELIVERED,
                        HostSecurityNotificationStatus.SKIPPED, HostSecurityNotificationStatus.FAILED);
        verify(notifications).save(argThat(row -> row.getChannel().equals("telegram")
                && row.getStatus() == HostSecurityNotificationStatus.DELIVERED));
        verify(notifications).save(argThat(row -> row.getChannel().equals("discord")
                && row.getStatus() == HostSecurityNotificationStatus.SKIPPED));
        verify(notifications).save(argThat(row -> row.getChannel().equals("slack")
                && row.getStatus() == HostSecurityNotificationStatus.FAILED));
        assertThat(notificationState()).isEqualTo("PARTIAL");
    }

    @Test
    void mixedTargetsArePartialAndChannelAliasesDoNotResend() {
        policy("HIGH", List.of("wecom", "wechat-work"), List.of("SCAN_FAILED"));
        when(channels.pushMessageDetailed(eq("wechat-work"), anyString())).thenReturn(
                new ChannelMessageRouter.PushReceipt(PushOutcome.DELIVERED,
                        Map.of("target-1", PushOutcome.DELIVERED, "target-2", PushOutcome.UNKNOWN)));

        service.deliver(scanEvent("scan:11:failed", HostSecurityNotificationEvent.SCAN_FAILED));

        verify(channels).pushMessageDetailed(eq("wechat-work"), anyString());
        verifyNoMoreInteractions(channels);
        assertThat(notificationState()).isEqualTo("PARTIAL");
    }

    @Test
    void partialReceiptCountsEveryOutcomeWithoutDestinationsAndSurvivesDiagnosticChanges() throws Exception {
        policy("HIGH", List.of("telegram"), List.of("SCAN_FAILED"));
        when(channels.pushMessageDetailed(eq("telegram"), anyString())).thenReturn(
                new ChannelMessageRouter.PushReceipt(PushOutcome.DELIVERED, Map.of(
                        "private-a", PushOutcome.DELIVERED, "private-b", PushOutcome.DELIVERED,
                        "private-c", PushOutcome.UNKNOWN, "private-d", PushOutcome.PUSH_FAILED,
                        "private-e", PushOutcome.INVALID_TARGET)));
        var event = scanEvent("scan:11:failed", HostSecurityNotificationEvent.SCAN_FAILED);
        service.deliver(event);

        var json = new ObjectMapper();
        String receipt = jdbc.queryForObject("SELECT delivery_receipt_json FROM host_security_notification", String.class);
        assertThat(json.readTree(receipt)).isEqualTo(json.readTree("""
                {"channel":"telegram","outcome":"DELIVERED","targets":5,
                 "counts":{"DELIVERED":2,"UNKNOWN":1,"PUSH_FAILED":1,"INVALID_TARGET":1}}
                """));
        assertThat(jdbc.queryForObject("SELECT status FROM host_security_notification", String.class)).isEqualTo("DELIVERED");
        verify(audit).log(eq(7L), anyString(), eq("SECURITY_NOTIFICATION_RESULT"), anyString(), anyString(),
                argThat(detail -> !detail.contains("private-")), isNull(), eq("partial"));
        jdbc.update("UPDATE host_security_notification SET last_error='unrelated diagnostic'");
        service.deliver(event);
        assertThat(notificationState()).isEqualTo("PARTIAL");
        verify(channels).pushMessageDetailed(eq("telegram"), anyString());
    }

    @Test
    void completeExternalDeliveryNeedsMatchingProofRegardlessOfLastError() {
        policy("HIGH", List.of("telegram"), List.of("SCAN_FAILED"));
        when(channels.pushMessageDetailed(eq("telegram"), anyString())).thenReturn(
                new ChannelMessageRouter.PushReceipt(PushOutcome.DELIVERED, Map.of("a", PushOutcome.DELIVERED)));
        var event = scanEvent("scan:11:failed", HostSecurityNotificationEvent.SCAN_FAILED);
        service.deliver(event);
        jdbc.update("UPDATE host_security_notification SET last_error='partial;targets=2;unknown=1'");
        service.deliver(event);
        assertThat(notificationState()).isEqualTo("DELIVERED");

        jdbc.update("UPDATE host_security_notification SET attempt=0");
        service.deliver(event);
        assertThat(notificationState()).isEqualTo("UNKNOWN");
        jdbc.update("UPDATE host_security_notification SET attempt=1,delivery_receipt_json=NULL");
        service.deliver(event);
        assertThat(notificationState()).isEqualTo("UNKNOWN");
        jdbc.update("UPDATE host_security_notification SET last_error=NULL");
        service.deliver(event);
        assertThat(notificationState()).isEqualTo("UNKNOWN");
        verify(channels).pushMessageDetailed(eq("telegram"), anyString());
    }

    @Test
    void corruptedOrContradictoryStoredReceiptsAreUnknownAndNeverResent() {
        policy("HIGH", List.of("telegram"), List.of("SCAN_FAILED"));
        when(channels.pushMessageDetailed(eq("telegram"), anyString())).thenReturn(
                new ChannelMessageRouter.PushReceipt(PushOutcome.DELIVERED, Map.of("a", PushOutcome.DELIVERED)));
        var event = scanEvent("scan:11:failed", HostSecurityNotificationEvent.SCAN_FAILED);
        service.deliver(event);
        String prefix = "{\"channel\":\"telegram\",\"outcome\":\"DELIVERED\",\"targets\":1,\"counts\":";
        String valid = prefix + "{\"DELIVERED\":1}}";
        for (String invalid : List.of("{", "null", "{}", valid + "{}", valid.replace("telegram", "inapp"),
                prefix + "{\"DELIVERED\":2}}", prefix + "{\"DELIVERED\":1.0}}", prefix + "{\"DELIVERED\":\"1\"}}",
                prefix + "{\"DELIVERED\":0,\"UNKNOWN\":1}}", prefix + "{\"DELIVERED\":2,\"UNKNOWN\":-1}}",
                prefix + "{\"DELIVERED\":1,\"DELIVERED\":1}}", prefix + "{\"PUSH_FAILED\":1}}",
                prefix + "{\"DELIVERED\":1,\"UNKNOWN\":2147483647,\"PUSH_FAILED\":2147483647,\"NO_TARGETS\":2}}",
                valid.replace("DELIVERED", "PUSH_FAILED"))) {
            jdbc.update("UPDATE host_security_notification SET delivery_receipt_json=?", invalid);
            jdbc.update("UPDATE host_security_scan SET notification_state=NULL");
            service.deliver(event);
            assertThat(notificationState()).as(invalid).isEqualTo("UNKNOWN");
        }
        verify(channels).pushMessageDetailed(eq("telegram"), anyString());
    }

    @Test
    void legacyInAppWriteIsDefinitiveButCannotProveExternalDelivery() {
        policy("HIGH", List.of("inapp"), List.of("SCAN_FAILED"));
        var event = scanEvent("scan:11:failed", HostSecurityNotificationEvent.SCAN_FAILED);
        service.deliver(event);
        jdbc.update("UPDATE host_security_notification SET delivery_receipt_json=NULL,last_error='partial;'");
        service.deliver(event);
        assertThat(notificationState()).isEqualTo("DELIVERED");
        jdbc.update("""
                INSERT INTO host_security_notification(id,scan_id,channel,status,attempt)
                VALUES(1,11,'telegram','DELIVERED',1)
                """);
        service.deliver(event);
        assertThat(notificationState()).isEqualTo("PARTIAL");
        verify(chat).securityEvent(eq(7L), any(), anyString(), anyString(), anyString());
        verifyNoInteractions(channels);
    }

    @Test
    void skippedExternalChannelWithAnInAppWriteIsPartial() {
        policy("HIGH", List.of("inapp", "telegram"), List.of("SCAN_FAILED"));
        when(channels.pushMessageDetailed(eq("telegram"), anyString())).thenReturn(
                new ChannelMessageRouter.PushReceipt(PushOutcome.CHANNEL_NOT_RUNNING, Map.of()));
        service.deliver(scanEvent("scan:11:failed", HostSecurityNotificationEvent.SCAN_FAILED));
        assertThat(notificationState()).isEqualTo("PARTIAL");
        assertThat(jdbc.queryForObject("""
                SELECT attempt FROM host_security_notification WHERE channel='telegram' AND status='SKIPPED'
                """, Integer.class)).isZero();
    }

    @Test
    void invalidOrMissingTransportFactsCannotAssertSuccessOrDefiniteFailure() throws Exception {
        policy("HIGH", List.of("telegram"), List.of("SCAN_FAILED"));
        when(channels.pushMessageDetailed(eq("telegram"), anyString()))
                .thenReturn(new ChannelMessageRouter.PushReceipt(PushOutcome.DELIVERED, Map.of()),
                        new ChannelMessageRouter.PushReceipt(PushOutcome.DELIVERED, Map.of("a", PushOutcome.UNKNOWN)),
                        new ChannelMessageRouter.PushReceipt(PushOutcome.PUSH_FAILED, Map.of("a", PushOutcome.DELIVERED)),
                        new ChannelMessageRouter.PushReceipt(PushOutcome.DELIVERED, null), null)
                .thenThrow(new IllegalStateException("private-destination"));
        for (int i = 0; i < 6; i++) {
            var event = scanEvent("scan:11:failed:" + i, HostSecurityNotificationEvent.SCAN_FAILED);
            service.deliver(event);
            service.deliver(event);
            assertThat(notificationState()).isEqualTo("UNKNOWN");
        }
        var json = new ObjectMapper();
        var receipts = jdbc.queryForList("""
                SELECT delivery_receipt_json FROM host_security_notification WHERE status='UNKNOWN' AND attempt=1
                """, String.class);
        assertThat(receipts).hasSize(6);
        for (String receipt : receipts) {
            assertThat(json.readTree(receipt)).isEqualTo(json.readTree("""
                    {"channel":"telegram","outcome":"UNKNOWN","targets":0,"counts":{}}
                    """));
        }
        verify(channels, times(6)).pushMessageDetailed(eq("telegram"), anyString());
    }

    @Test
    @DisplayName("UNKNOWN stays UNKNOWN and is never retried as failed")
    void unknownIsNeverRetried() {
        policy("HIGH", List.of("telegram"), List.of("SCAN_FAILED"));
        when(channels.pushMessageDetailed(eq("telegram"), anyString())).thenReturn(
                new ChannelMessageRouter.PushReceipt(PushOutcome.UNKNOWN,
                        Map.of("target-1", PushOutcome.UNKNOWN)));

        service.deliver(scanEvent("scan:11:failed", HostSecurityNotificationEvent.SCAN_FAILED));
        service.deliver(scanEvent("scan:11:failed", HostSecurityNotificationEvent.SCAN_FAILED));

        ArgumentCaptor<HostSecurityNotification> row = ArgumentCaptor.forClass(HostSecurityNotification.class);
        verify(notifications, times(2)).saveAndFlush(row.capture());
        assertThat(row.getAllValues().get(0).getStatus()).isEqualTo(HostSecurityNotificationStatus.UNKNOWN);
        assertThat(row.getAllValues().get(1).getStatus()).isEqualTo(HostSecurityNotificationStatus.PENDING);
        assertThat(notificationState()).isEqualTo("UNKNOWN");
        verify(channels, times(1)).pushMessageDetailed(eq("telegram"), anyString());
    }

    @Test
    @DisplayName("the same event id/dedupe key is pushed only once per channel")
    void duplicateEventIsSkippedBeforePush() {
        policy("HIGH", List.of("telegram"), List.of("FINDING_NEW"));
        when(channels.pushMessageDetailed(eq("telegram"), anyString())).thenReturn(
                new ChannelMessageRouter.PushReceipt(PushOutcome.DELIVERED,
                        Map.of("target-1", PushOutcome.DELIVERED)));

        HostSecurityNotificationEvent event = event("FINDING_NEW", HostSecuritySeverity.HIGH,
                "Open SSH root login");
        service.deliver(event);
        service.deliver(event);

        verify(notifications, times(2)).saveAndFlush(any(HostSecurityNotification.class));
        verify(channels, times(1)).pushMessageDetailed(eq("telegram"), anyString());
    }

    @Test
    @DisplayName("external text masks secrets and is bounded; no description, script or log is copied")
    void masksAndBoundsExternalText() {
        policy("LOW", List.of("telegram"), List.of("FINDING_NEW"));
        when(channels.pushMessageDetailed(eq("telegram"), anyString())).thenReturn(
                new ChannelMessageRouter.PushReceipt(PushOutcome.DELIVERED,
                        Map.of("target-1", PushOutcome.DELIVERED)));
        String summary = "password=supersecret123 " + "x".repeat(3000);

        service.deliver(event("FINDING_NEW", HostSecuritySeverity.LOW, summary));

        ArgumentCaptor<String> message = ArgumentCaptor.forClass(String.class);
        verify(channels).pushMessageDetailed(eq("telegram"), message.capture());
        assertThat(message.getValue()).doesNotContain("supersecret123");
        assertThat(message.getValue()).contains("***");
        assertThat(message.getValue().length()).isLessThanOrEqualTo(800);
        assertThat(message.getValue()).contains("新增风险", "请登录 EasyShell");
    }

    @Test
    @DisplayName("manual scans use in-app only unless a SystemConfig default opts into external channels")
    void manualScanDefaultsToInAppOnly() {
        scan.setScanType(HostSecurityScanType.MANUAL);
        scan.setScheduledTaskId(null);

        service.deliver(event("FINDING_NEW", HostSecuritySeverity.HIGH, "manual risk"));

        verifyNoInteractions(channels);
        verify(chat).securityEvent(eq(7L), eq("scan_5_7"), anyString(), anyString(), anyString());

        SystemConfig config = new SystemConfig();
        config.setConfigKey(HostSecurityNotificationPolicyResolver.DEFAULT_POLICY_KEY);
        config.setConfigValue("{\"minSeverity\":\"HIGH\",\"channels\":[\"telegram\"],"
                + "\"events\":[\"FINDING_NEW\"]}");
        when(configs.findByConfigKey(HostSecurityNotificationPolicyResolver.DEFAULT_POLICY_KEY))
                .thenReturn(Optional.of(config));

        service.deliver(event("FINDING_NEW", HostSecuritySeverity.HIGH, "manual risk"));
        verify(channels).pushMessageDetailed(eq("telegram"), anyString());
    }

    @Test
    @DisplayName("older severity-map notifyPolicy remains readable")
    void legacySeverityMapPolicy() {
        jdbc.update("UPDATE ai_scheduled_task SET security_policy_json=? WHERE id=5",
                "{\"objective\":\"check ssh\",\"notifyPolicy\":{\"MEDIUM\":[\"telegram\"]}}");

        service.deliver(scanEvent("scan:11:partial", HostSecurityNotificationEvent.SCAN_PARTIAL));

        verify(channels).pushMessageDetailed(eq("telegram"), anyString());
    }

    @Test
    @DisplayName("no notifications block means no notification, not a guessed default")
    void missingPolicyDoesNotNotify() {
        service.deliver(event("FINDING_NEW", HostSecuritySeverity.HIGH, "no policy"));

        verifyNoInteractions(channels, chat);
        verifyNoInteractions(notifications);
    }

    private void policy(String minSeverity, List<String> channels, List<String> events) {
        try {
            var mapper = new ObjectMapper();
            var root = mapper.createObjectNode();
            root.put("objective", "check ssh");
            var notify = root.putObject("notifications");
            notify.put("minSeverity", minSeverity);
            var channelArray = notify.putArray("channels");
            channels.forEach(channelArray::add);
            var eventArray = notify.putArray("events");
            events.forEach(eventArray::add);
            jdbc.update("UPDATE ai_scheduled_task SET security_policy_json=? WHERE id=5",
                    mapper.writeValueAsString(root));
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }

    private HostSecurityNotificationEvent event(String type, HostSecuritySeverity severity, String summary) {
        return new HostSecurityNotificationEvent("finding:100:new", "finding:100:new", 11L, 100L,
                severity, type, summary, 7L);
    }

    private HostSecurityNotificationEvent scanEvent(String id, String type) {
        return new HostSecurityNotificationEvent(id, id, 11L, null,
                HostSecuritySeverity.HIGH, type, "scan #11", 7L);
    }

    private String notificationState() {
        return jdbc.queryForObject("SELECT notification_state FROM host_security_scan WHERE id=11",
                String.class);
    }
}
