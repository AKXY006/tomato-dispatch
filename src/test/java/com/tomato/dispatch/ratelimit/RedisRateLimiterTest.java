package com.tomato.dispatch.ratelimit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

class RedisRateLimiterTest {

    private StringRedisTemplate redisTemplate;
    private RedisRateLimiter limiter;

    @BeforeEach
    void setUp() {
        redisTemplate = mock(StringRedisTemplate.class);
        Clock fixed = Clock.fixed(Instant.ofEpochMilli(1_700_000_040_000L), ZoneOffset.UTC);
        limiter = new RedisRateLimiter(redisTemplate, fixed);
    }

    @Test
    void allowsWhenCountIsWithinLimit() {
        when(redisTemplate.execute(any(RedisScript.class), anyList(), any())).thenReturn(List.of(2L, 45_000L));

        RateLimitDecision decision = limiter.tryAcquire("orders:user:1", 3, Duration.ofMinutes(1));

        assertTrue(decision.allowed());
        assertEquals(3, decision.limit());
        assertEquals(1, decision.remaining());
        assertEquals(0, decision.retryAfterSeconds());
    }

    @Test
    void rejectsWhenCountExceedsLimitWithRetryAfter() {
        when(redisTemplate.execute(any(RedisScript.class), anyList(), any())).thenReturn(List.of(4L, 30_000L));

        RateLimitDecision decision = limiter.tryAcquire("orders:user:1", 3, Duration.ofMinutes(1));

        assertFalse(decision.allowed());
        assertEquals(0, decision.remaining());
        assertEquals(60, decision.retryAfterSeconds());
    }

    @Test
    void failsOpenWhenRedisIsUnavailable() {
        when(redisTemplate.execute(any(RedisScript.class), anyList(), any()))
                .thenThrow(new RuntimeException("redis down"));

        RateLimitDecision decision = limiter.tryAcquire("orders:user:1", 3, Duration.ofMinutes(1));

        assertTrue(decision.allowed());
        assertEquals(3, decision.remaining());
    }
}
