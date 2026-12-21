package com.tomato.dispatch.dispatch;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

class RedisDispatchGuardTest {

    private StringRedisTemplate redisTemplate;
    private ValueOperations<String, String> valueOps;
    private RedisDispatchGuard guard;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        redisTemplate = mock(StringRedisTemplate.class);
        valueOps = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        guard = new RedisDispatchGuard(redisTemplate);
    }

    @Test
    void tryLockUsesAtomicSetIfAbsentWithTtl() {
        UUID orderId = UUID.randomUUID();
        Duration ttl = Duration.ofSeconds(5);
        when(valueOps.setIfAbsent(RedisDispatchGuard.lockKey(orderId), "tok-1", ttl)).thenReturn(true);
        when(valueOps.setIfAbsent(RedisDispatchGuard.lockKey(orderId), "tok-2", ttl)).thenReturn(false);

        assertTrue(guard.tryLockOrder(orderId, "tok-1", ttl));
        assertFalse(guard.tryLockOrder(orderId, "tok-2", ttl));
    }

    @Test
    @SuppressWarnings("unchecked")
    void unlockExecutesLuaCompareAndDeleteScript() {
        UUID orderId = UUID.randomUUID();

        guard.unlockOrder(orderId, "tok-1");

        verify(redisTemplate).execute(
                any(RedisScript.class),
                eq(List.of(RedisDispatchGuard.lockKey(orderId))),
                eq("tok-1"));
    }
}
