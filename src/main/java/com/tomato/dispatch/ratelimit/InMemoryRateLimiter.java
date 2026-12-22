package com.tomato.dispatch.ratelimit;

import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * In-memory fixed-window limiter used for tests and local development without
 * Redis. Production uses {@link RedisRateLimiter} so counters are shared
 * between instances.
 */
@Component
@ConditionalOnProperty(name = "app.rate-limit.store", havingValue = "memory")
public class InMemoryRateLimiter implements RateLimiter {

    private static final int CLEANUP_THRESHOLD = 10_000;

    private final Clock clock;
    private final ConcurrentHashMap<String, WindowCounter> windows = new ConcurrentHashMap<>();

    public InMemoryRateLimiter(Clock clock) {
        this.clock = clock;
    }

    @Override
    public RateLimitDecision tryAcquire(String key, int limit, Duration window) {
        long windowMillis = Math.max(1L, window.toMillis());
        long now = clock.millis();
        long windowStart = Math.floorDiv(now, windowMillis) * windowMillis;
        long resetAt = windowStart + windowMillis;
        long resetEpochSeconds = (resetAt + 999L) / 1000L;

        WindowCounter counter = windows.computeIfAbsent(key + ":" + windowStart,
                ignored -> new WindowCounter(resetAt));
        int current = counter.count().incrementAndGet();

        if (windows.size() > CLEANUP_THRESHOLD) {
            windows.entrySet().removeIf(entry -> entry.getValue().expiresAt() <= now);
        }

        if (current <= limit) {
            return RateLimitDecision.allow(limit, (long) limit - current, resetEpochSeconds);
        }
        long retryAfterSeconds = Math.max(1L, (resetAt - now + 999L) / 1000L);
        return RateLimitDecision.reject(limit, retryAfterSeconds, resetEpochSeconds);
    }

    private record WindowCounter(AtomicInteger count, long expiresAt) {
        WindowCounter(long expiresAt) {
            this(new AtomicInteger(), expiresAt);
        }
    }
}
