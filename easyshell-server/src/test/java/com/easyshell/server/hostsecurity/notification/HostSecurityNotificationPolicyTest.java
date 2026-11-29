package com.easyshell.server.hostsecurity.notification;

import com.easyshell.server.hostsecurity.model.HostSecuritySeverity;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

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
    void stillAcceptsCanonicalMinSeverityAndEventName() throws Exception {
        var policy = HostSecurityNotificationPolicy.parse(json.readTree("""
                {"minSeverity":"HIGH","channels":["telegram"],"events":["FINDING_REOPENED"]}
                """));

        assertThat(policy.minSeverity()).isEqualTo(HostSecuritySeverity.HIGH);
        assertThat(policy.events()).containsExactly(HostSecurityNotificationEvent.FINDING_REOPENED);
    }
}
