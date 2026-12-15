package com.easyshell.server.hostsecurity.notification;

import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.model.HostSecurityScanType;
import com.easyshell.server.hostsecurity.model.HostSecuritySeverity;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class HostSecurityNotificationPolicyTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void acceptsUiMinimumSeverityAndLegacyReopenedEvent() throws Exception {
        var policy = HostSecurityNotificationPolicy.parse(json.readTree("""
                {"minimumSeverity":"MEDIUM","channels":["telegram","inapp"],
                 "events":["REOPENED","SCAN_PARTIAL"]}
                """));

        assertThat(policy.minSeverity()).isEqualTo(HostSecuritySeverity.MEDIUM);
        assertThat(policy.channels()).containsExactlyInAnyOrder("telegram", "inapp");
        assertThat(policy.events()).containsExactlyInAnyOrder(
                HostSecurityNotificationEvent.FINDING_REOPENED,
                HostSecurityNotificationEvent.SCAN_PARTIAL);
        assertThat(policy.allows(HostSecuritySeverity.MEDIUM,
                HostSecurityNotificationEvent.FINDING_REOPENED)).isTrue();
        assertThat(policy.allows(HostSecuritySeverity.LOW,
                HostSecurityNotificationEvent.FINDING_REOPENED)).isFalse();
    }

    @Test
    void stillAcceptsLegacyMinSeverityAndCanonicalEventName() throws Exception {
        var policy = HostSecurityNotificationPolicy.parse(json.readTree("""
                {"minSeverity":"HIGH","channels":["telegram"],"events":["FINDING_REOPENED"]}
                """));

        assertThat(policy.minSeverity()).isEqualTo(HostSecuritySeverity.HIGH);
        assertThat(policy.events()).containsExactly(HostSecurityNotificationEvent.FINDING_REOPENED);
    }

    @Test
    void scheduledRoutingUsesEditedPolicyWithoutInheritingAnyLegacyRoutes() {
        var policy = resolve("""
                {"notifyPolicy":{"minimumSeverity":"HIGH","minSeverity":"LOW","channels":["inapp"],
                                 "events":["REOPENED"]},
                 "notifications":{"channelsBySeverity":{"LOW":["telegram"],"HIGH":["slack"]}},
                 "severityNotifyPolicy":{"channels":["telegram"]}}
                """);
        assertThat(policy.channelsFor(HostSecuritySeverity.LOW, HostSecurityNotificationEvent.FINDING_REOPENED))
                .isEmpty();
        assertThat(policy.channelsFor(HostSecuritySeverity.HIGH, HostSecurityNotificationEvent.FINDING_REOPENED))
                .containsExactly("inapp");
        assertThat(policy.channelsFor(HostSecuritySeverity.HIGH, HostSecurityNotificationEvent.SCAN_FAILED))
                .isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"notifyPolicy", "notifications", "severityNotifyPolicy"})
    void scheduledAliasHonorsExplicitEmptyEvents(String key) {
        var policy = resolve("""
                {"%s":{"minSeverity":"LOW","channels":["telegram"],"events":[]}}
                """.formatted(key));
        assertThat(policy.channels()).containsExactly("telegram");
        assertThat(policy.events()).isEmpty();
        assertThat(policy.channelsFor(HostSecuritySeverity.HIGH, HostSecurityNotificationEvent.FINDING_NEW))
                .isEmpty();
    }

    private HostSecurityNotificationPolicy resolve(String raw) {
        var scans = mock(HostSecurityScanRepository.class);
        var scan = new HostSecurityScan();
        scan.setScanType(HostSecurityScanType.SCHEDULED);
        scan.setScheduledTaskId(5L);
        when(scans.findById(11L)).thenReturn(Optional.of(scan));
        var jdbc = mock(JdbcTemplate.class);
        when(jdbc.query(anyString(), org.mockito.ArgumentMatchers.<RowMapper<String>>any(), eq(5L)))
                .thenReturn(List.of(raw));
        var resolver = new HostSecurityNotificationPolicyResolver(scans, null, null, jdbc, json);
        return resolver.resolve(HostSecurityNotificationEvent.scan("event", "dedupe", 11L,
                HostSecuritySeverity.HIGH, HostSecurityNotificationEvent.SCAN_FAILED, "summary", 7L));
    }
}
