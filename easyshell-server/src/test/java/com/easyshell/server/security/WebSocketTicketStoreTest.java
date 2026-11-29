package com.easyshell.server.security;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.time.Instant;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WebSocketTicketStoreTest {

    private StringRedisTemplate redis;
    private ValueOperations<String, String> values;
    private WebSocketTicketStore store;

    @BeforeEach
    void setUp() {
        redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> mockedValues = mock(ValueOperations.class);
        values = mockedValues;
        when(redis.opsForValue()).thenReturn(values);
        store = new WebSocketTicketStore(redis);
    }

    @Test
    void issueProduces32RandomBytesWith30SecondTtl() {
        Instant expiresAt = Instant.now().plusSeconds(600);

        String ticket = store.issue(7L, 3L, expiresAt);

        assertThat(Base64.getUrlDecoder().decode(ticket)).hasSize(32);
        assertThat(ticket).hasSize(43);
        verify(values).set(eq("easyshell:ws-ticket:" + ticket),
                eq("7:3:" + expiresAt.toEpochMilli()), eq(Duration.ofSeconds(30)));
    }

    @Test
    void twoTicketsDoNotRepeat() {
        Instant expiresAt = Instant.now().plusSeconds(600);

        assertThat(store.issue(7L, 3L, expiresAt)).isNotEqualTo(store.issue(7L, 3L, expiresAt));
    }

    @Test
    void consumeUsesAtomicGetAndDeleteAndParsesIdentity() {
        Instant expiresAt = Instant.now().plusSeconds(600);
        String ticket = store.issue(7L, 3L, expiresAt);
        when(values.getAndDelete("easyshell:ws-ticket:" + ticket))
                .thenReturn("7:3:" + expiresAt.toEpochMilli());

        var identity = store.consume(ticket);

        assertThat(identity).isPresent();
        assertThat(identity.get().userId()).isEqualTo(7L);
        assertThat(identity.get().sessionGeneration()).isEqualTo(3L);
        assertThat(identity.get().expiresAt().toEpochMilli()).isEqualTo(expiresAt.toEpochMilli());
        verify(values).getAndDelete("easyshell:ws-ticket:" + ticket);
    }

    @Test
    void missingExpiredReplayedAndMalformedValuesAreEmpty() {
        Instant expiresAt = Instant.now().plusSeconds(600);
        String ticket = store.issue(7L, 3L, expiresAt);
        when(values.getAndDelete(anyString())).thenReturn(null);
        assertThat(store.consume(ticket)).isEmpty();

        when(values.getAndDelete(anyString())).thenReturn("not-a-ticket-value");
        assertThat(store.consume(ticket)).isEmpty();

        assertThat(store.consume(null)).isEmpty();
        assertThat(store.consume("wrong")).isEmpty();
    }

    @Test
    void malformedTicketDoesNotTouchRedis() {
        assertThat(store.consume("not-a-valid-ticket")).isEmpty();
        verify(values, never()).getAndDelete(anyString());
    }

    @Test
    void redisFailurePropagatesForFailClosedHandshake() {
        String ticket = store.issue(7L, 3L, Instant.now().plusSeconds(600));
        when(values.getAndDelete(anyString()))
                .thenThrow(new RedisConnectionFailureException("redis unavailable"));

        assertThatThrownBy(() -> store.consume(ticket))
                .isInstanceOf(RedisConnectionFailureException.class);
    }
}
