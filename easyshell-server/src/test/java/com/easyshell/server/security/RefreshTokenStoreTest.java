package com.easyshell.server.security;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class RefreshTokenStoreTest {

    @Test
    void revokeUsesScanNotKeysAndDeletesOnlyTheUsersTokens() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        Cursor<String> cursor = mock(Cursor.class);
        when(redis.scan(any(ScanOptions.class))).thenReturn(cursor);
        when(cursor.hasNext()).thenReturn(true, true, false);
        when(cursor.next()).thenReturn("easyshell:refresh:7:a", "easyshell:refresh:7:b");
        var store = new RefreshTokenStore(redis);

        store.revokeAllForUser(7L);

        verify(redis).delete(List.of("easyshell:refresh:7:a", "easyshell:refresh:7:b"));
        verify(redis, never()).keys(anyString());
        verify(redis, never()).delete("easyshell:refresh:8:a");
    }

    @Test
    void keysForAlsoUsesScanAndReturnsTheMatchingKeys() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        Cursor<String> cursor = mock(Cursor.class);
        when(redis.scan(any(ScanOptions.class))).thenReturn(cursor);
        when(cursor.hasNext()).thenReturn(true, false);
        when(cursor.next()).thenReturn("easyshell:refresh:7:token");
        var store = new RefreshTokenStore(redis);

        assertThat(store.keysFor(7L)).containsExactly("easyshell:refresh:7:token");
        verify(redis, never()).keys(anyString());
    }
}
