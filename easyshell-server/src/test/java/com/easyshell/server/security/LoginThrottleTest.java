package com.easyshell.server.security;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

class LoginThrottleTest {

    private final AtomicLong clock = new AtomicLong(0);
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private LoginThrottle throttle;

    @BeforeEach
    void setup() {
        throttle = new LoginThrottle(registry, clock::get);
    }

    @Test
    void oneSourceCannotLockAnAccountForAnotherSource() {
        for (int attempt = 0; attempt < 10; attempt++) {
            throttle.recordFailure("alice", "198.51.100.7");
        }
        assertThat(throttle.blockedLayer("alice", "198.51.100.7")).isEqualTo("account");
        assertThat(throttle.blockedLayer("alice", "203.0.113.9")).isNull();
        assertThat(registry.get("easyshell.auth.login.throttled").tag("layer", "account")
                .counter().count()).isEqualTo(1.0);
    }

    @Test
    void sourceLayerTriggersAfterFiftyFailuresAcrossUsernames() {
        for (int attempt = 0; attempt < 50; attempt++) {
            throttle.recordFailure("user-" + attempt, "192.0.2.44");
        }
        assertThat(throttle.blockedLayer("another-user", "192.0.2.44")).isEqualTo("source");
        assertThat(throttle.blockedLayer("another-user", "192.0.2.45")).isNull();
        assertThat(registry.get("easyshell.auth.login.throttled").tag("layer", "source")
                .counter().count()).isEqualTo(1.0);
    }

    @Test
    void accountLockExpiresAfterOneMinuteAndSourceLockAfterFive() {
        for (int attempt = 0; attempt < 10; attempt++) {
            throttle.recordFailure("alice", "192.0.2.10");
        }
        assertThat(throttle.blockedLayer("alice", "192.0.2.10")).isEqualTo("account");

        clock.addAndGet(60_000_000_000L + 1);
        assertThat(throttle.blockedLayer("alice", "192.0.2.10")).isNull();

        for (int attempt = 0; attempt < 50; attempt++) {
            throttle.recordFailure("user-" + attempt, "192.0.2.11");
        }
        assertThat(throttle.blockedLayer("someone", "192.0.2.11")).isEqualTo("source");
        clock.addAndGet(300_000_000_000L + 1);
        assertThat(throttle.blockedLayer("someone", "192.0.2.11")).isNull();
    }

    @Test
    void successClearsOnlyTheAccountBucket() {
        for (int attempt = 0; attempt < 9; attempt++) {
            throttle.recordFailure("alice", "192.0.2.12");
        }
        throttle.recordSuccess("alice", "192.0.2.12");
        for (int attempt = 0; attempt < 9; attempt++) {
            throttle.recordFailure("alice", "192.0.2.12");
        }
        assertThat(throttle.blockedLayer("alice", "192.0.2.12")).isNull();
    }

    @Test
    void bcryptGateBoundsConcurrentPasswordChecks() {
        ReflectionTestUtils.setField(throttle, "bcryptConcurrency", 2);
        ReflectionTestUtils.setField(throttle, "bcryptWaitMs", 0L);

        assertThat(throttle.tryAcquirePasswordCheck()).isTrue();
        assertThat(throttle.tryAcquirePasswordCheck()).isTrue();
        assertThat(throttle.tryAcquirePasswordCheck()).isFalse();

        throttle.releasePasswordCheck();
        assertThat(throttle.tryAcquirePasswordCheck()).isTrue();
        throttle.releasePasswordCheck();
        throttle.releasePasswordCheck();
    }
}
