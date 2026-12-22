package com.tomato.dispatch.ratelimit;

import java.time.Clock;
import java.time.Duration;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

/**
 * Redis fixed-window limiter. A single Lua script atomically increments the
 * window counter and sets its TTL, so concurrent requests across instances
 * cannot overshoot the configured budget.
 *
 * <p>If Redis is temporarily unavailable the limiter fails open (allows the
 * request and logs a warning) so a rate-limit outage does not take down order
 * ingestion.</p>
 */
@Component
@ConditionalOnProperty(name = "app.rate-limit.store", havingValue = "redis", matchIfMissing = true)
public class RedisRateLimiter implements RateLimiter {

    private static final Logger log = LoggerFactory.getLogger(RedisRateLimiter.class);

    private static final DefaultRedisScript<List> INCREMENT_SCRIPT = new DefaultRedisScript<>("""
            local current = redis.call('INCR', KEYS[1])
            if current == 1 then
                redis.call('PEXPIRE', KEYS[1], ARGV[1])
            end
            local ttl = redis.call('PTTL', KEYS[1])
            if ttl < 0 then
                ttl = tonumber(ARGV[1])
            end
            return {current, ttl}
            """, List.class);

    private final StringRedisTemplate redisTemplate;
    private final Clock clock;

    public RedisRateLimiter(StringRedisTemplate redisTemplate, Clock clock) {
        this.redisTemplate = redisTemplate;
        this.clock = clock;
    }

    @Override
    public RateLimitDecision tryAcquire(String key, int limit, Duration window) {
        long windowMillis = Math.max(1L, window.toMillis());
        long now = clock.millis();
        long windowStart = Math.floorDiv(now, windowMillis) * windowMillis;
        long resetAt = windowStart + windowMillis;
        long resetEpochSeconds = (resetAt + 999L) / 1000L;
        String redisKey = "rl:" + key + ":" + windowStart;

        try {
            List<?> result = redisTemplate.execute(
                    INCREMENT_SCRIPT, List.of(redisKey), String.valueOf(windowMillis));
            long current = result != null && !result.isEmpty() && result.getFirst() instanceof Number number
                    ? number.longValue()
                    : 0L;
            if (current <= limit) {
                return RateLimitDecision.allow(limit, limit - current, resetEpochSeconds);
            }
            long retryAfterSeconds = Math.max(1L, (resetAt - now + 999L) / 1000L);
            return RateLimitDecision.reject(limit, retryAfterSeconds, resetEpochSeconds);
        } catch (RuntimeException ex) {
            log.warn("Rate limiter unavailable, allowing request {}: {}", key, ex.getMessage());
            return RateLimitDecision.allow(limit, limit, resetEpochSeconds);
        }
    }
}
